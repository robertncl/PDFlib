package io.github.robertncl.pdflib;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Decoding of JPEG 2000 images (ITU-T T.800), for the JPXDecode filter (7.4.9).
 *
 * <p>All of the standard's part 1: both wavelets, the five progressions and changes of them, tiles and
 * their parts, precincts, layers, subsampled components, regions of interest and every style of
 * code-blocks; palettes, channel definitions and sYCC colors of JP2 files. Components of more than 16 bits
 * are not supported. A damaged image is decoded as far as it goes.
 */
final class Jpx {

    /** The most samples: so many, and more by the size of the data, as a few bytes must not cost much work. */
    private static final long FREE_SAMPLES = 1 << 24;
    private static final long SAMPLES_A_BYTE = 1 << 10;
    private static final long MAX_SAMPLES = 1 << 28;
    /** The most steps through resolutions, precincts and code-blocks; and more by the size of the data. */
    private static final long FREE_STEPS = 1 << 22;
    private static final long STEPS_A_BYTE = 8;
    private static final int MOST_PAST = 64; // bytes to go on for past the end of a code-block's data
    private static final int MAX_PLANES = 30;

    private static PdfSyntaxException cutOff() {
        return new PdfSyntaxException("the JPEG 2000 data is cut off");
    }

    private static long number(byte[] data, long at, int size) {
        if (at + size > data.length) {
            throw cutOff();
        }
        long value = 0;
        for (int i = 0; i < size; i++) {
            value = value << 8 | data[(int) at + i] & 0xFF;
        }
        return value;
    }

    private static int small(byte[] data, long at, int size) {
        return (int) number(data, at, size);
    }

    private static byte[] part(byte[] data, long from, long to) {
        int start = (int) Math.min(from, data.length);
        return Arrays.copyOfRange(data, start, (int) Math.max(start, Math.min(to, data.length)));
    }

    private static boolean marked(byte[] data, long at, int marker) {
        return at + 2 <= data.length && (data[(int) at] & 0xFF) == 0xFF && (data[(int) at + 1] & 0xFF) == marker;
    }

    private static long up(long a, long b) {
        return Math.floorDiv(a + b - 1, b);
    }

    private record Component(int bits, int dx, int dy) {
    }

    /** How a component of a tile is coded (tables A.15 and A.20). */
    private static final class Style {
        final int levels;
        final int blockWidth;
        final int blockHeight;
        final int style;
        final boolean reversible;
        final int[] px;
        final int[] py;

        Style(byte[] data, boolean custom) {
            if (data.length < 5) {
                throw cutOff();
            }
            levels = data[0] & 0xFF;
            blockWidth = (data[1] & 15) + 2;
            blockHeight = (data[2] & 15) + 2;
            style = data[3] & 0xFF;
            reversible = data[4] == 1;
            if (levels > 32 || blockWidth > 10 || blockHeight > 10 || blockWidth + blockHeight > 12) {
                throw new PdfSyntaxException("the JPEG 2000 image has a bad coding style");
            }
            px = new int[levels + 1];
            py = new int[levels + 1];
            if (custom && data.length < 6 + levels) {
                throw cutOff();
            }
            for (int i = 0; i <= levels; i++) {
                px[i] = custom ? data[5 + i] & 15 : 15;
                py[i] = custom ? data[5 + i] >> 4 & 15 : 15;
                if (i > 0 && (px[i] == 0 || py[i] == 0)) {
                    throw new PdfSyntaxException("the JPEG 2000 image has a bad coding style");
                }
            }
        }
    }

    /** The quantization of a component (tables A.28 to A.30). */
    private static final class Steps {
        final int guard;
        final boolean derived;
        final int[] exponents;
        final int[] mantissas;

        Steps(byte[] data) {
            if (data.length == 0) {
                throw cutOff();
            }
            guard = data[0] >> 5 & 7;
            derived = (data[0] & 31) == 1;
            boolean plain = (data[0] & 31) == 0;
            int count = plain ? data.length - 1 : (data.length - 1) / 2;
            exponents = new int[count];
            mantissas = new int[count];
            for (int i = 0; i < count; i++) {
                int at = plain ? 1 + i : 1 + 2 * i;
                exponents[i] = data[at] >> 3 & 31;
                mantissas[i] = plain ? 0 : (data[at] & 7) << 8 | data[at + 1] & 0xFF;
            }
        }

        /** The place of a band's step: 0 is LL, then three for each level. */
        private int place(int band) {
            int place = derived && exponents.length > 0 ? 0 : band;
            if (place >= exponents.length) {
                throw new PdfSyntaxException("the JPEG 2000 image has no step size for a band");
            }
            return place;
        }

        int exponent(int band) {
            int exponent = exponents[place(band)];
            return derived ? Math.max(exponent - Math.max(band - 1, 0) / 3, 0) : exponent;
        }

        int mantissa(int band) {
            return mantissas[place(band)];
        }
    }

    private record Change(int firstLevel, int first, int layers, int lastLevel, int last, int progression) {
    }

    /** What the markers of a header say. */
    private static final class Settings {
        int order;
        int layers = 1;
        boolean mix;
        Style style;
        final Map<Integer, Style> styles = new HashMap<>();
        Steps steps;
        final Map<Integer, Steps> ownSteps = new HashMap<>();
        final Map<Integer, Integer> shifts = new HashMap<>();
        List<Change> changes = new ArrayList<>();

        /** For a tile: all but the changes of progression. */
        Settings copy() {
            Settings copy = new Settings();
            copy.order = order;
            copy.layers = layers;
            copy.mix = mix;
            copy.style = style;
            copy.styles.putAll(styles);
            copy.steps = steps;
            copy.ownSteps.putAll(ownSteps);
            copy.shifts.putAll(shifts);
            return copy;
        }

        void read(int marker, byte[] data, int components) {
            int wide = components > 256 ? 2 : 1;
            switch (marker) {
                case 0x52 -> { // COD
                    if (data.length < 5) {
                        throw cutOff();
                    }
                    order = data[1] & 0xFF;
                    layers = small(data, 2, 2);
                    mix = data[4] != 0;
                    style = new Style(part(data, 5, data.length), (data[0] & 1) != 0);
                    styles.clear();
                }
                case 0x53 -> { // COC
                    int component = small(data, 0, wide);
                    Style own = new Style(part(data, wide + 1, data.length), (small(data, wide, 1) & 1) != 0);
                    styles.put(component, own);
                }
                case 0x5C -> { // QCD
                    steps = new Steps(data);
                    ownSteps.clear();
                }
                case 0x5D -> ownSteps.put(small(data, 0, wide), new Steps(part(data, wide, data.length))); // QCC
                case 0x5E -> shifts.put(small(data, 0, wide), small(data, wide + 1, 1)); // RGN
                case 0x5F -> { // POC
                    int size = 5 + 2 * wide;
                    for (int at = 0; at + size <= data.length; at += size) {
                        int end = small(data, at + 4 + wide, wide);
                        changes.add(new Change(data[at] & 0xFF, small(data, at + 1, wide), small(data, at + 1 + wide, 2),
                                data[at + 3 + wide] & 0xFF, end != 0 ? end : components, data[at + 4 + 2 * wide] & 0xFF));
                    }
                }
                default -> {
                    // nothing that decoding needs
                }
            }
        }
    }

