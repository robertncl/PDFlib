package io.github.robertncl.pdflib;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.zip.CRC32;
import java.util.zip.Deflater;

/**
 * An image on a page (ISO 32000-1:2008, 8.9), from {@link PdfReader#getImages(int)}, as a file.
 *
 * <ul>
 *   <li>DCTDecode images are the JPEG data they hold ({@code jpg}), and JPXDecode images JPEG 2000
 *       ({@code jp2}), unchanged; {@link PdfReader#getImages(int, boolean)} can decode both,
 *       which come back as PNG like the others if their size and components are those the PDF gives.
 *   <li>Other images are decoded (CCITT fax and JBIG2 included) and written as PNG ({@code png}): gray, RGB,
 *       indexed and CMYK (converted to RGB) color spaces, 1 to 16 bits a component, with their
 *       Decode arrays applied (an image whose Decode array does more than invert is written with
 *       8 bits a component). Stencil masks are black where they paint.
 *   <li>Anything else (Lab, Separation, DeviceN, damaged JBIG2) is its data with the filters before
 *       the image codec undone ({@code raw}).
 * </ul>
 *
 * <p>A color table (an Indexed color space's lookup stream) shared by many images is decoded once
 * per call.
 *
 * <p>Not read: inline images, soft masks (SMask) and color key masking. Colors are not
 * color-managed: an ICC profile is read only for its number of components.
 *
 * @param name the image's resource name; for an image in a form, the form's name first: {@code Fm1/Im1}
 * @param colorSpace the color space's family ({@code DeviceRGB}, {@code Indexed}, ...), or {@code ImageMask}
 * @param filter the image's last filter, such as {@code DCTDecode}, or null
 * @param format {@code png}, {@code jpg}, {@code jp2} or {@code raw}: what {@code data} is
 */
