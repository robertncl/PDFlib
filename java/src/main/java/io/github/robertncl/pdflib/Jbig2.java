package io.github.robertncl.pdflib;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Decoding of JBIG2 images (ITU-T T.88), for the JBIG2Decode filter (7.4.7).
 *
 * <p>All of the standard's regions: generic, refinement, text and halftone, with their symbol and pattern
 * dictionaries, coded arithmetically, with Huffman codes or as in Group 4 fax (MMR). Not supported: the
 * extended templates and colors of its later amendments.
 */
final class Jbig2 {

    /** The most work for one image, in pixels to decode or copy: room for A2 at 600 dots an inch. */
    private static final long MAX_WORK = 1 << 28;
    private static final int ITEM = 64; // what reading a few numbers counts as
    private static final int REFERENCE = 8; // what naming a symbol in a list counts as
    private static final int MAX_SYMBOLS = 1 << 20;
    private static final int MAX_SEGMENTS = 1 << 16;
    private static final int MAX_LINES = 1 << 12; // of a custom Huffman table; the standard ones have 23 at most
    private static final long UNKNOWN = 0xFFFFFFFFL;
    private static final int AND = 1;
    private static final int XOR = 2;
    private static final int XNOR = 3;
    private static final int REPLACE = 4;
    /** A number out of band. */
    private static final long OUTSIDE = Long.MIN_VALUE;

    private static PdfSyntaxException cutOff() {
        return new PdfSyntaxException("the JBIG2 data is cut off");
    }

    /** Pixels, a byte each: 1 is black. */
    private static final class Bitmap {
        final int width;
        int height;
        byte[] pixels;

        Bitmap(int width, int height, int value) {
            this.width = width;
            this.height = height;
            pixels = new byte[Math.multiplyExact(width, height)];
            if (value != 0) {
                Arrays.fill(pixels, (byte) value);
            }
        }

        int at(long x, long y) {
            return x >= 0 && x < width && y >= 0 && y < height ? pixels[(int) y * width + (int) x] : 0;
        }

        /** Combines another with this at (x, y) (T.88, 6.4.5 and 7.4.1.5). */
        void draw(Bitmap other, long x, long y, int operator) {
            int left = (int) Math.min(Math.max(x, 0), width);
            int right = (int) Math.max(Math.min(x + other.width, width), 0);
            if (left >= right) {
                return;
            }
            long last = Math.min(other.height, height - y);
            for (int i = (int) Math.min(Math.max(-y, 0), other.height); i < last; i++) {
                int from = i * other.width + (int) (left - x);
                int to = (int) (y + i) * width + left;
                int end = to + right - left;
                switch (operator) {
                    case AND -> {
                        while (to < end) {
                            pixels[to++] &= other.pixels[from++];
                        }
                    }
                    case XOR -> {
                        while (to < end) {
                            pixels[to++] ^= other.pixels[from++];
                        }
                    }
                    case XNOR -> {
                        while (to < end) {
                            pixels[to++] ^= (byte) (other.pixels[from++] ^ 1);
                        }
                    }
                    case REPLACE -> System.arraycopy(other.pixels, from, pixels, to, end - to);
                    default -> {
                        while (to < end) {
                            pixels[to++] |= other.pixels[from++];
                        }
                    }
                }
            }
        }

        Bitmap cut(int x, int columns) {
            Bitmap out = new Bitmap(columns, height, 0);
            for (int y = 0; y < height; y++) {
                System.arraycopy(pixels, y * width + x, out.pixels, y * columns, columns);
            }
            return out;
        }
    }

    private static Bitmap unpack(byte[] data, int start, int width, int height) {
        Bitmap out = new Bitmap(width, height, 0);
        int size = (width + 7) / 8;
        for (int y = 0; y < height; y++) {
            for (int x = 0; x < width; x++) {
                out.pixels[y * width + x] = (byte) (data[start + y * size + x / 8] >> 7 - x % 8 & 1);
            }
        }
        return out;
    }

    // -- Huffman codes (annex B)

    private static final class Bits {
        final byte[] data;
        long position; // in bits

        Bits(byte[] data, int position) {
            this.data = data;
            this.position = 8L * position;
        }

        long read(int count) {
            if (position + count > 8L * data.length) {
                throw cutOff();
            }
            long value = 0;
            for (int i = 0; i < count; i++, position++) {
                value = value << 1 | data[(int) (position >> 3)] >> 7 - (int) (position & 7) & 1;
            }
            return value;
        }

        /** Goes to the next whole byte, and says which it is. */
        int align() {
            position = position + 7 & ~7L;
            return (int) (position >> 3);
        }

        /** Skips so many bytes from the byte {@code start}, and says where they end, or the data does. */
        int skip(int start, long size) {
            if (size < 0) {
                throw cutOff();
            }
            position = 8 * (start + size);
            return (int) Math.min(start + size, data.length);
        }
    }

    /**
     * Lines of {first value, length of the code, bits after it}; of these, {@code low} is the number of the
     * line for all lower values, and {@code outside} of the one for "out of band".
     */
    private static final class Huffman {
        final List<long[]> lines;
        final int low;
        final int outside;
        final Map<Long, Integer> codes = new HashMap<>();

        Huffman(List<long[]> lines, int low, int outside) {
            this.lines = lines;
            this.low = low;
            this.outside = outside;
            List<Integer> order = new ArrayList<>(); // B.3
            for (int i = 0; i < lines.size(); i++) {
                if (lines.get(i)[1] != 0) {
                    order.add(i);
                }
            }
            order.sort(Comparator.comparingLong(i -> lines.get(i)[1]));
            long code = 0;
            long before = 0;
            for (int i : order) {
                long length = lines.get(i)[1];
                code <<= Math.min(length - before, 40);
                before = length;
                if (length > 32 || code >> length != 0) {
                    throw new PdfSyntaxException("the JBIG2 data has a bad Huffman table");
                }
                codes.put(length << 32 | code, i);
                code++;
            }
        }

        /** The next value, or OUTSIDE. */
        long read(Bits bits) {
            long code = 0;
            for (long length = 1; length < 33; length++) {
                code = code << 1 | bits.read(1);
                Integer i = codes.get(length << 32 | code);
                if (i != null) {
                    if (i == outside) {
                        return OUTSIDE;
                    }
                    long[] line = lines.get(i);
                    long offset = bits.read((int) line[2]);
                    return i == low ? line[0] - offset : line[0] + offset;
                }
            }
            throw new PdfSyntaxException("the JBIG2 data has a Huffman code that does not exist");
        }
    }