    private static final class Tile {
        final Settings settings;
        final ByteArrayOutputStream data = new ByteArrayOutputStream();
        ByteArrayOutputStream headers; // packet headers apart from the packets

        Tile(Settings settings) {
            this.settings = settings;
        }

        void header(byte[] more) {
            if (headers == null) {
                headers = new ByteArrayOutputStream();
            }
            headers.writeBytes(more);
        }
    }

    // -- packets (annex B)

    private static final class HeaderBits {
        final byte[] data;
        long position;
        private int current;
        private int left;

        HeaderBits(byte[] data, long position) {
            this.data = data;
            this.position = position;
        }

        int bit() {
            if (left == 0) {
                if (position >= data.length) {
                    throw cutOff();
                }
                left = current == 0xFF ? 7 : 8;
                current = data[(int) position++] & 0xFF;
            }
            left--;
            return current >> left & 1;
        }

        long bits(int count) {
            long value = 0;
            for (int i = 0; i < count; i++) {
                value = value << 1 | bit();
            }
            return value;
        }

        /** Where the data goes on. */
        long finish() {
            return current == 0xFF ? position + 1 : position; // a stuffed byte
        }
    }

    /** B.10.2. */
    private static final class TagTree {
        private final List<int[]> values = new ArrayList<>(); // the least they can be so far
        private final List<boolean[]> known = new ArrayList<>();
        private final List<Integer> widths = new ArrayList<>();

        TagTree(int width, int height) {
            while (true) {
                widths.add(width);
                values.add(new int[width * height]);
                known.add(new boolean[width * height]);
                if (width * height <= 1) {
                    break;
                }
                width = (width + 1) / 2;
                height = (height + 1) / 2;
            }
        }

        /** The value at a leaf if less than {@code below}, and else {@code below} or more. */
        int read(HeaderBits bits, int x, int y, int below) {
            int least = 0;
            for (int level = widths.size() - 1; level >= 0; level--) {
                int[] of = values.get(level);
                boolean[] sure = known.get(level);
                int i = (y >> level) * widths.get(level) + (x >> level);
                of[i] = Math.max(of[i], least);
                while (!sure[i] && of[i] < below) {
                    if (bits.bit() != 0) {
                        sure[i] = true;
                    } else {
                        of[i]++;
                    }
                }
                least = of[i];
            }
            return least;
        }
    }

    /** A codeword segment: some passes and their data. */
    private static final class Codeword {
        int passes;
        final ByteArrayOutputStream data = new ByteArrayOutputStream();
    }

    private static final class Block {
        final int x; // in its band
        final int y;
        final int width;
        final int height;
        int planes;
        int passes;
        int sizeBits = 3;
        final List<Codeword> segments = new ArrayList<>();

        Block(int x, int y, int width, int height) {
            this.x = x;
            this.y = y;
            this.width = width;
            this.height = height;
        }
    }

    /** A subband: {@code kind} is 0 for LL, 1 HL, 2 LH, 3 HH. */
    private static final class Band {
        final int kind;
        final int number;
        final long x0;
        final long y0;
        final long x1;
        final long y1;
        final List<Block> blocks = new ArrayList<>();

        Band(int kind, int number, long x0, long y0, long x1, long y1) {
            this.kind = kind;
            this.number = number;
            this.x0 = x0;
            this.y0 = y0;
            this.x1 = x1;
            this.y1 = y1;
        }
    }

    /** The code-blocks of a band in a precinct. */
    private static final class Part {
        final Band band;
        final int w;
        final int h;
        final long x0;
        final long y0;
        final long x1;
        final long y1;
        final long left;
        final long top;
        final int across;
        final int down;
        final TagTree inclusion;
        final TagTree zeros;
        final Map<Integer, Block> blocks = new HashMap<>();

        Part(Image image, Band band, int w, int h, long x0, long y0, long x1, long y1) {
            this.band = band;
            this.w = w;
            this.h = h;
            this.x0 = x0;
            this.y0 = y0;
            this.x1 = x1;
            this.y1 = y1;
            left = x0 >> w;
            top = y0 >> h;
            long columns = (x1 - 1 >> w) + 1 - left;
            long rows = (y1 - 1 >> h) + 1 - top;
            image.spend(columns * rows);
            across = (int) columns;
            down = (int) rows;
            inclusion = new TagTree(across, down);
            zeros = new TagTree(across, down);
        }

        Block block(int x, int y) {
            long bx = Math.max(left + x << w, x0);
            long by = Math.max(top + y << h, y0);
            return new Block((int) (bx - band.x0), (int) (by - band.y0), (int) (Math.min(left + x + 1 << w, x1) - bx),
                    (int) (Math.min(top + y + 1 << h, y1) - by));
        }
    }

    private static final class Resolution {
        final int number;
        final long x0;
        final long y0;
        final long x1;
        final long y1;
        final int px;
        final int py;
        final long left;
        final long top;
        final long across;
        final long down;
        final List<Band> bands = new ArrayList<>();
        final Map<Integer, List<Part>> precincts = new HashMap<>();
        final Map<Integer, Integer> done = new HashMap<>(); // by precinct, how many layers have been read

        Resolution(int number, long x0, long y0, long x1, long y1, int px, int py) {
            this.number = number;
            this.x0 = x0;
            this.y0 = y0;
            this.x1 = x1;
            this.y1 = y1;
            this.px = px;
            this.py = py;
            boolean empty = x0 >= x1 || y0 >= y1;
            left = x0 >> px;
            top = y0 >> py;
            across = empty ? 0 : (x1 - 1 >> px) + 1 - left;
            down = empty ? 0 : (y1 - 1 >> py) + 1 - top;
        }

        List<Part> precinct(Image image, int k, Style style) {
            List<Part> parts = new ArrayList<>();
            int halved = number > 0 ? 1 : 0;
            int pw = px - halved;
            int ph = py - halved;
            long column = left + k % across;
            long row = top + k / across;
            for (Band band : bands) {
                long bx0 = Math.max(column << pw, band.x0);
                long bx1 = Math.min(column + 1 << pw, band.x1);
                long by0 = Math.max(row << ph, band.y0);
                long by1 = Math.min(row + 1 << ph, band.y1);
                if (bx0 < bx1 && by0 < by1) {
                    parts.add(new Part(image, band, Math.min(style.blockWidth, pw), Math.min(style.blockHeight, ph), bx0,
                            by0, bx1, by1));
                }
            }
            return parts;
        }
    }

