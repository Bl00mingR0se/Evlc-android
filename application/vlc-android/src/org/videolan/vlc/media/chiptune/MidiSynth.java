/*
 * ************************************************************************
 *  MidiSynth.java
 * *************************************************************************
 * E-VLC: a small built-in synthesizer for MIDI files, in the style of the 8-bit game consoles (pulse, triangle and noise
 * voices). libvlc plays MIDI with FluidSynth, which needs a SoundFont: without one a MIDI file stays silent. This renders
 * a Standard MIDI File to a WAV file instead, off the main thread, and libvlc plays that.
 *
 * No Android classes are used: it can be run and tested anywhere.
 *
 * This program is free software; you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation; either version 2 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program; if not, write to the Free Software
 * Foundation, Inc., 51 Franklin Street, Fifth Floor, Boston MA 02110-1301, USA.
 * **************************************************************************
 */
package org.videolan.vlc.media.chiptune;

import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;

public final class MidiSynth {
    public static final int SAMPLE_RATE = 32000;

    /** The longest piece that is rendered, in seconds: what comes after is cut */
    public static final int MAX_SECONDS = 15 * 60;

    /** The file is not a MIDI file, or has no notes in it */
    public static final class FormatException extends Exception {
        FormatException(String message) {
            super(message);
        }
    }

    /** Lets the caller stop a long rendering */
    public interface Cancellation {
        boolean isCancelled();
    }

    // events, in the order they have to be handled when they fall on the same tick
    private static final int TEMPO = 0;
    private static final int PROGRAM = 1;
    private static final int CONTROL = 2;
    private static final int BEND = 3;
    private static final int NOTE_OFF = 4;
    private static final int NOTE_ON = 5;

    private static final int WAVE_PULSE = 0;
    private static final int WAVE_TRIANGLE = 1;
    private static final int WAVE_NOISE = 2;
    private static final int WAVE_SINE = 3;

    private static final int ATTACK = 0;
    private static final int DECAY = 1;
    private static final int SUSTAIN = 2;
    private static final int RELEASE = 3;

    private static final int MAX_VOICES = 32;
    private static final int PERCUSSION_CHANNEL = 9;
    private static final double TAIL_SECONDS = 1.5;
    private static final double MASTER_GAIN = 0.16;
    private static final int CHUNK = 4096;
    private static final int MAX_TRACKS = 4096;
    private static final int MAX_EVENTS = 1000000;

    private static final class Event {
        long tick;
        long sample;
        int kind;
        int channel;
        /** tempo (microseconds per quarter note), program, controller, note or pitch bend (-8192 to 8191) */
        int a;
        /** velocity or controller value */
        int b;
        /** the order in the file, so that the sort keeps it for events that fall on the same tick */
        int seq;
    }

    private static final Comparator<Event> ORDER = new Comparator<Event>() {
        @Override
        public int compare(Event x, Event y) {
            if (x.tick != y.tick) return x.tick < y.tick ? -1 : 1;
            if (x.kind != y.kind) return x.kind - y.kind;
            return x.seq - y.seq;
        }
    };

    private static final class Patch {
        final int wave;
        final double duty;
        final double attack;
        final double decay;
        final double sustain;
        final double release;

        Patch(int wave, double duty, double attack, double decay, double sustain, double release) {
            this.wave = wave;
            this.duty = duty;
            this.attack = attack;
            this.decay = decay;
            this.sustain = sustain;
            this.release = release;
        }
    }

