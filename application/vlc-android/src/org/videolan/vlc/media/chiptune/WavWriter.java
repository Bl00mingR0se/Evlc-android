/*
 * ************************************************************************
 *  WavWriter.java
 * *************************************************************************
 * E-VLC: writes the header of a 16-bit PCM WAV file.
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

import java.io.IOException;
import java.io.OutputStream;

/** The 44 byte header of a 16-bit PCM WAV file whose length is known before the samples are written. */
final class WavWriter {
    private WavWriter() {
    }

    /**
     * @param dataBytes the number of bytes of samples that follow the header
     */
    static void writeHeader(OutputStream out, int sampleRate, int channels, long dataBytes) throws IOException {
        if (dataBytes < 0 || dataBytes > 0x7FFFFFFFL - 36) throw new IOException("Too much audio for a WAV file");
        final int blockAlign = channels * 2;
        final byte[] h = new byte[44];
        put(h, 0, "RIFF");
        putInt(h, 4, 36 + dataBytes);
        put(h, 8, "WAVE");
        put(h, 12, "fmt ");
        putInt(h, 16, 16);
        putShort(h, 20, 1);
        putShort(h, 22, channels);
        putInt(h, 24, sampleRate);
        putInt(h, 28, (long) sampleRate * blockAlign);
        putShort(h, 32, blockAlign);
        putShort(h, 34, 16);
        put(h, 36, "data");
        putInt(h, 40, dataBytes);
        out.write(h);
    }

    private static void put(byte[] b, int at, String s) {
        for (int i = 0; i < s.length(); i++) b[at + i] = (byte) s.charAt(i);
    }

    private static void putInt(byte[] b, int at, long v) {
        b[at] = (byte) v;
        b[at + 1] = (byte) (v >> 8);
        b[at + 2] = (byte) (v >> 16);
        b[at + 3] = (byte) (v >> 24);
    }

    private static void putShort(byte[] b, int at, int v) {
        b[at] = (byte) v;
        b[at + 1] = (byte) (v >> 8);
    }
}
