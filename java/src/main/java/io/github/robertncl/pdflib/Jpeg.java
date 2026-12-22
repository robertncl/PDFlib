package io.github.robertncl.pdflib;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Decoding of JPEG images (ITU-T T.81), for the DCTDecode filter (7.4.8).
 *
 * <p>Baseline, extended sequential and progressive images with Huffman coding and 8 bits a sample. The
 * arithmetic is all in integers, so every language gives the same pixels. Damage inside the image data
 * ends the decoding at the next restart marker, or for the scan; what was not decoded is gray.
 */
final class Jpeg {

    /** The place in a block of each coefficient in zigzag order (T.81, figure 5). */
    private static final int[] ZIGZAG = {0, 1, 8, 16, 9, 2, 3, 10, 17, 24, 32, 25, 18, 11, 4, 5, 12, 19, 26, 33, 40, 48,
        41, 34, 27, 20, 13, 6, 7, 14, 21, 28, 35, 42, 49, 56, 57, 50, 43, 36, 29, 22, 15, 23, 30, 37, 44, 51, 58, 59, 52,
        45, 38, 31, 39, 46, 53, 60, 61, 54, 47, 55, 62, 63};
    private static final int MAX_SCANS = 100;
    private static final int MAX_REFINEMENTS = 30; // of each block
    private static final long PIXELS_PER_BYTE = 1024; // twice what a byte can hold: a bit for each 64 of them

    private static final class Component {
        final int number;
        final int h;
        final int v;
        final int table;
        int[] quantization;
        int width; // samples
        int height;
        int across; // blocks that hold samples
        int down;
        int stride; // blocks, with those that fill the last MCUs
        int rows;
        byte[] plane;
        short[] coefficients; // of a progressive image
        int dc; // the last DC coefficient
        int refinements; // scans that refine it
        int[] dcTable;
        int[] acTable;

        Component(int number, int h, int v, int table) {
            this.number = number;
            this.h = h;
            this.v = v;
            this.table = table;
        }
    }

    private static final class Frame {
        final boolean progressive;
        final int width;
        final int height;
        final List<Component> components = new ArrayList<>();
        int h;
        int v;
        final int across; // MCUs
        final int down;

        Frame(byte[] data, int position, int end, boolean progressive) {
            if (end - position < 6) {
                throw new PdfSyntaxException("the JPEG frame header is too short");
            }
            if (data[position] != 8) {
                throw new PdfUnsupportedException((data[position] & 0xFF) + "-bit JPEG images are not supported");
            }
            this.progressive = progressive;
            height = u16(data, position + 1);
            width = u16(data, position + 3);
            int count = data[position + 5] & 0xFF;
            if (width == 0 || height == 0) {
                throw new PdfUnsupportedException(
                        "a JPEG image without its size in the frame header is not supported");
            }
            if (count < 1 || count > 4 || end - position < 6 + 3 * count) {
                throw new PdfSyntaxException("the JPEG frame header is damaged");
            }
            for (int i = position + 6; i < position + 6 + 3 * count; i += 3) {
                int across = data[i + 1] >> 4 & 15;
                int down = data[i + 1] & 15;
                if (across < 1 || across > 4 || down < 1 || down > 4 || (data[i + 2] & 0xFF) > 3) {
                    throw new PdfSyntaxException("the JPEG frame header is damaged");
                }
                components.add(new Component(data[i] & 0xFF, across, down, data[i + 2]));
                h = Math.max(h, across);
                v = Math.max(v, down);
            }
            across = divideUp(width, 8 * h);
            down = divideUp(height, 8 * v);
            for (Component c : components) {
                c.width = divideUp(width * c.h, h);
                c.height = divideUp(height * c.v, v);
                c.across = divideUp(c.width, 8);
                c.down = divideUp(c.height, 8);
                c.stride = across * c.h;
                c.rows = down * c.v;
            }
        }