    /** One patch for each of the 16 families of 8 General MIDI programs */
    private static final Patch[] FAMILIES = {
            new Patch(WAVE_PULSE, 0.25, 0.002, 0.35, 0.35, 0.12),      // piano
            new Patch(WAVE_PULSE, 0.125, 0.001, 0.25, 0.10, 0.15),     // chromatic percussion
            new Patch(WAVE_PULSE, 0.50, 0.005, 0.01, 0.90, 0.04),      // organ
            new Patch(WAVE_PULSE, 0.125, 0.001, 0.40, 0.25, 0.10),     // guitar
            new Patch(WAVE_TRIANGLE, 0.5, 0.002, 0.20, 0.70, 0.08),    // bass
            new Patch(WAVE_PULSE, 0.50, 0.040, 0.10, 0.80, 0.12),      // strings
            new Patch(WAVE_PULSE, 0.25, 0.050, 0.10, 0.80, 0.15),      // ensemble
            new Patch(WAVE_PULSE, 0.25, 0.020, 0.10, 0.80, 0.06),      // brass
            new Patch(WAVE_TRIANGLE, 0.5, 0.020, 0.05, 0.85, 0.06),    // reed
            new Patch(WAVE_TRIANGLE, 0.5, 0.030, 0.05, 0.85, 0.08),    // pipe
            new Patch(WAVE_PULSE, 0.50, 0.005, 0.05, 0.85, 0.05),      // synth lead
            new Patch(WAVE_TRIANGLE, 0.5, 0.080, 0.10, 0.80, 0.20),    // synth pad
            new Patch(WAVE_PULSE, 0.125, 0.010, 0.20, 0.40, 0.20),     // synth effects
            new Patch(WAVE_PULSE, 0.25, 0.005, 0.20, 0.50, 0.10),      // ethnic
            new Patch(WAVE_NOISE, 0.5, 0.001, 0.08, 0.00, 0.05),       // percussive
            new Patch(WAVE_NOISE, 0.5, 0.010, 0.30, 0.10, 0.20)        // sound effects
    };

    private static final class Channel {
        int program;
        double volume = 100.0 / 127.0;
        double expression = 1.0;
        /** in semitones, the pitch bend range is two */
        double bend;
        boolean pedal;
    }

    private static final class Voice {
        boolean active;
        boolean drum;
        boolean sustained;
        int channel;
        int note;
        int stage;
        int wave;
        double velocity;
        double duty;
        double phase;
        double inc;
        double level;
        double attackStep;
        double decayStep;
        double sustainLevel;
        double releaseStep;
        /** a drum fades out with this factor at each sample */
        double fade;
        /** a drum voice that is a falling tone: the factor of its frequency at each sample */
        double sweep;
        int lfsr;
        double noiseRate;
        double noiseAccumulator;
        double noiseValue;
        long started;
        double gain;
    }

    private final List<Event> events;
    private final long totalSamples;
    private final Channel[] channels = new Channel[16];
    private final Voice[] voices = new Voice[MAX_VOICES];
    private final Voice[] working = new Voice[MAX_VOICES];

    private MidiSynth(List<Event> events, long totalSamples) {
        this.events = events;
        this.totalSamples = totalSamples;
        for (int i = 0; i < channels.length; i++) channels[i] = new Channel();
        for (int i = 0; i < voices.length; i++) voices[i] = new Voice();
    }

    /**
     * Renders a Standard MIDI File (also one in a RIFF RMID wrapper) as a mono 16-bit WAV file.
     *
     * @return the length of the rendered audio, in seconds
     * @throws FormatException if the data is not a MIDI file or has no notes
     * @throws IOException if the output cannot be written, or the rendering was cancelled
     */
    public static double renderToWav(byte[] midi, File output, Cancellation cancellation) throws FormatException, IOException {
        final MidiSynth synth = prepare(midi);
        final OutputStream out = new BufferedOutputStream(new FileOutputStream(output), 1 << 16);
        try {
            WavWriter.writeHeader(out, SAMPLE_RATE, 1, synth.totalSamples * 2);
            synth.render(out, cancellation);
        } finally {
            out.close();
        }
        return synth.totalSamples / (double) SAMPLE_RATE;
    }

    /** How long the audio of a MIDI file is, in seconds (the tail that lets the last notes fade out is counted) */
    public static double lengthSeconds(byte[] midi) throws FormatException {
        return prepare(midi).totalSamples / (double) SAMPLE_RATE;
    }

    private static MidiSynth prepare(byte[] d) throws FormatException {
        final int[] division = new int[1];
        final List<Event> events = parse(d, division);
        int notes = 0;
        for (Event e : events) if (e.kind == NOTE_ON) notes++;
        if (notes == 0) throw new FormatException("There is no note in the file");
        Collections.sort(events, ORDER);
        final long cap = (long) MAX_SECONDS * SAMPLE_RATE;
        final long last = applyTempoMap(events, division[0], cap);
        // events after the cap are cut
        int keep = events.size();
        while (keep > 0 && events.get(keep - 1).sample > cap) keep--;
        final List<Event> kept = new ArrayList<Event>(events.subList(0, keep));
        final long total = Math.min(last, cap) + (long) (TAIL_SECONDS * SAMPLE_RATE);
        return new MidiSynth(kept, total);
    }