    // Tables B.1 to B.15: first value/length of the code/bits after it; the lines for lower and higher values
    // have 32 of these, and out of band is marked "o", lower "l".
    private static final String[] STANDARD = {
        "0/1/4 16/2/8 272/3/16 65808/3/32",
        "0/1/0 1/2/0 2/3/0 3/4/3 11/5/6 75/6/32 o0/6/0",
        "-256/8/8 0/1/0 1/2/0 2/3/0 3/4/3 11/5/6 l-257/8/32 75/7/32 o0/6/0",
        "1/1/0 2/2/0 3/3/0 4/4/3 12/5/6 76/5/32",
        "-255/7/8 1/1/0 2/2/0 3/3/0 4/4/3 12/5/6 l-256/7/32 76/6/32",
        "-2048/5/10 -1024/4/9 -512/4/8 -256/4/7 -128/5/6 -64/5/5 -32/4/5 0/2/7 128/3/7 256/3/8 512/4/9 "
            + "1024/4/10 l-2049/6/32 2048/6/32",
        "-1024/4/9 -512/3/8 -256/4/7 -128/5/6 -64/5/5 -32/4/5 0/4/5 32/5/5 64/5/6 128/4/7 256/3/8 "
            + "512/3/9 1024/3/10 l-1025/5/32 2048/5/32",
        "-15/8/3 -7/9/1 -5/8/1 -3/9/0 -2/7/0 -1/4/0 0/2/1 2/5/0 3/6/0 4/3/4 20/6/1 22/4/4 38/4/5 70/5/6 "
            + "134/5/7 262/6/7 390/7/8 646/6/10 l-16/9/32 1670/9/32 o0/2/0",
        "-31/8/4 -15/9/2 -11/8/2 -7/9/1 -5/7/1 -3/4/1 -1/3/1 1/3/1 3/5/1 5/6/1 7/3/5 39/6/2 43/4/5 "
            + "75/4/6 139/5/7 267/5/8 523/6/8 779/7/9 1291/6/11 l-32/9/32 3339/9/32 o0/2/0",
        "-21/7/4 -5/8/0 -4/7/0 -3/5/0 -2/2/2 2/5/0 3/6/0 4/7/0 5/8/0 6/2/6 70/5/5 102/6/5 134/6/6 "
            + "198/6/7 326/6/8 582/6/9 1094/6/10 2118/7/11 l-22/8/32 4166/8/32 o0/2/0",
        "1/1/0 2/2/1 4/4/0 5/4/1 7/5/1 9/5/2 13/6/2 17/7/2 21/7/3 29/7/4 45/7/5 77/7/6 141/7/32",
        "1/1/0 2/2/0 3/3/1 5/5/0 6/5/1 8/6/1 10/7/0 11/7/1 13/7/2 17/7/3 25/7/4 41/8/5 73/8/32",
        "1/1/0 2/3/0 3/4/0 4/5/0 5/4/1 7/3/3 15/6/1 17/6/2 21/6/3 29/6/4 45/6/5 77/7/6 141/7/32",
        "-2/3/0 -1/3/0 0/1/0 1/3/0 2/3/0",
        "-24/7/4 -8/6/2 -4/5/1 -2/4/0 -1/3/0 0/1/0 1/3/0 2/4/0 3/5/1 5/6/2 9/7/4 l-25/7/32 25/7/32"
    };

    private static Huffman standard(int number) {
        String[] words = STANDARD[number - 1].split(" ");
        List<long[]> lines = new ArrayList<>();
        int low = -1;
        int outside = -1;
        for (int i = 0; i < words.length; i++) {
            if (words[i].charAt(0) == 'l') {
                low = i;
            } else if (words[i].charAt(0) == 'o') {
                outside = i;
            }
            String[] parts = words[i].replaceAll("[lo]", "").split("/");
            lines.add(new long[] {Long.parseLong(parts[0]), Long.parseLong(parts[1]), Long.parseLong(parts[2])});
        }
        return new Huffman(lines, low, outside);
    }

    /** A code table segment (B.2). */
    private static Huffman customTable(byte[] data) {
        if (data.length < 9) {
            throw cutOff();
        }
        int flags = data[0];
        int lengthSize = (flags >> 1 & 7) + 1;
        int rangeSize = (flags >> 4 & 7) + 1;
        long low = int32(data, 1);
        long high = int32(data, 5);
        Bits bits = new Bits(data, 9);
        List<long[]> lines = new ArrayList<>();
        long current = low;
        while (current < high) {
            long length = bits.read(lengthSize);
            long extra = bits.read(rangeSize);
            if (extra > 32 || lines.size() == MAX_LINES) {
                throw new PdfSyntaxException("the JBIG2 data has a bad Huffman table");
            }
            lines.add(new long[] {current, length, extra});
            current += 1L << extra;
        }
        lines.add(new long[] {low - 1, bits.read(lengthSize), 32});
        lines.add(new long[] {high, bits.read(lengthSize), 32});
        boolean band = (flags & 1) != 0;
        if (band) {
            lines.add(new long[] {0, bits.read(lengthSize), 0});
        }
        return new Huffman(lines, lines.size() - (band ? 3 : 2), band ? lines.size() - 1 : -1);
    }

    // -- arithmetic coding of numbers (annex A)

    // How many bits follow each prefix, and what to add to them (table A.1).
    private static final int[][] PREFIXES = {{2, 0}, {4, 4}, {6, 20}, {8, 84}, {12, 340}, {32, 4436}};

    /** The contexts for numbers of each kind. */
    private static final class Numbers {
        final Map<String, byte[]> contexts = new HashMap<>();

        /** The next number of a kind, or OUTSIDE. */
        long read(Mq decoder, String kind) {
            byte[] own = contexts.computeIfAbsent(kind, k -> new byte[512]);
            int[] previous = {1};
            int negative = bit(decoder, own, previous);
            int i = 0;
            while (i < 5 && bit(decoder, own, previous) != 0) {
                i++;
            }
            long value = 0;
            for (int n = 0; n < PREFIXES[i][0]; n++) {
                value = value << 1 | bit(decoder, own, previous);
            }
            value += PREFIXES[i][1];
            return negative == 0 ? value : value != 0 ? -value : OUTSIDE;
        }