        void allocate() {
            for (Component c : components) {
                long size = 64L * c.stride * c.rows;
                if (size > Integer.MAX_VALUE - 8) {
                    throw new PdfSyntaxException("the JPEG image is too large");
                }
                c.plane = new byte[(int) size];
                Arrays.fill(c.plane, (byte) 128);
                if (progressive) {
                    c.coefficients = new short[(int) size];
                }
            }
        }
    }

    /**
     * The next bits of an interval's data. Past its end there are zeros: a block that ends past the
     * end, or a code that does not exist, ends the interval.
     */
    private static final class Bits {
        private final byte[] data;
        private long bits;
        private int left;
        private int position;

        Bits(byte[] data) {
            this.data = data;
        }

        private void fill() {
            while (left <= 48) {
                bits = bits << 8 | (position < data.length ? data[position] & 0xFF : 0);
                position++;
                left += 8;
            }
        }

        /** The length and value of the next code, and past it: length << 8 | value; 0 if there is none. */
        int code(int[] table) {
            if (left < 32) {
                fill();
            }
            int code = table[(int) (bits >> left - 16) & 0xFFFF];
            left -= code >> 8;
            return code;
        }

        int take(int count) {
            if (left < count) {
                fill();
            }
            left -= count;
            return (int) (bits >> left) & (1 << count) - 1;
        }

        /** A number of {@code size} bits, at least 1 (T.81, F.2.2.1). */
        int number(int size) {
            int value = take(size);
            return value >> size - 1 == 0 ? value - (1 << size) + 1 : value;
        }

        boolean over() {
            return 8L * position - left > 8L * data.length;
        }
    }

    private record Segment(int marker, int start, int end) {
    }

    private Jpeg() {
    }

    private static int u16(byte[] data, int at) {
        return (data[at] & 0xFF) << 8 | data[at + 1] & 0xFF;
    }

    private static int divideUp(int a, int b) {
        return (a + b - 1) / b;
    }

    /** The next marker segment from {@code position}, with the start and end of what follows its length, or null. */
    private static Segment next(byte[] data, int position) {
        while (true) {
            while (position < data.length && data[position] != (byte) 0xFF) {
                position++;
            }
            if (position + 1 >= data.length) {
                return null;
            }
            int marker = data[position + 1] & 0xFF;
            if (marker == 0xFF) { // fill
                position++;
                continue;
            }
            position += 2;
            if (marker == 0xD9) { // end of image
                return null;
            }
            if (marker <= 1 || marker >= 0xD0 && marker <= 0xD8) {
                continue; // stuffing after damage or an image's data, or a marker without a length
            }
            if (position + 2 > data.length) {
                return null;
            }
            int length = u16(data, position);
            if (length < 2 || length > data.length - position) {
                throw new PdfSyntaxException("a JPEG segment is cut off");
            }
            return new Segment(marker, position + 2, position + length);
        }
    }

    private static Segment first(byte[] data) {
        if (data.length < 2 || data[0] != (byte) 0xFF || data[1] != (byte) 0xD8) {
            throw new PdfSyntaxException("not a JPEG image");
        }
        return next(data, 2);
    }

    /** The frame if the segment starts one, or null. */
    private static Frame frame(byte[] data, Segment s) {
        if (s.marker < 0xC0 || s.marker > 0xCF || s.marker == 0xC4 || s.marker == 0xC8 || s.marker == 0xCC) {
            return null;
        }
        if (s.marker > 0xC2) {
            throw new PdfUnsupportedException(
                    "lossless, hierarchical and arithmetic-coded JPEG images are not supported");
        }
        return new Frame(data, s.start, s.end, s.marker == 0xC2);
    }

    /** The width, height and number of components. */
    static int[] size(byte[] data) {
        for (Segment s = first(data); s != null; s = next(data, s.end)) {
            Frame frame = frame(data, s);
            if (frame != null) {
                return new int[] {frame.width, frame.height, frame.components.size()};
            }
        }
        throw new PdfSyntaxException("the JPEG image has no frame header");
    }

