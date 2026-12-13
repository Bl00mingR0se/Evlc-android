/*
 * ************************************************************************
 *  TrackerReader.java
 * *************************************************************************
 * E-VLC: reads the notes of tracker modules (MOD, S3M, XM, IT) for the MIDI export.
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

import java.util.Arrays;

/**
 * Reads the pattern data of a module into a {@link TrackerModule}. Only what the notes need is read: the sound data of the samples
 * is skipped, so no sample is ever decoded and the files are read in a moment.
 *
 * Pitch: the note a module plays at the natural pitch of its sample (C-2 of a MOD, C-4 of an S3M or XM, C-5 of an IT) becomes the
 * MIDI note 60, middle C; the other notes are counted from there.
 */
final class TrackerReader {

    /** The most cells (channels of rows with something in them) of all the patterns of a module: a safety against damaged files */
    private static final int MAX_CELLS = 2000000;

    private final byte[] d;
    private int cellBudget = MAX_CELLS;

    private TrackerReader(byte[] data) {
        d = data;
    }

    /**
     * Reads a module.
     * @param data the whole file
     * @throws TrackerFormatException when the file is no MOD, S3M, XM or IT module, or is damaged
     */
    static TrackerModule read(byte[] data) throws TrackerFormatException {
        if (data == null || data.length < 0x40) throw new TrackerFormatException("The file is too small to be a module");
        final TrackerReader reader = new TrackerReader(data);
        try {
            if (reader.has(0, "Extended Module: ")) return reader.readXm();
            if (reader.has(0, "IMPM")) return reader.readIt();
            if (data.length > 0x30 && (data[0x1D] & 0xFF) == 16 && reader.has(0x2C, "SCRM")) return reader.readS3m();
            final int channels = reader.modChannels();
            if (channels > 0) return reader.readMod(channels);
        } catch (ArrayIndexOutOfBoundsException e) {
            throw new TrackerFormatException("The module is cut short");
        }
        throw new TrackerFormatException("This is not a MOD, S3M, XM or IT module");
    }

    // ---------------------------------------------------------------- MOD

    /** The number of channels of a MOD, found from the tag after its sample list, 0 when the file has no known tag */
    private int modChannels() {
        if (d.length < 1084) return 0;
        final char c0 = (char) (d[1080] & 0xFF);
        final char c1 = (char) (d[1081] & 0xFF);
        final char c2 = (char) (d[1082] & 0xFF);
        final char c3 = (char) (d[1083] & 0xFF);
        final String tag = "" + c0 + c1 + c2 + c3;
        if (tag.equals("M.K.") || tag.equals("M!K!") || tag.equals("M&K!") || tag.equals("N.T.") || tag.equals("FLT4")) return 4;
        if (tag.equals("OCTA") || tag.equals("OKTA")) return 8;
        if (c0 >= '1' && c0 <= '9' && c1 == 'C' && c2 == 'H' && c3 == 'N') return c0 - '0';
        if (c0 >= '0' && c0 <= '9' && c1 >= '0' && c1 <= '9' && c2 == 'C' && c3 == 'H') {
            final int channels = (c0 - '0') * 10 + (c1 - '0');
            return channels >= 1 && channels <= 32 ? channels : 0;
        }
        if (c0 == 'T' && c1 == 'D' && c2 == 'Z' && c3 >= '1' && c3 <= '9') return c3 - '0';
        return 0;
    }

