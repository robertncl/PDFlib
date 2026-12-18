package io.github.robertncl.pdflib;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * A QR Code (ISO/IEC 18004) of text or bytes. The smallest version (size) that holds the data at
 * the error correction level is used. Text of digits only is encoded in numeric mode, text of
 * digits, capitals and {@code " $%*+-./:"} in alphanumeric mode, and other text in byte mode: as
 * ISO 8859-1 if it can be, otherwise as UTF-8 with an ECI designator (26) saying so.
 */
public final class QRCode extends Barcode {

    /** The error correction level: about 7%, 15%, 25% or 30% of the symbol can be restored. */
    public enum Level {
        L(1), M(0), Q(3), H(2);

        final int bits; // in the format information (ISO/IEC 18004, table C.1)

        Level(int bits) {
            this.bits = bits;
        }
    }

    // Error correction codewords in each block, and the number of blocks, by level (L, M, Q, H)
    // and version 1-40 (ISO/IEC 18004, table 9).
    private static final int[][] EC_PER_BLOCK = {
        {7, 10, 15, 20, 26, 18, 20, 24, 30, 18, 20, 24, 26, 30, 22, 24, 28, 30, 28, 28,
            28, 28, 30, 30, 26, 28, 30, 30, 30, 30, 30, 30, 30, 30, 30, 30, 30, 30, 30, 30},
        {10, 16, 26, 18, 24, 16, 18, 22, 22, 26, 30, 22, 22, 24, 24, 28, 28, 26, 26, 26,
            26, 28, 28, 28, 28, 28, 28, 28, 28, 28, 28, 28, 28, 28, 28, 28, 28, 28, 28, 28},
        {13, 22, 18, 26, 18, 24, 18, 22, 20, 24, 28, 26, 24, 20, 30, 24, 28, 28, 26, 30,
            28, 30, 30, 30, 30, 28, 30, 30, 30, 30, 30, 30, 30, 30, 30, 30, 30, 30, 30, 30},
        {17, 28, 22, 16, 22, 28, 26, 26, 24, 28, 24, 28, 22, 24, 24, 30, 28, 28, 26, 28,
            30, 24, 30, 30, 30, 30, 30, 30, 30, 30, 30, 30, 30, 30, 30, 30, 30, 30, 30, 30},
    };
    private static final int[][] BLOCKS = {
        {1, 1, 1, 1, 1, 2, 2, 2, 2, 4, 4, 4, 4, 4, 6, 6, 6, 6, 7, 8,
            8, 9, 9, 10, 12, 12, 12, 13, 14, 15, 16, 17, 18, 19, 19, 20, 21, 22, 24, 25},
        {1, 1, 1, 2, 2, 4, 4, 4, 5, 5, 5, 8, 9, 9, 10, 10, 11, 13, 14, 16,
            17, 17, 18, 20, 21, 23, 25, 26, 28, 29, 31, 33, 35, 37, 38, 40, 43, 45, 47, 49},
        {1, 1, 2, 2, 4, 4, 6, 6, 8, 8, 8, 10, 12, 16, 12, 17, 16, 18, 21, 20,
            23, 23, 25, 27, 29, 34, 34, 35, 38, 40, 43, 45, 48, 51, 53, 56, 59, 62, 65, 68},
        {1, 1, 2, 4, 4, 4, 5, 6, 8, 8, 11, 11, 16, 16, 18, 16, 19, 21, 25, 25,
            25, 34, 30, 32, 35, 37, 40, 42, 45, 48, 51, 54, 57, 60, 63, 66, 70, 74, 77, 81},
    };