        private static int bit(Mq decoder, byte[] own, int[] previous) {
            int value = decoder.bit(own, previous[0]);
            int next = previous[0] << 1 | value;
            previous[0] = previous[0] < 256 ? next : next & 511 | 256;
            return value;
        }

        /** The number of a symbol, of {@code size} bits (A.3). */
        int symbol(Mq decoder, int size) {
            byte[] own = contexts.computeIfAbsent("symbol", k -> new byte[2 << size]);
            int previous = 1;
            for (int i = 0; i < size; i++) {
                previous = previous << 1 | decoder.bit(own, previous);
            }
            return previous - (1 << size);
        }
    }

    // -- regions

    // For each template (6.2.5.3): how many pixels of the row 2 above, how far right of the current one they go;
    // the same for the row above; how many before the current one; and the context of the bit that says a row
    // is like the one above. Then the bits of the adaptive pixels, and where those are by default.
    private static final int[][] TEMPLATES = {{5, 2, 7, 3, 4, 0x9B25}, {4, 2, 6, 3, 3, 0x0795}, {3, 1, 5, 2, 2, 0x00E5},
        {0, 0, 6, 2, 4, 0x0195}};
    private static final int[][] PLACES = {{4, 10, 11, 15}, {3}, {2}, {4}};
    private static final int[][][] USUAL = {{{3, -1}, {-3, -1}, {2, -2}, {-2, -2}}, {{3, -1}}, {{2, -1}}, {{2, -1}}};
    private static final int[] CONTEXTS = {1 << 16, 1 << 13, 1 << 10, 1 << 10};

    /** The parameters of a text region (table 9). */
    private static final class Text {
        boolean refine;
        boolean transposed;
        int initial;
        long width;
        long height;
        long instances;
        int stripBits;
        int corner = 1; // top left
        int operator;
        int offset;
        int template;
        int[][] adaptive = {};
        List<Bitmap> symbols = List.of();
        int codeSize;
        Huffman codes;
        Huffman[] tables; // first S, delta S, delta T, RDW, RDH, RDX, RDY, size
    }

    /** A symbol dictionary: the symbols it exports, and contexts for the next to go on with. */
    private record Symbols(List<Bitmap> symbols, byte[] generic, byte[] refinement) {
    }

    private record Segment(long number, int kind, long[] refers, byte[] data) {
    }

    /** Numbers coded either way; {@code table} is the one for Huffman codes. */
    private interface Source {
        long next(String kind, int table);
    }

    private static long certain(Source source, String kind, int table) {
        long value = source.next(kind, table);
        if (value == OUTSIDE) {
            throw new PdfSyntaxException("the JBIG2 data has a number out of band");
        }
        return value;
    }

    private static long orZero(long value) {
        return value == OUTSIDE ? 0 : value;
    }

    private static int int32(byte[] data, int at) {
        return data[at] << 24 | (data[at + 1] & 0xFF) << 16 | (data[at + 2] & 0xFF) << 8 | data[at + 3] & 0xFF;
    }

    private static long uint32(byte[] data, int at) {
        return int32(data, at) & 0xFFFFFFFFL;
    }

    private static int uint16(byte[] data, int at) {
        return (data[at] & 0xFF) << 8 | data[at + 1] & 0xFF;
    }

    private long work;
    private Bitmap page;
    private int background;
    private boolean growing; // the page's height is not known yet
    private final Map<Long, Object> results = new HashMap<>();
    private Map<Long, Object> shared = Map.of(); // those of the JBIG2Globals stream

    private final int maxSize; // of the page, in bytes

    private Jbig2(int maxSize) {
        this.maxSize = maxSize;
    }

    /** Counts work, so that a small file cannot ask for hours of it. */
    private void spend(long amount) {
        work += amount;
        if (work > MAX_WORK) {
            throw new PdfSyntaxException("the JBIG2 image is too large");
        }
    }

    /** Counts a new bitmap. */
    private void allow(long width, long height) {
        if (width > MAX_WORK || height > MAX_WORK) {
            throw new PdfSyntaxException("the JBIG2 image is too large");
        }
        spend((width + 32) * (height + 1));
    }

    private <T> List<T> referred(Segment segment, Class<T> kind) {
        List<T> out = new ArrayList<>();
        for (long number : segment.refers) {
            Object result = results.getOrDefault(number, shared.get(number));
            if (kind.isInstance(result)) {
                out.add(kind.cast(result));
            }
        }
        return out;
    }

    /** The symbols of some dictionaries, or of one many times. */
    private List<Bitmap> listed(List<Symbols> dictionaries) {
        long count = 0;
        for (Symbols d : dictionaries) {
            count += d.symbols.size();
        }
        if (count > MAX_SYMBOLS) {
            throw new PdfSyntaxException("the JBIG2 image has too many symbols");
        }
        spend(count * REFERENCE);
        List<Bitmap> out = new ArrayList<>();
        for (Symbols d : dictionaries) {
            out.addAll(d.symbols);
        }
        return out;
    }

    // -- generic regions (6.2)

