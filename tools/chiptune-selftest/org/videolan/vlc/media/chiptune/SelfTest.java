package org.videolan.vlc.media.chiptune;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.util.Arrays;
import java.util.Random;

public final class SelfTest {
    static int failures = 0;
    static int checks = 0;

    static void check(boolean ok, String what) {
        checks++;
        if (!ok) {
            failures++;
            System.out.println("FAIL: " + what);
        }
    }

    // ---- a small SMF writer ----
    static final class Track {
        final ByteArrayOutputStream out = new ByteArrayOutputStream();
        long last;

        void vlq(long v) {
            final byte[] tmp = new byte[5];
            int n = 0;
            tmp[n++] = (byte) (v & 0x7F);
            while ((v >>= 7) > 0) tmp[n++] = (byte) ((v & 0x7F) | 0x80);
            for (int i = n - 1; i >= 0; i--) out.write(tmp[i]);
        }

        Track ev(long tick, int... bytes) {
            vlq(tick - last);
            last = tick;
            for (int b : bytes) out.write(b);
            return this;
        }

        Track tempo(long tick, int us) {
            return ev(tick, 0xFF, 0x51, 0x03, (us >> 16) & 0xFF, (us >> 8) & 0xFF, us & 0xFF);
        }

        Track on(long tick, int ch, int note, int vel) {
            return ev(tick, 0x90 | ch, note, vel);
        }

        Track off(long tick, int ch, int note) {
            return ev(tick, 0x80 | ch, note, 0);
        }

        Track program(long tick, int ch, int p) {
            return ev(tick, 0xC0 | ch, p);
        }

        Track cc(long tick, int ch, int c, int v) {
            return ev(tick, 0xB0 | ch, c, v);
        }

        byte[] bytes() {
            ev(last, 0xFF, 0x2F, 0x00);
            final byte[] data = out.toByteArray();
            final ByteArrayOutputStream r = new ByteArrayOutputStream();
            r.write('M'); r.write('T'); r.write('r'); r.write('k');
            r.write(data.length >>> 24); r.write(data.length >>> 16); r.write(data.length >>> 8); r.write(data.length);
            r.write(data, 0, data.length);
            return r.toByteArray();
        }
    }

    static byte[] smf(int format, int division, Track... tracks) {
        final ByteArrayOutputStream r = new ByteArrayOutputStream();
        r.write('M'); r.write('T'); r.write('h'); r.write('d');
        r.write(0); r.write(0); r.write(0); r.write(6);
        r.write(0); r.write(format);
        r.write(0); r.write(tracks.length);
        r.write(division >> 8); r.write(division & 0xFF);
        for (Track t : tracks) {
            final byte[] b = t.bytes();
            r.write(b, 0, b.length);
        }
        return r.toByteArray();
    }

    static byte[] read(File f) throws IOException {
        final byte[] b = new byte[(int) f.length()];
        try (FileInputStream in = new FileInputStream(f)) {
            int off = 0;
            while (off < b.length) {
                final int n = in.read(b, off, b.length - off);
                if (n < 0) break;
                off += n;
            }
        }
        return b;
    }

    static int le16(byte[] b, int p) {
        return (b[p] & 0xFF) | ((b[p + 1] & 0xFF) << 8);
    }

    static long le32(byte[] b, int p) {
        return (le16(b, p) | ((long) le16(b, p + 2) << 16)) & 0xFFFFFFFFL;
    }

    static boolean tag(byte[] b, int p, String s) {
        for (int i = 0; i < s.length(); i++) if (b[p + i] != (byte) s.charAt(i)) return false;
        return true;
    }

    static short[] samples(byte[] wav) {
        final int n = (wav.length - 44) / 2;
        final short[] s = new short[n];
        for (int i = 0; i < n; i++) s[i] = (short) le16(wav, 44 + i * 2);
        return s;
    }

    static double goertzel(short[] s, int from, int to, double hz) {
        final double w = 2 * Math.PI * hz / MidiSynth.SAMPLE_RATE;
        double c = 2 * Math.cos(w), s1 = 0, s2 = 0;
        for (int i = from; i < to; i++) {
            final double s0 = s[i] + c * s1 - s2;
            s2 = s1;
            s1 = s0;
        }
        final double power = s1 * s1 + s2 * s2 - c * s1 * s2;
        return Math.sqrt(Math.max(power, 0)) / (to - from);
    }