    // ---- reading the file ----

    private static int u16(byte[] d, int at) {
        return ((d[at] & 0xFF) << 8) | (d[at + 1] & 0xFF);
    }

    private static long u32(byte[] d, int at) {
        return ((long) (d[at] & 0xFF) << 24) | ((d[at + 1] & 0xFF) << 16) | ((d[at + 2] & 0xFF) << 8) | (d[at + 3] & 0xFF);
    }

    private static boolean tag(byte[] d, int at, String s) {
        if (at < 0 || at + s.length() > d.length) return false;
        for (int i = 0; i < s.length(); i++) if (d[at + i] != (byte) s.charAt(i)) return false;
        return true;
    }

    /** Where the MThd chunk is: at the start, in a RIFF RMID wrapper or after a short header some files carry */
    private static int findHeader(byte[] d) {
        if (tag(d, 0, "RIFF") && tag(d, 8, "RMID")) {
            int p = 12;
            while (p + 8 <= d.length) {
                final long len = u32(d, p + 4) ;
                final int le = (int) Math.min(len, Integer.MAX_VALUE - 16);
                if (tag(d, p, "data")) return tag(d, p + 8, "MThd") ? p + 8 : -1;
                p += 8 + le + (le & 1);
                if (p < 0) break;
            }
            return -1;
        }
        final int scan = Math.min(d.length - 4, 4096);
        for (int p = 0; p <= scan; p++) if (tag(d, p, "MThd")) return p;
        return -1;
    }

    private static List<Event> parse(byte[] d, int[] divisionOut) throws FormatException {
        final int p = findHeader(d);
        if (p < 0 || p + 14 > d.length) throw new FormatException("Not a MIDI file");
        final long headerLength = u32(d, p + 4);
        if (headerLength < 6) throw new FormatException("Not a MIDI file");
        divisionOut[0] = u16(d, p + 12);
        final List<Event> events = new ArrayList<Event>();
        final int[] seq = new int[1];
        long pos = p + 8 + headerLength;
        int tracks = 0;
        while (pos + 8 <= d.length && tracks < MAX_TRACKS) {
            final int at = (int) pos;
            final long length = u32(d, at + 4);
            final int start = at + 8;
            final int end = (int) Math.min((long) start + length, d.length);
            if (tag(d, at, "MTrk")) {
                parseTrack(d, start, end, events, seq);
                tracks++;
            }
            pos = (long) start + length;
        }
        return events;
    }

    private static void add(List<Event> out, int[] seq, long tick, int kind, int channel, int a, int b) {
        if (out.size() >= MAX_EVENTS) return;
        final Event e = new Event();
        e.tick = tick;
        e.kind = kind;
        e.channel = channel;
        e.a = a;
        e.b = b;
        e.seq = seq[0]++;
        out.add(e);
    }