    // The centers of the alignment patterns, by version (ISO/IEC 18004, annex E).
    private static final int[][] ALIGNMENT = {
        {}, {6, 18}, {6, 22}, {6, 26}, {6, 30}, {6, 34}, {6, 22, 38}, {6, 24, 42}, {6, 26, 46}, {6, 28, 50},
        {6, 30, 54}, {6, 32, 58}, {6, 34, 62}, {6, 26, 46, 66}, {6, 26, 48, 70}, {6, 26, 50, 74},
        {6, 30, 54, 78}, {6, 30, 56, 82}, {6, 30, 58, 86}, {6, 34, 62, 90}, {6, 28, 50, 72, 94},
        {6, 26, 50, 74, 98}, {6, 30, 54, 78, 102}, {6, 28, 54, 80, 106}, {6, 32, 58, 84, 110},
        {6, 30, 58, 86, 114}, {6, 34, 62, 90, 118}, {6, 26, 50, 74, 98, 122}, {6, 30, 54, 78, 102, 126},
        {6, 26, 52, 78, 104, 130}, {6, 30, 56, 82, 108, 134}, {6, 34, 60, 86, 112, 138},
        {6, 30, 58, 86, 114, 142}, {6, 34, 62, 90, 118, 146}, {6, 30, 54, 78, 102, 126, 150},
        {6, 24, 50, 76, 102, 128, 154}, {6, 28, 54, 80, 106, 132, 158}, {6, 32, 58, 84, 110, 136, 162},
        {6, 26, 54, 82, 110, 138, 166}, {6, 30, 58, 86, 114, 142, 170},
    };

    static final String ALPHANUMERIC = "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZ $%*+-./:";

    // GF(256) with the polynomial x^8 + x^4 + x^3 + x^2 + 1, for the Reed-Solomon codes.
    private static final int[] EXP = new int[512];
    private static final int[] LOG = new int[256];

    static {
        int v = 1;
        for (int i = 0; i < 255; i++) {
            EXP[i] = v;
            LOG[v] = i;
            v <<= 1;
            if ((v & 0x100) != 0) {
                v ^= 0x11D;
            }
        }
        for (int i = 255; i < 512; i++) {
            EXP[i] = EXP[i - 255];
        }
    }

    private final String text;
    private final Level level;
    private final int version;
    private final int size;
    private final int mask;
    private final boolean[][] modules;

    /** A QR Code of {@code data} at level M. */
    public QRCode(String data) {
        this(data, Level.M);
    }

    /** A QR Code of {@code data} at {@code level}. */
    public QRCode(String data, Level level) {
        this(textBytes(data), mode(data), needsEci(data), data, level);
    }

    /** A QR Code of {@code data}, in byte mode, at {@code level}. */
    public QRCode(byte[] data, Level level) {
        this(data.clone(), "byte", false, new String(data, StandardCharsets.ISO_8859_1), level);
    }

    private QRCode(byte[] raw, String mode, boolean eci, String text, Level level) {
        if (level == null) {
            throw new IllegalArgumentException("level must be L, M, Q or H");
        }
        if (raw.length > 7089) {
            throw new IllegalArgumentException("too much data for a QR Code");
        }
        this.text = text;
        this.level = level;
        int found = 0;
        int capacity = 0;
        Bits bits = null;
        for (int v = 1; v <= 40; v++) {
            capacity = totalCodewords(v) - EC_PER_BLOCK[level.ordinal()][v - 1] * BLOCKS[level.ordinal()][v - 1];
            bits = segment(raw, mode, eci, v);
            if (bits.size() <= capacity * 8) {
                found = v;
                break;
            }
        }
        if (found == 0) {
            throw new IllegalArgumentException("too much data for a QR Code at level " + level);
        }
        version = found;
        size = 17 + 4 * version;
        int[] codewords = codewords(bits, capacity, level, version);
        Object[] symbol = symbol(codewords, level, version);
        mask = (Integer) symbol[0];
        modules = (boolean[][]) symbol[1];
    }

    private static boolean isNumeric(String data) {
        return !data.isEmpty() && data.chars().allMatch(c -> c >= '0' && c <= '9');
    }

