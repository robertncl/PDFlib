package io.github.robertncl.pdflib;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * CCITTFaxDecode (ISO 32000-1:2008, 7.4.6): ITU-T T.4 (Group 3) and T.6 (Group 4) facsimile
 * coding. K &lt; 0 is pure two-dimensional coding (Group 4), K = 0 one-dimensional coding
 * (Modified Huffman), K &gt; 0 mixed, each line tagged.
 *
 * <p>The decoded image has one bit per pixel, rows padded to a byte, black as 1 bits with
 * BlackIs1 and as 0 bits without. Decoding stops after Rows lines, at the end-of-block code
 * (EOFB, or EOLs one after another) when EndOfBlock is true, or at the end of the data. A damaged
 * line ends the image there (the lines before it are kept); uncompressed mode is not supported.
 * Missing lines, up to Rows, are filled with white.
 */
final class Ccitt {

    private Ccitt() {
    }

    // Run-length codes (ITU-T T.4, tables 2 and 3): bits, run length.
    private static final String WHITE = "00110101 0 000111 1 0111 2 1000 3 1011 4 1100 5 1110 6 1111 7 10011 8 10100 9"
            + " 00111 10 01000 11 001000 12 000011 13 110100 14 110101 15 101010 16 101011 17 0100111 18 0001100 19"
            + " 0001000 20 0010111 21 0000011 22 0000100 23 0101000 24 0101011 25 0010011 26 0100100 27 0011000 28"
            + " 00000010 29 00000011 30 00011010 31 00011011 32 00010010 33 00010011 34 00010100 35 00010101 36"
            + " 00010110 37 00010111 38 00101000 39 00101001 40 00101010 41 00101011 42 00101100 43 00101101 44"
            + " 00000100 45 00000101 46 00001010 47 00001011 48 01010010 49 01010011 50 01010100 51 01010101 52"
            + " 00100100 53 00100101 54 01011000 55 01011001 56 01011010 57 01011011 58 01001010 59 01001011 60"
            + " 00110010 61 00110011 62 00110100 63 11011 64 10010 128 010111 192 0110111 256 00110110 320"
            + " 00110111 384 01100100 448 01100101 512 01101000 576 01100111 640 011001100 704 011001101 768"
            + " 011010010 832 011010011 896 011010100 960 011010101 1024 011010110 1088 011010111 1152"
            + " 011011000 1216 011011001 1280 011011010 1344 011011011 1408 010011000 1472 010011001 1536"
            + " 010011010 1600 011000 1664 010011011 1728";
    private static final String BLACK = "0000110111 0 010 1 11 2 10 3 011 4 0011 5 0010 6 00011 7 000101 8"
            + " 000100 9 0000100 10 0000101 11 0000111 12 00000100 13 00000111 14 000011000 15 0000010111 16"
            + " 0000011000 17 0000001000 18 00001100111 19 00001101000 20 00001101100 21 00000110111 22"
            + " 00000101000 23 00000010111 24 00000011000 25 000011001010 26 000011001011 27 000011001100 28"
            + " 000011001101 29 000001101000 30 000001101001 31 000001101010 32 000001101011 33 000011010010 34"
            + " 000011010011 35 000011010100 36 000011010101 37 000011010110 38 000011010111 39 000001101100 40"
            + " 000001101101 41 000011011010 42 000011011011 43 000001010100 44 000001010101 45 000001010110 46"
            + " 000001010111 47 000001100100 48 000001100101 49 000001010010 50 000001010011 51 000000100100 52"
            + " 000000110111 53 000000111000 54 000000100111 55 000000101000 56 000001011000 57 000001011001 58"
            + " 000000101011 59 000000101100 60 000001011010 61 000001100110 62 000001100111 63 0000001111 64"
            + " 000011001000 128 000011001001 192 000001011011 256 000000110011 320 000000110100 384"
            + " 000000110101 448 0000001101100 512 0000001101101 576 0000001001010 640 0000001001011 704"
            + " 0000001001100 768 0000001001101 832 0000001110010 896 0000001110011 960 0000001110100 1024"
            + " 0000001110101 1088 0000001110110 1152 0000001110111 1216 0000001010010 1280 0000001010011 1344"
            + " 0000001010100 1408 0000001010101 1472 0000001011010 1536 0000001011011 1600 0000001100100 1664"
            + " 0000001100101 1728";
    // Make-up codes for long runs, the same for both colors (T.4, table 3a).
    private static final String EXTENDED = " 00000001000 1792 00000001100 1856 00000001101 1920 000000010010 1984"
            + " 000000010011 2048 000000010100 2112 000000010101 2176 000000010110 2240 000000010111 2304"
            + " 000000011100 2368 000000011101 2432 000000011110 2496 000000011111 2560";

