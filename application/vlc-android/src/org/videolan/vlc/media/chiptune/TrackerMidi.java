/*
 * ************************************************************************
 *  TrackerMidi.java
 * *************************************************************************
 * E-VLC: converts the notes of a tracker module (MOD, S3M, XM, IT) into a standard MIDI file.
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

import java.io.ByteArrayOutputStream;
import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;

/**
 * Plays the song of a module on paper and writes the notes as a MIDI file of format 1: one track for the tempo, one track for every
 * channel of the module that plays a note.
 *
 * What is followed: the order of the patterns, position jumps, pattern breaks, pattern loops and pattern delays, speed and tempo
 * changes (as tempo changes of the file, so the song lasts as long as in the module), note off, note cut, note delay, and the
 * volume of a note (as its velocity). An arpeggio becomes a chord for the row. The song is written once: when it goes back to a
 * place it has already played, it ends.
 *
 * What is not: slides, vibrato and the other effects of the sound itself, volume changes while a note sounds, panning, and what
 * the instruments sound like (the track of a channel is a square lead and the instruments are named in the text events).
 *
 * Time: a row is a sixteenth note and the tempo of the file follows the speed and the tempo of the module, so the notes stay on a
 * regular grid in a music program.
 */
public final class TrackerMidi {

    /** Ticks of a quarter note in the file */
    static final int TICKS_PER_QUARTER = 480;
    /** A row is a sixteenth note: four rows make a quarter note */
    static final int ROW_TICKS = TICKS_PER_QUARTER / 4;
    /** The rows a song may have once the loops are played (a bit over two hours at the usual speed) */
    private static final int MAX_ROWS = 60000;
    /** The most events of all the channels, a safety against damaged files */
    private static final int MAX_EVENTS = 1500000;
    /** The channels of the file that are used: 10 (the drums) is left out */
    private static final int[] MIDI_CHANNELS = {0, 1, 2, 3, 4, 5, 6, 7, 8, 10, 11, 12, 13, 14, 15};
    /** General MIDI "Lead 1 (square)" */
    private static final int PROGRAM = 80;
    private static final Charset LATIN1 = Charset.forName("ISO-8859-1");

    /** What a conversion made */
    public static final class Result {
        /** The MIDI file */
        public final byte[] midi;
        /** The number of notes of the file */
        public final int notes;
        /** The number of tracks with notes (the tempo track is not counted) */
        public final int tracks;
        /** How long the song lasts */
        public final int seconds;
        /** "MOD", "S3M", "XM" or "IT" */
        public final String format;
        /** The title written in the module, empty when it has none */
        public final String title;

        Result(byte[] midi, int notes, int tracks, int seconds, String format, String title) {
            this.midi = midi;
            this.notes = notes;
            this.tracks = tracks;
            this.seconds = seconds;
            this.format = format;
            this.title = title;
        }
    }

    /**
     * Converts a module.
     * @param data the whole file of the module
     * @throws TrackerFormatException when the file is not a module that can be read, is damaged, is too long, or has no note
     */
    public static Result convert(byte[] data) throws TrackerFormatException {
        return new TrackerMidi(TrackerReader.read(data)).run();
    }

    // ---------------------------------------------------------------- the song

    /** A note on or off, or a text, of one channel */
    private static final class Event {
        static final int OFF = 0;
        static final int META = 1;
        static final int ON = 2;

        final long tick;
        final int kind;
        final int note;
        final int velocity;
        final String text;
        final int sequence;
        /** A note that would last no time is taken out */
        boolean deleted;

        Event(long tick, int kind, int note, int velocity, String text, int sequence) {
            this.tick = tick;
            this.kind = kind;
            this.note = note;
            this.velocity = velocity;
            this.text = text;
            this.sequence = sequence;
        }
    }