    private Bitmap generic(Mq decoder, byte[] contexts, long wide, long high, int template, boolean typical,
            int[][] adaptive, Bitmap skip) {
        allow(wide, high);
        int width = (int) wide;
        int height = (int) high;
        int[] t = TEMPLATES[template];
        int ahead2 = t[1];
        int ahead1 = t[3];
        int shift1 = t[4];
        int shift2 = t[4] + t[2];
        int mask2 = (1 << t[0]) - 1;
        int mask1 = (1 << t[2]) - 1;
        int mask0 = (1 << t[4]) - 1;
        int keep = -1;
        List<int[]> moved = new ArrayList<>();
        for (int i = 0; i < adaptive.length; i++) {
            if (!Arrays.equals(adaptive[i], USUAL[template][i])) {
                moved.add(new int[] {1 << PLACES[template][i], adaptive[i][0], adaptive[i][1]});
                keep &= ~(1 << PLACES[template][i]);
            }
        }
        Bitmap out = new Bitmap(width, height, 0);
        byte[] pixels = out.pixels;
        int same = 0;
        for (int y = 0; y < height; y++) {
            int row = y * width;
            if (typical) {
                same ^= decoder.bit(contexts, t[5]);
                if (same != 0) {
                    if (y > 0) {
                        System.arraycopy(pixels, row - width, pixels, row, width);
                    }
                    continue;
                }
            }
            int line0 = 0;
            int line1 = 0;
            int line2 = 0;
            for (int i = 0; i <= ahead1; i++) {
                line1 = line1 << 1 | out.at(i, y - 1);
            }
            for (int i = 0; i <= ahead2; i++) {
                line2 = line2 << 1 | out.at(i, y - 2);
            }
            line2 &= mask2;
            for (int x = 0; x < width; x++) {
                int symbol = 0;
                if (skip == null || skip.pixels[row + x] == 0) {
                    int i = line2 << shift2 | line1 << shift1 | line0;
                    if (keep != -1) {
                        i &= keep;
                        for (int[] m : moved) {
                            if (out.at(x + m[1], y + m[2]) != 0) {
                                i |= m[0];
                            }
                        }
                    }
                    symbol = decoder.bit(contexts, i);
                    pixels[row + x] = (byte) symbol;
                }
                line0 = (line0 << 1 | symbol) & mask0;
                int next = x + ahead1 + 1;
                line1 = (line1 << 1 | (y > 0 && next < width ? pixels[row - width + next] : 0)) & mask1;
                next = x + ahead2 + 1;
                line2 = (line2 << 1 | (y > 1 && next < width ? pixels[row - 2 * width + next] : 0)) & mask2;
            }
        }
        return out;
    }

    /** An MMR-coded bitmap from the bytes {@code start} to {@code end}; {@code read} gets where it ends. */
    private Bitmap mmr(byte[] data, int start, int end, long wide, long high, int[] read) {
        allow(wide, high);
        read[0] = start;
        if (wide == 0) {
            return new Bitmap(0, (int) high, 0);
        }
        int[] used = new int[1];
        byte[] packed = Ccitt.decodeMmr(Arrays.copyOfRange(data, start, end), (int) wide, (int) high, used);
        read[0] = start + used[0];
        return unpack(packed, 0, (int) wide, (int) high);
    }

    // -- refinement (6.3)

    private Bitmap refine(Mq decoder, byte[] contexts, long wide, long high, int template, Bitmap reference, long dx,
            long dy, boolean typical, int[][] adaptive) {
        allow(wide, high);
        spend(3 * wide * high); // slower than others
        int width = (int) wide;
        int height = (int) high;
        Bitmap out = new Bitmap(width, height, 0);
        int same = 0;
        int[] r = new int[9];
        for (int y = 0; y < height; y++) {
            if (typical) {
                same ^= decoder.bit(contexts, template == 0 ? 0x100 : 0x80);
            }
            long ry = y - dy;
            for (int x = 0; x < width; x++) {
                long rx = x - dx;
                int sum = 0;
                for (int j = 0, k = 0; j < 3; j++) {
                    for (int i = 0; i < 3; i++, k++) {
                        r[k] = reference.at(rx + i - 1, ry + j - 1);
                        sum += r[k];
                    }
                }
                int value;
                if (same != 0 && (sum == 0 || sum == 9)) {
                    value = r[4];
                } else {
                    int i = out.at(x - 1, y) | out.at(x + 1, y - 1) << 1 | out.at(x, y - 1) << 2;
                    if (template != 0) {
                        i |= out.at(x - 1, y - 1) << 3 | r[8] << 4 | r[7] << 5 | r[5] << 6 | r[4] << 7 | r[3] << 8
                                | r[1] << 9;
                    } else {
                        i |= out.at(x + adaptive[0][0], y + adaptive[0][1]) << 3 | r[8] << 4 | r[7] << 5 | r[6] << 6
                                | r[5] << 7 | r[4] << 8 | r[3] << 9 | r[2] << 10 | r[1] << 11
                                | reference.at(rx + adaptive[1][0], ry + adaptive[1][1]) << 12;
                    }
                    value = decoder.bit(contexts, i);
                }
                out.pixels[y * width + x] = (byte) value;
            }
        }
        return out;
    }

    // -- text regions (6.4)

    private Bitmap text(Text p, Mq decoder, Numbers numbers, byte[] contexts, Bits bits) {
        allow(p.width, p.height);
        Bitmap region = new Bitmap((int) p.width, (int) p.height, p.initial);
        Source source = (kind, table) -> bits != null ? p.tables[table].read(bits) : numbers.read(decoder, kind);
        int strips = 1 << p.stripBits;
        long strip = -certain(source, "IADT", 2) * strips;
        long first = 0;
        long done = 0;
        while (done < p.instances) {
            spend(ITEM);
            strip += certain(source, "IADT", 2) * strips;
            first += certain(source, "IAFS", 0);
            long current = first;
            while (true) {
                long t = strip;
                if (strips > 1) {
                    t += bits != null ? bits.read(p.stripBits) : certain(source, "IAIT", 0);
                }
                long number = bits == null ? numbers.symbol(decoder, p.codeSize)
                        : p.codes != null ? p.codes.read(bits) : bits.read(p.codeSize);
                if (number >= p.symbols.size()) {
                    throw new PdfSyntaxException("the JBIG2 data has a symbol that does not exist");
                }
                Bitmap symbol = p.symbols.get((int) number);
                if (p.refine && (bits != null ? bits.read(1) : certain(source, "IARI", 0)) != 0) {
                    symbol = refined(p, symbol, decoder, contexts, bits, source);
                }
                spend((long) symbol.width * symbol.height + ITEM);
                // the corners: 0 bottom left, 1 top left, 2 bottom right, 3 top right
                boolean right = p.corner >= 2;
                boolean bottom = p.corner == 0 || p.corner == 2;
                int size = (p.transposed ? symbol.height : symbol.width) - 1;
                boolean before = p.transposed ? bottom : right;
                if (before) {
                    current += size;
                }
                long x = p.transposed ? t : current;
                long y = p.transposed ? current : t;
                region.draw(symbol, right ? x - symbol.width + 1 : x, bottom ? y - symbol.height + 1 : y, p.operator);
                if (!before) {
                    current += size;
                }
                if (++done > p.instances) {
                    throw new PdfSyntaxException("the JBIG2 data has too many symbols in a text region");
                }
                long step = source.next("IADS", 1);
                if (step == OUTSIDE) {
                    break;
                }
                current += step + p.offset;
            }
        }
        return region;
    }