    private TrackerModule readMod(int channels) throws TrackerFormatException {
        final TrackerModule m = new TrackerModule("MOD");
        m.title = text(0, 20);
        m.channels = channels;
        m.instrumentNames = new String[32];
        m.instrumentVolumes = new int[32];
        Arrays.fill(m.instrumentVolumes, -1);
        for (int i = 1; i <= 31; i++) {
            final int p = 20 + (i - 1) * 30;
            m.instrumentNames[i] = text(p, 22);
            m.instrumentVolumes[i] = Math.min(64, u8(p + 25));
        }
        int songLength = u8(950);
        if (songLength < 1) songLength = 1;
        if (songLength > 128) songLength = 128;
        m.orders = new int[songLength];
        for (int i = 0; i < songLength; i++) m.orders[i] = u8(952 + i);
        int highest = 0;
        for (int i = 0; i < 128; i++) highest = Math.max(highest, u8(952 + i));
        final int patternCount = highest + 1;
        final int patternBytes = 64 * channels * 4;
        m.patterns = new TrackerModule.Pattern[patternCount];
        final TrackerModule.Cell[] buffer = new TrackerModule.Cell[channels];
        for (int number = 0; number < patternCount; number++) {
            final int start = 1084 + number * patternBytes;
            // A file that is cut short: the patterns that are missing stay empty
            if (start + patternBytes > d.length) break;
            final TrackerModule.Pattern pattern = new TrackerModule.Pattern(64);
            for (int row = 0; row < 64; row++) {
                int count = 0;
                for (int channel = 0; channel < channels; channel++) {
                    final int p = start + (row * channels + channel) * 4;
                    final int b0 = u8(p);
                    final int b1 = u8(p + 1);
                    final int b2 = u8(p + 2);
                    final int b3 = u8(p + 3);
                    final int period = ((b0 & 0x0F) << 8) | b1;
                    final int sample = (b0 & 0xF0) | (b2 >> 4);
                    final int effect = b2 & 0x0F;
                    if (period == 0 && sample == 0 && effect == 0 && b3 == 0) continue;
                    final TrackerModule.Cell cell = newCell(channel);
                    cell.note = period == 0 ? TrackerModule.NO_NOTE : modNote(period);
                    cell.instrument = sample;
                    modEffect(cell, effect, b3);
                    if (!cell.isEmpty()) buffer[count++] = cell;
                }
                pattern.rows[row] = count == 0 ? TrackerModule.NO_CELLS : Arrays.copyOf(buffer, count);
            }
            m.patterns[number] = pattern;
        }
        return m;
    }

    /** The MIDI note of an Amiga period (428, C-2 of ProTracker, is middle C), {@link TrackerModule#NO_NOTE} when it is out of range */
    private static int modNote(int period) {
        final int note = (int) Math.round(60 + 12 * Math.log(428.0 / period) / Math.log(2));
        return note >= 0 && note <= 127 ? note : TrackerModule.NO_NOTE;
    }

    /** The ProTracker commands (also those of the XM format that have the same numbers) */
    private static void modEffect(TrackerModule.Cell cell, int effect, int param) {
        switch (effect) {
            case 0x0:
                if (param != 0) {
                    cell.effect = TrackerModule.FX_ARPEGGIO;
                    cell.param = param;
                }
                break;
            case 0x3:
            case 0x5:
                cell.effect = TrackerModule.FX_SLIDE_TO_NOTE;
                break;
            case 0xB:
                cell.effect = TrackerModule.FX_JUMP;
                cell.param = param;
                break;
            case 0xC:
                cell.volume = Math.min(64, param);
                break;
            case 0xD:
                cell.effect = TrackerModule.FX_BREAK;
                cell.param = decimal(param);
                break;
            case 0xE:
                extended(cell, param >> 4, param & 15, 0x6);
                break;
            case 0xF:
                if (param != 0) {
                    cell.effect = param < 32 ? TrackerModule.FX_SPEED : TrackerModule.FX_TEMPO;
                    cell.param = param;
                }
                break;
            default:
                break;
        }
    }

    // ---------------------------------------------------------------- S3M