    /** At the same moment: the notes end, then the texts, then the new notes begin; otherwise in the order they were made */
    private static final Comparator<Event> EVENT_ORDER = new Comparator<Event>() {
        @Override
        public int compare(Event a, Event b) {
            if (a.tick != b.tick) return a.tick < b.tick ? -1 : 1;
            if (a.kind != b.kind) return a.kind < b.kind ? -1 : 1;
            return a.sequence < b.sequence ? -1 : (a.sequence == b.sequence ? 0 : 1);
        }
    };

    /** What one channel of the module is doing */
    private final class Channel {
        final int number;
        final List<Event> events = new ArrayList<Event>();
        /** The notes that sound now: the note itself, and the notes of an arpeggio */
        final Event[] sounding = new Event[3];
        int count;
        /** The note of the channel, without the notes of an arpeggio; -1 when nothing sounds */
        int base = -1;
        int velocity = 100;
        /** 0 to 64 */
        int volume = 64;
        int textInstrument;
        /** The number of the last row this channel had a cell in, to see which channels a row leaves alone */
        int lastRow = -1;

        Channel(int number) {
            this.number = number;
        }

        Event add(long tick, int kind, int note, int velocity, String text) {
            final Event event = new Event(tick, kind, note, velocity, text, sequence++);
            events.add(event);
            return event;
        }

        void start(long tick, int note, int velocity) {
            if (note < 0 || note > 127 || count == sounding.length) return;
            for (int i = 0; i < count; i++) {
                if (sounding[i].note == note) return;
            }
            sounding[count++] = add(tick, Event.ON, note, velocity, null);
        }

        void stopAll(long tick) {
            for (int i = 0; i < count; i++) stop(sounding[i], tick);
            Arrays.fill(sounding, null);
            count = 0;
            base = -1;
        }

        /** Ends the notes of an arpeggio, the note itself goes on */
        void stopExtras(long tick) {
            int kept = 0;
            for (int i = 0; i < count; i++) {
                if (sounding[i].note == base) {
                    sounding[kept++] = sounding[i];
                } else {
                    stop(sounding[i], tick);
                }
            }
            for (int i = kept; i < count; i++) sounding[i] = null;
            count = kept;
        }

        private void stop(Event on, long tick) {
            if (tick <= on.tick) {
                on.deleted = true;
            } else {
                add(tick, Event.OFF, on.note, 64, null);
            }
        }
    }

    private final TrackerModule module;
    private final Channel[] channels;
    /** {tick, microseconds of a quarter note} */
    private final List<long[]> tempos = new ArrayList<long[]>();
    private int sequence;
    private int speed;
    private int tempo;

    private TrackerMidi(TrackerModule module) {
        this.module = module;
        this.channels = new Channel[module.channels];
        for (int i = 0; i < channels.length; i++) channels[i] = new Channel(i);
        this.speed = module.speed;
        this.tempo = module.tempo;
    }

