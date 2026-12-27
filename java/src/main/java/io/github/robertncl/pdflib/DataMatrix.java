package io.github.robertncl.pdflib;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * A Data Matrix symbol (ISO/IEC 16022) with the error correction ECC 200. The smallest symbol that
 * holds the data is used. Text outside ISO 8859-1 is encoded as UTF-8, and the symbol says so.
 */
public final class DataMatrix extends Barcode {

    /** A size of symbol: of the whole, of one data region, and its codewords (ISO/IEC 16022, table 7). */
    private record Size(int rows, int columns, int height, int width, int data, int correction, int blocks) {
    }

    private static final Size[] SQUARE = {
        new Size(10, 10, 8, 8, 3, 5, 1), new Size(12, 12, 10, 10, 5, 7, 1), new Size(14, 14, 12, 12, 8, 10, 1),
        new Size(16, 16, 14, 14, 12, 12, 1), new Size(18, 18, 16, 16, 18, 14, 1), new Size(20, 20, 18, 18, 22, 18, 1),
        new Size(22, 22, 20, 20, 30, 20, 1), new Size(24, 24, 22, 22, 36, 24, 1), new Size(26, 26, 24, 24, 44, 28, 1),
        new Size(32, 32, 14, 14, 62, 36, 1), new Size(36, 36, 16, 16, 86, 42, 1), new Size(40, 40, 18, 18, 114, 48, 1),
        new Size(44, 44, 20, 20, 144, 56, 1), new Size(48, 48, 22, 22, 174, 68, 1), new Size(52, 52, 24, 24, 204, 42, 2),
        new Size(64, 64, 14, 14, 280, 56, 2), new Size(72, 72, 16, 16, 368, 36, 4), new Size(80, 80, 18, 18, 456, 48, 4),
        new Size(88, 88, 20, 20, 576, 56, 4), new Size(96, 96, 22, 22, 696, 68, 4),
        new Size(104, 104, 24, 24, 816, 56, 6), new Size(120, 120, 18, 18, 1050, 68, 6),
        new Size(132, 132, 20, 20, 1304, 62, 8), new Size(144, 144, 22, 22, 1558, 62, 10),
    };
    private static final Size[] RECTANGULAR = {
        new Size(8, 18, 6, 16, 5, 7, 1), new Size(8, 32, 6, 14, 10, 11, 1), new Size(12, 26, 10, 24, 16, 14, 1),
        new Size(12, 36, 10, 16, 22, 18, 1), new Size(16, 36, 14, 16, 32, 24, 1), new Size(16, 48, 14, 22, 49, 28, 1),
    };

    /** Stands for the function character among the character codes. */
    private static final int FNC1 = 256;
    /** The encodation schemes, in the order ties are broken in. */
    private static final int ASCII = 0;
    private static final int C40 = 1;
    private static final int TEXT = 2;
    private static final int X12 = 3;
    private static final int EDIFACT = 4;
    private static final int BYTES = 5;
    private static final int[] LATCH = {0, 230, 239, 238, 240, 231};
    private static final int UNLATCH = 254;
    private static final int PAD = 129;
    private static final int INF = 1 << 30;

    private final String text;
    private final boolean[][] modules;

    /** A square symbol of {@code data}. */
    public DataMatrix(String data) {
        this(data, false);
    }

    /** A symbol of {@code data}: square, or if {@code rectangular} wider than tall (up to 49 codewords). */
    public DataMatrix(String data, boolean rectangular) {
        this(checked(data), isLatin1(data) ? new int[0] : new int[] {241, 27}, // 27: the characters are in UTF-8
                codes(data.getBytes(isLatin1(data) ? StandardCharsets.ISO_8859_1 : StandardCharsets.UTF_8)), rectangular);
    }

    /** A symbol of bytes: square, or if {@code rectangular} wider than tall (up to 49 codewords). */
    public DataMatrix(byte[] data, boolean rectangular) {
        this(new String(data, StandardCharsets.ISO_8859_1), new int[0], codes(data), rectangular);
    }