    /** Rows of coefficients or samples: whole numbers too, which are exact as doubles; null: all zero. */
    private record Plane(long x0, long y0, long x1, long y1, double[] values) {
        int width() {
            return (int) Math.max(x1 - x0, 0);
        }

        int height() {
            return (int) Math.max(y1 - y0, 0);
        }

        boolean sameBox(Plane other) {
            return x0 == other.x0 && y0 == other.y0 && x1 == other.x1 && y1 == other.y1;
        }
    }

    private static final class TileDecoder {
        final Image image;
        final Settings settings;
        final byte[] data;
        final byte[] headers;
        final long[] box;
        final List<Resolution[]> resolutions = new ArrayList<>();
        final List<Style> styles = new ArrayList<>();
        long position;
        long headerPosition;

        TileDecoder(Image image, Tile tile, long[] box) {
            this.image = image;
            settings = tile.settings;
            data = tile.data.toByteArray();
            headers = tile.headers == null ? null : tile.headers.toByteArray();
            this.box = box;
            for (int c = 0; c < image.components.length; c++) {
                Component component = image.components[c];
                Style style = settings.styles.getOrDefault(c, settings.style);
                if (style == null) {
                    throw new PdfSyntaxException("the JPEG 2000 image has no coding style");
                }
                styles.add(style);
                long x0 = up(box[0], component.dx);
                long y0 = up(box[1], component.dy);
                long x1 = up(box[2], component.dx);
                long y1 = up(box[3], component.dy);
                image.spend(style.levels + 1);
                Resolution[] found = new Resolution[style.levels + 1];
                for (int r = 0; r <= style.levels; r++) {
                    long d = 1L << style.levels - r;
                    found[r] = new Resolution(r, up(x0, d), up(y0, d), up(x1, d), up(y1, d), style.px[r], style.py[r]);
                    long size = r == 0 ? d : 2 * d;
                    for (int kind = r == 0 ? 0 : 1; kind <= (r == 0 ? 0 : 3); kind++) {
                        long ox = (kind & 1) * d;
                        long oy = (kind >> 1) * d;
                        found[r].bands.add(new Band(kind, r == 0 ? 0 : 3 * r - 3 + kind, up(x0 - ox, size),
                                up(y0 - oy, size), up(x1 - ox, size), up(y1 - oy, size)));
                    }
                }
                resolutions.add(found);
            }
        }

        /** A precinct, and what it is sorted by. */
        private record Place(int c, int r, int k, long[] key) implements Comparable<Place> {
            @Override
            public int compareTo(Place other) {
                return Arrays.compare(key, other.key);
            }
        }

        /** The precincts in the order of a progression (B.12). */
        private List<Place> order(int progression, Change change) {
            List<Place> out = new ArrayList<>();
            for (int c = change.first; c < Math.min(change.last, image.components.length); c++) {
                Component component = image.components[c];
                Resolution[] of = resolutions.get(c);
                for (int r = change.firstLevel; r < Math.min(change.lastLevel, of.length); r++) {
                    Resolution resolution = of[r];
                    int scale = of.length - 1 - r;
                    image.spend(resolution.across * resolution.down);
                    int count = (int) (resolution.across * resolution.down);
                    for (int k = 0; k < count; k++) {
                        long x = Math.max((resolution.left + k % resolution.across << resolution.px + scale) * component.dx,
                                box[0]);
                        long y = Math.max((resolution.top + k / resolution.across << resolution.py + scale) * component.dy,
                                box[1]);
                        out.add(new Place(c, r, k, switch (progression) {
                            case 0, 1 -> new long[] {r, c, k};
                            case 2 -> new long[] {r, y, x, c, k};
                            case 3 -> new long[] {y, x, c, r, k};
                            default -> new long[] {c, y, x, r, k};
                        }));
                    }
                }
            }
            out.sort(null);
            return out;
        }

        /** Reads the packets, as far as there are any. */
        void packets() {
            List<Change> changes = settings.changes;
            if (changes.isEmpty()) {
                changes = List.of(new Change(0, 0, settings.layers, 33, image.components.length, settings.order));
            }
            for (Change change : changes) {
                if (change.progression > 4) {
                    throw new PdfSyntaxException("the JPEG 2000 image has an unknown progression");
                }
                int layers = Math.min(change.layers, settings.layers);
                List<Place> places = order(change.progression, change);
                int from = 0;
                while (from < places.size()) { // groups of precincts whose layers are read in turn
                    int to = from + 1;
                    if (change.progression == 0) {
                        to = places.size();
                    } else if (change.progression == 1) {
                        while (to < places.size() && places.get(to).r == places.get(from).r) {
                            to++;
                        }
                    }
                    for (int layer = 0; layer < layers; layer++) {
                        for (int i = from; i < to; i++) {
                            Place place = places.get(i);
                            Resolution resolution = resolutions.get(place.c)[place.r];
                            if (layer < resolution.done.getOrDefault(place.k, 0)) {
                                continue;
                            }
                            if (position >= data.length && headers == null) {
                                return;
                            }
                            resolution.done.put(place.k, layer + 1);
                            packet(resolution, place.k, layer, styles.get(place.c));
                        }
                    }
                    from = to;
                }
            }
        }

        private record Piece(Codeword segment, long size) {
        }

        private void packet(Resolution resolution, int k, int layer, Style style) {
            if (marked(data, position, 0x91)) { // SOP
                position += 6;
            }
            byte[] source = headers == null ? data : headers;
            HeaderBits bits = new HeaderBits(source, headers == null ? position : headerPosition);
            List<Piece> found = new ArrayList<>();
            if (bits.bit() != 0) {
                List<Part> parts = resolution.precincts.get(k);
                if (parts == null) {
                    parts = resolution.precinct(image, k, style);
                    resolution.precincts.put(k, parts);
                }
                for (Part part : parts) {
                    int count = part.across * part.down;
                    image.spend(count);
                    for (int i = 0; i < count; i++) {
                        int x = i % part.across;
                        int y = i / part.across;
                        Block block = part.blocks.get(i);
                        if (block == null) {
                            if (part.inclusion.read(bits, x, y, layer + 1) > layer) {
                                continue;
                            }
                            block = part.block(x, y);
                            part.blocks.put(i, block);
                            int planes = 0;
                            while (part.zeros.read(bits, x, y, planes + 1) > planes) {
                                if (++planes > 80) {
                                    throw new PdfSyntaxException("the JPEG 2000 image has a damaged packet");
                                }
                            }
                            block.planes = planes;
                            part.band.blocks.add(block);
                        } else if (bits.bit() == 0) {
                            continue;
                        }
                        lengths(bits, block, style.style, found);
                    }
                }
            }
            long end = bits.finish();
            if (marked(source, end, 0x92)) { // EPH
                end += 2;
            }
            if (headers == null) {
                position = end;
            } else {
                headerPosition = end;
            }
            for (Piece piece : found) {
                piece.segment.data.writeBytes(part(data, position, position + piece.size));
                position += piece.size;
            }
        }