    /**
     * The samples: 8 bits each, the components of a pixel together.
     *
     * @param colorTransform the ColorTransform of the filter's parameters, null if not given
     */
    static byte[] decode(byte[] data, Integer colorTransform, long maxSize) {
        Map<Integer, int[]> quantization = new HashMap<>();
        Map<Integer, Integer> huffman = new HashMap<>(); // where each table is: built when used
        Map<Integer, int[]> built = new HashMap<>();
        Integer adobe = null;
        boolean jfif = false;
        Frame frame = null;
        int interval = 0;
        int scans = 0;
        for (Segment s = first(data); s != null; s = next(data, s.end)) {
            int start = s.start;
            int end = s.end;
            switch (s.marker) {
                case 0xDB -> {
                    while (start < end) {
                        boolean wide = (data[start] & 0xF0) != 0;
                        int last = start + (wide ? 129 : 65);
                        if (last > end) {
                            throw new PdfSyntaxException("a JPEG quantization table is cut off");
                        }
                        int[] table = new int[64];
                        for (int i = 0; i < 64; i++) {
                            table[i] = wide ? u16(data, start + 1 + 2 * i) : data[start + 1 + i] & 0xFF;
                        }
                        quantization.put(data[start] & 15, table);
                        start = last;
                    }
                }
                case 0xC4 -> {
                    while (start < end) {
                        int last = start + 17;
                        for (int i = start + 1; i < Math.min(start + 17, end); i++) {
                            last += data[i] & 0xFF;
                        }
                        if (last > end) {
                            throw new PdfSyntaxException("a JPEG Huffman table is cut off");
                        }
                        huffman.put(data[start] & 0xFF, start + 1);
                        start = last;
                    }
                }
                case 0xDD -> {
                    if (end - start >= 2) {
                        interval = u16(data, start);
                    }
                }
                case 0xEE -> {
                    if (end - start >= 12 && startsWith(data, start, "Adobe")) {
                        adobe = data[start + 11] & 0xFF;
                    }
                }
                case 0xE0 -> jfif |= end - start >= 5 && startsWith(data, start, "JFIF\0");
                case 0xDA -> {
                    if (frame == null) {
                        throw new PdfSyntaxException("the JPEG image has no frame header");
                    }
                    if (++scans > MAX_SCANS) {
                        throw new PdfSyntaxException("the JPEG image has too many scans");
                    }
                    scan(frame, data, start, end, quantization, huffman, built, interval);
                }
                default -> {
                    Frame found = frame(data, s);
                    if (found != null) {
                        if (frame != null) {
                            throw new PdfSyntaxException("the JPEG image has two frames");
                        }
                        frame = found;
                        if ((long) frame.width * frame.height * frame.components.size() > maxSize) {
                            throw new PdfSyntaxException("the decoded data is larger than " + maxSize + " bytes");
                        }
                        if ((long) frame.width * frame.height > PIXELS_PER_BYTE * data.length + (1 << 20)) {
                            throw new PdfSyntaxException("the JPEG image has too little data for its size");
                        }
                        frame.allocate();
                    }
                }
            }
        }
        if (frame == null || scans == 0) {
            throw new PdfSyntaxException("the JPEG image has no data");
        }
        if (frame.progressive) {
            frame.components.forEach(Jpeg::reconstruct);
        }
        return pixels(frame, adobe, jfif, colorTransform);
    }

    private static boolean startsWith(byte[] data, int at, String text) {
        for (int i = 0; i < text.length(); i++) {
            if (data[at + i] != text.charAt(i)) {
                return false;
            }
        }
        return true;
    }

    /** For each 16 bits, the length and value of the code they start with: length << 8 | value, or 0. */
    private static int[] huffman(byte[] data, int start) {
        int[] out = new int[65536];
        int filled = 0;
        int value = start + 16;
        for (int length = 1; length <= 16; length++) {
            for (int i = data[start + length - 1] & 0xFF; i > 0; i--) {
                int next = filled + (1 << 16 - length);
                if (next > 65536) {
                    throw new PdfSyntaxException("a JPEG Huffman table has too many codes");
                }
                Arrays.fill(out, filled, next, length << 8 | data[value++] & 0xFF);
                filled = next;
            }
        }
        return out;
    }