    private TrackerModule readS3m() throws TrackerFormatException {
        final TrackerModule m = new TrackerModule("S3M");
        m.title = text(0, 28);
        m.orderMarkers = true;
        final int orderCount = u16(0x20);
        final int instrumentCount = u16(0x22);
        final int patternCount = u16(0x24);
        if (orderCount > 256 || instrumentCount > 255 || patternCount > 255) throw new TrackerFormatException("The S3M header is damaged");
        final int speed = u8(0x31);
        final int tempo = u8(0x32);
        m.speed = speed > 0 ? speed : 6;
        m.tempo = tempo >= 32 ? tempo : 125;
        final boolean[] enabled = new boolean[32];
        int channels = 0;
        for (int i = 0; i < 32; i++) {
            enabled[i] = u8(0x40 + i) < 128;
            if (enabled[i]) channels = i + 1;
        }
        m.channels = channels;
        m.orders = new int[orderCount];
        for (int i = 0; i < orderCount; i++) m.orders[i] = u8(0x60 + i);
        final int instrumentTable = 0x60 + orderCount;
        final int patternTable = instrumentTable + instrumentCount * 2;

        m.instrumentNames = new String[instrumentCount + 1];
        m.instrumentVolumes = new int[instrumentCount + 1];
        Arrays.fill(m.instrumentVolumes, -1);
        for (int i = 1; i <= instrumentCount; i++) {
            final int pointer = u16(instrumentTable + (i - 1) * 2) * 16;
            if (pointer == 0 || pointer + 0x30 + 28 > d.length) continue;
            m.instrumentNames[i] = text(pointer + 0x30, 28);
            m.instrumentVolumes[i] = Math.min(64, u8(pointer + 0x1C));
        }

        m.patterns = new TrackerModule.Pattern[patternCount];
        for (int number = 0; number < patternCount; number++) {
            final int pointer = u16(patternTable + number * 2) * 16;
            if (pointer == 0 || pointer + 2 > d.length) continue;
            final int end = Math.min(d.length, pointer + u16(pointer));
            int p = pointer + 2;
            final TrackerModule.Pattern pattern = new TrackerModule.Pattern(64);
            TrackerModule.Cell[] buffer = new TrackerModule.Cell[32];
            int count = 0;
            int row = 0;
            while (row < 64 && p < end) {
                final int flags = u8(p++);
                if (flags == 0) {
                    pattern.rows[row++] = count == 0 ? TrackerModule.NO_CELLS : Arrays.copyOf(buffer, count);
                    count = 0;
                    continue;
                }
                final int channel = flags & 31;
                int note = 255;
                int instrument = 0;
                int volume = 255;
                int command = 0;
                int info = 0;
                if ((flags & 32) != 0) {
                    note = u8(p++);
                    instrument = u8(p++);
                }
                if ((flags & 64) != 0) volume = u8(p++);
                if ((flags & 128) != 0) {
                    command = u8(p++);
                    info = u8(p++);
                }
                if (!enabled[channel]) continue;
                final TrackerModule.Cell cell = newCell(channel);
                cell.note = note == 255 ? TrackerModule.NO_NOTE : note == 254 ? TrackerModule.NOTE_OFF : s3mNote(note);
                cell.instrument = instrument;
                if (volume <= 64) cell.volume = volume;
                scream(cell, command, info, false);
                if (cell.isEmpty()) continue;
                if (count == buffer.length) buffer = Arrays.copyOf(buffer, count * 2);
                buffer[count++] = cell;
            }
            // The last row is not closed when the data stops early
            if (row < 64 && count > 0) pattern.rows[row] = Arrays.copyOf(buffer, count);
            m.patterns[number] = pattern;
        }
        return m;
    }

    /** The note byte of an S3M cell: the octave in the high nibble, the semitone in the low one; C-4 is middle C */
    private static int s3mNote(int note) {
        final int semitone = note & 15;
        if (semitone > 11) return TrackerModule.NO_NOTE;
        final int midi = (note >> 4) * 12 + semitone + 12;
        return midi <= 127 ? midi : TrackerModule.NO_NOTE;
    }

    /**
     * The commands of Scream Tracker 3 and Impulse Tracker, numbered from A (1). The break of a pattern is a decimal number written
     * in hexadecimal in the S3M format and a plain number in the IT format.
     */
    private static void scream(TrackerModule.Cell cell, int command, int info, boolean impulse) {
        switch (command) {
            case 1: // A: speed
                if (info > 0) {
                    cell.effect = TrackerModule.FX_SPEED;
                    cell.param = info;
                }
                break;
            case 2: // B: jump to a position of the song
                cell.effect = TrackerModule.FX_JUMP;
                cell.param = info;
                break;
            case 3: // C: break to a row of the next pattern
                cell.effect = TrackerModule.FX_BREAK;
                cell.param = impulse ? info : decimal(info);
                break;
            case 7: // G: slide to the note
            case 12: // L: slide to the note while the volume slides
                cell.effect = TrackerModule.FX_SLIDE_TO_NOTE;
                break;
            case 10: // J: arpeggio
                if (info != 0) {
                    cell.effect = TrackerModule.FX_ARPEGGIO;
                    cell.param = info;
                }
                break;
            case 19: // S: the special commands
                extended(cell, info >> 4, info & 15, 0xB);
                break;
            case 20: // T: tempo (the values under 32 slide the tempo, which is not followed)
                if (info >= 32) {
                    cell.effect = TrackerModule.FX_TEMPO;
                    cell.param = info;
                }
                break;
            default:
                break;
        }
    }

    // ---------------------------------------------------------------- XM