        /** The segments a packet adds to a block, and how much data for each (B.10.6 and B.10.7). */
        private static void lengths(HeaderBits bits, Block block, int style, List<Piece> out) {
            int passes = 1;
            if (bits.bit() != 0) {
                passes = 2;
                if (bits.bit() != 0) {
                    passes = 3 + (int) bits.bits(2);
                    if (passes == 6) {
                        passes += (int) bits.bits(5);
                        if (passes == 37) {
                            passes += (int) bits.bits(7);
                        }
                    }
                }
            }
            while (bits.bit() != 0) {
                block.sizeBits++;
            }
            while (passes > 0) {
                Codeword segment = block.segments.isEmpty() ? null : block.segments.get(block.segments.size() - 1);
                if (segment == null || segment.passes == room(block.passes - segment.passes, style)) {
                    segment = new Codeword();
                    block.segments.add(segment);
                }
                int count = Math.min(passes, room(block.passes - segment.passes, style) - segment.passes);
                int size = block.sizeBits + 31 - Integer.numberOfLeadingZeros(count);
                if (size > 32) {
                    throw new PdfSyntaxException("the JPEG 2000 image has a damaged packet");
                }
                segment.passes += count;
                block.passes += count;
                passes -= count;
                out.add(new Piece(segment, bits.bits(size)));
            }
        }

        // -- from code-blocks to samples

        /** A component's part in this tile. */
        Plane samples(int c) {
            Style style = styles.get(c);
            Steps steps = settings.ownSteps.getOrDefault(c, settings.steps);
            if (steps == null) {
                throw new PdfSyntaxException("the JPEG 2000 image has no quantization");
            }
            int shift = settings.shifts.getOrDefault(c, 0);
            double[] rows = null;
            for (Resolution resolution : resolutions.get(c)) {
                double[][] bands = new double[resolution.bands.size()][];
                for (int i = 0; i < bands.length; i++) {
                    Band band = resolution.bands.get(i);
                    int exponent = steps.exponent(band.number);
                    double step = 1;
                    if (!style.reversible) {
                        int gain = band.kind == 0 ? 0 : band.kind == 3 ? 2 : 1;
                        step = Math.scalb(1 + steps.mantissa(band.number) / 2048.0,
                                image.components[c].bits + gain - exponent - 1);
                    }
                    bands[i] = coefficients(band, steps.guard + exponent - 1 + shift, shift, style, step);
                }
                rows = resolution.number == 0 ? bands[0] : join(rows, bands, resolution, style.reversible);
            }
            Resolution[] of = resolutions.get(c);
            Resolution last = of[of.length - 1];
            return new Plane(last.x0, last.y0, last.x1, last.y1, rows);
        }
    }

    /** How many passes the segment has that begins after so many (table D.9). */
    private static int room(int before, int style) {
        if ((style & 4) != 0) {
            return 1;
        }
        if ((style & 1) != 0) {
            return before == 0 ? 10 : before % 3 == 1 ? 2 : 1;
        }
        return 200;
    }

    // -- code-blocks (annex D)

    // Which neighbors of a coefficient are significant, as bits, and the sign of the first four.
    private static final int W = 1;
    private static final int E = 2;
    private static final int N = 4;
    private static final int S = 8;
    private static final int NW = 16;
    private static final int NE = 32;
    private static final int SW = 64;
    private static final int SE = 128;
    private static final int SIGNS = 8; // shift
    private static final int SIGNIFICANT = 1 << 12;
    private static final int VISITED = 1 << 13;
    private static final int REFINED = 1 << 14;
    private static final int ABOVE_ONLY = ~(S | SW | SE | S << SIGNS); // vertically causal contexts

    /** Table D.1, by kind of band and neighbors. */
    private static final byte[][] ZERO = new byte[4][256];
    /** Tables D.2 and D.3, by the bits of W, E, N and S and then their signs: the context, times 2, and the flip. */
    private static final byte[] SIGN = new byte[256];
    /** Table D.7: the states of the contexts. */
    private static final byte[] START = new byte[19];

    static {
        for (int kind = 0; kind < 4; kind++) {
            for (int i = 0; i < 256; i++) {
                int h = (i & 1) + (i >> 1 & 1);
                int v = (i >> 2 & 1) + (i >> 3 & 1);
                int d = Integer.bitCount(i >> 4);
                int context;
                if (kind == 3) {
                    context = d >= 3 ? 8 : d == 2 ? (h + v > 0 ? 7 : 6) : d == 1 ? 3 + Math.min(h + v, 2) : Math.min(h + v, 2);
                } else {
                    if (kind == 1) {
                        int turned = h;
                        h = v;
                        v = turned;
                    }
                    context = h == 2 ? 8 : h == 1 ? (v > 0 ? 7 : d > 0 ? 6 : 5) : v > 0 ? 2 + v : Math.min(d, 2);
                }
                ZERO[kind][i] = (byte) context;
            }
        }
        for (int i = 0; i < 256; i++) {
            int[] signs = new int[4];
            for (int j = 0; j < 4; j++) {
                signs[j] = (i >> j & 1) * ((i >> j + 4 & 1) != 0 ? -1 : 1);
            }
            int h = Math.min(1, Math.max(-1, signs[0] + signs[1]));
            int v = Math.min(1, Math.max(-1, signs[2] + signs[3]));
            boolean flip = h < 0 || h == 0 && v < 0;
            if (flip) {
                h = -h;
                v = -v;
            }
            SIGN[i] = (byte) (2 * (h != 0 ? 12 + v : 9 + v) + (flip ? 1 : 0));
        }
        START[0] = 8;
        START[17] = 6;
        START[18] = 92;
    }

    private static final class BlockDecoder {
        final int width;
        final int height;
        final int stride; // two more, for the neighbors outside
        final int[] flags;
        /** The magnitudes, times 2 and with half of the last bit read added. */
        final int[] values;
        final boolean[] negative;
        private final byte[] zero;
        private final boolean causal;
        private final int style;
        private final byte[] contexts = START.clone();
        private int plane;
        private Mq mq;
        // bits that are not coded arithmetically (D.6)
        private byte[] raw;
        private int rawPosition;
        private int rawByte;
        private int rawLeft;

        BlockDecoder(Block block, int kind, int planes, int style) {
            width = block.width;
            height = block.height;
            stride = width + 2;
            flags = new int[stride * (height + 2)];
            values = new int[flags.length];
            negative = new boolean[flags.length];
            zero = ZERO[kind];
            causal = (style & 8) != 0;
            this.style = style;
            plane = planes - 1;
            try {
                run(block);
            } catch (PdfSyntaxException e) {
                // the data ended early: what there is counts
            }
        }