    private static void scan(Frame frame, byte[] data, int start, int end, Map<Integer, int[]> quantization,
            Map<Integer, Integer> huffman, Map<Integer, int[]> built, int interval) {
        int count = start < end ? data[start] & 0xFF : 0;
        if (count < 1 || count > 4 || end - start < 4 + 2 * count) {
            throw new PdfSyntaxException("a JPEG scan header is damaged");
        }
        int first = data[start + 1 + 2 * count] & 0xFF;
        int last = data[start + 2 + 2 * count] & 0xFF;
        int high = data[start + 3 + 2 * count] >> 4 & 15;
        int low = data[start + 3 + 2 * count] & 15;
        if (!frame.progressive) {
            first = 0;
            last = 63;
            high = 0;
            low = 0;
        } else if (first > last || last > 63 || low > 13 || first == 0 && last != 0 || first > 0 && count > 1) {
            throw new PdfSyntaxException("a JPEG scan header is damaged");
        }
        List<Component> components = new ArrayList<>();
        for (int i = start + 1; i < start + 1 + 2 * count; i += 2) {
            int number = data[i] & 0xFF;
            Component c = frame.components.stream().filter(x -> x.number == number).findFirst().orElse(null);
            if (c == null || components.contains(c)) {
                throw new PdfSyntaxException("a JPEG scan has an unknown component");
            }
            if (c.quantization == null) {
                c.quantization = quantization.get(c.table);
                if (c.quantization == null) {
                    throw new PdfSyntaxException("a JPEG quantization table is missing");
                }
            }
            for (int ac = 0; ac < 2; ac++) {
                if (first > 0 && ac == 0 || last == 0 && ac == 1 || first == 0 && high > 0) {
                    continue; // not used by this scan
                }
                Integer place = huffman.get(ac == 0 ? data[i + 1] >> 4 & 15 : 16 | data[i + 1] & 15);
                if (place == null) {
                    throw new PdfSyntaxException("a JPEG Huffman table is missing");
                }
                int[] table = built.computeIfAbsent(place, p -> huffman(data, p));
                if (ac == 1) {
                    c.acTable = table;
                } else {
                    c.dcTable = table;
                }
            }
            components.add(c);
        }

        // One component is not interleaved: an MCU is a block, and there are none just to fill MCUs.
        boolean single = count == 1;
        Component only = components.get(0);
        int across = single ? only.across : frame.across;
        int total = across * (single ? only.down : frame.down);
        boolean refined = first > 0 && high > 0;
        if (refined && ++only.refinements > MAX_REFINEMENTS) {
            throw new PdfSyntaxException("the JPEG image has too many scans");
        }
        int mcu = 0;
        int position = end;
        while (mcu < total) {
            int stop = position;
            while (stop + 1 < data.length && (data[stop] != (byte) 0xFF || data[stop + 1] == 0
                    || data[stop + 1] == (byte) 0xFF)) {
                stop += data[stop] == (byte) 0xFF && data[stop + 1] == 0 ? 2 : 1;
            }
            boolean more = stop + 1 < data.length && (data[stop + 1] & 0xF8) == 0xD0;
            Bits bits = new Bits(unstuffed(data, position, stop + 1 < data.length ? stop : data.length));
            int until = interval > 0 ? Math.min(total, mcu + interval) : total;
            if (refined) {
                refine(only, bits, mcu, until, first, last, low);
            } else if (first > 0) {
                progress(only, bits, mcu, until, first, last, low);
            } else {
                blocks(frame.progressive, components, bits, mcu, until, across, high, low);
            }
            mcu = until;
            if (!more) {
                break;
            }
            position = stop + 2;
        }
    }

    /** The data between markers, without the zeros stuffed after FF. */
    private static byte[] unstuffed(byte[] data, int start, int end) {
        ByteArrayOutputStream out = new ByteArrayOutputStream(Math.max(end - start, 0));
        int from = start;
        for (int i = start; i + 1 < end; i++) {
            if (data[i] == (byte) 0xFF && data[i + 1] == 0) {
                out.write(data, from, i + 1 - from);
                from = i + 2;
                i++;
            }
        }
        if (from < end) {
            out.write(data, from, end - from);
        }
        return out.toByteArray();
    }