    private Result run() throws TrackerFormatException {
        long tick = 0;
        double milliseconds = 0;
        int lastSpeed = -1;
        int lastTempo = -1;
        int order = 0;
        int row = 0;
        int played = 0;
        final boolean[] visited = new boolean[Math.max(1, module.orders.length) * 256];
        final int[] loopStart = new int[channels.length];
        final int[] loopCount = new int[channels.length];

        while (order >= 0 && order < module.orders.length) {
            final int number = module.orders[order];
            if (module.orderMarkers && number == TrackerModule.ORDER_END) break;
            if (module.orderMarkers && number == TrackerModule.ORDER_SKIP) {
                order++;
                row = 0;
                Arrays.fill(loopStart, 0);
                continue;
            }
            final TrackerModule.Pattern pattern = module.patternAt(order);
            final int rowCount = pattern != null ? pattern.rows.length : 64;
            if (row >= rowCount) {
                order++;
                row = 0;
                Arrays.fill(loopStart, 0);
                continue;
            }
            if (++played > MAX_ROWS) throw new TrackerFormatException("The song is too long to convert");
            visited[order * 256 + row] = true;
            final TrackerModule.Cell[] cells = pattern != null ? pattern.rows[row] : TrackerModule.NO_CELLS;

            // What changes the speed or the way the song goes on
            int jump = -1;
            int breakRow = -1;
            int extraRows = 0;
            int loopTo = -1;
            for (TrackerModule.Cell cell : cells) {
                switch (cell.effect) {
                    case TrackerModule.FX_SPEED:
                        speed = cell.param;
                        break;
                    case TrackerModule.FX_TEMPO:
                        tempo = cell.param;
                        break;
                    case TrackerModule.FX_JUMP:
                        jump = cell.param;
                        break;
                    case TrackerModule.FX_BREAK:
                        breakRow = cell.param;
                        break;
                    case TrackerModule.FX_PATTERN_DELAY:
                        if (extraRows == 0) extraRows = cell.param;
                        break;
                    case TrackerModule.FX_LOOP:
                        if (cell.param == 0) {
                            loopStart[cell.channel] = row;
                        } else if (loopCount[cell.channel] == 0) {
                            loopCount[cell.channel] = cell.param;
                            loopTo = loopStart[cell.channel];
                        } else {
                            loopCount[cell.channel]--;
                            if (loopCount[cell.channel] > 0) loopTo = loopStart[cell.channel];
                        }
                        break;
                    default:
                        break;
                }
            }
            if (speed != lastSpeed || tempo != lastTempo) {
                addTempo(tick, speed, tempo);
                lastSpeed = speed;
                lastTempo = tempo;
            }

            // The notes
            for (TrackerModule.Cell cell : cells) play(cell, tick, played);
            for (Channel channel : channels) {
                if (channel.lastRow != played && channel.count > 1) channel.stopExtras(tick);
            }
            if (events() > MAX_EVENTS) throw new TrackerFormatException("The song has too many notes to convert");

            // The next row
            final int rows = 1 + extraRows;
            milliseconds += rows * speed * 2500.0 / tempo;
            tick += (long) ROW_TICKS * rows;
            int nextOrder = order;
            int nextRow = row + 1;
            if (loopTo >= 0) {
                nextRow = loopTo;
            } else if (jump >= 0 || breakRow >= 0) {
                nextOrder = jump >= 0 ? jump : order + 1;
                nextRow = breakRow >= 0 ? breakRow : 0;
                Arrays.fill(loopStart, 0);
                if (nextOrder >= module.orders.length) break;
                // Going back to where the song has been: it starts over, and the conversion ends
                if (nextRow < 256 && visited[nextOrder * 256 + nextRow]) break;
            }
            order = nextOrder;
            row = nextRow;
        }

        final long endTick = tick;
        for (Channel channel : channels) channel.stopAll(endTick);
        return write(endTick, (int) Math.round(milliseconds / 1000.0));
    }

    private int events() {
        int total = 0;
        for (Channel channel : channels) total += channel.events.size();
        return total;
    }