    /** A symbol refined before it is drawn (6.4.11). */
    private Bitmap refined(Text p, Bitmap symbol, Mq decoder, byte[] contexts, Bits bits, Source source) {
        long wider = certain(source, "IARDW", 3);
        long higher = certain(source, "IARDH", 4);
        long dx = certain(source, "IARDX", 5);
        long dy = certain(source, "IARDY", 6);
        long width = symbol.width + wider;
        long height = symbol.height + higher;
        if (width < 0 || height < 0) {
            throw new PdfSyntaxException("the JBIG2 data has a symbol of negative size");
        }
        if (bits != null) {
            long size = certain(source, "", 7);
            int start = bits.align();
            decoder = new Mq(bits.data, start, bits.skip(start, size));
        }
        return refine(decoder, contexts, width, height, p.template, symbol, (wider >> 1) + dx, (higher >> 1) + dy, false,
                p.adaptive);
    }

    // -- symbol dictionaries (6.5 and 7.4.2)

    private Symbols symbols(Segment segment) {
        byte[] data = segment.data;
        if (data.length < 2) {
            throw cutOff();
        }
        int flags = uint16(data, 0);
        boolean huffman = (flags & 1) != 0;
        boolean aggregate = (flags & 2) != 0;
        int template = flags >> 10 & 3;
        int refinementTemplate = flags >> 12 & 1;
        int at = 2;
        int[][] adaptive = {};
        int[][] refinementAdaptive = {};
        if (!huffman) {
            adaptive = adaptive(data, at, template == 0 ? 4 : 1);
            at += 2 * adaptive.length;
        }
        if (aggregate && refinementTemplate == 0) {
            refinementAdaptive = adaptive(data, at, 2);
            at += 4;
        }
        if (data.length < at + 8) {
            throw cutOff();
        }
        long exported = uint32(data, at);
        long count = uint32(data, at + 4);
        at += 8;
        List<Symbols> dictionaries = referred(segment, Symbols.class);
        List<Huffman> custom = referred(segment, Huffman.class);
        List<Bitmap> symbols = listed(dictionaries);
        int known = symbols.size();
        if (count > MAX_SYMBOLS) {
            throw new PdfSyntaxException("the JBIG2 image has too many symbols");
        }
        int codeSize = bitLength(known + (int) count - 1);
        byte[] generic = new byte[CONTEXTS[template]];
        byte[] refinement = new byte[1 << 13];
        if ((flags & 0x100) != 0 && !dictionaries.isEmpty()) {
            Symbols last = dictionaries.get(dictionaries.size() - 1);
            generic = Arrays.copyOf(last.generic, Math.max(CONTEXTS[template], last.generic.length));
            refinement = last.refinement.clone();
        }
        Numbers numbers = new Numbers();
        Bits bits = huffman ? new Bits(data, at) : null;
        Mq decoder = huffman ? null : new Mq(data, at, data.length);
        Huffman[] tables = new Huffman[4];
        Text text = new Text(); // table 17
        if (huffman) {
            codeSize = Math.max(codeSize, 1);
            tables[0] = choose(flags >> 2 & 3, custom, 4, 5);
            tables[1] = choose(flags >> 4 & 3, custom, 2, 3);
            tables[2] = choose(flags >> 6 & 1, custom, 1);
            tables[3] = choose(flags >> 7 & 1, custom, 1);
            text.tables = new Huffman[] {standard(6), standard(8), standard(11), standard(15), standard(15), standard(15),
                standard(15), standard(1)};
        }
        Source source = (kind, table) -> bits != null ? tables[table].read(bits) : numbers.read(decoder, kind);
        text.refine = true;
        text.codeSize = codeSize;
        text.symbols = symbols;
        text.template = refinementTemplate;
        text.adaptive = refinementAdaptive;
        Huffman offsets = standard(15);
        Huffman sizes = standard(1);
        long height = 0;
        while (symbols.size() < known + count) {
            spend(ITEM);
            height += orZero(source.next("IADH", 0));
            long width = 0;
            long total = 0;
            List<Integer> widths = new ArrayList<>();
            while (true) {
                long step = source.next("IADW", 1);
                if (step == OUTSIDE) {
                    break;
                }
                if (symbols.size() + widths.size() >= known + count) {
                    throw new PdfSyntaxException("the JBIG2 image has more symbols than it says");
                }
                width += step;
                if (width < 0 || height < 0) {
                    throw new PdfSyntaxException("the JBIG2 data has a symbol of negative size");
                }
                if (huffman && !aggregate) {
                    spend(ITEM);
                    if (width > MAX_WORK) {
                        throw new PdfSyntaxException("the JBIG2 image is too large");
                    }
                    widths.add((int) width);
                    total += width;
                } else if (!aggregate) {
                    symbols.add(generic(decoder, generic, width, height, template, false, adaptive, null));
                } else {
                    long instances = orZero(source.next("IAAI", 3));
                    if (instances != 1) {
                        text.width = width;
                        text.height = height;
                        text.instances = instances;
                        symbols.add(text(text, decoder, numbers, refinement, bits));
                        continue;
                    }
                    Mq inner = decoder;
                    long which;
                    long dx;
                    long dy;
                    if (bits != null) {
                        which = bits.read(codeSize);
                        dx = orZero(offsets.read(bits));
                        dy = orZero(offsets.read(bits));
                        long size = orZero(sizes.read(bits));
                        int start = bits.align();
                        inner = new Mq(data, start, bits.skip(start, size));
                    } else {
                        which = numbers.symbol(decoder, codeSize);
                        dx = orZero(numbers.read(decoder, "IARDX"));
                        dy = orZero(numbers.read(decoder, "IARDY"));
                    }
                    if (which >= symbols.size()) {
                        throw new PdfSyntaxException("the JBIG2 data has a symbol that does not exist");
                    }
                    symbols.add(refine(inner, refinement, width, height, refinementTemplate, symbols.get((int) which), dx,
                            dy, false, refinementAdaptive));
                }
            }
            if (!widths.isEmpty()) { // the symbols of a height, side by side (6.5.9)
                long size = orZero(tables[2].read(bits));
                int start = bits.align();
                Bitmap together;
                if (size == 0) {
                    allow(total, height);
                    size = (total + 7) / 8 * height;
                    if (start + size > data.length) {
                        throw cutOff();
                    }
                    together = unpack(data, start, (int) total, (int) height);
                    bits.skip(start, size);
                } else {
                    together = mmr(data, start, bits.skip(start, size), total, height, new int[1]);
                }
                int x = 0;
                for (int w : widths) {
                    symbols.add(together.cut(x, w));
                    x += w;
                }
            }
        }

        List<Bitmap> out = new ArrayList<>(); // those exported: runs of no and yes (6.5.10)
        boolean export = false;
        for (int i = 0; i < symbols.size(); export = !export) {
            spend(ITEM);
            long run = bits != null ? sizes.read(bits) : numbers.read(decoder, "IAEX");
            if (run < 0 || i + run > symbols.size() || run == 0 && i > 0) {
                throw new PdfSyntaxException("the JBIG2 data exports symbols that do not exist");
            }
            if (export) {
                out.addAll(symbols.subList(i, i + (int) run));
            }
            i += (int) run;
        }
        if (out.size() != exported) {
            throw new PdfSyntaxException("the JBIG2 data does not export the symbols it says");
        }
        return new Symbols(out, generic, refinement);
    }

