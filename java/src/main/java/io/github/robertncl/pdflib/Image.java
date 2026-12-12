package io.github.robertncl.pdflib;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.zip.Deflater;

/**
 * An image to draw on pages: JPEG or PNG (ISO 32000-1:2008, 8.9 and 11.6.5.3).
 *
 * <p>JPEG data is embedded unchanged with the DCTDecode filter. PNG data without an
 * alpha channel is embedded unchanged too, as FlateDecode with the PNG predictor.
 * PNGs with an alpha channel or a transparent palette are decoded so that the alpha
 * can go in a separate soft mask; both parts are then compressed again.
 */
public final class Image {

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
        throw new ImageFormatException("not a JPEG or PNG image");
    }

    @Override
    public String toString() {
        return "Image(" + width + "x" + height + ")";
    }

    private static PdfDictionary imageDict(int width, int height, PdfObject colorSpace, int bits) {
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
        if (header[12] != 0) {
            throw new PdfUnsupportedException("interlaced PNG is not supported");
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

        PdfDictionary parms = new PdfDictionary().put("Predictor", 15).put("Colors", channels)
                .put("BitsPerComponent", depth).put("Columns", w);
        boolean hasAlpha = colorType == 4 || colorType == 6 || (colorType == 3 && transparency != null);
        if (!hasAlpha) {
            // Embed the PNG's own compressed data; the PNG predictor undoes its row filters.
            PdfDictionary d = imageDict(w, h, colorSpace, depth);
            d.put("Filter", new PdfName("FlateDecode"));
            d.put("DecodeParms", parms);
            if (transparency != null) { // color key masking (8.9.6.4)
                int samples = transparency.length / 2;
                if (samples != (colorType == 0 ? 1 : 3)) {
                    throw new ImageFormatException("malformed PNG transparency chunk");
                }
                PdfArray mask = new PdfArray();
                for (int i = 0; i < samples; i++) {
                    int v = u16(transparency, i * 2);
                    mask.add(v).add(v);
                }
                d.put("Mask", mask);
            }
            return new Image(w, h, new PdfStream(idat.toArray(), d), null);
        }

        // The alpha has to be split out, so the data is inflated here. Bound the work by
        // what the declared size needs (one filter byte per row) so a small, highly
        // compressed file cannot claim gigabytes.
        long rowLength = ((long) channels * depth * w + 7) / 8;
        long expected = (rowLength + 1) * h;
        if (expected > Filters.MAX_DECODED_SIZE) {
            throw new ImageFormatException("PNG image is too large to separate its alpha (" + w + "x" + h + ")");
        }
        byte[] pixels;
        try {
            // Data past what the size needs is ignored, as libpng does, and never inflated.
            pixels = Filters.applyPredictor(Filters.inflatePrefix(idat.toArray(), (int) expected), parms);
        } catch (PdfSyntaxException e) {
            throw new ImageFormatException("corrupt PNG image data: " + e.getMessage());
        }
        if (pixels.length < rowLength * h) {
            throw new ImageFormatException("PNG image data is too short");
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