    /** The notes of one cell of the row that begins at tick */
    private void play(TrackerModule.Cell cell, long tick, int rowId) {
        final Channel c = channels[cell.channel];
        c.lastRow = rowId;
        int delay = 0;
        int cut = -1;
        int arpeggio = 0;
        switch (cell.effect) {
            case TrackerModule.FX_NOTE_DELAY:
                delay = cell.param;
                break;
            case TrackerModule.FX_NOTE_CUT:
                cut = cell.param;
                break;
            case TrackerModule.FX_ARPEGGIO:
                arpeggio = cell.param;
                break;
            default:
                break;
        }
        if (cell.instrument != 0) {
            c.volume = module.instrumentVolume(cell.instrument);
            if (cell.instrument != c.textInstrument) {
                c.textInstrument = cell.instrument;
                final String name = module.instrumentName(cell.instrument);
                c.add(tick, Event.META, 0, 0, "Instrument " + cell.instrument + (name.length() > 0 ? ": " + name : ""));
            }
        }
        if (cell.volume >= 0) c.volume = cell.volume;

        if (cell.note == TrackerModule.NOTE_OFF) {
            c.stopAll(tick);
            return;
        }
        final boolean newNote = cell.note >= 0 && cell.effect != TrackerModule.FX_SLIDE_TO_NOTE;
        if (newNote) {
            // A note that is delayed to the end of the row or after it is never heard
            if (delay >= speed) return;
            final long start = tick + (long) delay * ROW_TICKS / speed;
            c.stopAll(start);
            // A note at volume 0 is silent
            if (c.volume <= 0) return;
            c.base = cell.note;
            c.velocity = velocity(c.volume);
            c.start(start, cell.note, c.velocity);
            if (arpeggio != 0) {
                c.start(start, cell.note + (arpeggio >> 4), c.velocity);
                c.start(start, cell.note + (arpeggio & 15), c.velocity);
            }
            if (cut >= 0 && cut < speed) c.stopAll(tick + (long) cut * ROW_TICKS / speed);
        } else if (c.count > 0) {
            // No new note: the note that sounds goes on (a volume of 0 ends it)
            if (cell.volume == 0) {
                c.stopAll(tick);
                return;
            }
            if (arpeggio != 0 && c.base >= 0) {
                c.start(tick, c.base + (arpeggio >> 4), c.velocity);
                c.start(tick, c.base + (arpeggio & 15), c.velocity);
            } else if (c.count > 1) {
                c.stopExtras(tick);
            }
            if (cut >= 0 && cut < speed) c.stopAll(tick + (long) cut * ROW_TICKS / speed);
        }
    }

    /** The velocity of a note of a volume of 0 to 64 */
    private static int velocity(int volume) {
        return Math.max(1, Math.min(127, (volume * 127 + 32) / 64));
    }

    /**
     * A row is a sixteenth note, so a quarter note lasts four rows: speed * 2.5 / tempo seconds each, which is
     * 10 000 000 * speed / tempo microseconds for four of them.
     */
    private void addTempo(long tick, int speed, int tempo) {
        long micros = 10000000L * speed / tempo;
        if (micros < 1) micros = 1;
        if (micros > 0xFFFFFFL) micros = 0xFFFFFFL;
        if (!tempos.isEmpty()) {
            final long[] last = tempos.get(tempos.size() - 1);
            if (last[0] == tick) {
                last[1] = micros;
                return;
            }
            if (last[1] == micros) return;
        }
        tempos.add(new long[]{tick, micros});
    }

    // ---------------------------------------------------------------- the file

    private Result write(long endTick, int seconds) throws TrackerFormatException {
        final List<Channel> used = new ArrayList<Channel>();
        int notes = 0;
        for (Channel channel : channels) {
            int count = 0;
            for (Event event : channel.events) {
                if (event.kind == Event.ON && !event.deleted) count++;
            }
            if (count > 0) {
                used.add(channel);
                notes += count;
            }
        }
        if (notes == 0) throw new TrackerFormatException("The module has no notes to export");

        final ByteArrayOutputStream file = new ByteArrayOutputStream();
        writeText(file, "MThd");
        writeInt(file, 6);
        writeShort(file, 1);
        writeShort(file, used.size() + 1);
        writeShort(file, TICKS_PER_QUARTER);
        writeTrack(file, tempoTrack(endTick));
        for (int i = 0; i < used.size(); i++) writeTrack(file, noteTrack(used.get(i), MIDI_CHANNELS[i % MIDI_CHANNELS.length], endTick));
        return new Result(file.toByteArray(), notes, used.size(), seconds, module.format, module.title);
    }