    /** The blocks of a sequential scan, or the DC coefficients of a progressive one. */
    private static void blocks(boolean progressive, List<Component> components, Bits bits, int mcu, int stop,
            int across, int high, int low) {
        components.forEach(c -> c.dc = 0);
        int[] block = new int[64];
        boolean single = components.size() == 1;
        for (; mcu < stop; mcu++) {
            int row = mcu / across;
            int column = mcu % across;
            for (Component c : components) {
                int h = single ? 1 : c.h;
                int v = single ? 1 : c.v;
                for (int i = 0; i < h * v; i++) {
                    int down = row * v + i / h;
                    int right = column * h + i % h;
                    boolean done = !progressive ? sequential(c, bits, block, down, right)
                            : dc(c, bits, (down * c.stride + right) * 64, high, low);
                    if (!done) {
                        return;
                    }
                }
            }
        }
    }

    private static boolean sequential(Component c, Bits bits, int[] block, int down, int right) {
        Arrays.fill(block, 0);
        int code = bits.code(c.dcTable);
        int size = code & 255;
        if (code == 0 || size > 15) {
            return false;
        }
        if (size > 0) {
            c.dc = (short) (c.dc + bits.number(size));
        }
        block[0] = c.dc * c.quantization[0];
        for (int k = 1; k < 64;) {
            code = bits.code(c.acTable);
            if (code == 0) {
                return false;
            }
            size = code & 15;
            int zeros = code >> 4 & 15;
            if (size > 0) {
                k += zeros;
                int value = bits.number(size);
                if (k > 63) {
                    return false;
                }
                block[ZIGZAG[k]] = value * c.quantization[k];
                k++;
            } else if (zeros == 15) {
                k += 16;
            } else {
                break;
            }
        }
        if (bits.over()) {
            return false;
        }
        inverse(block, c.plane, down * 64 * c.stride + right * 8, 8 * c.stride);
        return true;
    }

    private static boolean dc(Component c, Bits bits, int at, int high, int low) {
        if (high > 0) { // one more bit
            int bit = bits.take(1);
            if (bits.over()) {
                return false;
            }
            c.coefficients[at] |= (short) (bit << low);
            return true;
        }
        int code = bits.code(c.dcTable);
        int size = code & 255;
        if (code == 0 || size > 15) {
            return false;
        }
        int difference = size > 0 ? bits.number(size) : 0;
        if (bits.over()) {
            return false;
        }
        c.dc = (short) (c.dc + difference);
        c.coefficients[at] = (short) (c.dc << low);
        return true;
    }

    /** The first scan of some AC coefficients (T.81, G.1.2.2). */
    private static void progress(Component c, Bits bits, int block, int stop, int first, int last, int low) {
        while (block < stop) {
            int at = (block / c.across * c.stride + block % c.across) * 64;
            int run = 1; // blocks done after this
            for (int k = first; k <= last;) {
                int code = bits.code(c.acTable);
                if (code == 0) {
                    return;
                }
                int size = code & 15;
                int zeros = code >> 4 & 15;
                if (size > 0) {
                    k += zeros;
                    int value = bits.number(size);
                    if (k > last) {
                        return;
                    }
                    c.coefficients[at + ZIGZAG[k]] = (short) (value << low);
                    k++;
                } else if (zeros == 15) {
                    k += 16;
                } else { // the end of this block, and of so many more
                    run = (1 << zeros) + bits.take(zeros);
                    break;
                }
            }
            if (bits.over()) {
                return;
            }
            block += run;
        }
    }