        private int rawBit() {
            if (rawLeft == 0) {
                if (rawPosition >= raw.length + MOST_PAST) {
                    throw cutOff();
                }
                rawLeft = rawByte == 0xFF ? 7 : 8;
                rawByte = rawPosition < raw.length ? raw[rawPosition] & 0xFF : 0xFF;
                rawPosition++;
            }
            rawLeft--;
            return rawByte >> rawLeft & 1;
        }

        /** A coefficient becomes significant: reads its sign. */
        private void become(int i, boolean coded, boolean last) {
            int minus;
            if (coded) {
                int f = causal && last ? flags[i] & ABOVE_ONLY : flags[i];
                int sign = SIGN[f & 15 | f >> SIGNS - 4 & 0xF0];
                minus = mq.bit(contexts, sign >> 1) ^ sign & 1;
            } else {
                minus = rawBit();
            }
            negative[i] = minus != 0;
            values[i] = 3 << plane;
            flags[i] |= SIGNIFICANT;
            flags[i - 1] |= E | minus << SIGNS + 1;
            flags[i + 1] |= W | minus << SIGNS;
            flags[i - stride] |= S | minus << SIGNS + 3;
            flags[i + stride] |= N | minus << SIGNS + 2;
            flags[i - stride - 1] |= SE;
            flags[i - stride + 1] |= SW;
            flags[i + stride - 1] |= NE;
            flags[i + stride + 1] |= NW;
        }

        private void run(Block block) {
            int kind = 2;
            int number = 0;
            for (Codeword segment : block.segments) {
                boolean coded = (style & 1) == 0 || number < 10 || kind == 2;
                byte[] data = segment.data.toByteArray();
                if (coded) {
                    mq = new Mq(data, 0, data.length);
                } else {
                    raw = data;
                    rawPosition = rawByte = rawLeft = 0;
                }
                for (int i = 0; i < segment.passes; i++) {
                    if (plane < 0) {
                        return;
                    }
                    pass(kind, coded);
                    number++;
                    if (++kind == 3) {
                        if ((style & 32) != 0) { // a mark, to find errors by
                            for (int j = 0; j < 4; j++) {
                                mq.bit(contexts, 18);
                            }
                        }
                        kind = 0;
                        plane--;
                        for (int j = 0; j < flags.length; j++) {
                            flags[j] &= ~VISITED;
                        }
                    }
                    if ((style & 2) != 0) {
                        System.arraycopy(START, 0, contexts, 0, START.length);
                    }
                }
            }
        }

        private void pass(int kind, boolean coded) {
            for (int top = 0; top < height; top += 4) {
                int rows = Math.min(4, height - top);
                for (int x = 0; x < width; x++) {
                    int first = (top + 1) * stride + 1 + x;
                    int y = 0;
                    if (kind == 2 && rows == 4 && (flags[first] | flags[first + stride] | flags[first + 2 * stride]
                            | (causal ? flags[first + 3 * stride] & ABOVE_ONLY : flags[first + 3 * stride])) == 0) {
                        if (mq.bit(contexts, 17) == 0) {
                            continue;
                        }
                        y = mq.bit(contexts, 18) << 1;
                        y |= mq.bit(contexts, 18);
                        become(first + stride * y, true, y == 3);
                        y++;
                    }
                    for (; y < rows; y++) {
                        int i = first + stride * y;
                        int f = causal && y == 3 ? flags[i] & ABOVE_ONLY : flags[i];
                        if (kind == 0) {
                            if ((f & 0xFF) != 0 && (f & SIGNIFICANT) == 0) {
                                flags[i] |= VISITED;
                                if ((coded ? mq.bit(contexts, zero[f & 0xFF]) : rawBit()) != 0) {
                                    become(i, coded, y == 3);
                                }
                            }
                        } else if (kind == 1) {
                            if ((f & (SIGNIFICANT | VISITED)) == SIGNIFICANT) {
                                int one = coded ? mq.bit(contexts, (f & REFINED) != 0 ? 16 : (f & 0xFF) != 0 ? 15 : 14)
                                        : rawBit();
                                values[i] += one != 0 ? 1 << plane : -(1 << plane);
                                flags[i] |= REFINED;
                            }
                        } else if ((f & (SIGNIFICANT | VISITED)) == 0 && mq.bit(contexts, zero[f & 0xFF]) != 0) {
                            become(i, true, y == 3);
                        }
                    }
                }
            }
        }
    }

    /** The coefficients of a band; null if all are zero. */
    private static double[] coefficients(Band band, int planes, int shift, Style style, double step) {
        if (band.blocks.stream().allMatch(block -> block.passes == 0)) {
            return null;
        }
        int width = (int) (band.x1 - band.x0);
        double[] out = new double[width * (int) (band.y1 - band.y0)];
        for (Block block : band.blocks) {
            int count = planes - block.planes;
            if (count > MAX_PLANES) {
                throw new PdfUnsupportedException("JPEG 2000 images with so many bits are not supported");
            }
            if (count <= 0) {
                continue;
            }
            BlockDecoder decoder = new BlockDecoder(block, band.kind, count, style.style);
            for (int y = 0; y < block.height; y++) {
                int from = (y + 1) * decoder.stride + 1;
                int to = (block.y + y) * width + block.x;
                for (int x = 0; x < block.width; x++) {
                    int value = decoder.values[from + x];
                    if (value == 0) {
                        continue;
                    }
                    if (shift > 0 && shift < 31 && value >> 1 + shift != 0) {
                        value >>= shift; // H.1: what is of interest has been moved above the rest
                    }
                    double v = style.reversible ? value >> 1 : value * step;
                    out[to + x] = decoder.negative[from + x] ? -v : v;
                }
            }
        }
        return out;
    }

    // -- wavelets (annex F)

    private static final double[] LIFTS = {0.443506852043971, 0.882911075530934, -0.052980118572961, -1.586134342059924};
    private static final double SCALE = 1.230174104914001;

    /** The next resolution of the last one and the three bands that add detail to it. */
    private static double[] join(double[] low, double[][] bands, Resolution r, boolean reversible) {
        int width = (int) Math.max(r.x1 - r.x0, 0);
        int height = (int) Math.max(r.y1 - r.y0, 0);
        if (low == null && bands[0] == null && bands[1] == null && bands[2] == null || width == 0 || height == 0) {
            return null;
        }
        int oddX = (int) (r.x0 & 1);
        int oddY = (int) (r.y0 & 1);
        int evenW = (int) ((r.x1 + 1 >> 1) - (r.x0 + 1 >> 1));
        double[] out = new double[width * height];
        double[][] four = {low, bands[0], bands[1], bands[2]};
        for (int i = 0; i < 4; i++) {
            if (four[i] == null) {
                continue;
            }
            int startX = (i & 1) == 0 ? oddX : 1 - oddX;
            int startY = i < 2 ? oddY : 1 - oddY;
            int across = (i & 1) == 0 ? evenW : width - evenW;
            for (int y = startY, row = 0; y < height; y += 2, row++) {
                for (int x = 0; x < across; x++) {
                    out[y * width + startX + 2 * x] = four[i][row * across + x];
                }
            }
        }
        for (int y = 0; y < height; y++) {
            lift(out, y * width, 1, width, 1, oddX, reversible);
        }
        lift(out, 0, width, height, width, oddY, reversible);
        return out;
    }

