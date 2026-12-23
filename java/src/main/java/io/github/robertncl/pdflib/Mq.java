package io.github.robertncl.pdflib;

/**
 * The adaptive binary arithmetic decoder of JBIG2 and JPEG 2000 (ITU-T T.88, annex E, and T.800, annex C).
 *
 * <p>A context is a byte: the number of a row of the table of probabilities, times 2, plus the more
 * probable symbol. Past the end of the data there are 1 bits, as the standards say. An encoder leaves out
 * only a few bytes, though, so much more means damage: a few bytes must not cost the work of a large image.
 */
final class Mq {

    // T.88, table E.1: the probability, the next row after a more and a less probable symbol, and whether
    // the latter also switches which symbol is the more probable.
    private static final int[] ROWS = {
        0x5601, 1, 1, 1, 0x3401, 2, 6, 0, 0x1801, 3, 9, 0, 0x0AC1, 4, 12, 0, 0x0521, 5, 29, 0, 0x0221, 38, 33, 0,
        0x5601, 7, 6, 1, 0x5401, 8, 14, 0, 0x4801, 9, 14, 0, 0x3801, 10, 14, 0, 0x3001, 11, 17, 0,
        0x2401, 12, 18, 0, 0x1C01, 13, 20, 0, 0x1601, 29, 21, 0, 0x5601, 15, 14, 1, 0x5401, 16, 14, 0,
        0x5101, 17, 15, 0, 0x4801, 18, 16, 0, 0x3801, 19, 17, 0, 0x3401, 20, 18, 0, 0x3001, 21, 19, 0,
        0x2801, 22, 19, 0, 0x2401, 23, 20, 0, 0x2201, 24, 21, 0, 0x1C01, 25, 22, 0, 0x1801, 26, 23, 0,
        0x1601, 27, 24, 0, 0x1401, 28, 25, 0, 0x1201, 29, 26, 0, 0x1101, 30, 27, 0, 0x0AC1, 31, 28, 0,
        0x09C1, 32, 29, 0, 0x08A1, 33, 30, 0, 0x0521, 34, 31, 0, 0x0441, 35, 32, 0, 0x02A1, 36, 33, 0,
        0x0221, 37, 34, 0, 0x0141, 38, 35, 0, 0x0111, 39, 36, 0, 0x0085, 40, 37, 0, 0x0049, 41, 38, 0,
        0x0025, 42, 39, 0, 0x0015, 43, 40, 0, 0x0009, 44, 41, 0, 0x0005, 45, 42, 0, 0x0001, 45, 43, 0,
        0x5601, 46, 46, 0
    };
    /** The most bytes to go on for past the end of the data. */
    private static final int MOST_PAST = 64;
    /** By context: the probability, and the context after a more and a less probable symbol. */
    static final int[] QE = new int[ROWS.length / 2];
    static final byte[] MORE = new byte[QE.length];
    static final byte[] LESS = new byte[QE.length];

    static {
        for (int i = 0; i < QE.length; i++) {
            int row = i / 2 * 4;
            QE[i] = ROWS[row];
            MORE[i] = (byte) (2 * ROWS[row + 1] + i % 2);
            LESS[i] = (byte) (2 * ROWS[row + 2] + (i % 2 ^ ROWS[row + 3]));
        }
    }

    private final byte[] data;
    private final int end;
    private int position;
    private int a;
    private int c;
    private int left;
    private int past;

    Mq(byte[] data, int start, int end) {
        this.data = data;
        this.end = end;
        position = start;
        c = at(position) << 16;
        fill();
        c <<= 7;
        left -= 7;
        a = 0x8000;
    }

    private int at(int i) {
        return i < end ? data[i] & 0xFF : 0xFF;
    }

    private void fill() {
        int after = at(position + 1);
        if (at(position) != 0xFF) {
            position++;
            c += after << 8;
            left = 8;
        } else if (after > 0x8F) { // a marker: the end
            if (++past > MOST_PAST) {
                throw new PdfSyntaxException("the arithmetic-coded data is cut off");
            }
            c += 0xFF00;
            left = 8;
        } else {
            position++;
            c += after << 9;
            left = 7;
        }
    }

    int bit(byte[] contexts, int i) {
        int context = contexts[i];
        int q = QE[context];
        a -= q;
        boolean likely;
        if (c >>> 16 < q) {
            likely = a < q;
            a = q;
        } else {
            c -= q << 16;
            if ((a & 0x8000) != 0) {
                return context & 1;
            }
            likely = a >= q;
        }
        contexts[i] = likely ? MORE[context] : LESS[context];
        do {
            if (left == 0) {
                fill();
            }
            a <<= 1;
            c <<= 1;
            left--;
        } while ((a & 0x8000) == 0);
        return likely ? context & 1 : context & 1 ^ 1;
    }
}