    private TrackerModule readXm() throws TrackerFormatException {
        final TrackerModule m = new TrackerModule("XM");
        m.title = text(17, 20);
        if (u16(58) < 0x0104) throw new TrackerFormatException("This old version of the XM format is not supported");
        final int headerSize = u32(60);
        final int songLength = u16(64);
        final int channels = u16(68);
        final int patternCount = u16(70);
        final int instrumentCount = u16(72);
        if (channels < 1 || channels > 32) throw new TrackerFormatException("The XM header is damaged");
        if (patternCount > 256 || instrumentCount > 128) throw new TrackerFormatException("The XM header is damaged");
        m.channels = channels;
        final int speed = u16(76);
        final int tempo = u16(78);
        m.speed = speed >= 1 && speed <= 31 ? speed : 6;
        m.tempo = tempo >= 32 && tempo <= 255 ? tempo : 125;
        final int orderCount = Math.min(songLength, 256);
        m.orders = new int[orderCount];
        for (int i = 0; i < orderCount; i++) m.orders[i] = u8(80 + i);

        int p = 60 + headerSize;
        m.patterns = new TrackerModule.Pattern[patternCount];
        final TrackerModule.Cell[] buffer = new TrackerModule.Cell[channels];
        boolean complete = true;
        for (int number = 0; number < patternCount; number++) {
            final int headerLength = u32(p);
            final int rows = u16(p + 5);
            final int packedSize = u16(p + 7);
            if (rows < 1 || rows > 256) throw new TrackerFormatException("A pattern of the module has " + rows + " rows");
            final int next = nextPattern(p, headerLength, packedSize);
            int i = p + headerLength;
            final int end = Math.min(d.length, next);
            final TrackerModule.Pattern pattern = new TrackerModule.Pattern(rows);
            for (int row = 0; row < rows && i < end; row++) {
                int count = 0;
                for (int channel = 0; channel < channels && i < end; channel++) {
                    final int first = u8(i++);
                    int note = 0;
                    int instrument = 0;
                    int volume = 0;
                    int effect = 0;
                    int param = 0;
                    if ((first & 0x80) != 0) {
                        if ((first & 1) != 0) note = u8(i++);
                        if ((first & 2) != 0) instrument = u8(i++);
                        if ((first & 4) != 0) volume = u8(i++);
                        if ((first & 8) != 0) effect = u8(i++);
                        if ((first & 16) != 0) param = u8(i++);
                    } else {
                        note = first;
                        instrument = u8(i++);
                        volume = u8(i++);
                        effect = u8(i++);
                        param = u8(i++);
                    }
                    if (note == 0 && instrument == 0 && volume == 0 && effect == 0 && param == 0) continue;
                    final TrackerModule.Cell cell = newCell(channel);
                    cell.note = note >= 1 && note <= 96 ? note + 11 : note == 97 ? TrackerModule.NOTE_OFF : TrackerModule.NO_NOTE;
                    cell.instrument = instrument;
                    if (volume >= 0x10 && volume <= 0x50) cell.volume = volume - 0x10;
                    xmEffect(cell, effect, param);
                    // Fx of the volume column: slide to the note
                    if (cell.effect == TrackerModule.FX_NONE && volume >= 0xF0 && cell.note >= 0) cell.effect = TrackerModule.FX_SLIDE_TO_NOTE;
                    if (!cell.isEmpty()) buffer[count++] = cell;
                }
                pattern.rows[row] = count == 0 ? TrackerModule.NO_CELLS : Arrays.copyOf(buffer, count);
            }
            m.patterns[number] = pattern;
            // The packed data starts after the pattern header and is packedSize bytes long; the next pattern follows it
            p = next;
            if (p > d.length) {
                complete = false;
                break;
            }
        }

        m.instrumentNames = new String[instrumentCount + 1];
        m.instrumentVolumes = new int[instrumentCount + 1];
        Arrays.fill(m.instrumentVolumes, -1);
        if (complete) {
            try {
                for (int number = 1; number <= instrumentCount; number++) {
                    final int size = u32(p);
                    if (size < 29) break;
                    m.instrumentNames[number] = text(p + 4, 22);
                    final int samples = u16(p + 27);
                    long next = (long) p + size;
                    if (samples > 0) {
                        final int sampleHeaderSize = u32(p + 29);
                        if (sampleHeaderSize < 13) break;
                        m.instrumentVolumes[number] = Math.min(64, u8((int) next + 12));
                        long dataLength = 0;
                        for (int s = 0; s < samples; s++) dataLength += u32((int) next + s * sampleHeaderSize);
                        next += (long) samples * sampleHeaderSize + dataLength;
                    }
                    if (next >= d.length) break;
                    p = (int) next;
                }
            } catch (ArrayIndexOutOfBoundsException e) {
                // The names and volumes of the instruments are a convenience: what was read is kept
            } catch (TrackerFormatException e) {
                // Same
            }
        }
        return m;
    }