    /**
     * Lifts {@code count} lines of {@code length} values, {@code apart} from each other;
     * {@code odd} is 1 if the first is odd.
     */
    private static void lift(double[] data, int start, int apart, int count, int length, int odd,
            boolean reversible) {
        if (count == 1) { // F.3.6
            if (odd != 0) {
                for (int i = start; i < start + length; i++) {
                    data[i] = reversible ? Math.floor(data[i] * 0.5) : data[i] * 0.5;
                }
            }
            return;
        }
        if (!reversible) {
            double unscale = 1 / SCALE;
            for (int i = 0; i < count; i++) {
                double k = ((i ^ odd) & 1) != 0 ? unscale : SCALE;
                int at = start + i * apart;
                for (int j = at; j < at + length; j++) {
                    data[j] = data[j] * k;
                }
            }
        }
        for (int number = 0; number < (reversible ? 2 : 4); number++) {
            for (int i = number % 2 == 0 ? odd : 1 - odd; i < count; i += 2) {
                int at = start + i * apart;
                int before = i > 0 ? at - apart : at + apart;
                int after = i + 1 < count ? at + apart : at - apart;
                if (!reversible) {
                    double k = LIFTS[number];
                    for (int j = 0; j < length; j++) {
                        data[at + j] = data[at + j] - k * (data[before + j] + data[after + j]);
                    }
                } else if (number == 0) {
                    for (int j = 0; j < length; j++) {
                        data[at + j] -= Math.floor((data[before + j] + data[after + j] + 2) * 0.25);
                    }
                } else {
                    for (int j = 0; j < length; j++) {
                        data[at + j] += Math.floor((data[before + j] + data[after + j]) * 0.5);
                    }
                }
            }
        }
    }

    // -- the image

    /** The codestream (annex A). */
    private static final class Image {
        final byte[] data;
        final long[] size = new long[8]; // x1, y1, x0, y0, tile width, height, x and y
        final Component[] components;
        final boolean even;
        final long width;
        final long height;
        final int start;
        private long steps;

        Image(byte[] data) {
            this.data = data;
            if (!marked(data, 0, 0x4F) || !marked(data, 2, 0x51)) {
                throw new PdfSyntaxException("not a JPEG 2000 image");
            }
            int length = small(data, 4, 2);
            byte[] header = part(data, 6, 4 + length);
            for (int i = 0; i < 8; i++) {
                size[i] = number(header, 2 + 4 * i, 4);
            }
            int count = small(header, 34, 2);
            if (!(size[2] < size[0] && size[3] < size[1] && size[4] > 0 && size[5] > 0 && count > 0
                    && size[6] <= size[2] && size[2] < size[6] + size[4] && size[7] <= size[3]
                    && size[3] < size[7] + size[5])) {
                throw new PdfSyntaxException("the JPEG 2000 image has a bad size");
            }
            components = new Component[count];
            boolean same = true;
            for (int i = 0; i < count; i++) {
                int bits = small(header, 36 + 3 * i, 1);
                int dx = small(header, 37 + 3 * i, 1);
                int dy = small(header, 38 + 3 * i, 1);
                if (dx == 0 || dy == 0) {
                    throw new PdfSyntaxException("the JPEG 2000 image has a bad size");
                }
                components[i] = new Component((bits & 127) + 1, dx, dy);
                same &= dx == components[0].dx && dy == components[0].dy;
            }
            even = same;
            int dx = even ? components[0].dx : 1;
            int dy = even ? components[0].dy : 1;
            width = up(size[0], dx) - up(size[2], dx);
            height = up(size[1], dy) - up(size[3], dy);
            if (width <= 0 || height <= 0) {
                throw new PdfSyntaxException("the JPEG 2000 image has a bad size");
            }
            start = 4 + length;
        }

        /** Counts work, so that a small file cannot ask for hours of it. */
        void spend(long count) {
            long most = FREE_STEPS + STEPS_A_BYTE * data.length;
            steps = count > most ? most + 1 : steps + count;
            if (steps > most) {
                throw new PdfSyntaxException("the JPEG 2000 image has too many parts");
            }
        }

        private void check() {
            for (Component component : components) {
                if (component.bits > 16) {
                    throw new PdfUnsupportedException("JPEG 2000 images with more than 16 bits a sample are not supported");
                }
            }
            long most = Math.min(MAX_SAMPLES, FREE_SAMPLES + SAMPLES_A_BYTE * data.length) / components.length;
            if (width > most / height) {
                throw new PdfSyntaxException("the JPEG 2000 image has too little data for its size");
            }
        }

        /** The data and settings of each tile. */
        private Map<Integer, Tile> tiles() {
            int count = components.length;
            long total = up(size[0] - size[6], size[4]) * up(size[1] - size[7], size[5]);
            Settings main = new Settings();
            Map<Integer, Tile> tiles = new TreeMap<>();
            Map<Integer, byte[]> packed = new TreeMap<>(); // packet headers in the main header, for the tile-parts in turn
            List<byte[]> apart = null;
            int turn = 0;
            long at = start;
            while (at + 4 <= data.length) {
                int marker = small(data, at, 2);
                int length = small(data, at + 2, 2);
                if (marker == 0xFFD9 || marker >> 8 != 0xFF || length < 2) {
                    break; // the end, or damage: what there is counts
                }
                byte[] body = part(data, at + 4, at + 2 + length);
                if (marker != 0xFF90) {
                    if (marker == 0xFF60 && body.length > 0) { // PPM
                        packed.put(body[0] & 0xFF, part(body, 1, body.length));
                    } else {
                        main.read(marker & 0xFF, body, count);
                    }
                    at += 2 + length;
                    continue;
                }
                if (body.length < 8) {
                    break;
                }
                if (apart == null) {
                    apart = split(packed);
                }
                int index = small(body, 0, 2);
                long all = number(body, 2, 4);
                if (index >= total) {
                    throw new PdfSyntaxException("the JPEG 2000 image has a tile outside of it");
                }
                long end = all != 0 ? Math.min(at + all, data.length) : data.length;
                at += 2 + length;
                Tile tile = tiles.computeIfAbsent(index, i -> new Tile(main.copy()));
                if (!packed.isEmpty()) {
                    tile.header(turn < apart.size() ? apart.get(turn) : new byte[0]);
                    turn++;
                }
                Map<Integer, byte[]> own = new TreeMap<>();
                while (at + 2 <= end && !marked(data, at, 0x93)) { // SOD
                    length = small(data, at + 2, 2);
                    body = part(data, at + 4, at + 2 + length);
                    if ((data[(int) at] & 0xFF) != 0xFF || length < 2) {
                        throw new PdfSyntaxException("the JPEG 2000 image has a damaged tile");
                    }
                    int kind = data[(int) at + 1] & 0xFF;
                    if (kind == 0x61 && body.length > 0) { // PPT
                        own.put(body[0] & 0xFF, part(body, 1, body.length));
                    } else {
                        tile.settings.read(kind, body, count);
                    }
                    at += 2 + length;
                }
                own.values().forEach(tile::header);
                tile.data.writeBytes(part(data, at + 2, end));
                at = Math.max(end, at);
            }
            for (Tile tile : tiles.values()) {
                if (tile.settings.changes.isEmpty()) {
                    tile.settings.changes = main.changes;
                }
            }
            return tiles;
        }