    private static boolean isAlphanumeric(String data) {
        return !data.isEmpty() && data.chars().allMatch(c -> ALPHANUMERIC.indexOf(c) >= 0);
    }

    private static boolean isLatin1(String data) {
        return data.chars().allMatch(c -> c < 256);
    }

    private static String mode(String data) {
        if (data == null) {
            throw new IllegalArgumentException("QR Code data is text or bytes");
        }
        return isNumeric(data) ? "numeric" : isAlphanumeric(data) ? "alphanumeric" : "byte";
    }

    private static boolean needsEci(String data) {
        return !isLatin1(data);
    }

    private static byte[] textBytes(String data) {
        if (data == null) {
            throw new IllegalArgumentException("QR Code data is text or bytes");
        }
        if (isLatin1(data)) {
            return data.getBytes(StandardCharsets.ISO_8859_1);
        }
        try {
            java.nio.ByteBuffer bytes = StandardCharsets.UTF_8.newEncoder()
                    .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                    .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
                    .encode(java.nio.CharBuffer.wrap(data));
            byte[] out = new byte[bytes.remaining()];
            bytes.get(out);
            return out;
        } catch (java.nio.charset.CharacterCodingException e) {
            throw new IllegalArgumentException("QR Code text has an unpaired surrogate");
        }
    }

    @Override
    public String getText() {
        return text;
    }

    /** The error correction level. */
    public Level getLevel() {
        return level;
    }

    /** The version, 1 to 40. */
    public int getVersion() {
        return version;
    }

    /** The number of modules on a side: 17 + 4 × version. */
    public int getSize() {
        return size;
    }

    /** The mask pattern applied, 0 to 7. */
    public int getMask() {
        return mask;
    }

    /** Whether the module in {@code row} (from the top) and {@code column} is dark. */
    public boolean isDark(int row, int column) {
        return modules[row][column];
    }

    @Override
    public int getColumns() {
        return size;
    }

    @Override
    public int getRows() {
        return size;
    }

    @Override
    List<int[]> runs() {
        List<int[]> runs = new ArrayList<>();
        for (int row = 0; row < size; row++) {
            int column = 0;
            while (column < size) {
                if (modules[row][column]) {
                    int start = column;
                    while (column < size && modules[row][column]) {
                        column++;
                    }
                    runs.add(new int[] {row, start, column - start});
                } else {
                    column++;
                }
            }
        }
        return runs;
    }

    /** All codewords of a version: its modules less the function patterns and the format and version information, in bytes. */
    static int totalCodewords(int version) {
        int size = 17 + 4 * version;
        int modules = size * size - 3 * 64 - 2 * (size - 16) - 31;
        int aligns = ALIGNMENT[version - 1].length;
        if (aligns > 0) {
            modules -= 25 * (aligns * aligns - 3) - 10 * (aligns - 2);
        }
        if (version >= 7) {
            modules -= 36;
        }
        return modules / 8;
    }

    static final class Bits {
        private final List<Boolean> bits = new ArrayList<>();

        void add(int value, int count) {
            for (int i = count - 1; i >= 0; i--) {
                bits.add(((value >> i) & 1) == 1);
            }
        }

        int size() {
            return bits.size();
        }

        boolean get(int i) {
            return bits.get(i);
        }
    }