    private static void xmEffect(TrackerModule.Cell cell, int effect, int param) {
        if (effect == 0x14) { // K: key off at a tick of the row
            cell.effect = TrackerModule.FX_NOTE_CUT;
            cell.param = param;
            return;
        }
        modEffect(cell, effect, param);
    }

    // ---------------------------------------------------------------- IT

    private TrackerModule readIt() throws TrackerFormatException {
        final TrackerModule m = new TrackerModule("IT");
        m.title = text(4, 26);
        m.orderMarkers = true;
        final int orderCount = u16(32);
        final int instrumentCount = u16(34);
        final int sampleCount = u16(36);
        final int patternCount = u16(38);
        if (orderCount > 1024 || instrumentCount > 1024 || sampleCount > 4000 || patternCount > 4000) {
            throw new TrackerFormatException("The IT header is damaged");
        }
        final int speed = u8(50);
        final int tempo = u8(51);
        m.speed = speed > 0 ? speed : 6;
        m.tempo = tempo >= 32 ? tempo : 125;
        m.channels = 64;
        m.orders = new int[orderCount];
        for (int i = 0; i < orderCount; i++) m.orders[i] = u8(192 + i);
        final int instrumentTable = 192 + orderCount;
        final int sampleTable = instrumentTable + instrumentCount * 4;
        final int patternTable = sampleTable + sampleCount * 4;

        // The names of the instruments, or of the samples when the module has no instruments
        final int named = instrumentCount > 0 ? instrumentCount : sampleCount;
        m.instrumentNames = new String[named + 1];
        m.instrumentVolumes = new int[named + 1];
        Arrays.fill(m.instrumentVolumes, -1);
        for (int i = 1; i <= named; i++) {
            final int pointer = u32(instrumentCount > 0 ? instrumentTable + (i - 1) * 4 : sampleTable + (i - 1) * 4);
            if (pointer <= 0 || pointer + 0x40 > d.length) continue;
            if (instrumentCount > 0) {
                if (has(pointer, "IMPI")) m.instrumentNames[i] = text(pointer + 0x20, 26);
            } else if (has(pointer, "IMPS")) {
                m.instrumentNames[i] = text(pointer + 0x14, 26);
                m.instrumentVolumes[i] = Math.min(64, u8(pointer + 0x13));
            }
        }

        m.patterns = new TrackerModule.Pattern[patternCount];
        final int[] lastMask = new int[64];
        final int[] lastNote = new int[64];
        final int[] lastInstrument = new int[64];
        final int[] lastVolume = new int[64];
        final int[] lastCommand = new int[64];
        final int[] lastParam = new int[64];
        for (int number = 0; number < patternCount; number++) {
            final int pointer = u32(patternTable + number * 4);
            if (pointer <= 0 || pointer + 8 > d.length) continue;
            final int length = u16(pointer);
            final int rows = u16(pointer + 2);
            if (rows < 1 || rows > 256) continue;
            final int end = Math.min(d.length, pointer + 8 + length);
            int p = pointer + 8;
            Arrays.fill(lastMask, 0);
            Arrays.fill(lastNote, 0);
            Arrays.fill(lastInstrument, 0);
            Arrays.fill(lastVolume, 0);
            Arrays.fill(lastCommand, 0);
            Arrays.fill(lastParam, 0);
            final TrackerModule.Pattern pattern = new TrackerModule.Pattern(rows);
            TrackerModule.Cell[] buffer = new TrackerModule.Cell[64];
            int count = 0;
            int row = 0;
            while (row < rows && p < end) {
                final int variable = u8(p++);
                if (variable == 0) {
                    pattern.rows[row++] = count == 0 ? TrackerModule.NO_CELLS : Arrays.copyOf(buffer, count);
                    count = 0;
                    continue;
                }
                final int channel = (variable - 1) & 63;
                int mask;
                if ((variable & 128) != 0) {
                    mask = u8(p++);
                    lastMask[channel] = mask;
                } else {
                    mask = lastMask[channel];
                }
                int note = -1;
                int instrument = 0;
                int volume = -1;
                int command = 0;
                int param = 0;
                if ((mask & 1) != 0) {
                    lastNote[channel] = u8(p++);
                    note = lastNote[channel];
                }
                if ((mask & 2) != 0) {
                    lastInstrument[channel] = u8(p++);
                    instrument = lastInstrument[channel];
                }
                if ((mask & 4) != 0) {
                    lastVolume[channel] = u8(p++);
                    volume = lastVolume[channel];
                }
                if ((mask & 8) != 0) {
                    lastCommand[channel] = u8(p++);
                    lastParam[channel] = u8(p++);
                    command = lastCommand[channel];
                    param = lastParam[channel];
                }
                if ((mask & 16) != 0) note = lastNote[channel];
                if ((mask & 32) != 0) instrument = lastInstrument[channel];
                if ((mask & 64) != 0) volume = lastVolume[channel];
                if ((mask & 128) != 0) {
                    command = lastCommand[channel];
                    param = lastParam[channel];
                }
                final TrackerModule.Cell cell = newCell(channel);
                if (note >= 0) cell.note = note <= 119 ? note : TrackerModule.NOTE_OFF;
                cell.instrument = instrument;
                if (volume >= 0 && volume <= 64) cell.volume = volume;
                scream(cell, command, param, true);
                // 193 to 202 of the volume column: slide to the note
                if (cell.effect == TrackerModule.FX_NONE && volume >= 193 && volume <= 202 && cell.note >= 0) {
                    cell.effect = TrackerModule.FX_SLIDE_TO_NOTE;
                }
                if (cell.isEmpty()) continue;
                if (count == buffer.length) buffer = Arrays.copyOf(buffer, count * 2);
                buffer[count++] = cell;
            }
            if (row < rows && count > 0) pattern.rows[row] = Arrays.copyOf(buffer, count);
            m.patterns[number] = pattern;
        }
        return m;
    }

