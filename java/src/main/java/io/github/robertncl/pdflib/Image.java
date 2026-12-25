package io.github.robertncl.pdflib;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.zip.Deflater;

/**
 * An image to draw on pages: JPEG, PNG, GIF or BMP (ISO 32000-1:2008, 8.9 and 11.6.5.3).
 *
 * <p>JPEG data is embedded unchanged with the DCTDecode filter. PNG data without an
 * alpha channel is embedded unchanged too, as FlateDecode with the PNG predictor.
 * PNGs with an alpha channel or a transparent palette are decoded so that the alpha
 * can go in a separate soft mask; both parts are then compressed again. GIF and BMP images are
 * decoded and compressed again (see {@code Bitmaps}).
 */
public final class Image {

    private static final int MAX_ROWS = 1 << 22; // of a PNG to decode: rows of a few bytes are slow

    private final int width;
    private final int height;
    private final PdfStream xobject;
    private final PdfStream smask;

    Image(int width, int height, PdfStream xobject, PdfStream smask) {
        this.width = width;
        this.height = height;
        this.xobject = xobject;
        this.smask = smask;
    }

    /** Width in pixels. */
    public int getWidth() {
        return width;
    }

    /** Height in pixels. */
    public int getHeight() {
        return height;
    }

    /** The image XObject (without its SMask entry, which is added when the document is written). */
    public PdfStream getXObject() {
        return xobject;
    }

    /** The soft mask holding the alpha channel, or null. */
    public PdfStream getSMask() {
        return smask;
    }

    public static Image open(Path path) throws IOException {
        return fromBytes(Files.readAllBytes(path));
    }

    public static Image fromBytes(byte[] data) {
        if (data.length >= 2 && (data[0] & 0xFF) == 0xFF && (data[1] & 0xFF) == 0xD8) {
            return jpeg(data);
        }
        byte[] signature = {(byte) 0x89, 'P', 'N', 'G', '\r', '\n', 0x1A, '\n'};
        if (data.length >= 8 && Arrays.equals(Arrays.copyOf(data, 8), signature)) {
            return png(data);
        }
        if (data.length >= 6 && (startsWith(data, "GIF87a") || startsWith(data, "GIF89a"))) {
            return Bitmaps.gif(data);
        }
        if (startsWith(data, "BM")) {
            return Bitmaps.bmp(data);
        }
        throw new ImageFormatException("not a JPEG, PNG, GIF or BMP image");
    }

    private static boolean startsWith(byte[] data, String prefix) {
        if (data.length < prefix.length()) {
            return false;
        }
        for (int i = 0; i < prefix.length(); i++) {
            if (data[i] != (byte) prefix.charAt(i)) {
                return false;
            }
        }
        return true;
    }

    @Override
    public String toString() {
        return "Image(" + width + "x" + height + ")";
    }

    static PdfDictionary imageDict(int width, int height, PdfObject colorSpace, int bits) {
        return new PdfDictionary()
                .put("Type", new PdfName("XObject"))
                .put("Subtype", new PdfName("Image"))
                .put("Width", width)
                .put("Height", height)
                .put("ColorSpace", colorSpace)
                .put("BitsPerComponent", bits);
    }

    private static int u16(byte[] data, int pos) {
        return ((data[pos] & 0xFF) << 8) | (data[pos + 1] & 0xFF);
    }

    private static long u32(byte[] data, int pos) {
        return ((long) u16(data, pos) << 16) | u16(data, pos + 2);
    }

    // -- JPEG ------------------------------------------------------------------

    private static boolean isSof(int marker) {
        // Start-of-frame markers (ITU T.81, Table B.1), excluding DHT, JPG and DAC.
        return marker >= 0xC0 && marker <= 0xCF && marker != 0xC4 && marker != 0xC8 && marker != 0xCC;
    }