    /** Key: code length * 65536 + code. */
    @SuppressWarnings("unchecked")
    private static final Map<Integer, Integer>[] RUNS = new Map[] {table(WHITE), table(BLACK)};

    private static final int PASS = 100;
    private static final int HORIZONTAL = 101;
    // Two-dimensional mode codes (T.4, table 4); vertical modes as -3..3.
    private static final Map<Integer, Integer> MODES = Map.of(
            1 << 16 | 0b1, 0, 3 << 16 | 0b011, 1, 3 << 16 | 0b010, -1, 3 << 16 | 0b001, HORIZONTAL,
            4 << 16 | 0b0001, PASS, 6 << 16 | 0b000011, 2, 6 << 16 | 0b000010, -2, 7 << 16 | 0b0000011, 3,
            7 << 16 | 0b0000010, -3);

    private static Map<Integer, Integer> table(String text) {
        String[] words = (text + EXTENDED).trim().split("\\s+");
        Map<Integer, Integer> out = new HashMap<>();
        for (int i = 0; i < words.length; i += 2) {
            out.put(words[i].length() << 16 | Integer.parseInt(words[i], 2), Integer.parseInt(words[i + 1]));
        }
        return out;
    }

    /** The data ended, or a line is damaged: the image ends here. */
    private static final class End extends Exception {
        End() {
            super(null, null, false, false);
        }
    }

    private static final class Bits {
        final byte[] data;
        long pos;
        final long size;

        Bits(byte[] data) {
            this.data = data;
            this.size = data.length * 8L;
        }

        int bit() throws End {
            if (pos >= size) {
                throw new End();
            }
            int b = (data[(int) (pos >> 3)] >> (7 - (int) (pos & 7))) & 1;
            pos++;
            return b;
        }

        void align() {
            pos = (pos + 7) & ~7L;
        }

        /** Reads an EOL (eleven or more 0 bits, then a 1) if one is next; leaves the position if not. */
        boolean eol() {
            long p = pos;
            int zeros = 0;
            while (p < size && ((data[(int) (p >> 3)] >> (7 - (int) (p & 7))) & 1) == 0) {
                zeros++;
                p++;
            }
            if (zeros >= 11 && p < size) {
                pos = p + 1;
                return true;
            }
            return false;
        }
    }

    /** One run of {@code color}: make-up codes, then a terminating code. */
    private static long run(Bits bits, int color) throws End {
        Map<Integer, Integer> table = RUNS[color];
        long total = 0;
        while (true) {
            int code = 0;
            int length = 0;
            Integer run;
            while (true) {
                code = code << 1 | bits.bit();
                length++;
                run = table.get(length << 16 | code);
                if (run != null) {
                    break;
                }
                if (length >= 13) {
                    throw new End();
                }
            }
            total += run;
            if (run < 64) {
                return total;
            }
        }
    }

    private static List<Integer> line1d(Bits bits, int columns) throws End {
        List<Integer> changes = new ArrayList<>();
        long position = 0;
        int color = 0;
        while (position < columns) {
            position += run(bits, color);
            if (position > columns) {
                throw new End();
            }
            changes.add((int) position);
            color ^= 1;
        }
        return changes;
    }

    private static List<Integer> line2d(Bits bits, int columns, List<Integer> reference) throws End {
        int[] ref = new int[reference.size() + 2];
        for (int i = 0; i < reference.size(); i++) {
            ref[i] = reference.get(i);
        }
        ref[ref.length - 2] = columns;
        ref[ref.length - 1] = columns;
        List<Integer> changes = new ArrayList<>();
        long a0 = -1;
        int color = 0;
        int j = 0; // the first change on the reference line right of a0; a0 only grows, so j does too
        while (a0 < columns) {
            while (ref[j] <= a0) {
                j++;
            }
            // b1: the first change right of a0 to the other color (even changes are to black).
            int b = (j & 1) == color ? j : j + 1;
            long b1 = b < ref.length ? ref[b] : columns;
            long b2 = b + 1 < ref.length ? ref[b + 1] : columns;
            int code = 0;
            int length = 0;
            Integer mode;
            while (true) {
                code = code << 1 | bits.bit();
                length++;
                mode = MODES.get(length << 16 | code);
                if (mode != null) {
                    break;
                }
                if (length >= 7) {
                    throw new End(); // an extension (uncompressed mode), an EOL, or damage
                }
            }
            if (mode == PASS) {
                a0 = b2;
            } else if (mode == HORIZONTAL) {
                long a1 = Math.max(a0, 0) + run(bits, color);
                long a2 = a1 + run(bits, color ^ 1);
                if (a2 > columns) {
                    throw new End();
                }
                changes.add((int) a1);
                changes.add((int) a2);
                a0 = a2;
            } else {
                long a1 = b1 + mode;
                if (a1 <= a0 || a1 < 0 || a1 > columns) {
                    throw new End();
                }
                changes.add((int) a1);
                a0 = a1;
                color ^= 1;
            }
        }
        changes.removeIf(c -> c >= columns);
        return changes;
    }