    private DataMatrix(String text, int[] prefix, int[] codes, boolean rectangular) {
        if (codes.length == 0) {
            throw new IllegalArgumentException("a Data Matrix symbol needs at least one character");
        }
        this.text = text;
        boolean[][] found = null;
        if (codes.length <= 3200) { // digits, two in a codeword, are the most that fit
            Words words = shortest(codes, prefix);
            for (Size size : rectangular ? RECTANGULAR : SQUARE) {
                int[] fitted = words.fitted(size.data);
                if (fitted != null) {
                    found = symbol(withCorrection(fitted, size), size);
                    break;
                }
            }
        }
        if (found == null) {
            throw new IllegalArgumentException(
                    "too much data for a " + (rectangular ? "rectangular " : "") + "Data Matrix symbol");
        }
        modules = found;
    }

    /**
     * A GS1 DataMatrix symbol. {@code data} is written as people read it, with the application
     * identifiers in parentheses: {@code "(01)09501101530003(17)271231(10)AB-123"}.
     */
    public static DataMatrix gs1(String data, boolean rectangular) {
        List<Integer> codes = new ArrayList<>();
        for (Gs1.Element element : Gs1.elements(data)) {
            element.text().chars().forEach(codes::add);
            if (!element.last()) {
                codes.add(FNC1);
            }
        }
        return new DataMatrix(data, new int[] {232}, codes.stream().mapToInt(Integer::intValue).toArray(), rectangular);
    }

    /** A square GS1 DataMatrix symbol; see {@link #gs1(String, boolean)}. */
    public static DataMatrix gs1(String data) {
        return gs1(data, false);
    }

    private static String checked(String data) {
        if (data == null) {
            throw new IllegalArgumentException("Data Matrix data is text or bytes");
        }
        return data;
    }

    private static boolean isLatin1(String data) {
        return data.chars().allMatch(c -> c < 256);
    }

    private static int[] codes(byte[] data) {
        int[] codes = new int[data.length];
        for (int i = 0; i < codes.length; i++) {
            codes[i] = data[i] & 255;
        }
        return codes;
    }

    @Override
    public String getText() {
        return text;
    }

    @Override
    public int getColumns() {
        return modules[0].length;
    }

    @Override
    public int getRows() {
        return modules.length;
    }

    /** Whether the module at {@code row} (from the top) and {@code column} is dark. */
    public boolean isDark(int row, int column) {
        return modules[row][column];
    }

    @Override
    double defaultHeight(double width) {
        return width * getRows() / getColumns();
    }

    @Override
    List<int[]> runs() {
        return moduleRuns(modules);
    }

    // -- Encodation (5.2) -----------------------------------------------------

    /** The values of a character in C40, Text or X12 (tables 3 to 5), or null if X12 lacks it. */
    private static int[] values(int scheme, int code) {
        if (scheme == X12 && code != ' ' && !(code >= '0' && code <= '9')) {
            return switch (code) {
                case '\r' -> new int[] {0};
                case '*' -> new int[] {1};
                case '>' -> new int[] {2};
                default -> code >= 'A' && code <= 'Z' ? new int[] {code - 'A' + 14} : null;
            };
        }
        if (code == FNC1) {
            return new int[] {1, 27};
        }
        if (code > 127) {
            int[] rest = values(scheme, code - 128);
            return rest.length == 1 ? new int[] {1, 30, rest[0]} : new int[] {1, 30, rest[0], rest[1]};
        }
        if (code == ' ') {
            return new int[] {3};
        }
        if (code >= '0' && code <= '9') {
            return new int[] {code - '0' + 4};
        }
        int letters = scheme == C40 ? 'A' : 'a';
        if (code >= letters && code < letters + 26) {
            return new int[] {code - letters + 14};
        }
        if (code < 32) {
            return new int[] {0, code};
        }
        if (code <= 47) {
            return new int[] {1, code - 33};
        }
        if (code <= 64) {
            return new int[] {1, code - 43};
        }
        if (code >= 91 && code <= 95) {
            return new int[] {1, code - 69};
        }
        return new int[] {2, code >= 96 ? code - 96 : code - 64};
    }