    static void checkWav(byte[] wav, String name) {
        check(wav.length >= 44, name + ": has a header");
        check(tag(wav, 0, "RIFF") && tag(wav, 8, "WAVE") && tag(wav, 12, "fmt ") && tag(wav, 36, "data"), name + ": chunk tags");
        check(le32(wav, 16) == 16 && le16(wav, 20) == 1 && le16(wav, 22) == 1, name + ": PCM mono");
        check(le32(wav, 24) == 32000 && le32(wav, 28) == 64000 && le16(wav, 32) == 2 && le16(wav, 34) == 16, name + ": rate and sample size");
        check(le32(wav, 40) == wav.length - 44, name + ": data size " + le32(wav, 40) + " vs " + (wav.length - 44));
        check(le32(wav, 4) == wav.length - 8, name + ": riff size");
    }

    static File tmp(String name) {
        return new File(System.getProperty("java.io.tmpdir"), "chip-selftest-" + name + ".wav");
    }

    static byte[] render(byte[] midi, String name) throws Exception {
        final File f = tmp(name);
        try {
            MidiSynth.renderToWav(midi, f, null);
            return read(f);
        } finally {
            f.delete();
        }
    }

    public static void main(String[] args) throws Exception {
        // ---- A: a scale, drums and a tempo change ----
        {
            final Track t0 = new Track().tempo(0, 500000).tempo(960, 250000);
            final Track t1 = new Track().program(0, 0, 0);
            final int[] scale = {60, 62, 64, 65, 67, 69, 71, 72};
            for (int i = 0; i < 8; i++) t1.on(i * 480L, 0, scale[i], 100).off(i * 480L + 440, 0, scale[i]);
            final Track t2 = new Track();
            for (int i = 0; i < 16; i++) {
                t2.on(i * 240L, 9, i % 4 == 0 ? 36 : (i % 4 == 2 ? 38 : 42), 110);
            }
            final byte[] midi = smf(1, 480, t0, t1, t2);
            final double expected = 3.979;
            final double len = MidiSynth.lengthSeconds(midi);
            check(Math.abs(len - expected) < 0.05, "A: length " + len + " expected about " + expected);
            final byte[] wav = render(midi, "a");
            checkWav(wav, "A");
            check(Math.abs((wav.length - 44) / 2 / 32000.0 - len) < 1e-6, "A: file length equals the announced length");
            final short[] s = samples(wav);
            double sum = 0;
            int peak = 0;
            for (short v : s) {
                sum += (double) v * v;
                peak = Math.max(peak, Math.abs(v));
            }
            final double rms = Math.sqrt(sum / s.length);
            System.out.printf("A: %d samples, rms %.0f, peak %d%n", s.length, rms, peak);
            check(rms > 300, "A: not silent");
            check(peak < 32767 && peak > 2000, "A: peak in range " + peak);
            // the last 1 s must be (nearly) quiet: the tail fades out
            double tail = 0;
            for (int i = s.length - 16000; i < s.length; i++) tail += Math.abs(s[i]);
            check(tail / 16000 < 50, "A: the tail is quiet " + tail / 16000);
            // deterministic
            check(Arrays.equals(wav, render(midi, "a2")), "A: two renderings are the same");
        }

        // ---- B: tuning ----
        {
            final int[] notes = {45, 57, 69, 81, 93};
            final int[] programs = {0, 33, 56, 80, 24};
            for (int program : programs) {
                for (int note : notes) {
                    final Track t = new Track().program(0, 0, program).on(0, 0, note, 100).off(1920, 0, note);
                    final byte[] midi = smf(0, 480, t);
                    final short[] s = samples(render(midi, "b"));
                    final double hz = 440.0 * Math.pow(2, (note - 69) / 12.0);
                    final int from = 3200, to = 3200 + 32000;
                    final double at = goertzel(s, from, to, hz);
                    final double below = goertzel(s, from, to, hz * Math.pow(2, -0.5 / 12));
                    final double above = goertzel(s, from, to, hz * Math.pow(2, 0.5 / 12));
                    check(at > below * 3 && at > above * 3, "B: program " + program + " note " + note + " is at " + String.format("%.1f", hz) + " Hz: " + at + " vs " + below + " / " + above);
                }
            }
        }

        // ---- C: bad data ----
        {
            final byte[][] bad = {
                    new byte[0], new byte[]{1, 2, 3}, "MThd".getBytes(), "MThd\0\0\0\6\0\1".getBytes(),
                    "not a midi file at all, some text".getBytes(), new byte[5000],
                    smf(1, 480, new Track()), // no notes
                    smf(1, 480, new Track().program(0, 0, 5)),
            };
            for (int i = 0; i < bad.length; i++) {
                try {
                    MidiSynth.lengthSeconds(bad[i]);
                    check(false, "C: bad data " + i + " must be refused");
                } catch (MidiSynth.FormatException expected) {
                    check(true, "");
                }
            }
            // truncated in the middle of an event: the notes before it still play
            final Track t = new Track().on(0, 0, 60, 100).off(480, 0, 60).on(960, 0, 64, 100);
            final byte[] full = smf(0, 480, t);
            for (int cut = full.length - 1; cut > 14; cut--) {
                final byte[] part = Arrays.copyOf(full, cut);
                try {
                    final double len = MidiSynth.lengthSeconds(part);
                    check(len > 0 && len < 100, "C: truncated at " + cut + " gives " + len);
                } catch (MidiSynth.FormatException e) {
                    // fine: nothing playable left
                }
            }
            // huge time: capped
            final Track far = new Track().on(0, 0, 60, 100).off(0x0FFFFFFFL, 0, 60);
            final double lenFar = MidiSynth.lengthSeconds(smf(0, 480, far));
            check(lenFar <= MidiSynth.MAX_SECONDS + 2, "C: the length is capped " + lenFar);
        }

        // ---- D: wrappers, SMPTE, running status ----
        {
            final Track t = new Track().program(0, 0, 80).on(0, 0, 69, 100).off(480, 0, 69);
            final byte[] plain = smf(0, 480, t);
            final double lenPlain = MidiSynth.lengthSeconds(plain);
            // RIFF RMID wrapper
            final ByteArrayOutputStream r = new ByteArrayOutputStream();
            r.write("RIFF".getBytes());
            final int sz = 4 + 8 + plain.length + (plain.length & 1);
            r.write(sz); r.write(sz >> 8); r.write(sz >> 16); r.write(sz >> 24);
            r.write("RMID".getBytes());
            r.write("data".getBytes());
            r.write(plain.length); r.write(plain.length >> 8); r.write(plain.length >> 16); r.write(plain.length >> 24);
            r.write(plain);
            if ((plain.length & 1) != 0) r.write(0);
            check(Math.abs(MidiSynth.lengthSeconds(r.toByteArray()) - lenPlain) < 1e-9, "D: RMID wrapper");
            // junk in front
            final byte[] junk = new byte[100 + plain.length];
            System.arraycopy(plain, 0, junk, 100, plain.length);
            check(Math.abs(MidiSynth.lengthSeconds(junk) - lenPlain) < 1e-9, "D: junk before the header");
            // SMPTE: 25 fps, 40 ticks per frame -> 1000 ticks/s
            final byte[] smpte = smf(0, (0xE7 << 8) | 40, new Track().on(0, 0, 60, 100).off(2000, 0, 60));
            final double lenSmpte = MidiSynth.lengthSeconds(smpte);
            check(Math.abs(lenSmpte - (2.0 + 1.5)) < 0.01, "D: SMPTE time " + lenSmpte);
            // running status: 90 3C 64 | 3E 64 | (delta) 3C 00
            final ByteArrayOutputStream tr = new ByteArrayOutputStream();
            final byte[] ev = {0, (byte) 0x90, 60, 100, 0x10, 62, 100, (byte) 0x81, 0x70, 60, 0, 0, 62, 0, 0, (byte) 0xFF, 0x2F, 0};
            tr.write("MTrk".getBytes());
            tr.write(0); tr.write(0); tr.write(0); tr.write(ev.length);
            tr.write(ev);
            final ByteArrayOutputStream f = new ByteArrayOutputStream();
            f.write("MThd".getBytes()); f.write(new byte[]{0, 0, 0, 6, 0, 0, 0, 1, 0x01, (byte) 0xE0});
            f.write(tr.toByteArray());
            check(MidiSynth.lengthSeconds(f.toByteArray()) > 1.5, "D: running status");
        }

        // ---- E: cancellation ----
        {
            final Track t = new Track().on(0, 0, 60, 100).off(480 * 20, 0, 60);
            final byte[] midi = smf(0, 480, t);
            final int[] calls = new int[1];
            final File f = tmp("cancel");
            try {
                MidiSynth.renderToWav(midi, f, new MidiSynth.Cancellation() {
                    @Override
                    public boolean isCancelled() {
                        return ++calls[0] > 3;
                    }
                });
                check(false, "E: must be cancelled");
            } catch (IOException e) {
                check("Cancelled".equals(e.getMessage()), "E: cancelled with the right message");
            } finally {
                f.delete();
            }
        }

        // ---- F: many voices ----
        {
            final Track t = new Track().program(0, 0, 0);
            for (int i = 0; i < 100; i++) t.on(0, i % 8, 30 + i % 60, 127);
            for (int i = 0; i < 100; i++) t.off(960, i % 8, 30 + i % 60);
            final byte[] wav = render(smf(0, 480, t), "f");
            checkWav(wav, "F");
            int peak = 0;
            for (short v : samples(wav)) peak = Math.max(peak, Math.abs(v));
            check(peak <= 32000 && peak > 1000, "F: peak " + peak);
        }

        // ---- G: speed of a dense five-minute piece ----
        {
            final Track t = new Track().tempo(0, 500000);
            final Random rnd = new Random(7);
            for (int ch = 0; ch < 10; ch++) {
                t.program(0, ch == 9 ? 0 : ch, rnd.nextInt(128));
            }
            long tick = 0;
            for (int i = 0; i < 12000; i++) {
                final int ch = rnd.nextInt(10);
                final int note = ch == 9 ? 35 + rnd.nextInt(16) : 36 + rnd.nextInt(48);
                t.on(tick, ch, note, 60 + rnd.nextInt(60));
                t.off(tick + 60 + rnd.nextInt(700), ch, note);
                tick += rnd.nextInt(60);
                if (tick < t.last) tick = t.last;
            }
            final byte[] midi = smf(1, 480, t);
            final long t0 = System.nanoTime();
            final double len = MidiSynth.lengthSeconds(midi);
            final File f = tmp("g");
            MidiSynth.renderToWav(midi, f, null);
            final double took = (System.nanoTime() - t0) / 1e9;
            System.out.printf("G: %.0f s of audio rendered in %.2f s (%.0fx real time), %d bytes%n", len, took, len / took, f.length());
            f.delete();
        }

        // ---- H: fuzzing ----
        {
            final Track t0 = new Track().tempo(0, 500000);
            final Track t1 = new Track().program(0, 0, 4).cc(0, 0, 7, 90).cc(0, 0, 64, 127);
            for (int i = 0; i < 20; i++) t1.on(i * 120L, 0, 50 + i, 100).off(i * 120L + 100, 0, 50 + i);
            t1.ev(2400, 0xE0, 0, 100).cc(2400, 0, 64, 0).cc(2400, 0, 123, 0);
            final Track t2 = new Track().on(0, 9, 36, 100).on(240, 9, 38, 100);
            final byte[] base = smf(1, 480, t0, t1, t2);
            final Random rnd = new Random(12345);
            int refused = 0, rendered = 0;
            for (int i = 0; i < 4000; i++) {
                final byte[] m = base.clone();
                final int muts = 1 + rnd.nextInt(6);
                for (int k = 0; k < muts; k++) m[rnd.nextInt(m.length)] = (byte) rnd.nextInt(256);
                final byte[] use = rnd.nextInt(5) == 0 ? Arrays.copyOf(m, rnd.nextInt(m.length)) : m;
                try {
                    final double len = MidiSynth.lengthSeconds(use);
                    check(len > 0 && len <= MidiSynth.MAX_SECONDS + 2, "H: length " + len);
                    if (len < 15 && i % 10 == 0) {
                        final File f = tmp("h");
                        MidiSynth.renderToWav(use, f, null);
                        check(f.length() == 44 + (long) Math.round(len * 32000) * 2 || Math.abs(f.length() - 44 - len * 64000) < 4, "H: size matches");
                        f.delete();
                        rendered++;
                    }
                } catch (MidiSynth.FormatException e) {
                    refused++;
                } catch (Throwable e) {
                    check(false, "H: unexpected " + e);
                    e.printStackTrace(System.out);
                }
            }
            System.out.println("H: fuzz done, refused " + refused + ", rendered " + rendered);
        }

        // ---- I: format detection ----
        {
            check(ChiptuneFormat.detect("a.nsf", "NESM\u001A\u0001".getBytes("ISO-8859-1"), 6) == ChiptuneFormat.NSF, "I: nsf");
            check(ChiptuneFormat.detect("a.bin", "NESM\u001A\u0001".getBytes("ISO-8859-1"), 6) == ChiptuneFormat.NSF, "I: nsf by magic with another extension");
            check(ChiptuneFormat.detect("a.nsf", "NSFE....".getBytes(), 8) == ChiptuneFormat.NSFE, "I: the header wins over the extension");
            check(ChiptuneFormat.detect("a.gbs", new byte[]{'G', 'B', 'S', 1, 0}, 5) == ChiptuneFormat.GBS, "I: gbs");
            check(ChiptuneFormat.detect("a.gbs", new byte[]{'G', 'B', 'S', 9, 0}, 5) == null, "I: not a gbs");
            check(ChiptuneFormat.detect("a.spc", "SNES-SPC700 Sound File Data v0.30".getBytes(), 33) == ChiptuneFormat.SPC, "I: spc");
            check(ChiptuneFormat.detect("a.vgm", "Vgm ....".getBytes(), 8) == ChiptuneFormat.VGM, "I: vgm");
            check(ChiptuneFormat.detect("a.vgz", new byte[]{0x1F, (byte) 0x8B, 8, 0}, 4) == ChiptuneFormat.VGZ, "I: vgz");
            check(ChiptuneFormat.detect("a.vgm", new byte[]{0x1F, (byte) 0x8B, 8, 0}, 4) == ChiptuneFormat.VGZ, "I: a compressed .vgm");
            check(ChiptuneFormat.detect("a.gz", new byte[]{0x1F, (byte) 0x8B, 8, 0}, 4) == null, "I: a .gz is none of them");
            check(ChiptuneFormat.detect("a.ay", "ZXAYEMUL".getBytes(), 8) == ChiptuneFormat.AY, "I: ay");
            check(ChiptuneFormat.detect("a.hes", "HESM".getBytes(), 4) == ChiptuneFormat.HES, "I: hes");
            check(ChiptuneFormat.detect("a.sap", "SAP\r\nAUTHOR".getBytes(), 10) == ChiptuneFormat.SAP, "I: sap");
            check(ChiptuneFormat.detect("a.xm", "Extended Module: x".getBytes(), 18) == ChiptuneFormat.XM, "I: xm");
            check(ChiptuneFormat.detect("a.it", "IMPM....".getBytes(), 8) == ChiptuneFormat.IT, "I: it");
            check(ChiptuneFormat.detect("a.mptm", "IMPM....".getBytes(), 8) == ChiptuneFormat.MPTM, "I: mptm");
            final byte[] s3m = new byte[100];
            System.arraycopy("SCRM".getBytes(), 0, s3m, 44, 4);
            check(ChiptuneFormat.detect("a.s3m", s3m, 100) == ChiptuneFormat.S3M, "I: s3m");
            final byte[] mod = new byte[1100];
            System.arraycopy("M.K.".getBytes(), 0, mod, 1080, 4);
            check(ChiptuneFormat.detect("a.mod", mod, 1100) == ChiptuneFormat.MOD, "I: mod");
            final byte[] mod16 = new byte[1100];
            System.arraycopy("16CH".getBytes(), 0, mod16, 1080, 4);
            check(ChiptuneFormat.detect("a.mod", mod16, 1100) == ChiptuneFormat.MOD, "I: mod 16 channels");
            final byte[] mpeg = new byte[4096];
            mpeg[2] = 1; mpeg[3] = (byte) 0xBA;
            check(ChiptuneFormat.detect("MOV001.MOD", mpeg, 4096) == null, "I: a camera video named .MOD");
            check(ChiptuneFormat.detect("MOV001.MOD", null, 0) == null, "I: .mod alone says nothing");
            check(ChiptuneFormat.detect("a.mid", "MThd\0\0\0\6".getBytes(), 8) == ChiptuneFormat.MIDI, "I: mid");
            check(ChiptuneFormat.detect("song.KAR", null, 0) == ChiptuneFormat.MIDI, "I: .KAR with no header");
            check(ChiptuneFormat.detect("a.rmi", "RIFF\0\0\0\0RMIDdata".getBytes(), 16) == ChiptuneFormat.MIDI, "I: rmi");
            final byte[] prefixed = new byte[64];
            System.arraycopy("MThd".getBytes(), 0, prefixed, 20, 4);
            check(ChiptuneFormat.detect("a.mid", prefixed, 64) == ChiptuneFormat.MIDI, "I: mid with a prefix");
            check(ChiptuneFormat.detect("a.txt", "MThd".getBytes(), 4) == ChiptuneFormat.MIDI, "I: mid by magic with another extension");
            check(ChiptuneFormat.detect("a.nsf", "hello world".getBytes(), 11) == null, "I: nothing recognised");
            check(ChiptuneFormat.hasKnownExtension("/sdcard/Music/Mega Man 2.NSF") && !ChiptuneFormat.hasKnownExtension("/sdcard/Music/a.mp3") && !ChiptuneFormat.hasKnownExtension("noext"), "I: hasKnownExtension");
            check("nsf".equals(ChiptuneFormat.extensionOf("file:///a/b.c/d.NSF?x=y.z")), "I: extensionOf");
            check("".equals(ChiptuneFormat.extensionOf("/a.b/c")) && "".equals(ChiptuneFormat.extensionOf("c.")), "I: extensionOf without one");
        }

        System.out.println(checks + " checks, " + failures + " failures");
        System.exit(failures == 0 ? 0 : 1);
    }
}