    /** One more bit of some AC coefficients (T.81, G.1.2.3). */
    private static void refine(Component c, Bits bits, int block, int stop, int first, int last, int low) {
        int one = 1 << low;
        int run = 0; // blocks, with this one, that have no new coefficients
        for (; block < stop; block++) {
            int at = (block / c.across * c.stride + block % c.across) * 64;
            for (int k = first; k <= last;) {
                int zeros = 64; // how many zeros to pass, and what to put in the next
                int value = 0;
                if (run == 0) {
                    int code = bits.code(c.acTable);
                    if (code == 0) {
                        return;
                    }
                    zeros = code >> 4 & 15;
                    if ((code & 15) != 0) {
                        value = bits.take(1) != 0 ? one : -one;
                    } else if (zeros < 15) {
                        run = (1 << zeros) + bits.take(zeros);
                        zeros = 64;
                    }
                }
                while (k <= last) {
                    int i = at + ZIGZAG[k++];
                    int old = c.coefficients[i];
                    if (old != 0) {
                        if (bits.take(1) != 0 && (Math.abs(old) & one) == 0) {
                            c.coefficients[i] = (short) (old > 0 ? old + one : old - one);
                        }
                    } else if (zeros-- == 0) {
                        if (value != 0) {
                            c.coefficients[i] = (short) value;
                        }
                        break;
                    }
                }
            }
            if (run > 0) {
                run--;
            }
            if (bits.over()) {
                return;
            }
        }
    }

    private static void reconstruct(Component c) {
        if (c.quantization == null) { // no scan has it
            return;
        }
        int[] factors = new int[64];
        for (int k = 0; k < 64; k++) {
            factors[ZIGZAG[k]] = c.quantization[k];
        }
        int[] block = new int[64];
        for (int row = 0; row < c.down; row++) {
            for (int column = 0; column < c.across; column++) {
                int at = (row * c.stride + column) * 64;
                for (int i = 0; i < 64; i++) {
                    block[i] = c.coefficients[at + i] * factors[i];
                }
                inverse(block, c.plane, row * 64 * c.stride + column * 8, 8 * c.stride);
            }
        }
    }

    private static byte clamp(long value) {
        return (byte) (value < 0 ? 0 : value > 255 ? 255 : value);
    }

    /**
     * The inverse DCT (T.81, A.3.3): columns, then rows, each as sums and differences of the even and
     * odd coefficients. The factors are sqrt(2) cos(k pi / 16) in 13 bits; there are 2 more bits
     * between the two passes.
     */
    private static void inverse(int[] block, byte[] plane, int at, int stride) {
        boolean flat = true;
        for (int i = 1; i < 64 && flat; i++) {
            flat = block[i] == 0;
        }
        if (flat) {
            byte value = clamp(((long) block[0] + 4 >> 3) + 128);
            for (int i = 0; i < 8; i++) {
                Arrays.fill(plane, at + i * stride, at + i * stride + 8, value);
            }
            return;
        }
        long[] work = new long[64];
        for (int i = 0; i < 8; i++) {
            pass(block[i], block[8 + i], block[16 + i], block[24 + i], block[32 + i], block[40 + i], block[48 + i],
                    block[56 + i], 1024, 11, work, i, 8);
        }
        long[] line = new long[8];
        for (int i = 0; i < 64; i += 8) {
            pass(work[i], work[i + 1], work[i + 2], work[i + 3], work[i + 4], work[i + 5], work[i + 6], work[i + 7],
                    33685504, 18, line, 0, 1); // rounding, and 128 to add to each sample
            for (int k = 0; k < 8; k++) {
                plane[at + k] = clamp(line[k]);
            }
            at += stride;
        }
    }

    private static void pass(long x0, long x1, long x2, long x3, long x4, long x5, long x6, long x7, long round, int shift,
            long[] out, int at, int step) {
        long a = (x0 + x4 << 13) + round;
        long b = (x0 - x4 << 13) + round;
        long c = 10703 * x2 + 4433 * x6;
        long d = 4433 * x2 - 10703 * x6;
        long o0 = 11363 * x1 + 9633 * x3 + 6436 * x5 + 2260 * x7;
        long o1 = 9633 * x1 - 2260 * x3 - 11363 * x5 - 6436 * x7;
        long o2 = 6436 * x1 - 11363 * x3 + 2260 * x5 + 9633 * x7;
        long o3 = 2260 * x1 - 6436 * x3 + 9633 * x5 - 11363 * x7;
        out[at] = a + c + o0 >> shift;
        out[at + step] = b + d + o1 >> shift;
        out[at + 2 * step] = b - d + o2 >> shift;
        out[at + 3 * step] = a - c + o3 >> shift;
        out[at + 4 * step] = a - c - o3 >> shift;
        out[at + 5 * step] = b - d - o2 >> shift;
        out[at + 6 * step] = b + d - o1 >> shift;
        out[at + 7 * step] = a + c - o0 >> shift;
    }