    private static boolean isPair(int[] codes, int i) {
        return i + 1 < codes.length && codes[i] >= '0' && codes[i] <= '9' && codes[i + 1] >= '0' && codes[i + 1] <= '9';
    }

    /** {@code prefix} and the codewords of {@code codes}, as few as the schemes allow. */
    private static Words shortest(int[] codes, int[] prefix) {
        int n = codes.length;
        // Backwards, for codes[i:]: asciiCost[i] is the fewest codewords from the ASCII scheme, and
        // choice[i] the scheme to go on in; triples[s][i][p] the fewest in scheme s when p values wait
        // for a triple, and quads[i][p] the same for EDIFACT, which has four characters in three codewords.
        int[] asciiCost = new int[n + 1];
        int[] choice = new int[n + 1];
        int[] until = new int[n + 1]; // where a run of bytes that starts here ends
        int[][][] values = new int[4][n][];
        int[][][] triples = new int[4][n + 1][3];
        boolean[][] leave = new boolean[4][n + 1]; // whether to unlatch here
        int[][] quads = new int[n + 1][4];
        boolean[][] leaveQuads = new boolean[n + 1][4];
        for (int s = C40; s <= X12; s++) {
            for (int i = 0; i < n; i++) {
                values[s][i] = values(s, codes[i]);
                Arrays.fill(triples[s][i], INF);
            }
            triples[s][n] = new int[] {0, INF, s == X12 ? INF : 2};
        }
        for (int i = 0; i < n; i++) {
            Arrays.fill(quads[i], INF);
        }
        quads[n] = new int[] {0, 2, 3, 3};
        int stop = n; // the next function character: a run of bytes cannot hold it
        int far = INF; // the least of asciiCost[j] + j for i + 250 <= j <= stop, and that j
        int farEnd = n;
        for (int i = n - 1; i >= 0; i--) {
            int best;
            if (codes[i] == FNC1) {
                stop = i;
                far = INF;
                best = 1 + asciiCost[i + 1];
            } else if (isPair(codes, i)) {
                best = 1 + asciiCost[i + 2];
            } else {
                best = (codes[i] < 128 ? 1 : 2) + asciiCost[i + 1];
            }
            int kind = ASCII;
            for (int s = C40; s <= X12; s++) {
                if (values[s][i] == null) {
                    continue;
                }
                int count = values[s][i].length;
                int[] here = triples[s][i];
                for (int p = 0; p < 3; p++) {
                    here[p] = Math.min(INF, (p + count) / 3 * 2 + triples[s][i + 1][(p + count) % 3]);
                }
                if (1 + here[0] < best) {
                    best = 1 + here[0];
                    kind = s;
                }
            }
            if (codes[i] >= 32 && codes[i] <= 94) {
                int[] following = quads[i + 1];
                quads[i] = new int[] {following[1], following[2], following[3], 3 + following[0]};
                if (1 + quads[i][0] < best) {
                    best = 1 + quads[i][0];
                    kind = EDIFACT;
                }
            }
            if (i + 250 <= stop && asciiCost[i + 250] + i + 250 <= far) {
                far = asciiCost[i + 250] + i + 250;
                farEnd = i + 250;
            }
            int total = far + 3 - i;
            int end = farEnd;
            for (int j = i + 1; j <= Math.min(stop, i + 249); j++) {
                if (2 + j - i + asciiCost[j] < total) {
                    total = 2 + j - i + asciiCost[j];
                    end = j;
                }
            }
            if (total < best) {
                best = total;
                kind = BYTES;
                until[i] = end;
            }
            asciiCost[i] = best;
            choice[i] = kind;
            for (int s = C40; s <= X12; s++) {
                if (1 + best < triples[s][i][0]) {
                    triples[s][i][0] = 1 + best;
                    leave[s][i] = true;
                }
            }
            for (int p = 0; p < 4; p++) {
                int unlatch = Math.min(p + 1, 3);
                if (unlatch + best < quads[i][p]) {
                    quads[i][p] = unlatch + best;
                    leaveQuads[i][p] = true;
                }
            }
        }
        Words out = new Words(prefix);
        int i = 0;
        while (i < n) {
            int scheme = choice[i];
            if (scheme == ASCII) {
                i += ascii(codes, i, out.words);
                continue;
            }
            out.words.add(LATCH[scheme]);
            if (scheme == BYTES) {
                bytes(codes, i, until[i], out);
                i = until[i];
            } else if (scheme == EDIFACT) {
                i = quads(codes, i, leaveQuads, out);
            } else {
                i = triples(codes, i, values[scheme], leave[scheme], out);
            }
        }
        return out;
    }