    private static void parseTrack(byte[] d, int start, int end, List<Event> out, int[] seq) {
        int pos = start;
        long tick = 0;
        int running = 0;
        while (pos < end) {
            long delta = 0;
            int count = 0;
            int b;
            do {
                if (pos >= end) return;
                b = d[pos++] & 0xFF;
                delta = (delta << 7) | (b & 0x7F);
                count++;
            } while ((b & 0x80) != 0 && count < 4);
            tick += delta;
            if (pos >= end) return;
            int status = d[pos] & 0xFF;
            if (status < 0x80) {
                if (running == 0) return;
                status = running;
            } else {
                pos++;
                if (status < 0xF0) running = status;
            }
            if (status == 0xFF) {
                if (pos >= end) return;
                final int type = d[pos++] & 0xFF;
                long length = 0;
                count = 0;
                do {
                    if (pos >= end) return;
                    b = d[pos++] & 0xFF;
                    length = (length << 7) | (b & 0x7F);
                    count++;
                } while ((b & 0x80) != 0 && count < 4);
                if (pos + length > end) return;
                if (type == 0x51 && length == 3) {
                    final int tempo = ((d[pos] & 0xFF) << 16) | ((d[pos + 1] & 0xFF) << 8) | (d[pos + 2] & 0xFF);
                    if (tempo > 0) add(out, seq, tick, TEMPO, 0, tempo, 0);
                }
                pos += (int) length;
                if (type == 0x2F) return;
            } else if (status == 0xF0 || status == 0xF7) {
                long length = 0;
                count = 0;
                do {
                    if (pos >= end) return;
                    b = d[pos++] & 0xFF;
                    length = (length << 7) | (b & 0x7F);
                    count++;
                } while ((b & 0x80) != 0 && count < 4);
                if (pos + length > end) return;
                pos += (int) length;
            } else if (status >= 0xF1) {
                // system messages have no place in a file; skip what they carry
                final int skip = status == 0xF2 ? 2 : (status == 0xF1 || status == 0xF3) ? 1 : 0;
                if (pos + skip > end) return;
                pos += skip;
            } else {
                final int type = status & 0xF0;
                final int channel = status & 0x0F;
                final int need = (type == 0xC0 || type == 0xD0) ? 1 : 2;
                if (pos + need > end) return;
                final int a = d[pos] & 0x7F;
                final int v = need == 2 ? d[pos + 1] & 0x7F : 0;
                pos += need;
                switch (type) {
                    case 0x80:
                        add(out, seq, tick, NOTE_OFF, channel, a, v);
                        break;
                    case 0x90:
                        if (v == 0) add(out, seq, tick, NOTE_OFF, channel, a, 0);
                        else add(out, seq, tick, NOTE_ON, channel, a, v);
                        break;
                    case 0xB0:
                        add(out, seq, tick, CONTROL, channel, a, v);
                        break;
                    case 0xC0:
                        add(out, seq, tick, PROGRAM, channel, a, 0);
                        break;
                    case 0xE0:
                        add(out, seq, tick, BEND, channel, ((v << 7) | a) - 8192, 0);
                        break;
                    default:
                        break;
                }
            }
        }
    }

    /**
     * Gives every event its place in the output, from the tempo changes of the file.
     *
     * @return the place of the last event, in samples
     */
    private static long applyTempoMap(List<Event> events, int division, long cap) {
        final boolean smpte = (division & 0x8000) != 0;
        double ticksPerSecond = 0;
        int ticksPerQuarter = division;
        if (smpte) {
            final int frames = -(byte) (division >> 8);
            ticksPerSecond = (double) frames * (division & 0xFF);
            if (ticksPerSecond <= 0) ticksPerSecond = 30.0 * 80.0;
        } else if (ticksPerQuarter <= 0) {
            ticksPerQuarter = 480;
        }
        long lastTick = 0;
        double seconds = 0;
        double microsPerQuarter = 500000;
        long lastSample = 0;
        for (Event e : events) {
            final long delta = e.tick - lastTick;
            if (delta > 0) {
                seconds += smpte ? delta / ticksPerSecond : delta * microsPerQuarter / (1e6 * ticksPerQuarter);
                lastTick = e.tick;
            }
            e.sample = Math.round(seconds * SAMPLE_RATE);
            if (e.sample > lastSample && e.sample <= cap) lastSample = e.sample;
            if (e.kind == TEMPO && !smpte) microsPerQuarter = e.a;
        }
        return lastSample;
    }

    // ---- making the sound ----

    private void render(OutputStream out, Cancellation cancellation) throws IOException {
        final byte[] buffer = new byte[CHUNK * 2];
        long position = 0;
        int next = 0;
        while (position < totalSamples) {
            if (cancellation != null && cancellation.isCancelled()) throw new IOException("Cancelled");
            final int n = (int) Math.min(CHUNK, totalSamples - position);
            int filled = 0;
            while (filled < n) {
                final long current = position + filled;
                while (next < events.size() && events.get(next).sample <= current) handle(events.get(next++), current);
                final long due = next < events.size() ? events.get(next).sample : Long.MAX_VALUE;
                final int run = (int) Math.min((long) (n - filled), due - current);
                mix(buffer, filled, run);
                filled += run;
            }
            out.write(buffer, 0, n * 2);
            position += n;
        }
    }

    private void handle(Event e, long now) {
        final Channel ch = channels[e.channel];
        switch (e.kind) {
            case PROGRAM:
                ch.program = e.a;
                break;
            case CONTROL:
                control(e.channel, e.a, e.b);
                break;
            case BEND:
                ch.bend = e.a / 8192.0 * 2.0;
                for (Voice v : voices) if (v.active && !v.drum && v.channel == e.channel) v.inc = frequency(v.note, ch.bend) / SAMPLE_RATE;
                break;
            case NOTE_ON:
                noteOn(e.channel, e.a, e.b, now);
                break;
            case NOTE_OFF:
                noteOff(e.channel, e.a);
                break;
            default:
                break;
        }
    }