    // -- from components to pixels

    /**
     * A row of the image from the component's samples. Those at half the resolution are interpolated,
     * 3 parts of the nearer sample and 1 of the next; others are repeated.
     */
    private static void row(Component c, Frame frame, int y, int[] out) {
        boolean twice = frame.h == 2 * c.h;
        boolean both = frame.v == 2 * c.v && (twice || frame.h == c.h);
        int line = (both ? y >> 1 : y * c.v / frame.v) * 8 * c.stride;
        int next = Math.min(Math.max((y >> 1) + ((y & 1) != 0 ? 1 : -1), 0), c.height - 1) * 8 * c.stride;
        if (twice && (both || frame.v == c.v)) {
            int shift = both ? 4 : 2;
            for (int x = 0; x < out.length; x++) {
                int near = x >> 1;
                int other = Math.min(Math.max(near + ((x & 1) != 0 ? 1 : -1), 0), c.width - 1);
                int a = c.plane[line + near] & 0xFF;
                int b = c.plane[line + other] & 0xFF;
                if (both) {
                    a = 3 * a + (c.plane[next + near] & 0xFF);
                    b = 3 * b + (c.plane[next + other] & 0xFF);
                }
                out[x] = 3 * a + b + (both ? 8 - (x & 1) : 1 + (x & 1)) >> shift;
            }
        } else if (both) {
            for (int x = 0; x < out.length; x++) {
                out[x] = 3 * (c.plane[line + x] & 0xFF) + (c.plane[next + x] & 0xFF) + 1 + (y & 1) >> 2;
            }
        } else {
            for (int x = 0; x < out.length; x++) {
                out[x] = c.plane[line + x * c.h / frame.h] & 0xFF;
            }
        }
    }

    private static byte[] pixels(Frame frame, Integer adobe, boolean jfif, Integer colorTransform) {
        List<Component> components = frame.components;
        int count = components.size();
        boolean transform;
        if (count == 3) { // YCbCr, unless the Adobe marker, the parameters or the components' names say RGB
            transform = adobe != null ? adobe != 0 : colorTransform != null ? colorTransform != 0
                    : jfif || components.get(0).number != 'R' || components.get(1).number != 'G'
                            || components.get(2).number != 'B';
        } else { // YCCK, if they say so
            transform = count == 4 && (adobe != null ? adobe == 2 : colorTransform != null && colorTransform == 1);
        }
        byte[] out = new byte[frame.width * frame.height * count];
        int[][] rows = new int[count][frame.width];
        int at = 0;
        for (int y = 0; y < frame.height; y++) {
            for (int i = 0; i < count; i++) {
                row(components.get(i), frame, y, rows[i]);
            }
            for (int x = 0; x < frame.width; x++) {
                if (transform) {
                    int luma = rows[0][x];
                    int cb = rows[1][x] - 128;
                    int cr = rows[2][x] - 128;
                    byte r = clamp(luma + (91881 * cr + 32768 >> 16));
                    byte g = clamp(luma + (-22554 * cb - 46802 * cr + 32768 >> 16));
                    byte b = clamp(luma + (116130 * cb + 32768 >> 16));
                    int complement = count == 4 ? 0xFF : 0; // what comes out for CMYK is the complement
                    out[at] = (byte) (r ^ complement);
                    out[at + 1] = (byte) (g ^ complement);
                    out[at + 2] = (byte) (b ^ complement);
                    if (count == 4) {
                        out[at + 3] = (byte) rows[3][x];
                    }
                } else {
                    for (int i = 0; i < count; i++) {
                        out[at + i] = (byte) rows[i][x];
                    }
                }
                at += count;
            }
        }
        return out;
    }
}