    private static Image jpeg(byte[] data) {
        int pos = 2;
        boolean adobe = false;
        int n = data.length;
        while (pos + 4 <= n) {
            if ((data[pos] & 0xFF) != 0xFF) {
                throw new ImageFormatException("bad JPEG marker at byte " + pos);
            }
            int marker = data[pos + 1] & 0xFF;
            if (marker == 0xFF) { // fill byte
                pos++;
                continue;
            }
            if (marker == 0x01 || (marker >= 0xD0 && marker <= 0xD7)) { // markers without a length
                pos += 2;
                continue;
            }
            int length = u16(data, pos + 2);
            if (length < 2 || pos + 2 + length > n) {
                throw new ImageFormatException("truncated JPEG segment");
            }
            int seg = pos + 4;
            int segLength = length - 2;
            if (marker == 0xEE && segLength >= 5 && new String(data, seg, 5, java.nio.charset.StandardCharsets.ISO_8859_1).equals("Adobe")) {
                adobe = true;
            }
            if (isSof(marker)) {
                if (segLength < 6) {
                    throw new ImageFormatException("truncated JPEG frame header");
                }
                int precision = data[seg] & 0xFF;
                int height = u16(data, seg + 1);
                int width = u16(data, seg + 3);
                int components = data[seg + 5] & 0xFF;
                if (precision != 8) {
                    throw new PdfUnsupportedException(precision + "-bit JPEG is not supported");
                }
                if (width == 0 || height == 0) {
                    throw new PdfUnsupportedException("JPEG without its size in the frame header is not supported");
                }
                String space = switch (components) {
                    case 1 -> "DeviceGray";
                    case 3 -> "DeviceRGB";
                    case 4 -> "DeviceCMYK";
                    default -> throw new ImageFormatException("JPEG with " + components + " components");
                };
                PdfDictionary d = imageDict(width, height, new PdfName(space), 8);
                d.put("Filter", new PdfName("DCTDecode"));
                if (components == 4 && adobe) { // Adobe applications write CMYK JPEGs inverted.
                    d.put("Decode", PdfArray.of(1, 0, 1, 0, 1, 0, 1, 0));
                }
                return new Image(width, height, new PdfStream(data, d), null);
            }
            if (marker == 0xDA) { // start of scan before any frame header
                break;
            }
            pos += 2 + length;
        }
        throw new ImageFormatException("JPEG has no frame header");
    }

    // -- PNG -------------------------------------------------------------------

    private static int channels(int colorType) {
        return switch (colorType) {
            case 0, 3 -> 1;
            case 2 -> 3;
            case 4 -> 2;
            case 6 -> 4;
            default -> -1;
        };
    }

    private static boolean validDepth(int colorType, int depth) {
        return switch (colorType) {
            case 0 -> depth == 1 || depth == 2 || depth == 4 || depth == 8 || depth == 16;
            case 3 -> depth == 1 || depth == 2 || depth == 4 || depth == 8;
            default -> depth == 8 || depth == 16;
        };
    }