    static Bits segment(byte[] raw, String mode, boolean eci, int version) {
        int group = version <= 9 ? 0 : version <= 26 ? 1 : 2;
        Bits bits = new Bits();
        if (eci) {
            bits.add(0b0111, 4);
            bits.add(26, 8); // UTF-8
        }
        switch (mode) {
            case "numeric" -> {
                bits.add(0b0001, 4);
                bits.add(raw.length, new int[] {10, 12, 14}[group]);
                for (int i = 0; i < raw.length; i += 3) {
                    int length = Math.min(3, raw.length - i);
                    int value = Integer.parseInt(new String(raw, i, length, StandardCharsets.US_ASCII));
                    bits.add(value, new int[] {4, 7, 10}[length - 1]);
                }
            }
            case "alphanumeric" -> {
                bits.add(0b0010, 4);
                bits.add(raw.length, new int[] {9, 11, 13}[group]);
                int i = 0;
                for (; i + 1 < raw.length; i += 2) {
                    bits.add(ALPHANUMERIC.indexOf(raw[i]) * 45 + ALPHANUMERIC.indexOf(raw[i + 1]), 11);
                }
                if (i < raw.length) {
                    bits.add(ALPHANUMERIC.indexOf(raw[i]), 6);
                }
            }
            default -> {
                bits.add(0b0100, 4);
                bits.add(raw.length, new int[] {8, 16, 16}[group]);
                for (byte b : raw) {
                    bits.add(b & 0xFF, 8);
                }
            }
        }
        return bits;
    }

    /** The data codewords, padded, split into blocks with their error correction, interleaved. */
    static int[] codewords(Bits bits, int capacity, Level level, int version) {
        List<Boolean> data = new ArrayList<>();
        for (int i = 0; i < bits.size(); i++) {
            data.add(bits.get(i));
        }
        int terminator = Math.min(4, capacity * 8 - data.size());
        for (int i = 0; i < terminator; i++) {
            data.add(false);
        }
        while (data.size() % 8 != 0) {
            data.add(false);
        }
        int[] words = new int[capacity];
        int count = data.size() / 8;
        for (int i = 0; i < count; i++) {
            int word = 0;
            for (int j = 0; j < 8; j++) {
                word = word << 1 | (data.get(i * 8 + j) ? 1 : 0);
            }
            words[i] = word;
        }
        int pad = 0xEC;
        for (int i = count; i < capacity; i++) {
            words[i] = pad;
            pad ^= 0xEC ^ 0x11;
        }
        int blocks = BLOCKS[level.ordinal()][version - 1];
        int ec = EC_PER_BLOCK[level.ordinal()][version - 1];
        int total = totalCodewords(version);
        int shortBlocks = blocks - total % blocks;
        int shortLength = total / blocks - ec;
        int[][] dataBlocks = new int[blocks][];
        int at = 0;
        for (int b = 0; b < blocks; b++) {
            int length = shortLength + (b < shortBlocks ? 0 : 1);
            dataBlocks[b] = java.util.Arrays.copyOfRange(words, at, at + length);
            at += length;
        }
        int[][] ecBlocks = new int[blocks][];
        for (int b = 0; b < blocks; b++) {
            ecBlocks[b] = reedSolomon(dataBlocks[b], ec);
        }
        int[] out = new int[total];
        int o = 0;
        for (int i = 0; i <= shortLength; i++) {
            for (int[] block : dataBlocks) {
                if (i < block.length) {
                    out[o++] = block[i];
                }
            }
        }
        for (int i = 0; i < ec; i++) {
            for (int[] block : ecBlocks) {
                out[o++] = block[i];
            }
        }
        return out;
    }

    /** The coefficients of (x - a^0)...(x - a^(degree-1)), highest first, without the leading 1. */
    private static int[] generator(int degree) {
        int[] g = {1};
        for (int i = 0; i < degree; i++) {
            int[] next = new int[g.length + 1];
            for (int j = 0; j < g.length; j++) {
                next[j] ^= g[j];
                if (g[j] != 0) {
                    next[j + 1] ^= EXP[LOG[g[j]] + i];
                }
            }
            g = next;
        }
        return java.util.Arrays.copyOfRange(g, 1, g.length);
    }

    private static int[] reedSolomon(int[] data, int degree) {
        int[] generator = generator(degree);
        int[] remainder = new int[degree];
        for (int b : data) {
            int factor = b ^ remainder[0];
            System.arraycopy(remainder, 1, remainder, 0, degree - 1);
            remainder[degree - 1] = 0;
            if (factor != 0) {
                int log = LOG[factor];
                for (int i = 0; i < degree; i++) {
                    if (generator[i] != 0) {
                        remainder[i] ^= EXP[log + LOG[generator[i]]];
                    }
                }
            }
        }
        return remainder;
    }

