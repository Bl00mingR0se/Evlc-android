/*
 * ************************************************************************
 *  TrackerModule.java
 * *************************************************************************
 * E-VLC: the notes of a tracker module (MOD, S3M, XM or IT), without the sound data.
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

/**
 * What the MIDI converter needs of a module: the order the patterns are played in, the notes of each pattern row, the commands that
 * change the speed or the flow of the song, and the names of the instruments. Every format is translated into the same small set of
 * commands by {@link TrackerReader}, so the player of the song ({@link TrackerMidi}) does not depend on the format.
 */
final class TrackerModule {

    /** A row cell without a note */
    static final int NO_NOTE = -1;
    /** A row cell that ends the sounding note (key off, note cut) */
    static final int NOTE_OFF = -2;

    /** No command that matters for the notes */
    static final int FX_NONE = 0;
    /** param: ticks per row */
    static final int FX_SPEED = 1;
    /** param: beats per minute (32 and more) */
    static final int FX_TEMPO = 2;
    /** param: position in the order list */
    static final int FX_JUMP = 3;
    /** param: row of the next pattern */
    static final int FX_BREAK = 4;
    /** param: 0 marks the start of the loop, n goes back n times */
    static final int FX_LOOP = 5;
    /** param: how many times the row is played again */
    static final int FX_PATTERN_DELAY = 6;
    /** param: tick of the row at which the note ends */
    static final int FX_NOTE_CUT = 7;
    /** param: tick of the row at which the note starts */
    static final int FX_NOTE_DELAY = 8;
    /** param: x * 16 + y, the note is played with the notes x and y semitones above it */
    static final int FX_ARPEGGIO = 9;
    /** The note of the cell is where a slide ends: the slide does not start a new note */
    static final int FX_SLIDE_TO_NOTE = 10;

    /** Order list entry that ends the song (S3M, IT) */
    static final int ORDER_END = 255;
    /** Order list entry that is skipped (S3M, IT) */
    static final int ORDER_SKIP = 254;

    static final Cell[] NO_CELLS = new Cell[0];

    /** One channel of one row, only made when something is written in it */
    static final class Cell {
        final int channel;
        /** A MIDI note number, {@link #NO_NOTE} or {@link #NOTE_OFF} */
        int note = NO_NOTE;
        /** 1 and more, 0 when the cell names no instrument */
        int instrument;
        /** 0 to 64, -1 when the cell sets no volume */
        int volume = -1;
        int effect = FX_NONE;
        int param;

        Cell(int channel) {
            this.channel = channel;
        }

        boolean isEmpty() {
            return note == NO_NOTE && instrument == 0 && volume < 0 && effect == FX_NONE;
        }
    }

    /** The rows of a pattern, each one the cells that are not empty */
    static final class Pattern {
        final Cell[][] rows;

        Pattern(int rowCount) {
            rows = new Cell[rowCount][];
            for (int i = 0; i < rowCount; i++) rows[i] = NO_CELLS;
        }
    }

    /** "MOD", "S3M", "XM" or "IT" */
    final String format;
    String title = "";
    /** Number of channels the cells can be in (their numbers go from 0 up to this) */
    int channels;
    /** Ticks per row at the start of the song */
    int speed = 6;
    /** Beats per minute at the start of the song */
    int tempo = 125;
    /** The pattern number of every position of the song (with {@link #ORDER_END} and {@link #ORDER_SKIP} for S3M and IT) */
    int[] orders = new int[0];
    /** True when {@link #orders} holds {@link #ORDER_END} and {@link #ORDER_SKIP} entries (S3M, IT) */
    boolean orderMarkers;
    /** The patterns by number; a number without a pattern is a pattern of 64 empty rows */
    Pattern[] patterns = new Pattern[0];
    /** The names of the instruments, the number of the instrument being the index (so 0 is never used) */
    String[] instrumentNames = new String[0];
    /** The volume (0 to 64) an instrument starts with, the number of the instrument being the index */
    int[] instrumentVolumes = new int[0];

    TrackerModule(String format) {
        this.format = format;
    }

    /** The pattern of a position of the song: null for an empty one */
    Pattern patternAt(int order) {
        final int number = orders[order];
        return number >= 0 && number < patterns.length ? patterns[number] : null;
    }

    String instrumentName(int number) {
        if (number < 0 || number >= instrumentNames.length || instrumentNames[number] == null) return "";
        return instrumentNames[number];
    }

    /** The volume the instrument starts with, 64 (the highest) when the file does not say */
    int instrumentVolume(int number) {
        if (number < 0 || number >= instrumentVolumes.length || instrumentVolumes[number] < 0) return 64;
        return instrumentVolumes[number];
    }
}
