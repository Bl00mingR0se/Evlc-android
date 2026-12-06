/*
 * ************************************************************************
 *  ChiptuneFormat.java
 * *************************************************************************
 * E-VLC: the kinds of music files that E-VLC renders itself instead of handing them to libvlc (game console music, tracker
 * modules, MIDI), and how they are recognised: by what the start of the file says first, by the file extension second.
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

import java.util.Locale;

public enum ChiptuneFormat {
    // game console music (Game_Music_Emu)
    NSF("nsf", Engine.GAME_MUSIC_EMU),
    NSFE("nsfe", Engine.GAME_MUSIC_EMU),
    GBS("gbs", Engine.GAME_MUSIC_EMU),
    SPC("spc", Engine.GAME_MUSIC_EMU),
    VGM("vgm", Engine.GAME_MUSIC_EMU),
    VGZ("vgz", Engine.GAME_MUSIC_EMU),
    AY("ay", Engine.GAME_MUSIC_EMU),
    HES("hes", Engine.GAME_MUSIC_EMU),
    SAP("sap", Engine.GAME_MUSIC_EMU),
    // tracker modules (libopenmpt)
    MOD("mod", Engine.MODULE),
    XM("xm", Engine.MODULE),
    IT("it", Engine.MODULE),
    S3M("s3m", Engine.MODULE),
    MPTM("mptm", Engine.MODULE),
    // MIDI (the synthesizer built into E-VLC, used when no SoundFont is set)
    MIDI("mid", Engine.MIDI_SYNTH);

    /** What turns a file of the format into sound */
    public enum Engine {
        GAME_MUSIC_EMU,
        MODULE,
        MIDI_SYNTH
    }

    /** The usual extension of the format, lower case and without the dot */
    public final String extension;
    public final Engine engine;

    ChiptuneFormat(String extension, Engine engine) {
        this.extension = extension;
        this.engine = engine;
    }

    /** Every file extension that is looked at (lower case, no dot) */
    public static final String[] EXTENSIONS = {
            "nsf", "nsfe", "gbs", "spc", "vgm", "vgz", "ay", "hes", "sap",
            "mod", "xm", "it", "s3m", "mptm",
            "mid", "midi", "kar", "rmi"
    };

    /** How many bytes from the start of the file {@link #detect} needs: the tag of a module is at 1080 and a MIDI file may start with some other bytes */
    public static final int HEAD_BYTES = 4096;

    /** The extension of a file name or path, lower case and without the dot, or an empty string */
    public static String extensionOf(String fileName) {
        if (fileName == null) return "";
        String name = fileName;
        final int query = name.indexOf('?');
        if (query >= 0) name = name.substring(0, query);
        final int slash = Math.max(name.lastIndexOf('/'), name.lastIndexOf('\\'));
        final int dot = name.lastIndexOf('.');
        if (dot < 0 || dot < slash || dot == name.length() - 1) return "";
        return name.substring(dot + 1).toLowerCase(Locale.ROOT);
    }

    /** Whether the extension of the file name is one of {@link #EXTENSIONS}: the cheap test that comes before any file is opened */
    public static boolean hasKnownExtension(String fileName) {
        final String ext = extensionOf(fileName);
        if (ext.isEmpty()) return false;
        for (String known : EXTENSIONS) if (known.equals(ext)) return true;
        return false;
    }

    public static boolean isMidiExtension(String ext) {
        return "mid".equals(ext) || "midi".equals(ext) || "kar".equals(ext) || "rmi".equals(ext);
    }

    /**
     * The format of a file.
     *
     * @param fileName the name of the file (its extension is used)
     * @param head the first bytes of the file, or null if they could not be read
     * @param headLength how many bytes of [head] are valid
     * @return the format, or null when the file is none of them (libvlc then plays it as it did before).
     * When the start of the file is known only that decides (a file of another kind can have the extension of a
     * module: some camcorders name their MPEG video files .mod). The extension is used alone only when the start of
     * the file is not known, and then not for the extensions that other kinds of files are known to carry.
     */
    public static ChiptuneFormat detect(String fileName, byte[] head, int headLength) {
        final String ext = extensionOf(fileName);
        if (head != null && headLength > 0) return fromMagic(head, Math.min(headLength, head.length), ext);
        return fromExtension(ext);
    }

    /** The format that the extension names. Null for the extensions that files of other kinds carry (.mod). */
    public static ChiptuneFormat fromExtension(String ext) {
        if (ext == null) return null;
        switch (ext) {
            case "nsf": return NSF;
            case "nsfe": return NSFE;
            case "gbs": return GBS;
            case "spc": return SPC;
            case "vgm": return VGM;
            case "vgz": return VGZ;
            case "ay": return AY;
            case "hes": return HES;
            case "sap": return SAP;
            case "xm": return XM;
            case "it": return IT;
            case "s3m": return S3M;
            case "mptm": return MPTM;
            case "mid":
            case "midi":
            case "kar":
            case "rmi":
                return MIDI;
            default:
                return null;
        }
    }

    static ChiptuneFormat fromMagic(byte[] d, int n, String ext) {
        if (at(d, n, 0, "NESM\u001A")) return NSF;
        if (at(d, n, 0, "NSFE")) return NSFE;
        if (at(d, n, 0, "GBS") && n > 3 && d[3] == 1) return GBS;
        if (at(d, n, 0, "SNES-SPC700 Sound File Data")) return SPC;
        if (at(d, n, 0, "Vgm ")) return VGM;
        // a compressed VGM file: gzip. Which files that are gzip are meant is told by the extension
        if (n >= 3 && (d[0] & 0xFF) == 0x1F && (d[1] & 0xFF) == 0x8B && ("vgz".equals(ext) || "vgm".equals(ext))) return VGZ;
        if (at(d, n, 0, "ZXAYEMUL")) return AY;
        if (at(d, n, 0, "HESM")) return HES;
        if (at(d, n, 0, "SAP\r\n")) return SAP;
        if (at(d, n, 0, "Extended Module: ")) return XM;
        if (at(d, n, 0, "IMPM")) return "mptm".equals(ext) ? MPTM : IT;
        if (at(d, n, 44, "SCRM")) return S3M;
        if (n >= 1084 && isModTag(d, n, 1080)) return MOD;
        if (at(d, n, 0, "MThd")) return MIDI;
        if (at(d, n, 0, "RIFF") && at(d, n, 8, "RMID")) return MIDI;
        // some MIDI files carry a few bytes in front of the MThd chunk
        if (isMidiExtension(ext)) {
            final int last = Math.min(n - 4, 1024);
            for (int p = 1; p <= last; p++) if (at(d, n, p, "MThd")) return MIDI;
        }
        return null;
    }

    /** The four bytes at 1080 of a ProTracker style module: the number of channels and the kind of the module */
    private static boolean isModTag(byte[] d, int n, int p) {
        final String[] tags = {"M.K.", "M!K!", "FLT4", "FLT8", "4CHN", "6CHN", "8CHN", "CD81", "OKTA", "OCTA", "FA04", "FA06", "FA08"};
        for (String tag : tags) if (at(d, n, p, tag)) return true;
        // 10CH to 32CH or CN
        if (p + 4 <= n && isDigit(d[p]) && isDigit(d[p + 1])) {
            final boolean ch = d[p + 2] == 'C' && (d[p + 3] == 'H' || d[p + 3] == 'N');
            if (ch) {
                final int channels = (d[p] - '0') * 10 + (d[p + 1] - '0');
                return channels >= 10 && channels <= 32;
            }
        }
        return false;
    }

    private static boolean isDigit(byte b) {
        return b >= '0' && b <= '9';
    }

    private static boolean at(byte[] d, int n, int p, String s) {
        if (p < 0 || p + s.length() > n) return false;
        for (int i = 0; i < s.length(); i++) if (d[p + i] != (byte) s.charAt(i)) return false;
        return true;
    }
}