        /** The samples of each component, as rows; from 0 up, also those that are signed. */
        int[][] decode() {
            check();
            int count = components.length;
            long[] lefts = new long[count];
            long[] tops = new long[count];
            int[] widths = new int[count];
            int[] heights = new int[count];
            int[][] planes = new int[count][];
            for (int c = 0; c < count; c++) {
                lefts[c] = up(size[2], components[c].dx);
                tops[c] = up(size[3], components[c].dy);
                widths[c] = (int) (up(size[0], components[c].dx) - lefts[c]);
                heights[c] = (int) (up(size[1], components[c].dy) - tops[c]);
                planes[c] = new int[widths[c] * heights[c]];
            }
            long across = up(size[0] - size[6], size[4]);
            for (Map.Entry<Integer, Tile> entry : tiles().entrySet()) {
                long column = entry.getKey() % across;
                long row = entry.getKey() / across;
                Tile tile = entry.getValue();
                TileDecoder decoder = new TileDecoder(this, tile, new long[] {
                    Math.max(size[6] + column * size[4], size[2]), Math.max(size[7] + row * size[5], size[3]),
                    Math.min(size[6] + (column + 1) * size[4], size[0]), Math.min(size[7] + (row + 1) * size[5], size[1])});
                try {
                    decoder.packets();
                } catch (PdfSyntaxException e) {
                    // damaged: what came before counts
                }
                Plane[] parts = new Plane[count];
                for (int c = 0; c < count; c++) {
                    parts[c] = decoder.samples(c);
                }
                if (tile.settings.mix && count >= 3
                        && (parts[0].values != null || parts[1].values != null || parts[2].values != null)) {
                    unmix(parts, decoder.styles.get(0).reversible);
                }
                for (int c = 0; c < count; c++) {
                    Plane part = parts[c];
                    double half = 1 << components[c].bits - 1;
                    double most = (1 << components[c].bits) - 1;
                    for (int y = 0; y < part.height(); y++) {
                        int to = (int) (part.y0 - tops[c] + y) * widths[c] + (int) (part.x0 - lefts[c]);
                        for (int x = 0; x < part.width(); x++) {
                            double v = part.values == null ? 0 : part.values[y * part.width() + x];
                            planes[c][to + x] = (int) Math.min(Math.max(Math.floor(v + 0.5) + half, 0), most);
                        }
                    }
                }
            }
            if (!even) {
                for (int c = 0; c < count; c++) {
                    planes[c] = spread(planes[c], components[c], lefts[c], tops[c], widths[c], heights[c]);
                }
            }
            return planes;
        }

        /** The samples of a component with fewer of them, for every pixel. */
        private int[] spread(int[] plane, Component component, long left, long top, int w, int h) {
            if (w == 0 || h == 0) {
                throw new PdfSyntaxException("the JPEG 2000 image has a component without samples");
            }
            int[] out = new int[(int) (width * height)];
            for (int y = 0, i = 0; y < height; y++) {
                int row = (int) Math.min(Math.max((size[3] + y) / component.dy - top, 0), h - 1) * w;
                for (int x = 0; x < width; x++) {
                    out[i++] = plane[row + (int) Math.min(Math.max((size[2] + x) / component.dx - left, 0), w - 1)];
                }
            }
            return out;
        }
    }

    /** The packet headers for each tile-part (A.7.4). */
    private static List<byte[]> split(Map<Integer, byte[]> packed) {
        ByteArrayOutputStream all = new ByteArrayOutputStream();
        packed.values().forEach(all::writeBytes);
        byte[] data = all.toByteArray();
        List<byte[]> out = new ArrayList<>();
        long at = 0;
        while (at + 4 <= data.length) {
            long size = number(data, at, 4);
            out.add(part(data, at + 4, at + 4 + size));
            at += 4 + size;
        }
        return out;
    }

    /** Red, green and blue from a luma and two differences (annex G). */
    private static void unmix(Plane[] parts, boolean reversible) {
        if (!parts[0].sameBox(parts[1]) || !parts[0].sameBox(parts[2])) {
            throw new PdfSyntaxException("the JPEG 2000 image mixes components of other sizes");
        }
        int count = parts[0].width() * parts[0].height();
        double[][] of = new double[3][];
        for (int i = 0; i < 3; i++) {
            of[i] = parts[i].values != null ? parts[i].values : new double[count];
            parts[i] = new Plane(parts[i].x0, parts[i].y0, parts[i].x1, parts[i].y1, of[i]);
        }
        for (int i = 0; i < count; i++) {
            double y = of[0][i];
            double u = of[1][i];
            double v = of[2][i];
            if (reversible) {
                double g = y - Math.floor((u + v) * 0.25);
                of[0][i] = v + g;
                of[1][i] = g;
                of[2][i] = u + g;
            } else {
                of[0][i] = y + 1.402 * v;
                of[1][i] = y - 0.344136 * u - 0.714136 * v;
                of[2][i] = y + 1.772 * u;
            }
        }
    }

    // -- JP2 files (annex I)

    private record Box(String kind, byte[] body) {
    }

    private record Channel(int component, int kind, int place) {
    }

    private static List<Box> boxes(byte[] data) {
        List<Box> out = new ArrayList<>();
        long at = 0;
        while (at + 8 <= data.length) {
            long size = number(data, at, 4);
            long start = at + 8;
            if (size == 1 && at + 16 <= data.length) {
                size = number(data, at + 8, 8);
                start = at + 16;
                if (size < 0 || size > data.length) {
                    size = data.length; // more than there is
                }
            }
            long end = size == 0 ? data.length : at + size;
            if (end < start) {
                break;
            }
            out.add(new Box(new String(data, (int) at + 4, 4, java.nio.charset.StandardCharsets.ISO_8859_1),
                    part(data, start, end)));
            at = end;
        }
        return out;
    }

    private final Image image;
    private int[] paletteBits;
    private int[][] palette; // by column
    private List<Channel> map = new ArrayList<>();
    private List<Channel> channels = new ArrayList<>();
    private boolean ycc;
    private final List<Integer> colors;
    private final int[] bits;
    private final int depth;