public record PageImage(String name, int width, int height, int bitsPerComponent, String colorSpace, String filter,
        String format, byte[] data) {

    private static final Map<String, String> CODECS = Map.of("DCTDecode", "jpg", "JPXDecode", "jp2",
            "JBIG2Decode", "raw");
    private static final int MAX_DEPTH = 16;

    /** The most bytes that the images of one page may decode to, all together. */
    static final long MAX_PAGE_BYTES = 4L * Filters.MAX_DECODED_SIZE;
    private static final long MAX_NAME_BYTES = 64 * 1024 * 1024; // of all the names: many images can be in a form
                                                                 // with a long one
    // The most columns and rows of an image to write as PNG: rows of a few bytes are slow.
    private static final int MAX_COLUMNS = 1 << 24;
    private static final int MAX_ROWS = 1 << 22;

    static List<PageImage> read(PdfReader reader, PdfObject resources, boolean decode) {
        List<PageImage> out = new ArrayList<>();
        walk(reader, resources, "", 0, new HashSet<>(), 0, out, new Lookups(), decode);
        return out;
    }

    /** Decoded color tables, by their stream, since many images can share one; and how much the images have come to. */
    static final class Lookups {
        final Map<PdfStream, byte[]> tables = new IdentityHashMap<>();
        // The XObject dictionaries looked at: forms can share one, with each other or the page.
        final Set<PdfDictionary> listed = Collections.newSetFromMap(new IdentityHashMap<>());
        long decoded;
        long names;

        /** The data of a stream; {@code bits} is what a sample has if the last filter decodes a sample at a time. */
        byte[] decode(PdfReader reader, PdfStream stream, int bits) {
            byte[] data = reader.decodeStream(stream);
            decoded += data.length * 8L / bits;
            return data;
        }

        void check() {
            if (decoded > MAX_PAGE_BYTES) {
                throw new PdfSyntaxException("the images of a page decode to more than " + MAX_PAGE_BYTES + " bytes");
            }
        }

        /** Counts samples that are written out anew; false if they are too many. */
        boolean room(long size) {
            if (size > Filters.MAX_DECODED_SIZE) {
                return false;
            }
            decoded += size;
            return true;
        }

        byte[] table(PdfReader reader, PdfStream stream) {
            byte[] table = tables.get(stream);
            if (table == null) {
                table = decode(reader, stream, 8);
                tables.put(stream, table);
            }
            return table;
        }
    }

    private static void walk(PdfReader reader, PdfObject resources, String prefix, long prefixBytes, Set<Integer> seen,
            int depth, List<PageImage> out, Lookups lookups, boolean decode) {
        if (!(reader.resolve(resources) instanceof PdfDictionary dict) || depth > MAX_DEPTH) {
            return;
        }
        if (!(reader.resolve(dict.get("XObject")) instanceof PdfDictionary xobjects) || !lookups.listed.add(xobjects)) {
            return;
        }
        for (Map.Entry<String, PdfObject> entry : xobjects.entries().entrySet()) {
            String name = entry.getKey();
            PdfObject value = entry.getValue();
            if (value instanceof PdfReference ref && !seen.add(ref.getNumber())) {
                continue; // a form that contains itself, or an image used twice
            }
            if (!(reader.resolve(value) instanceof PdfStream stream)) {
                continue;
            }
            PdfObject subtype = stream.getDictionary().get("Subtype");
            boolean image = new PdfName("Image").equals(subtype);
            if (!image && !new PdfName("Form").equals(subtype)) {
                continue;
            }
            long size = prefixBytes + name.getBytes(StandardCharsets.UTF_8).length;
            lookups.names += size;
            if (lookups.names > MAX_NAME_BYTES) {
                return;
            }
            if (image) {
                out.add(image(reader, prefix + name, stream, lookups, decode));
                lookups.check();
            } else {
                walk(reader, stream.getDictionary().get("Resources"), prefix + name + "/", size, seen, depth + 1, out,
                        lookups, decode);
            }
        }
    }

    private static int intOf(PdfReader reader, PdfDictionary d, String key, int defaultValue) {
        if (reader.resolve(d.get(key)) instanceof PdfInteger i) {
            long v = i.getValue();
            return v > Integer.MAX_VALUE || v < Integer.MIN_VALUE ? -1 : (int) v;
        }
        return defaultValue;
    }

    /** The full names of the filters; none if there are too many to decode. */
    static List<String> names(PdfReader reader, PdfDictionary d) {
        PdfObject filterEntry = reader.resolve(d.get("Filter"));
        List<String> names = new ArrayList<>();
        if (filterEntry instanceof PdfArray many && many.size() > Filters.MAX_FILTERS) {
            return names;
        }
        for (PdfObject f : filterEntry instanceof PdfArray a ? a.items() : java.util.Collections.singletonList(filterEntry)) {
            if (f instanceof PdfName n) {
                names.add(Filters.canonicalName(n.getValue()));
            }
        }
        return names;
    }

    /** The data with all filters but the last undone. */
    private static byte[] beforeCodec(PdfReader reader, PdfStream stream, List<String> names) {
        PdfArray before = new PdfArray();
        for (String n : names.subList(0, names.size() - 1)) {
            before.add(new PdfName(n));
        }
        PdfArray beforeParms = null;
        if (reader.resolve(stream.getDictionary().get("DecodeParms")) instanceof PdfArray p) {
            beforeParms = new PdfArray(p.items().subList(0, Math.min(p.size(), names.size() - 1)));
        }
        return Filters.decode(stream.getData(), before, beforeParms);
    }

    /** The color space of a JPEG 2000 image whose own the PDF does not give, by components. */
    static final Map<Integer, String> SPACES = Map.of(1, "DeviceGray", 3, "DeviceRGB", 4, "DeviceCMYK");

    /**
     * What a JPEG 2000 image is, decoded; null if the stream is no such image, or a damaged one, or one of
     * indexes that decoding would scale.
     */
    static Jpx.Size jpxSize(PdfReader reader, PdfStream stream) {
        List<String> names = names(reader, stream.getDictionary());
        if (names.isEmpty() || !names.get(names.size() - 1).equals("JPXDecode")) {
            return null;
        }
        try {
            Jpx.Size size = Jpx.size(beforeCodec(reader, stream, names));
            String family = family(reader, stream.getDictionary().get("ColorSpace"));
            return size.exact() || !family.equals("Indexed") && !family.equals("I") ? size : null;
        } catch (PdfException e) {
            return null;
        }
    }

    /**
     * Whether an image's samples, decoded, are so many: false for an image whose own data (JPEG, JPEG 2000, JBIG2, fax)
     * has another size, number of components or of bits than the PDF says.
     */
    static boolean sized(PdfReader reader, PdfStream stream, long width, long height, int components, int bits) {
        List<String> names = names(reader, stream.getDictionary());
        try {
            switch (names.isEmpty() ? "" : names.get(names.size() - 1)) {
                case "DCTDecode":
                    int[] size = Jpeg.size(beforeCodec(reader, stream, names));
                    return bits == 8 && size[0] == width && size[1] == height && size[2] == components;
                case "JBIG2Decode":
                    long[] page = Jbig2.size(beforeCodec(reader, stream, names));
                    return bits == 1 && components == 1 && page[0] == width && page[1] == height;
                case "JPXDecode":
                    Jpx.Size jpx = jpxSize(reader, stream);
                    return jpx != null && jpx.width() == width && jpx.height() == height
                            && jpx.components() == components && jpx.bits() == bits;
                case "CCITTFaxDecode":
                    PdfObject parms = reader.resolve(stream.getDictionary().get("DecodeParms"));
                    if (parms instanceof PdfArray a) {
                        parms = a.size() >= names.size() ? reader.resolve(a.get(names.size() - 1)) : null;
                    }
                    long columns = 1728;
                    if (parms instanceof PdfDictionary d) {
                        if (d.entries().values().stream().anyMatch(v -> v instanceof PdfReference)) {
                            return false; // these are not read when decoding
                        }
                        columns = d.get("Columns") instanceof PdfInteger i ? i.getValue() : columns;
                    }
                    return bits == 1 && components == 1 && columns == width;
                default:
                    return true;
            }
        } catch (PdfException e) {
            return false;
        }
    }

    private static PageImage image(PdfReader reader, String name, PdfStream stream,
            Lookups lookups, boolean decode) {
        PdfDictionary d = stream.getDictionary();
        int width = intOf(reader, d, "Width", 0);
        int height = intOf(reader, d, "Height", 0);
        boolean mask = reader.resolve(d.get("ImageMask")) instanceof PdfBoolean b && b.getValue();
        int bits = mask ? 1 : intOf(reader, d, "BitsPerComponent", 8);
        List<String> names = names(reader, d);
        String last = names.isEmpty() ? null : names.get(names.size() - 1);
        String space = mask ? "ImageMask" : family(reader, d.get("ColorSpace"));
        try {
            if (last != null && CODECS.containsKey(last)) {
                boolean jbig2 = last.equals("JBIG2Decode");
                if (jbig2 || decode && !mask) {
                    byte[] png = decoded(reader, d, stream, width, height, jbig2 ? 1 : 8, mask, lookups);
                    if (png != null) {
                        return new PageImage(name, width, height, bits, space, last, "png", png);
                    }
                }
                byte[] data = beforeCodec(reader, stream, names);
                return new PageImage(name, width, height, bits, space, last, CODECS.get(last), data);
            }
            byte[] samples = lookups.decode(reader, stream, 8);
            byte[] png = png(reader, d, width, height, bits, mask, samples, lookups);
            return png != null ? new PageImage(name, width, height, bits, space, last, "png", png)
                    : new PageImage(name, width, height, bits, space, last, "raw", samples);
        } catch (PdfException e) {
            return new PageImage(name, width, height, bits, space, last, "raw", stream.getData());
        }
    }

    /** A JPEG, JPEG 2000 or JBIG2 image as PNG, or null to leave it as it is. */
    private static byte[] decoded(PdfReader reader, PdfDictionary d, PdfStream stream, int width, int height,
            int bits, boolean mask, Lookups lookups) {
        try {
            Jpx.Size jpx = jpxSize(reader, stream);
            if (jpx != null) {
                bits = jpx.bits();
                if (reader.resolve(d.get("ColorSpace")) instanceof PdfNull && SPACES.containsKey(jpx.components())) {
                    d = new PdfDictionary(d.entries()).put("ColorSpace", new PdfName(SPACES.get(jpx.components())));
                }
            }
            int[] found = components(reader, d.get("ColorSpace"));
            return sized(reader, stream, width, height, found != null ? found[1] : 1, bits)
                    ? png(reader, d, width, height, bits, mask, lookups.decode(reader, stream, bits), lookups) : null;
        } catch (PdfException e) {
            return null;
        }
    }

    private static String family(PdfReader reader, PdfObject value) {
        value = reader.resolve(value);
        if (value instanceof PdfArray a && a.size() > 0) {
            value = reader.resolve(a.get(0));
        }
        return value instanceof PdfName n ? n.getValue() : "";
    }

    /** A color space as {kind (0 gray, 1 rgb, 2 cmyk), components}, or null if not one this converts. */
    private static int[] components(PdfReader reader, PdfObject value) {
        value = reader.resolve(value);
        switch (family(reader, value)) {
            case "DeviceGray", "CalGray", "G":
                return new int[] {0, 1};
            case "DeviceRGB", "CalRGB", "RGB":
                return new int[] {1, 3};
            case "DeviceCMYK", "CMYK":
                return new int[] {2, 4};
            case "ICCBased":
                if (value instanceof PdfArray a && a.size() > 1 && reader.resolve(a.get(1)) instanceof PdfStream p) {
                    return switch (intOf(reader, p.getDictionary(), "N", 0)) {
                        case 1 -> new int[] {0, 1};
                        case 3 -> new int[] {1, 3};
                        case 4 -> new int[] {2, 4};
                        default -> null;
                    };
                }
                return null;
            default:
                return null;
        }
    }

    private static final int GRAY = 0;
    private static final int RGB = 1;
    private static final int CMYK = 2;
    private static final int INDEXED = 3;

    private static byte[] png(PdfReader reader, PdfDictionary d, int width, int height, int bits, boolean mask,
            byte[] samples, Lookups lookups) {
        if (width <= 0 || height <= 0 || (bits != 1 && bits != 2 && bits != 4 && bits != 8 && bits != 16)) {
            return null;
        }
        PdfObject space = reader.resolve(d.get("ColorSpace"));
        byte[] palette = null;
        int kind;
        int n;
        String family = family(reader, space);
        if (mask) {
            kind = GRAY;
            n = 1;
        } else if ((family.equals("Indexed") || family.equals("I")) && space instanceof PdfArray a && a.size() == 4) {
            int[] base = components(reader, a.get(1));
            PdfObject hival = reader.resolve(a.get(2));
            PdfObject lookup = reader.resolve(a.get(3));
            if (base == null || !(hival instanceof PdfInteger h) || bits > 8) {
                return null;
            }
            byte[] table;
            if (lookup instanceof PdfStream st) {
                table = lookups.table(reader, st);
            } else {
                table = lookup instanceof PdfString s ? s.getValue() : new byte[0];
            }
            int count = (int) Math.min(Math.max(h.getValue(), 0), (1 << bits) - 1) + 1;
            byte[] entries = Arrays.copyOf(table, count * base[1]);
            palette = Arrays.copyOf(rgb(base[0], entries, count, 1, 8), 3 << bits); // entries past hival: black
            kind = INDEXED;
            n = 1;
        } else {
            int[] found = components(reader, space);
            if (found == null) {
                return null;
            }
            kind = found[0];
            n = found[1];
        }
        long rowLong = ((long) width * n * bits + 7) / 8;
        if (rowLong * height > Filters.MAX_DECODED_SIZE || width > MAX_COLUMNS || height > MAX_ROWS) {
            return null;
        }
        int row = (int) rowLong;
        lookups.decoded += 64L * height + Math.max(0, row * height - samples.length);
        samples = Arrays.copyOf(samples, row * height); // short data: zeros

        int maximum = (1 << bits) - 1;
        if (reader.resolve(d.get("Decode")) instanceof PdfArray decode && decode.size() >= 2 * n) {
            double[] values = new double[2 * n];
            boolean numbers = true;
            for (int i = 0; i < 2 * n; i++) {
                PdfObject v = reader.resolve(decode.get(i));
                if (v instanceof PdfInteger iv) {
                    values[i] = iv.getValue();
                } else if (v instanceof PdfReal rv) {
                    values[i] = rv.getValue();
                } else {
                    numbers = false;
                }
            }
            boolean identity = true;
            boolean inverted = true;
            for (int c = 0; c < n; c++) {
                identity &= values[2 * c] == 0.0 && values[2 * c + 1] == (kind == INDEXED ? maximum : 1.0);
                inverted &= values[2 * c] == 1.0 && values[2 * c + 1] == 0.0;
            }
            if (numbers && !identity) {
                if (kind == INDEXED) { // Decode maps to an index (8.9.5.2)
                    int[][] tables = new int[1][maximum + 1];
                    for (int v = 0; v <= maximum; v++) {
                        double x = values[0] + v * (values[1] - values[0]) / maximum + 0.5;
                        tables[0][v] = (int) Math.min(maximum, Math.max(0, Math.floor(x)));
                    }
                    samples = map(samples, width, height, 1, bits, bits, tables);
                } else if (inverted) { // exact at the same depth
                    int[][] tables = new int[n][maximum + 1];
                    for (int c = 0; c < n; c++) {
                        for (int v = 0; v <= maximum; v++) {
                            tables[c][v] = maximum - v;
                        }
                    }
                    samples = map(samples, width, height, n, bits, bits, tables);
                } else { // anything else: written with 8 bits a component (16 stays 16)
                    int outBits = bits == 16 ? 16 : 8;
                    if (bits < 8 && !lookups.room((long) width * n * height)) {
                        return null;
                    }
                    int top = (1 << outBits) - 1;
                    int[][] tables = new int[n][maximum + 1];
                    for (int c = 0; c < n; c++) {
                        double low = values[2 * c];
                        double high = values[2 * c + 1];
                        for (int v = 0; v <= maximum; v++) {
                            double x = (low + v * (high - low) / maximum) * top + 0.5;
                            tables[c][v] = (int) Math.min(top, Math.max(0, Math.floor(x)));
                        }
                    }
                    samples = map(samples, width, height, n, bits, outBits, tables);
                    bits = outBits;
                    row = (width * n * bits + 7) / 8;
                }
            }
        }
        // A stencil mask paints where its sample is 0 (with the default Decode [0 1]): as gray,
        // painted is black, 0, so its samples are already the gray values.

        if (kind == GRAY) {
            return writePng(width, height, bits, 0, null, samples, row);
        }
        if (kind == INDEXED) {
            return writePng(width, height, bits, 3, palette, samples, row);
        }
        if (kind == RGB && bits >= 8) {
            return writePng(width, height, bits, 2, null, samples, row);
        }
        // RGB of 1, 2 or 4 bits, and CMYK: 8-bit RGB.
        if (!lookups.room(width * 3L * height)) {
            return null;
        }
        return writePng(width, height, 8, 2, null, rgb(kind, samples, width, height, bits), width * 3);
    }

    /** Fills {@code out} with the samples of a row. */
    private static void unpack(byte[] data, int offset, int[] out, int bits) {
        if (bits == 8) {
            for (int i = 0; i < out.length; i++) {
                out[i] = data[offset + i] & 0xFF;
            }
        } else if (bits == 16) {
            for (int i = 0; i < out.length; i++) {
                out[i] = (data[offset + 2 * i] & 0xFF) << 8 | data[offset + 2 * i + 1] & 0xFF;
            }
        } else {
            for (int i = 0, bit = 0; i < out.length; i++, bit += bits) {
                out[i] = data[offset + (bit >> 3)] >> 8 - bits - (bit & 7) & (1 << bits) - 1;
            }
        }
    }

    /** Each sample through its component's table, from {@code bits} to {@code outBits} a sample. */
    private static byte[] map(byte[] samples, int width, int height, int n, int bits, int outBits, int[][] tables) {
        int row = (width * n * bits + 7) / 8;
        int outRow = (width * n * outBits + 7) / 8;
        byte[] out = new byte[outRow * height];
        int[] values = new int[width * n];
        for (int y = 0; y < height; y++) {
            unpack(samples, y * row, values, bits);
            int base = y * outRow;
            for (int i = 0; i < values.length; i++) {
                int v = tables[i % n][values[i]];
                if (outBits == 8) {
                    out[base + i] = (byte) v;
                } else if (outBits == 16) {
                    out[base + 2 * i] = (byte) (v >> 8);
                    out[base + 2 * i + 1] = (byte) v;
                } else {
                    int perByte = 8 / outBits;
                    out[base + i / perByte] |= (byte) (v << (8 - outBits * (i % perByte + 1)));
                }
            }
        }
        return out;
    }

    /**
     * Rows of colors as 8-bit RGB; CMYK without color management: each of R, G and B is (1 - C)(1 - K) and so on.
     */
    private static byte[] rgb(int kind, byte[] samples, int width, int height, int bits) {
        int n = kind == GRAY ? 1 : kind == RGB ? 3 : 4;
        int row = (width * n * bits + 7) / 8;
        int maximum = (1 << bits) - 1;
        byte[] out = new byte[3 * width * height];
        int[] v = new int[width * n];
        int at = 0;
        for (int y = 0; y < height; y++) {
            unpack(samples, y * row, v, bits);
            if (bits != 8) {
                for (int i = 0; i < v.length; i++) {
                    v[i] = bits == 16 ? v[i] >> 8 : v[i] * 255 / maximum;
                }
            }
            for (int x = 0; x < v.length; x += n) {
                int light = kind == CMYK ? 255 - v[x + 3] : 0;
                for (int i = 0; i < 3; i++) {
                    out[at++] = (byte) (kind == GRAY ? v[x] : kind == RGB ? v[x + i]
                            : ((255 - v[x + i]) * light + 127) / 255);
                }
            }
        }
        return out;
    }

    private static void chunk(ByteArrayOutputStream out, String kind, byte[] data) {
        byte[] type = kind.getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        out.writeBytes(java.nio.ByteBuffer.allocate(4).putInt(data.length).array());
        out.writeBytes(type);
        out.writeBytes(data);
        CRC32 crc = new CRC32();
        crc.update(type);
        crc.update(data);
        out.writeBytes(java.nio.ByteBuffer.allocate(4).putInt((int) crc.getValue()).array());
    }

    /** A PNG (ISO/IEC 15948) of rows already in PNG sample order, each with filter type 0. */
    private static byte[] writePng(int width, int height, int bits, int colorType, byte[] palette, byte[] samples,
            int row) {
        ByteArrayOutputStream raw = new ByteArrayOutputStream();
        for (int y = 0; y < height; y++) {
            raw.write(0);
            raw.write(samples, y * row, row);
        }
        Deflater deflater = new Deflater(6);
        deflater.setInput(raw.toByteArray());
        deflater.finish();
        ByteArrayOutputStream idat = new ByteArrayOutputStream();
        byte[] buffer = new byte[65536];
        while (!deflater.finished()) {
            idat.write(buffer, 0, deflater.deflate(buffer));
        }
        deflater.end();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.writeBytes(new byte[] {(byte) 0x89, 'P', 'N', 'G', '\r', '\n', 0x1A, '\n'});
        chunk(out, "IHDR", java.nio.ByteBuffer.allocate(13).putInt(width).putInt(height).put((byte) bits)
                .put((byte) colorType).put((byte) 0).put((byte) 0).put((byte) 0).array());
        if (palette != null) {
            chunk(out, "PLTE", palette);
        }
        chunk(out, "IDAT", idat.toByteArray());
        chunk(out, "IEND", new byte[0]);
        return out.toByteArray();
    }
}