    /** {@code value} followed by the BCH remainder of {@code value} shifted by {@code bits}. */
    static int bch(int value, int generator, int bits) {
        int top = 31 - Integer.numberOfLeadingZeros(generator);
        int remainder = value << bits;
        while (32 - Integer.numberOfLeadingZeros(remainder) > top) {
            remainder ^= generator << (32 - Integer.numberOfLeadingZeros(remainder) - 1 - top);
        }
        return value << bits | remainder;
    }

    private static Object[] symbol(int[] codewords, Level level, int version) {
        int size = 17 + 4 * version;
        boolean[][] dark = new boolean[size][size];
        boolean[][] function = new boolean[size][size];
        int[][] corners = {{0, 0}, {0, size - 7}, {size - 7, 0}};
        for (int[] corner : corners) {
            for (int r = -1; r < 8; r++) {
                for (int c = -1; c < 8; c++) {
                    int row = corner[0] + r;
                    int column = corner[1] + c;
                    if (row >= 0 && row < size && column >= 0 && column < size) {
                        int ring = Math.max(Math.abs(r - 3), Math.abs(c - 3));
                        dark[row][column] = ring != 2 && ring != 4;
                        function[row][column] = true;
                    }
                }
            }
        }
        for (int i = 8; i < size - 8; i++) {
            dark[6][i] = dark[i][6] = i % 2 == 0;
            function[6][i] = function[i][6] = true;
        }
        int[] centers = ALIGNMENT[version - 1];
        if (centers.length > 0) {
            int first = centers[0];
            int last = centers[centers.length - 1];
            for (int row : centers) {
                for (int column : centers) {
                    if ((row == first && column == first) || (row == first && column == last)
                            || (row == last && column == first)) {
                        continue;
                    }
                    for (int r = -2; r <= 2; r++) {
                        for (int c = -2; c <= 2; c++) {
                            dark[row + r][column + c] = Math.max(Math.abs(r), Math.abs(c)) != 1;
                            function[row + r][column + c] = true;
                        }
                    }
                }
            }
        }
        for (int i = 0; i < 9; i++) {
            function[8][i] = function[i][8] = true;
        }
        for (int i = 0; i < 8; i++) {
            function[8][size - 1 - i] = function[size - 1 - i][8] = true;
        }
        dark[size - 8][8] = true;
        if (version >= 7) {
            int info = bch(version, 0x1F25, 12);
            for (int i = 0; i < 18; i++) {
                boolean bit = ((info >> i) & 1) == 1;
                int a = size - 11 + i % 3;
                int b = i / 3;
                dark[b][a] = dark[a][b] = bit; // left of the top-right finder, above the bottom-left one
                function[b][a] = function[a][b] = true;
            }
        }
        int index = 0;
        int bitCount = codewords.length * 8;
        for (int right = size - 1; right >= 1; right -= 2) {
            if (right == 6) {
                right = 5; // the vertical timing pattern
            }
            boolean upward = ((right + 1) & 2) == 0;
            for (int step = 0; step < size; step++) {
                int row = upward ? size - 1 - step : step;
                for (int column = right; column >= right - 1; column--) {
                    if (!function[row][column]) {
                        dark[row][column] = index < bitCount
                                && ((codewords[index >> 3] >> (7 - (index & 7))) & 1) == 1;
                        index++;
                    }
                }
            }
        }
        int bestPenalty = Integer.MAX_VALUE;
        int bestMask = 0;
        boolean[][] best = null;
        for (int m = 0; m < 8; m++) {
            boolean[][] modules = new boolean[size][];
            for (int row = 0; row < size; row++) {
                modules[row] = dark[row].clone();
                for (int column = 0; column < size; column++) {
                    if (!function[row][column] && masked(m, row, column)) {
                        modules[row][column] = !modules[row][column];
                    }
                }
            }
            format(modules, level, m);
            int penalty = penalty(modules);
            if (penalty < bestPenalty) {
                bestPenalty = penalty;
                bestMask = m;
                best = modules;
            }
        }
        return new Object[] {bestMask, best};
    }