    /** The row's pixels, one bit each, padded to a byte. */
    private static byte[] row(List<Integer> changes, int columns, boolean blackIs1) {
        byte[] out = new byte[(int) ((columns + 7L) / 8)];
        int color = 0;
        int start = 0;
        for (int k = 0; k <= changes.size(); k++) {
            int change = k < changes.size() ? changes.get(k) : columns;
            if ((color == 1) == blackIs1) {
                for (int x = start; x < change; x++) {
                    out[x >> 3] |= (byte) (0x80 >> (x & 7));
                }
            }
            start = change;
            color ^= 1;
        }
        return out;
    }

    static byte[] decode(byte[] data, int k, boolean endOfLine, boolean byteAlign, int columns, int rows,
            boolean endOfBlock, boolean blackIs1, int maxSize) {
        if (columns <= 0 || columns > maxSize * 8L || rows < 0) {
            throw new PdfSyntaxException("CCITTFaxDecode needs positive Columns and Rows of at least 0");
        }
        int rowSize = (int) ((columns + 7L) / 8);
        if ((long) rows * rowSize > maxSize) {
            throw new PdfSyntaxException("decoded stream data exceeds " + maxSize + " bytes");
        }
        Bits bits = new Bits(data);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        List<Integer> reference = new ArrayList<>();
        int decoded = 0;
        try {
            while (rows == 0 || decoded < rows) {
                if (byteAlign && (k < 0 || !endOfLine)) {
                    bits.align();
                }
                boolean twoD;
                if (k < 0) {
                    twoD = true;
                    if (endOfBlock && bits.eol()) {
                        break; // EOFB
                    }
                } else {
                    if (bits.eol() && endOfBlock && k == 0 && bits.eol()) {
                        break; // RTC: EOLs one after another
                    }
                    twoD = k > 0 && bits.bit() == 0; // the tag bit: 1 for a one-dimensional line
                    if (k > 0 && endOfBlock && bits.eol()) {
                        break; // RTC
                    }
                }
                if (bits.pos >= bits.size) {
                    break;
                }
                List<Integer> changes = twoD ? line2d(bits, columns, reference) : line1d(bits, columns);
                out.writeBytes(row(changes, columns, blackIs1));
                if (out.size() > maxSize) {
                    throw new PdfSyntaxException("decoded stream data exceeds " + maxSize + " bytes");
                }
                reference = changes;
                decoded++;
            }
        } catch (End e) {
            // the image ends here
        }
        byte[] white = row(List.of(), columns, blackIs1);
        for (; rows != 0 && decoded < rows; decoded++) { // missing lines are white
            out.writeBytes(white);
        }
        return out.toByteArray();
    }

    /**
     * The bitmap of so many rows that JBIG2 codes as in Group 4 (T.88, 6.2.6), black as 1 bits; {@code read}
     * gets the number of bytes read, an end-of-block code included if there is one.
     */
    static byte[] decodeMmr(byte[] data, int columns, int rows, int[] read) {
        Bits bits = new Bits(data);
        int rowSize = (columns + 7) / 8;
        byte[] out = new byte[rowSize * rows];
        List<Integer> reference = new ArrayList<>();
        try {
            for (int y = 0; y < rows; y++) {
                reference = line2d(bits, columns, reference);
                System.arraycopy(row(reference, columns, true), 0, out, y * rowSize, rowSize);
            }
        } catch (End e) {
            // the rest is white
        }
        int code = 0;
        for (int i = 0; i < 24; i++) {
            long at = bits.pos + i;
            code = code << 1 | (at < bits.size ? data[(int) (at >> 3)] >> 7 - (int) (at & 7) & 1 : 0);
        }
        read[0] = (int) Math.min((bits.pos + (code == 0x001001 ? 24 : 0) + 7) / 8, data.length);
        return out;
    }
}