    private byte[] tempoTrack(long endTick) {
        final ByteArrayOutputStream t = new ByteArrayOutputStream();
        if (module.title.length() > 0) writeMeta(t, 0, 0x03, module.title);
        // 4/4, 24 clocks to the metronome click, 8 thirty-second notes to the quarter
        writeVarLen(t, 0);
        t.write(0xFF);
        t.write(0x58);
        t.write(4);
        t.write(4);
        t.write(2);
        t.write(24);
        t.write(8);
        long last = 0;
        for (long[] tempo : tempos) {
            writeVarLen(t, tempo[0] - last);
            last = tempo[0];
            t.write(0xFF);
            t.write(0x51);
            t.write(3);
            t.write((int) ((tempo[1] >> 16) & 0xFF));
            t.write((int) ((tempo[1] >> 8) & 0xFF));
            t.write((int) (tempo[1] & 0xFF));
        }
        endOfTrack(t, endTick - last);
        return t.toByteArray();
    }

    private byte[] noteTrack(Channel channel, int midiChannel, long endTick) {
        final ByteArrayOutputStream t = new ByteArrayOutputStream();
        writeMeta(t, 0, 0x03, "Channel " + (channel.number + 1));
        writeVarLen(t, 0);
        t.write(0xC0 | midiChannel);
        t.write(PROGRAM);
        Collections.sort(channel.events, EVENT_ORDER);
        long last = 0;
        for (Event event : channel.events) {
            if (event.deleted) continue;
            writeVarLen(t, event.tick - last);
            last = event.tick;
            switch (event.kind) {
                case Event.ON:
                    t.write(0x90 | midiChannel);
                    t.write(event.note);
                    t.write(event.velocity);
                    break;
                case Event.OFF:
                    t.write(0x80 | midiChannel);
                    t.write(event.note);
                    t.write(event.velocity);
                    break;
                default:
                    t.write(0xFF);
                    t.write(0x01);
                    final byte[] text = event.text.getBytes(LATIN1);
                    writeVarLen(t, text.length);
                    t.write(text, 0, text.length);
                    break;
            }
        }
        endOfTrack(t, endTick - last);
        return t.toByteArray();
    }

    private static void endOfTrack(ByteArrayOutputStream t, long delta) {
        writeVarLen(t, delta);
        t.write(0xFF);
        t.write(0x2F);
        t.write(0);
    }

    private static void writeMeta(ByteArrayOutputStream t, long delta, int type, String text) {
        final byte[] bytes = text.getBytes(LATIN1);
        writeVarLen(t, delta);
        t.write(0xFF);
        t.write(type);
        writeVarLen(t, bytes.length);
        t.write(bytes, 0, bytes.length);
    }

    private static void writeTrack(ByteArrayOutputStream file, byte[] body) {
        writeText(file, "MTrk");
        writeInt(file, body.length);
        file.write(body, 0, body.length);
    }

    /** A number of 7 bits per byte, the last byte without the high bit set */
    private static void writeVarLen(ByteArrayOutputStream out, long value) {
        long v = value < 0 ? 0 : Math.min(value, 0x0FFFFFFFL);
        final int[] bytes = new int[4];
        int n = 0;
        bytes[n++] = (int) (v & 0x7F);
        v >>= 7;
        while (v > 0) {
            bytes[n++] = (int) ((v & 0x7F) | 0x80);
            v >>= 7;
        }
        for (int i = n - 1; i >= 0; i--) out.write(bytes[i]);
    }

    private static void writeText(ByteArrayOutputStream out, String text) {
        for (int i = 0; i < text.length(); i++) out.write(text.charAt(i));
    }

    private static void writeInt(ByteArrayOutputStream out, int value) {
        out.write((value >> 24) & 0xFF);
        out.write((value >> 16) & 0xFF);
        out.write((value >> 8) & 0xFF);
        out.write(value & 0xFF);
    }

    private static void writeShort(ByteArrayOutputStream out, int value) {
        out.write((value >> 8) & 0xFF);
        out.write(value & 0xFF);
    }
}