    private static int bitLength(int value) {
        return value <= 0 ? 0 : 32 - Integer.numberOfLeadingZeros(value);
    }

    // -- the other segments (7.4)

    private Bitmap textRegion(Segment segment, long width, long height) {
        byte[] data = segment.data;
        if (data.length < 19) {
            throw cutOff();
        }
        int flags = uint16(data, 17);
        int at = 19;
        Text p = new Text();
        p.width = width;
        p.height = height;
        boolean huffman = (flags & 1) != 0;
        p.refine = (flags & 2) != 0;
        p.stripBits = flags >> 2 & 3;
        p.corner = flags >> 4 & 3;
        p.transposed = (flags & 0x40) != 0;
        p.operator = flags >> 7 & 3;
        p.initial = flags >> 9 & 1;
        p.offset = (flags >> 10 & 31 ^ 16) - 16;
        p.template = flags >> 15;
        int choices = 0;
        if (huffman) {
            if (data.length < at + 2) {
                throw cutOff();
            }
            choices = uint16(data, at);
            at += 2;
        }
        if (p.refine && p.template == 0) {
            p.adaptive = adaptive(data, at, 2);
            at += 4;
        }
        if (data.length < at + 4) {
            throw cutOff();
        }
        p.instances = uint32(data, at);
        at += 4;
        p.symbols = listed(referred(segment, Symbols.class));
        p.codeSize = bitLength(p.symbols.size() - 1);
        byte[] contexts = new byte[1 << 13];
        if (!huffman) {
            return text(p, new Mq(data, at, data.length), new Numbers(), contexts, null);
        }
        List<Huffman> custom = referred(segment, Huffman.class);
        p.tables = new Huffman[] {choose(choices & 3, custom, 6, 7), choose(choices >> 2 & 3, custom, 8, 9, 10),
            choose(choices >> 4 & 3, custom, 11, 12, 13), choose(choices >> 6 & 3, custom, 14, 15),
            choose(choices >> 8 & 3, custom, 14, 15), choose(choices >> 10 & 3, custom, 14, 15),
            choose(choices >> 12 & 3, custom, 14, 15), choose(choices >> 14 & 1, custom, 1)};
        Bits bits = new Bits(data, at);
        p.codes = symbolCodes(bits, p.symbols.size());
        return text(p, null, new Numbers(), contexts, bits);
    }

    private Bitmap genericRegion(Segment segment, long width, long height) {
        byte[] data = segment.data;
        int flags = data.length > 17 ? data[17] : 0;
        if ((flags & 1) != 0) {
            return mmr(data, 18, data.length, width, height, new int[1]);
        }
        if ((flags & 0x10) != 0) {
            throw new PdfUnsupportedException("JBIG2 images with extended templates are not supported");
        }
        int template = flags >> 1 & 3;
        int[][] adaptive = adaptive(data, 18, template == 0 ? 4 : 1);
        return generic(new Mq(data, 18 + 2 * adaptive.length, data.length), new byte[CONTEXTS[template]], width, height,
                template, (flags & 8) != 0, adaptive, null);
    }

    private Bitmap refinementRegion(Segment segment, long width, long height, int x, int y) {
        byte[] data = segment.data;
        int flags = data.length > 17 ? data[17] : 0;
        int at = 18;
        int[][] adaptive = {};
        if ((flags & 1) == 0) {
            adaptive = adaptive(data, at, 2);
            at += 4;
        }
        List<Bitmap> found = referred(segment, Bitmap.class);
        Bitmap reference;
        if (!found.isEmpty()) {
            reference = found.get(0);
        } else { // what the page has there
            if (page == null) {
                throw new PdfSyntaxException("the JBIG2 image has no page");
            }
            allow(width, height);
            reference = new Bitmap((int) width, (int) height, 0);
            reference.draw(page, -(long) x, -(long) y, REPLACE);
        }
        return refine(new Mq(data, at, data.length), new byte[1 << 13], width, height, flags & 1, reference, 0, 0,
                (flags & 2) != 0, adaptive);
    }

    /** A pattern dictionary (6.7 and 7.4.4). */
    private Bitmap[] patterns(Segment segment) {
        byte[] data = segment.data;
        if (data.length < 7) {
            throw cutOff();
        }
        int flags = data[0];
        int width = data[1] & 0xFF;
        int height = data[2] & 0xFF;
        long count = uint32(data, 3) + 1;
        if (count > MAX_SYMBOLS || width == 0 || height == 0) {
            throw new PdfSyntaxException("the JBIG2 data has a bad pattern dictionary");
        }
        Bitmap together;
        if ((flags & 1) != 0) {
            together = mmr(data, 7, data.length, width * count, height, new int[1]);
        } else {
            int template = flags >> 1 & 3;
            int[][] adaptive = {{-width, 0}, {-3, -1}, {2, -2}, {-2, -2}};
            together = generic(new Mq(data, 7, data.length), new byte[CONTEXTS[template]], width * count, height, template,
                    false, Arrays.copyOf(adaptive, template == 0 ? 4 : 1), null);
        }
        Bitmap[] out = new Bitmap[(int) count];
        for (int i = 0; i < out.length; i++) {
            out[i] = together.cut(i * width, width);
        }
        return out;
    }