    private void control(int channel, int controller, int value) {
        final Channel ch = channels[channel];
        switch (controller) {
            case 7:
                ch.volume = value / 127.0;
                break;
            case 11:
                ch.expression = value / 127.0;
                break;
            case 64:
                final boolean down = value >= 64;
                if (ch.pedal && !down) {
                    for (Voice v : voices) if (v.active && v.channel == channel && v.sustained) release(v);
                }
                ch.pedal = down;
                break;
            case 120:
                for (Voice v : voices) if (v.channel == channel) v.active = false;
                break;
            case 121:
                ch.expression = 1.0;
                ch.bend = 0;
                ch.pedal = false;
                break;
            case 123:
                for (Voice v : voices) if (v.active && !v.drum && v.channel == channel) noteOff(channel, v.note);
                break;
            default:
                break;
        }
    }

    private static double frequency(int note, double bend) {
        return 440.0 * Math.pow(2.0, (note - 69 + bend) / 12.0);
    }

    private Voice allocate(long now) {
        Voice oldest = null;
        Voice quietest = null;
        for (Voice v : voices) {
            if (!v.active) return v;
            if (v.stage == RELEASE && (quietest == null || v.level < quietest.level)) quietest = v;
            if (oldest == null || v.started < oldest.started) oldest = v;
        }
        return quietest != null ? quietest : oldest;
    }

    private void noteOn(int channel, int note, int velocity, long now) {
        final Channel ch = channels[channel];
        // the same note again on the same channel: the first one is let go
        for (Voice v : voices) {
            if (v.active && !v.drum && v.channel == channel && v.note == note) {
                v.sustained = false;
                release(v);
            }
        }
        final Voice v = allocate(now);
        v.active = true;
        v.drum = false;
        v.sustained = false;
        v.channel = channel;
        v.note = note;
        v.velocity = velocity / 127.0;
        v.started = now;
        v.phase = 0;
        v.level = 0;
        v.stage = ATTACK;
        v.lfsr = 1;
        v.noiseAccumulator = 0;
        v.noiseValue = 1;
        if (channel == PERCUSSION_CHANNEL) {
            drum(v, note);
            return;
        }
        final Patch p = FAMILIES[(ch.program >> 3) & 15];
        v.wave = p.wave;
        v.duty = p.duty;
        v.inc = frequency(note, ch.bend) / SAMPLE_RATE;
        v.noiseRate = 2000.0 + note * 120.0;
        v.attackStep = 1.0 / Math.max(1.0, p.attack * SAMPLE_RATE);
        v.sustainLevel = p.sustain;
        v.decayStep = (1.0 - p.sustain) / Math.max(1.0, p.decay * SAMPLE_RATE);
        v.releaseStep = 0;
        v.fade = 1.0;
        v.sweep = 1.0;
        // low notes of the sound effect and percussive programs would be a rumble
        if (p.wave == WAVE_NOISE && note < 40) v.noiseRate = 2000.0;
    }

    /** The drum kit: a falling tone for the kick and the toms, noise for the rest */
    private static void drum(Voice v, int note) {
        v.drum = true;
        v.stage = SUSTAIN;
        v.level = 1.0;
        v.attackStep = 0;
        v.decayStep = 0;
        v.sustainLevel = 1.0;
        double seconds;
        double startHz = 0;
        double endHz = 0;
        double noiseRate = 8000;
        boolean tone = false;
        switch (note) {
            case 35:
            case 36:
                tone = true;
                startHz = 170;
                endHz = 45;
                seconds = 0.28;
                break;
            case 38:
            case 40:
                seconds = 0.16;
                noiseRate = 9000;
                break;
            case 37:
                seconds = 0.05;
                noiseRate = 12000;
                break;
            case 39:
                seconds = 0.14;
                noiseRate = 7000;
                break;
            case 41:
            case 43:
            case 45:
            case 47:
            case 48:
            case 50:
                tone = true;
                startHz = 90 + (note - 41) * 12;
                endHz = startHz * 0.55;
                seconds = 0.32;
                break;
            case 42:
            case 44:
                seconds = 0.05;
                noiseRate = 20000;
                break;
            case 46:
                seconds = 0.28;
                noiseRate = 20000;
                break;
            case 49:
            case 57:
                seconds = 0.9;
                noiseRate = 15000;
                break;
            case 51:
            case 59:
                seconds = 0.4;
                noiseRate = 17000;
                break;
            default:
                seconds = 0.09;
                noiseRate = 6000;
                break;
        }
        final double samples = seconds * SAMPLE_RATE;
        // -60 dB at the end of its time
        v.fade = Math.pow(0.001, 1.0 / samples);
        if (tone) {
            v.wave = WAVE_SINE;
            v.inc = startHz / SAMPLE_RATE;
            v.sweep = Math.pow(endHz / startHz, 1.0 / (0.12 * SAMPLE_RATE));
        } else {
            v.wave = WAVE_NOISE;
            v.noiseRate = noiseRate;
            v.sweep = 1.0;
        }
        // a drum is louder than its velocity says, so that it is heard among the 8-bit voices
        v.velocity = Math.min(1.0, v.velocity * 1.2);
    }