    /** A codestream, and what the boxes around it say about its colors. */
    private Jpx(byte[] data) {
        byte[] stream = marked(data, 0, 0x4F) ? data : null;
        if (stream == null) {
            for (Box box : boxes(data)) {
                if (box.kind.equals("jp2c") && stream == null) {
                    stream = box.body;
                } else if (box.kind.equals("jp2h")) {
                    header(box.body);
                }
            }
        }
        if (stream == null) {
            throw new PdfSyntaxException("not a JPEG 2000 image");
        }
        image = new Image(stream);
        int[] all = Arrays.stream(image.components).mapToInt(Component::bits).toArray();
        if (palette != null) {
            if (map.isEmpty()) {
                for (int i = 0; i < palette.length; i++) {
                    map.add(new Channel(0, 1, i));
                }
            }
            int[] mapped = new int[map.size()];
            for (int i = 0; i < mapped.length; i++) {
                Channel m = map.get(i);
                if (m.component >= all.length || m.kind == 1 && m.place >= palette.length) {
                    throw new PdfSyntaxException("the JPEG 2000 image has a bad palette");
                }
                mapped[i] = m.kind == 1 ? paletteBits[m.place] : all[m.component];
            }
            all = mapped;
        }
        // the channels of colors, in order; those of opacity are left out
        int count = all.length;
        List<Integer> found = new ArrayList<>(channels.stream().filter(c -> c.kind == 0 && c.component < count)
                .sorted(java.util.Comparator.comparingInt(Channel::place).thenComparingInt(Channel::component))
                .map(Channel::component).toList());
        for (int i = 0; channels.stream().noneMatch(c -> c.kind == 0 && c.component < count) && i < count; i++) {
            found.add(i);
        }
        colors = found;
        int[] each = all;
        bits = colors.stream().mapToInt(i -> each[i]).toArray();
        depth = Arrays.stream(bits).max().getAsInt() <= 8 ? 8 : 16;
    }

    private void header(byte[] data) {
        boolean colored = false;
        for (Box box : boxes(data)) {
            byte[] body = box.body;
            switch (box.kind) {
                case "colr" -> {
                    if (!colored && body.length >= 3) {
                        if (body[0] == 1) {
                            ycc = number(body, 3, 4) == 18;
                        }
                        colored = body[0] == 1 || body[0] == 2;
                    }
                }
                case "pclr" -> {
                    if (palette == null) {
                        palette(body);
                    }
                }
                case "cmap" -> {
                    map = new ArrayList<>();
                    for (int i = 0; i + 3 < body.length; i += 4) {
                        map.add(new Channel(small(body, i, 2), body[i + 2] & 0xFF, body[i + 3] & 0xFF));
                    }
                }
                case "cdef" -> {
                    channels = new ArrayList<>();
                    for (int i = 2; i + 5 < body.length; i += 6) {
                        channels.add(new Channel(small(body, i, 2), small(body, i + 2, 2), small(body, i + 4, 2)));
                    }
                }
                default -> {
                    // nothing that decoding needs
                }
            }
        }
    }

    private void palette(byte[] body) {
        int entries = small(body, 0, 2);
        int columns = Math.min(small(body, 2, 1), body.length - 3);
        int[] sizes = new int[columns];
        boolean bad = entries == 0 || entries > 1024 || columns == 0;
        for (int i = 0; i < columns; i++) {
            sizes[i] = (body[3 + i] & 127) + 1;
            bad |= sizes[i] > 16;
        }
        if (bad) {
            throw new PdfSyntaxException("the JPEG 2000 image has a bad palette");
        }
        int[][] table = new int[columns][entries];
        int at = 3 + (body[2] & 0xFF);
        for (int row = 0; row < entries; row++) {
            for (int i = 0; i < columns; i++) {
                int size = (sizes[i] + 7) / 8;
                table[i][row] = Math.min(small(body, at, size), (1 << sizes[i]) - 1);
                at += size;
            }
        }
        paletteBits = sizes;
        palette = table;
    }

    /**
     * What decoding an image gives: {@code exact} if the samples are as in the file, not scaled to
     * another number of bits.
     */
    record Size(long width, long height, int components, int bits, boolean exact) {
    }

    static Size size(byte[] data) {
        Jpx file = new Jpx(data);
        return new Size(file.image.width, file.image.height, file.bits.length, file.depth,
                Arrays.stream(file.bits).allMatch(bits -> bits == file.depth));
    }

    /**
     * The samples of the colors, 8 bits each, or 16 if any has more than 8; the components of a pixel
     * together. Samples of other depths are scaled to these.
     */
    static byte[] decode(byte[] data, int maxSize) {
        Jpx file = new Jpx(data);
        Image image = file.image;
        int count = file.bits.length;
        int wide = file.depth / 8;
        if (image.width > (long) maxSize / (count * wide) / image.height) {
            throw new PdfSyntaxException("the decoded data is larger than " + maxSize + " bytes");
        }
        int[][] decoded = image.decode();
        int most = (1 << file.depth) - 1;
        int pixels = (int) (image.width * image.height);
        byte[] out = new byte[pixels * count * wide];
        int[][] planes = new int[count][];
        for (int i = 0; i < count; i++) {
            int color = file.colors.get(i);
            int[] plane = decoded[file.palette != null ? file.map.get(color).component : color];
            int[] table = null;
            if (file.palette != null && file.map.get(color).kind == 1) {
                table = file.palette[file.map.get(color).place];
            }
            long top = (1 << file.bits[i]) - 1;
            planes[i] = new int[pixels];
            for (int j = 0; j < pixels; j++) {
                int v = table != null ? table[Math.min(plane[j], table.length - 1)] : plane[j];
                planes[i][j] = top == most ? v : (int) ((v * (long) most + top / 2) / top);
            }
        }
        if (file.ycc && count == 3) {
            fromYcc(planes, most);
        }
        for (int i = 0; i < count; i++) {
            for (int j = 0; j < pixels; j++) {
                int at = (j * count + i) * wide;
                if (wide == 2) {
                    out[at++] = (byte) (planes[i][j] >> 8);
                }
                out[at] = (byte) planes[i][j];
            }
        }
        return out;
    }

    /** sYCC as sRGB. */
    private static void fromYcc(int[][] planes, int most) {
        int half = (most + 1) / 2;
        for (int i = 0; i < planes[0].length; i++) {
            int y = planes[0][i];
            int u = planes[1][i] - half;
            int v = planes[2][i] - half;
            planes[0][i] = clip(y + 1.402 * v, most);
            planes[1][i] = clip(y - 0.344136 * u - 0.714136 * v, most);
            planes[2][i] = clip(y + 1.772 * u, most);
        }
    }

    private static int clip(double v, int most) {
        return (int) Math.min(Math.max(Math.floor(v + 0.5), 0), most);
    }
}