    /** A halftone region (6.6 and 7.4.5). */
    private Bitmap halftone(Segment segment, long width, long height) {
        byte[] data = segment.data;
        if (data.length < 38) {
            throw cutOff();
        }
        int flags = data[17];
        long across = uint32(data, 18);
        long down = uint32(data, 22);
        long left = int32(data, 26);
        long top = int32(data, 30);
        long stepX = uint16(data, 34);
        long stepY = uint16(data, 36);
        List<Bitmap[]> found = referred(segment, Bitmap[].class);
        if (found.isEmpty()) {
            throw new PdfSyntaxException("the JBIG2 data has a halftone without patterns");
        }
        Bitmap[] patterns = found.get(0);
        allow(width, height);
        Bitmap region = new Bitmap((int) width, (int) height, flags >> 7 & 1);
        allow(across, down);
        int columns = (int) across;
        int rows = (int) down;
        int high = patterns[0].height;
        int wide = patterns[0].width;
        spend(across * down * ((long) wide * high + ITEM));
        Bitmap skip = null;
        if ((flags & 8) != 0) {
            skip = new Bitmap(columns, rows, 0);
            for (int m = 0; m < rows; m++) {
                for (int n = 0; n < columns; n++) {
                    long x = left + m * stepY + n * stepX >> 8;
                    long y = top + m * stepX - n * stepY >> 8;
                    skip.pixels[m * columns + n] = (byte) (x + wide <= 0 || x >= width || y + high <= 0 || y >= height
                            ? 1 : 0);
                }
            }
        }
        // the patterns' numbers, a bitmap for each bit, in Gray code (annex C)
        int template = flags >> 1 & 3;
        int[][] adaptive = {{template <= 1 ? 3 : 2, -1}, {-3, -1}, {2, -2}, {-2, -2}};
        adaptive = Arrays.copyOf(adaptive, template == 0 ? 4 : 1);
        byte[] contexts = new byte[CONTEXTS[template]];
        int[] rest = {38};
        Mq decoder = new Mq(data, 38, data.length);
        int[] values = new int[Math.multiplyExact(columns, rows)];
        Bitmap previous = null;
        for (int bit = bitLength(patterns.length - 1); bit > 0; bit--) {
            Bitmap plane = (flags & 1) != 0 ? mmr(data, rest[0], data.length, across, down, rest)
                    : generic(decoder, contexts, across, down, template, false, adaptive, skip);
            if (previous != null) {
                plane.draw(previous, 0, 0, XOR);
            }
            previous = plane;
            for (int i = 0; i < values.length; i++) {
                values[i] = values[i] << 1 | plane.pixels[i];
            }
        }
        for (int m = 0; m < rows; m++) {
            for (int n = 0; n < columns; n++) {
                region.draw(patterns[Math.min(values[m * columns + n], patterns.length - 1)],
                        left + m * stepY + n * stepX >> 8, top + m * stepX - n * stepY >> 8, flags >> 4 & 7);
            }
        }
        return region;
    }

    // -- the page

    private void run(List<Segment> segments) {
        for (Segment segment : segments) {
            byte[] data = segment.data;
            switch (segment.kind) {
                case 0 -> results.put(segment.number, symbols(segment));
                case 16 -> results.put(segment.number, patterns(segment));
                case 53 -> {
                    Huffman table = customTable(data);
                    results.put(segment.number, table);
                    spend(4L * ITEM * table.lines.size());
                }
                case 48 -> {
                    if (page != null) {
                        throw new PdfSyntaxException("the JBIG2 image has two pages");
                    }
                    if (data.length < 19) {
                        throw cutOff();
                    }
                    long width = uint32(data, 0);
                    long height = uint32(data, 4);
                    background = data[16] >> 2 & 1;
                    growing = height == UNKNOWN;
                    height = growing ? 0 : height;
                    allowPage(width, height);
                    allow(width, height);
                    page = new Bitmap((int) width, (int) height, background);
                }
                case 50 -> {
                    if (growing && data.length >= 4) {
                        grow(uint32(data, 0) + 1);
                    }
                }
                case 4, 6, 7, 20, 22, 23, 36, 38, 39, 40, 42, 43 -> region(segment);
                default -> {
                    // nothing to draw
                }
            }
        }
    }

    private void allowPage(long width, long height) {
        if (height > 0 && (width + 7) / 8 > maxSize / height) {
            throw new PdfSyntaxException("the decoded data is larger than " + maxSize + " bytes");
        }
    }

    private void grow(long height) {
        if (height > page.height) {
            allowPage(page.width, height);
            allow(page.width, height - page.height);
            int before = page.pixels.length;
            page.pixels = Arrays.copyOf(page.pixels, Math.multiplyExact(page.width, (int) height));
            Arrays.fill(page.pixels, before, page.pixels.length, (byte) background);
            page.height = (int) height;
        }
    }

    private void region(Segment segment) {
        byte[] data = segment.data;
        int kind = segment.kind;
        if (data.length < 17) {
            throw cutOff();
        }
        long width = uint32(data, 0);
        long height = uint32(data, 4);
        int x = int32(data, 8);
        int y = int32(data, 12);
        int operator = data[16] & 7;
        if (operator > REPLACE) {
            throw new PdfSyntaxException("the JBIG2 data has an unknown operator");
        }
        Bitmap region = kind < 16 ? textRegion(segment, width, height)
                : kind < 32 ? halftone(segment, width, height)
                : kind < 40 ? genericRegion(segment, width, height) : refinementRegion(segment, width, height, x, y);
        if ((kind & 3) == 0) { // an intermediate region, for another segment to refine
            results.put(segment.number, region);
            return;
        }
        if (page == null) {
            throw new PdfSyntaxException("the JBIG2 image has no page");
        }
        if (growing) {
            grow(y + height);
        }
        page.draw(region, x, y, operator);
    }