    private void noteOff(int channel, int note) {
        final Channel ch = channels[channel];
        for (Voice v : voices) {
            if (!v.active || v.drum || v.channel != channel || v.note != note || v.stage == RELEASE) continue;
            if (ch.pedal) v.sustained = true;
            else release(v);
        }
    }

    private void release(Voice v) {
        if (v.drum || v.stage == RELEASE) return;
        final Patch p = FAMILIES[(channels[v.channel].program >> 3) & 15];
        v.stage = RELEASE;
        v.sustained = false;
        v.releaseStep = v.level / Math.max(1.0, p.release * SAMPLE_RATE);
    }

    private void mix(byte[] buffer, int offset, int count) {
        int active = 0;
        for (Voice v : voices) {
            if (!v.active) continue;
            final Channel ch = channels[v.channel];
            v.gain = v.velocity * ch.volume * ch.expression * MASTER_GAIN;
            working[active++] = v;
        }
        for (int i = 0; i < count; i++) {
            double sum = 0;
            for (int k = 0; k < active; k++) {
                final Voice v = working[k];
                if (v.active) sum += next(v);
            }
            // gentle clipping instead of a hard one
            if (sum > 1.0) sum = 1.0;
            else if (sum < -1.0) sum = -1.0;
            else sum = sum * (1.5 - 0.5 * sum * sum);
            final int s = (int) Math.round(sum * 32000.0);
            final int at = (offset + i) * 2;
            buffer[at] = (byte) s;
            buffer[at + 1] = (byte) (s >> 8);
        }
    }

    private static double next(Voice v) {
        double out;
        switch (v.wave) {
            case WAVE_PULSE:
                out = v.phase < v.duty ? 1.0 : -1.0;
                break;
            case WAVE_TRIANGLE:
                out = 4.0 * Math.abs(v.phase - 0.5) - 1.0;
                break;
            case WAVE_SINE:
                out = Math.sin(2.0 * Math.PI * v.phase);
                break;
            default:
                v.noiseAccumulator += v.noiseRate / SAMPLE_RATE;
                while (v.noiseAccumulator >= 1.0) {
                    v.noiseAccumulator -= 1.0;
                    final int bit = (v.lfsr ^ (v.lfsr >> 1)) & 1;
                    v.lfsr = (v.lfsr >> 1) | (bit << 14);
                    v.noiseValue = (v.lfsr & 1) != 0 ? 1.0 : -1.0;
                }
                out = v.noiseValue;
                break;
        }
        if (v.wave != WAVE_NOISE) {
            v.phase += v.inc;
            if (v.phase >= 1.0) v.phase -= Math.floor(v.phase);
            if (v.drum) v.inc *= v.sweep;
        }
        if (v.drum) {
            v.level *= v.fade;
            if (v.level < 0.001) v.active = false;
        } else {
            switch (v.stage) {
                case ATTACK:
                    v.level += v.attackStep;
                    if (v.level >= 1.0) {
                        v.level = 1.0;
                        v.stage = DECAY;
                    }
                    break;
                case DECAY:
                    v.level -= v.decayStep;
                    if (v.level <= v.sustainLevel) {
                        v.level = v.sustainLevel;
                        v.stage = SUSTAIN;
                    }
                    break;
                case RELEASE:
                    v.level -= v.releaseStep;
                    if (v.level <= 0.0) {
                        v.level = 0;
                        v.active = false;
                    }
                    break;
                default:
                    break;
            }
        }
        return out * v.level * v.gain;
    }
}