    private static void bytes(int[] codes, int start, int end, Words out) {
        int length = end - start;
        if (length < 250) {
            out.addByte(length);
        } else {
            out.addByte(length / 250 + 249);
            out.addByte(length % 250);
        }
        for (int i = start; i < end; i++) {
            out.addByte(codes[i]);
        }
    }

    /** Adds characters in EDIFACT, and returns the index after them. */
    private static int quads(int[] codes, int start, boolean[][] leave, Words out) {
        int i = start;
        int waiting = 0;
        int bits = 0;
        while (i < codes.length && !leave[i][waiting]) {
            bits = bits << 6 | codes[i++] & 63;
            if (++waiting == 4) {
                out.addBits(bits, 3);
                waiting = 0;
                bits = 0;
            }
            if (waiting == 0) {
                out.mark(codes, i, 2);
            }
        }
        if (waiting > 0 || i < codes.length) {
            out.addBits((bits << 6 | 31) << 6 * (3 - waiting), Math.min(3, waiting + 1));
        } else {
            out.unlatch = 31 << 2;
        }
        return i;
    }

    /** Adds characters in C40, Text or X12, and returns the index after them. */
    private static int triples(int[] codes, int start, int[][] values, boolean[] leave, Words out) {
        int i = start;
        int waiting = 0;
        int sum = 0;
        while (i < codes.length && (waiting > 0 || !leave[i])) {
            for (int value : values[i++]) {
                sum = 40 * sum + value;
                if (++waiting == 3) {
                    out.addTriple(sum);
                    waiting = 0;
                    sum = 0;
                }
            }
            if (waiting == 0) {
                out.mark(codes, i, 1);
            }
        }
        if (waiting > 0) {
            out.addTriple(40 * sum); // two values, and the first shift
        }
        if (i < codes.length) {
            out.words.add(UNLATCH);
        } else {
            out.unlatch = UNLATCH;
        }
        return i;
    }

    /** Adds the next character, or two digits, in the ASCII scheme. Returns how many it was. */
    private static int ascii(int[] codes, int i, List<Integer> words) {
        if (codes[i] == FNC1) {
            words.add(232);
        } else if (isPair(codes, i)) {
            words.add((codes[i] - '0') * 10 + codes[i + 1] - '0' + 130);
            return 2;
        } else if (codes[i] < 128) {
            words.add(codes[i] + 1);
        } else {
            words.add(235);
            words.add(codes[i] - 127);
        }
        return 1;
    }

    /** The codewords of some data, before padding. */
    private static final class Words {
        final List<Integer> words = new ArrayList<>();
        /** What must come before padding, or -1. */
        int unlatch = -1;
        /**
         * Where the last scheme had no value waiting, and the codewords after it if the rest is ASCII.
         * If no more than {@code room} codewords of the symbol are left there, a reader goes back to
         * ASCII by itself.
         */
        private int at;
        private List<Integer> rest;
        private int room;