    private static Image png(byte[] data) {
        int pos = 8;
        byte[] header = null;
        byte[] palette = new byte[0];
        byte[] transparency = null;
        Parser.ByteBuilder idat = new Parser.ByteBuilder();
        while (pos + 8 <= data.length) {
            long length = u32(data, pos);
            String kind = new String(data, pos + 4, 4, java.nio.charset.StandardCharsets.ISO_8859_1);
            if (pos + 8 + length > data.length) {
                throw new ImageFormatException("truncated PNG chunk");
            }
            byte[] body = Arrays.copyOfRange(data, pos + 8, pos + 8 + (int) length);
            switch (kind) {
                case "IHDR":
                    if (length != 13) {
                        throw new ImageFormatException("bad PNG header");
                    }
                    header = body;
                    break;
                case "PLTE":
                    palette = body;
                    break;
                case "tRNS":
                    transparency = body;
                    break;
                case "IDAT":
                    idat.add(body, 0, body.length);
                    break;
                default:
                    break;
            }
            if (kind.equals("IEND")) {
                break;
            }
            pos += 12 + (int) length;
        }
        if (header == null || idat.size() == 0) {
            throw new ImageFormatException("PNG lacks a header or image data");
        }

        long width = u32(header, 0);
        long height = u32(header, 4);
        int depth = header[8] & 0xFF;
        int colorType = header[9] & 0xFF;
        int channels = channels(colorType);
        if (channels < 0 || header[10] != 0 || header[11] != 0 || width == 0 || height == 0
                || width > Integer.MAX_VALUE || height > Integer.MAX_VALUE) {
            throw new ImageFormatException("unsupported PNG header values");
        }
        if (!validDepth(colorType, depth)) {
            throw new ImageFormatException("bit depth " + depth + " is not valid for PNG color type " + colorType);
        }
        int interlace = header[12] & 0xFF;
        if (interlace > 1) {
            throw new ImageFormatException("unknown PNG interlace method " + interlace);
        }
        int w = (int) width;
        int h = (int) height;

        PdfObject colorSpace;
        if (colorType == 3) {
            if (palette.length == 0 || palette.length % 3 != 0) {
                throw new ImageFormatException("PNG palette is missing or malformed");
            }
            colorSpace = PdfArray.of(new PdfName("Indexed"), new PdfName("DeviceRGB"), palette.length / 3 - 1,
                    new PdfString(palette, true));
        } else if (colorType == 0 || colorType == 4) {
            colorSpace = new PdfName("DeviceGray");
        } else {
            colorSpace = new PdfName("DeviceRGB");
        }

        boolean hasAlpha = colorType == 4 || colorType == 6 || (colorType == 3 && transparency != null);
        PdfArray colorKey = null;
        if (transparency != null && !hasAlpha) { // color key masking (8.9.6.4)
            int samples = transparency.length / 2;
            if (samples != (colorType == 0 ? 1 : 3)) {
                throw new ImageFormatException("malformed PNG transparency chunk");
            }
            colorKey = new PdfArray();
            for (int i = 0; i < samples; i++) {
                int v = u16(transparency, i * 2);
                colorKey.add(v).add(v);
            }
        }
        if (!hasAlpha && interlace == 0) {
            // Embed the PNG's own compressed data; the PNG predictor undoes its row filters.
            PdfDictionary d = imageDict(w, h, colorSpace, depth);
            d.put("Filter", new PdfName("FlateDecode"));
            d.put("DecodeParms", predictor(channels, depth, w));
            if (colorKey != null) {
                d.put("Mask", colorKey);
            }
            return new Image(w, h, new PdfStream(idat.toArray(), d), null);
        }

        // The alpha has to be split out, or the passes put together, so the data is inflated
        // here. Bound the work by what the declared size needs (one filter byte per row) so a
        // small, highly compressed file cannot claim gigabytes.
        long rowLength = ((long) channels * depth * w + 7) / 8;
        List<int[]> passes = interlace == 1 ? adam7(w, h) : List.of(new int[] {0, 0, 1, 1, w, h});
        long expected = 0;
        for (int[] p : passes) {
            expected += (((long) channels * depth * p[4] + 7) / 8 + 1) * p[5];
        }
        long alphaSize = colorType == 3 && hasAlpha ? (long) w * h : 0; // a byte a pixel
        if (Math.max(Math.max(expected, rowLength * h), alphaSize) > Filters.MAX_DECODED_SIZE || h > MAX_ROWS) {
            throw new ImageFormatException("PNG image is too large to decode (" + w + "x" + h + ")");
        }
        byte[] pixels;
        try {
            // Data past what the size needs is ignored, as libpng does, and never inflated.
            byte[] raw = Filters.inflate(idat.toArray(), expected);
            pixels = unfilter(raw, passes, (int) rowLength, h, channels, depth);
        } catch (PdfSyntaxException e) {
            throw new ImageFormatException("corrupt PNG image data: " + e.getMessage());
        }
        if (!hasAlpha) {
            PdfDictionary d = imageDict(w, h, colorSpace, depth);
            d.put("Filter", new PdfName("FlateDecode"));
            if (colorKey != null) {
                d.put("Mask", colorKey);
            }
            return new Image(w, h, new PdfStream(deflate(pixels), d), null);
        }

        Parser.ByteBuilder color = new Parser.ByteBuilder();
        Parser.ByteBuilder alpha = new Parser.ByteBuilder();
        int colorBits;
        int alphaBits;
        if (colorType == 3) {
            int row = (int) rowLength;
            for (int y = 0; y < h; y++) {
                for (int x = 0; x < w; x++) {
                    int bit = x * depth;
                    int index = ((pixels[y * row + bit / 8] & 0xFF) >> (8 - depth - bit % 8)) & ((1 << depth) - 1);
                    alpha.add(index < transparency.length ? transparency[index] & 0xFF : 255);
                }
            }
            color.add(pixels, 0, row * h);
            colorBits = depth;
            alphaBits = 8;
        } else {
            int sample = depth / 8; // bytes per sample: 1 or 2
            int colorBytes = (channels - 1) * sample;
            int pixel = channels * sample;
            for (long start = 0; start < (long) w * h * pixel; start += pixel) {
                color.add(pixels, (int) start, colorBytes);
                alpha.add(pixels, (int) start + colorBytes, sample);
            }
            colorBits = depth;
            alphaBits = depth;
        }
        PdfDictionary d = imageDict(w, h, colorSpace, colorBits);
        d.put("Filter", new PdfName("FlateDecode"));
        PdfDictionary mask = imageDict(w, h, new PdfName("DeviceGray"), alphaBits);
        mask.put("Filter", new PdfName("FlateDecode"));
        return new Image(w, h, new PdfStream(deflate(color.toArray()), d), new PdfStream(deflate(alpha.toArray()), mask));
    }