    // ---------------------------------------------------------------- shared

    /**
     * The commands of the family "E" of ProTracker and "S" of Scream Tracker (the same numbers, except the loop).
     * @param loopSub the number of the loop command: 6 for MOD and XM, 0xB for S3M and IT
     */
    private static void extended(TrackerModule.Cell cell, int sub, int x, int loopSub) {
        if (sub == loopSub) {
            cell.effect = TrackerModule.FX_LOOP;
            cell.param = x;
        } else if (sub == 0xC) {
            cell.effect = TrackerModule.FX_NOTE_CUT;
            cell.param = x;
        } else if (sub == 0xD) {
            cell.effect = TrackerModule.FX_NOTE_DELAY;
            cell.param = x;
        } else if (sub == 0xE) {
            cell.effect = TrackerModule.FX_PATTERN_DELAY;
            cell.param = x;
        }
    }

    /** A number written as two decimal digits in a byte (0x32 is 32) */
    private static int decimal(int value) {
        return (value >> 4) * 10 + (value & 15);
    }

    private TrackerModule.Cell newCell(int channel) throws TrackerFormatException {
        if (--cellBudget < 0) throw new TrackerFormatException("The module is too big to convert");
        return new TrackerModule.Cell(channel);
    }

    private int u8(int position) {
        return d[position] & 0xFF;
    }

    private int u16(int position) {
        return (d[position] & 0xFF) | ((d[position + 1] & 0xFF) << 8);
    }

    private int u32(int position) throws TrackerFormatException {
        final long value = (d[position] & 0xFFL) | ((d[position + 1] & 0xFFL) << 8) | ((d[position + 2] & 0xFFL) << 16) | ((d[position + 3] & 0xFFL) << 24);
        if (value > Integer.MAX_VALUE) throw new TrackerFormatException("The module is damaged");
        return (int) value;
    }

    private boolean has(int position, String text) {
        if (position < 0 || position + text.length() > d.length) return false;
        for (int i = 0; i < text.length(); i++) {
            if ((d[position + i] & 0xFF) != text.charAt(i)) return false;
        }
        return true;
    }

    /** A name of the file: it stops at the first zero byte, control characters are blanks */
    private String text(int position, int length) {
        final StringBuilder b = new StringBuilder();
        final int end = Math.min(d.length, position + length);
        for (int i = position; i < end; i++) {
            final int c = d[i] & 0xFF;
            if (c == 0) break;
            b.append(c < 32 || c == 127 ? ' ' : (char) c);
        }
        return b.toString().trim();
    }

    private static int nextPattern(int start, int headerLength, int packedSize) {
        final long next = (long) start + headerLength + packedSize;
        return next > Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) next;
    }
}