        Words(int[] prefix) {
            for (int word : prefix) {
                words.add(word);
            }
        }

        void addByte(int value) {
            words.add((value + 149 * (words.size() + 1) % 255 + 1) % 256);
        }

        void addBits(int bits, int count) {
            for (int i = 0; i < count; i++) {
                words.add(bits >> 16 - 8 * i & 255);
            }
        }

        void addTriple(int sum) {
            words.add((sum + 1) / 256);
            words.add((sum + 1) % 256);
        }

        void mark(int[] codes, int i, int room) {
            rest = null;
            if (codes.length - i <= 4) {
                at = words.size();
                this.room = room;
                rest = new ArrayList<>();
                for (int k = i; k < codes.length;) {
                    k += ascii(codes, k, rest);
                }
            }
        }

        /** The {@code count} codewords of a symbol, with padding (5.2.3), or null if they do not fit. */
        int[] fitted(int count) {
            List<Integer> all = new ArrayList<>(words);
            if (rest != null && at + rest.size() <= count && count <= at + room && (!rest.isEmpty() || room == 2)) {
                all.subList(at, all.size()).clear();
                all.addAll(rest);
            } else if (all.size() > count) {
                return null;
            } else if (unlatch >= 0 && all.size() < count) {
                all.add(unlatch);
            }
            if (all.size() < count) {
                all.add(PAD);
            }
            while (all.size() < count) {
                int value = PAD + 149 * (all.size() + 1) % 253 + 1;
                all.add(value <= 254 ? value : value - 254);
            }
            return all.stream().mapToInt(Integer::intValue).toArray();
        }
    }

    // -- Error correction (5.7) -----------------------------------------------

    /** Powers of 2 in GF(256) with the polynomial x^8 + x^5 + x^3 + x^2 + 1. */
    private static final int[] EXP = new int[510];
    private static final int[] LOG = new int[256];

    static {
        EXP[0] = 1;
        for (int i = 1; i < EXP.length; i++) {
            EXP[i] = EXP[i - 1] << 1 ^ ((EXP[i - 1] & 128) != 0 ? 0x12D : 0);
        }
        for (int i = 0; i < 255; i++) {
            LOG[EXP[i]] = i;
        }
    }

    /** {@code words} and their error correction codewords. The codewords of the blocks take turns. */
    private static int[] withCorrection(int[] words, Size size) {
        int degree = size.correction;
        int[] generator = new int[degree + 1]; // the highest power first
        generator[0] = 1;
        for (int i = 1; i <= degree; i++) { // times (x + 2^i)
            for (int k = i; k > 0; k--) {
                generator[k] ^= generator[k - 1] != 0 ? EXP[LOG[generator[k - 1]] + i] : 0;
            }
        }
        int[] out = Arrays.copyOf(words, words.length + degree * size.blocks);
        for (int block = 0; block < size.blocks; block++) {
            int[] rest = new int[degree + 1];
            for (int i = block; i < words.length; i += size.blocks) {
                int factor = words[i] ^ rest[0];
                System.arraycopy(rest, 1, rest, 0, degree);
                for (int k = 0; k < degree && factor != 0; k++) {
                    rest[k] ^= EXP[LOG[generator[k + 1]] + LOG[factor]];
                }
            }
            int to = words.length + Math.floorMod(block - words.length, size.blocks);
            for (int k = 0; k < degree; k++) {
                out[to + k * size.blocks] = rest[k];
            }
        }
        return out;
    }

    // -- Placement (annex F) --------------------------------------------------