    /** The places of adaptive pixels. They come before the current pixel. */
    private static int[][] adaptive(byte[] data, int at, int count) {
        if (data.length < at + 2 * count) {
            throw cutOff();
        }
        int[][] out = new int[count][];
        for (int i = 0; i < count; i++) {
            out[i] = new int[] {data[at + 2 * i], data[at + 2 * i + 1]};
        }
        return out;
    }

    /** The standard table chosen, or the next custom one. */
    private static Huffman choose(int choice, List<Huffman> custom, int... usual) {
        if (choice < usual.length) {
            return standard(usual[choice]);
        }
        if (custom.isEmpty()) {
            throw new PdfSyntaxException("a JBIG2 Huffman table is missing");
        }
        return custom.remove(0);
    }

    /** The codes for symbols, whose lengths are themselves coded (7.4.3.1.7). */
    private static Huffman symbolCodes(Bits bits, int count) {
        List<long[]> lines = new ArrayList<>();
        for (int i = 0; i < 35; i++) {
            lines.add(new long[] {i, bits.read(4), 0});
        }
        Huffman lengths = new Huffman(lines, -1, -1);
        List<long[]> out = new ArrayList<>();
        while (out.size() < count) {
            long value = lengths.read(bits);
            if (value < 32) {
                out.add(new long[] {out.size(), value, 0});
                continue;
            }
            if (value == 32 && out.isEmpty()) {
                throw new PdfSyntaxException("the JBIG2 data repeats a code length before the first");
            }
            long length = value == 32 ? out.get(out.size() - 1)[1] : 0;
            for (long n = value == 32 ? bits.read(2) + 3 : value == 33 ? bits.read(3) + 3 : bits.read(7) + 11; n > 0; n--) {
                out.add(new long[] {out.size(), length, 0});
            }
        }
        if (out.size() > count) {
            throw new PdfSyntaxException("the JBIG2 data has too many code lengths");
        }
        bits.align();
        return new Huffman(out, -1, -1);
    }

    /** The segments (7.2), each header followed by its data. */
    private static List<Segment> segments(byte[] data) {
        List<Segment> out = new ArrayList<>();
        int at = 0;
        while (at + 11 <= data.length) {
            long number = uint32(data, at);
            int kind = data[at + 4] & 63;
            boolean large = (data[at + 4] & 0x40) != 0;
            long count = data[at + 5] >> 5 & 7;
            long next = at + 6;
            if (count == 7) {
                count = uint32(data, at + 5) & 0x1FFFFFFF;
                next += 3 + (count + 8) / 8;
            }
            int size = number <= 256 ? 1 : number <= 65536 ? 2 : 4;
            long end = next + count * size;
            if (end + (large ? 8 : 5) > data.length) {
                throw cutOff();
            }
            if (out.size() == MAX_SEGMENTS) {
                throw new PdfSyntaxException("the JBIG2 data has too many segments");
            }
            long[] refers = new long[(int) count];
            at = (int) next;
            for (int i = 0; i < refers.length; i++) {
                for (int k = 0; k < size; k++) {
                    refers[i] = refers[i] << 8 | data[at++] & 0xFF;
                }
            }
            at += large ? 4 : 1;
            long length = uint32(data, at);
            at += 4;
            if (length == UNKNOWN && (kind == 38 || kind == 39)) {
                // a generic region that says at its end how high it is (7.2.7)
                boolean mmr = data.length > at + 17 && (data[at + 17] & 1) != 0;
                int found = at + 18;
                while (found + 1 < data.length && !(data[found] == (byte) (mmr ? 0 : 0xFF)
                        && data[found + 1] == (byte) (mmr ? 0 : 0xAC))) {
                    found++;
                }
                if (found + 6 > data.length) {
                    throw cutOff();
                }
                byte[] own = Arrays.copyOfRange(data, at, found + 2);
                System.arraycopy(data, found + 2, own, 4, 4);
                out.add(new Segment(number, kind, refers, own));
                at = found + 6;
                continue;
            }
            int stop = (int) Math.min(at + length, data.length); // of the last maybe a part
            out.add(new Segment(number, kind, refers, Arrays.copyOfRange(data, at, stop)));
            at = stop;
        }
        return out;
    }

    /** The width and height of the page. */
    static long[] size(byte[] data) {
        long width = -1;
        long height = -1;
        long last = 0;
        for (Segment segment : segments(data)) {
            if (segment.kind == 48 && width < 0) {
                if (segment.data.length < 19) {
                    throw cutOff();
                }
                width = uint32(segment.data, 0);
                height = uint32(segment.data, 4);
            } else if (segment.kind == 50 && segment.data.length >= 4) {
                last = Math.max(last, uint32(segment.data, 0) + 1);
            }
        }
        if (width < 0) {
            throw new PdfSyntaxException("the JBIG2 image has no page");
        }
        return new long[] {width, height == UNKNOWN ? last : height}; // the ends of its stripes tell
    }

    /** What the segments of a JBIG2Globals stream define, for all the images that use them. */
    static final class Shared {
        private final Map<Long, Object> results;
        final long work;
        private final byte[] data; // the stream itself if it has a page, which each image then goes on with

        Shared(byte[] data, int maxSize) {
            Jbig2 decoder = new Jbig2(maxSize);
            decoder.run(segments(data));
            results = decoder.results;
            work = decoder.work;
            this.data = decoder.page != null ? data : null;
        }
    }

    /** The page, one bit a pixel, rows padded to bytes; black is 0, as in PDF. */
    static byte[] decode(byte[] data, Shared shared, int maxSize) {
        Jbig2 decoder = new Jbig2(maxSize);
        if (shared != null && shared.data != null) {
            decoder.run(segments(shared.data));
        } else if (shared != null) {
            decoder.shared = shared.results;
            decoder.work = shared.work;
        }
        decoder.run(segments(data));
        Bitmap page = decoder.page;
        if (page == null) {
            throw new PdfSyntaxException("the JBIG2 image has no page");
        }
        int size = (page.width + 7) / 8;
        byte[] out = new byte[size * page.height];
        for (int y = 0; y < page.height; y++) {
            for (int x = 0; x < page.width; x++) {
                if (page.pixels[y * page.width + x] == 0) {
                    out[y * size + x / 8] |= (byte) (0x80 >> x % 8);
                }
            }
        }
        return out;
    }
}