    /** Whether the mask pattern inverts the module in row i, column j (ISO/IEC 18004, table 10). */
    private static boolean masked(int mask, int i, int j) {
        return switch (mask) {
            case 0 -> (i + j) % 2 == 0;
            case 1 -> i % 2 == 0;
            case 2 -> j % 3 == 0;
            case 3 -> (i + j) % 3 == 0;
            case 4 -> (i / 2 + j / 3) % 2 == 0;
            case 5 -> (i * j) % 2 + (i * j) % 3 == 0;
            case 6 -> ((i * j) % 2 + (i * j) % 3) % 2 == 0;
            default -> ((i + j) % 2 + (i * j) % 3) % 2 == 0;
        };
    }

    private static void format(boolean[][] modules, Level level, int mask) {
        int size = modules.length;
        int info = bch(level.bits << 3 | mask, 0x537, 10) ^ 0x5412;
        boolean[] bit = new boolean[15];
        for (int i = 0; i < 15; i++) {
            bit[i] = ((info >> i) & 1) == 1;
        }
        for (int i = 0; i < 6; i++) {
            modules[i][8] = bit[i];
        }
        modules[7][8] = bit[6];
        modules[8][8] = bit[7];
        modules[8][7] = bit[8];
        for (int i = 9; i < 15; i++) {
            modules[8][14 - i] = bit[i];
        }
        for (int i = 0; i < 8; i++) {
            modules[8][size - 1 - i] = bit[i];
        }
        for (int i = 8; i < 15; i++) {
            modules[size - 15 + i][8] = bit[i];
        }
    }

    /** The mask penalty (ISO/IEC 18004, 7.8.3): runs, blocks, finder-like patterns, balance. */
    private static int penalty(boolean[][] modules) {
        int size = modules.length;
        int penalty = 0;
        boolean[] line = new boolean[size];
        for (int pass = 0; pass < 2; pass++) {
            for (int k = 0; k < size; k++) {
                for (int i = 0; i < size; i++) {
                    line[i] = pass == 0 ? modules[k][i] : modules[i][k];
                }
                int run = 1;
                for (int i = 1; i <= size; i++) {
                    if (i < size && line[i] == line[i - 1]) {
                        run++;
                    } else {
                        if (run >= 5) {
                            penalty += 3 + run - 5;
                        }
                        run = 1;
                    }
                }
                for (int i = 0; i + 6 < size; i++) {
                    if (line[i] && !line[i + 1] && line[i + 2] && line[i + 3] && line[i + 4] && !line[i + 5]
                            && line[i + 6]) {
                        boolean before = true;
                        for (int j = Math.max(0, i - 4); j < i; j++) {
                            before &= !line[j];
                        }
                        boolean after = true;
                        for (int j = i + 7; j < Math.min(size, i + 11); j++) {
                            after &= !line[j];
                        }
                        if (before || after) {
                            penalty += 40;
                        }
                    }
                }
            }
        }
        int dark = 0;
        for (int r = 0; r < size; r++) {
            for (int c = 0; c < size; c++) {
                if (modules[r][c]) {
                    dark++;
                }
                if (r + 1 < size && c + 1 < size) {
                    boolean v = modules[r][c];
                    if (modules[r][c + 1] == v && modules[r + 1][c] == v && modules[r + 1][c + 1] == v) {
                        penalty += 3;
                    }
                }
            }
        }
        int total = size * size;
        penalty += 10 * (Math.abs(20 * dark - 10 * total) / total);
        return penalty;
    }
}