    /** The modules of a codeword from its highest bit, as rows and columns from the lowest bit's module. */
    private static final int[][] SHAPE = {{-2, -2}, {-2, -1}, {-1, -2}, {-1, -1}, {-1, 0}, {0, -2}, {0, -1}, {0, 0}};
    /** The four shapes in the corners, from the edges: a negative number counts from the end. */
    private static final int[][][] CORNERS = {
        {{-1, 0}, {-1, 1}, {-1, 2}, {0, -2}, {0, -1}, {1, -1}, {2, -1}, {3, -1}},
        {{-3, 0}, {-2, 0}, {-1, 0}, {0, -4}, {0, -3}, {0, -2}, {0, -1}, {1, -1}},
        {{-3, 0}, {-2, 0}, {-1, 0}, {0, -2}, {0, -1}, {1, -1}, {2, -1}, {3, -1}},
        {{-1, 0}, {-1, -1}, {0, -3}, {0, -2}, {0, -1}, {1, -3}, {1, -2}, {1, -1}},
    };

    /** Places codewords in the data modules of a symbol. */
    private static final class Placement {
        private final int[] words;
        private final int rows;
        private final int columns;
        private final boolean[][] taken;
        final boolean[][] dark;
        private int next;

        Placement(int[] words, int rows, int columns) {
            this.words = words;
            this.rows = rows;
            this.columns = columns;
            taken = new boolean[rows][columns];
            dark = new boolean[rows][columns];
            int row = 4;
            int column = 0;
            while (row < rows || column < columns) {
                if (column == 0 && row == rows) {
                    corner(0);
                } else if (column == 0 && row == rows - 2 && columns % 4 != 0) {
                    corner(1);
                }
                if (column == 0 && row == rows - 2 && columns % 8 == 4) {
                    corner(2);
                } else if (column == 2 && row == rows + 4 && columns % 8 == 0) {
                    corner(3);
                }
                for (; row >= 0 && column < columns; row -= 2, column += 2) { // up and to the right
                    place(row, column);
                }
                row += 1;
                column += 3;
                for (; row < rows && column >= 0; row += 2, column -= 2) { // down and to the left
                    place(row, column);
                }
                row += 3;
                column += 1;
            }
            if (!taken[rows - 1][columns - 1]) { // a corner that no codeword reaches
                dark[rows - 1][columns - 1] = true;
                dark[rows - 2][columns - 2] = true;
            }
        }

        private void put(int row, int column, int bit) {
            taken[row][column] = true;
            dark[row][column] = (words[next] >> 7 - bit & 1) == 1;
        }

        private void corner(int shape) {
            for (int bit = 0; bit < 8; bit++) {
                int[] at = CORNERS[shape][bit];
                put(Math.floorMod(at[0], rows), Math.floorMod(at[1], columns), bit);
            }
            next++;
        }

        private void place(int row, int column) {
            if (row < 0 || row >= rows || column < 0 || column >= columns || taken[row][column]) {
                return;
            }
            for (int bit = 0; bit < 8; bit++) {
                int r = row + SHAPE[bit][0];
                int c = column + SHAPE[bit][1];
                if (r < 0) { // what leaves at one edge comes back at the other, shifted
                    r += rows;
                    c += 4 - (rows + 4) % 8;
                }
                if (c < 0) {
                    c += columns;
                    r += 4 - (columns + 4) % 8;
                }
                put(r, c, bit);
            }
            next++;
        }
    }

    /** The modules: the data, in regions with a finder pattern round each. */
    private static boolean[][] symbol(int[] words, Size size) {
        int height = size.height;
        int width = size.width;
        boolean[][] data = new Placement(words, size.rows / (height + 2) * height, size.columns / (width + 2) * width).dark;
        boolean[][] modules = new boolean[size.rows][size.columns];
        for (int row = 0; row < size.rows; row++) {
            int r = row % (height + 2);
            for (int column = 0; column < size.columns; column++) {
                int c = column % (width + 2);
                if (c == 0 || r == height + 1) {
                    modules[row][column] = true;
                } else if (r == 0) {
                    modules[row][column] = c % 2 == 0;
                } else if (c == width + 1) {
                    modules[row][column] = r % 2 == 1;
                } else {
                    modules[row][column] = data[row / (height + 2) * height + r - 1][column / (width + 2) * width + c - 1];
                }
            }
        }
        return modules;
    }
}