    private static PdfDictionary predictor(int channels, int depth, int columns) {
        return new PdfDictionary().put("Predictor", 15).put("Colors", channels).put("BitsPerComponent", depth)
                .put("Columns", columns);
    }

    // The seven passes of Adam7: the first column and row of each, and the steps between them.
    private static final int[][] ADAM7 = {
        {0, 0, 8, 8}, {4, 0, 8, 8}, {0, 4, 4, 8}, {2, 0, 4, 4}, {0, 2, 2, 4}, {1, 0, 2, 2}, {0, 1, 1, 2}};

    /** The passes that hold pixels, as {x0, y0, dx, dy, pass width, pass height}. */
    private static List<int[]> adam7(int width, int height) {
        List<int[]> passes = new ArrayList<>();
        for (int[] p : ADAM7) {
            int pw = width > p[0] ? (width - p[0] + p[2] - 1) / p[2] : 0;
            int ph = height > p[1] ? (height - p[1] + p[3] - 1) / p[3] : 0;
            if (pw > 0 && ph > 0) {
                passes.add(new int[] {p[0], p[1], p[2], p[3], pw, ph});
            }
        }
        return passes;
    }

    /** Undoes the row filters of each pass and puts its pixels in place: the image's rows, packed. */
    private static byte[] unfilter(byte[] raw, List<int[]> passes, int rowLength, int height, int channels,
            int depth) {
        if (passes.size() == 1 && passes.get(0)[2] == 1) { // not interlaced: one pass of the whole image
            byte[] pixels = Filters.applyPredictor(raw, predictor(channels, depth, passes.get(0)[4]));
            if (pixels.length < (long) rowLength * height) {
                throw new ImageFormatException("PNG image data is too short");
            }
            return pixels.length == rowLength * height ? pixels : Arrays.copyOf(pixels, rowLength * height);
        }
        byte[] out = new byte[rowLength * height];
        int pos = 0;
        int bpp = channels * depth / 8; // bytes per pixel, for 8 and 16 bits
        for (int[] p : passes) {
            int x0 = p[0], y0 = p[1], dx = p[2], dy = p[3], pw = p[4], ph = p[5];
            int passRow = (channels * depth * pw + 7) / 8;
            int size = (passRow + 1) * ph;
            byte[] slice = Arrays.copyOfRange(raw, Math.min(pos, raw.length), Math.min(pos + size, raw.length));
            byte[] rows = Filters.applyPredictor(slice, predictor(channels, depth, pw));
            pos += size;
            if (rows.length < passRow * ph) {
                throw new ImageFormatException("PNG image data is too short");
            }
            for (int j = 0; j < ph; j++) {
                int source = j * passRow;
                int base = (y0 + j * dy) * rowLength;
                if (depth >= 8) {
                    for (int i = 0; i < pw; i++) {
                        System.arraycopy(rows, source + i * bpp, out, base + (x0 + i * dx) * bpp, bpp);
                    }
                } else { // one sample a pixel (gray or palette), several pixels a byte
                    int ones = (1 << depth) - 1;
                    for (int i = 0; i < pw; i++) {
                        int bit = i * depth;
                        int value = ((rows[source + (bit >> 3)] & 0xFF) >> (8 - depth - (bit & 7))) & ones;
                        int at = (x0 + i * dx) * depth;
                        out[base + (at >> 3)] |= (byte) (value << (8 - depth - (at & 7)));
                    }
                }
            }
        }
        return out;
    }

    static byte[] deflate(byte[] data) {
        Deflater deflater = new Deflater();
        deflater.setInput(data);
        deflater.finish();
        Parser.ByteBuilder out = new Parser.ByteBuilder();
        byte[] buffer = new byte[8192];
        while (!deflater.finished()) {
            int count = deflater.deflate(buffer);
            out.add(buffer, 0, count);
        }
        deflater.end();
        return out.toArray();
    }
}
