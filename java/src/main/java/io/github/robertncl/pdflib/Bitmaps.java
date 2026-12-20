package io.github.robertncl.pdflib;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * GIF (GIF89a specification) and BMP (Windows bitmap) images, decoded and compressed again: palette
 * images as indexed color, others as RGB. A GIF's first frame is taken, at its own size; its
 * transparent color becomes a color key mask. A BMP's alpha channel, if it has one that is not all
 * opaque, becomes a soft mask. Both are bounded by their declared size, like PNGs, and never read
 * past the end of the data.
 */
final class Bitmaps {

    private Bitmaps() {
    }

    private static PdfDictionary indexed(int width, int height, byte[] palette) {
        PdfDictionary d = Image.imageDict(width, height, PdfArray.of(new PdfName("Indexed"), new PdfName("DeviceRGB"),
                palette.length / 3 - 1, new PdfString(palette, true)), 8);
        d.put("Filter", new PdfName("FlateDecode"));
        return d;
    }

    private static void checkSize(long width, long height, int bytesPerPixel, String kind) {
        if (width <= 0 || height <= 0) {
            throw new ImageFormatException(kind + " image has no pixels");
        }
        if (width * height * bytesPerPixel > Filters.MAX_DECODED_SIZE) {
            throw new ImageFormatException(kind + " image is too large to decode (" + width + "x" + height + ")");
        }
    }

    private static int u8(byte[] data, int pos) {
        return data[pos] & 0xFF;
    }

    private static int le16(byte[] data, int pos) {
        return u8(data, pos) | u8(data, pos + 1) << 8;
    }

    private static long le32(byte[] data, int pos) {
        return le16(data, pos) | (long) le16(data, pos + 2) << 16;
    }

    // -- GIF ----------------------------------------------------------------

    /** The most pixels one byte of LZW data can give: a code has 3 bits or more, and stands for 4096 pixels at most. */
    static final long GIF_PIXELS_PER_BYTE = 4096L * 8 / 3;

    /** Missing pixels are 0, but not so many that a few bytes could claim the largest image. */
    private static void checkGifData(long width, long height, int length) {
        if (width * height > length * GIF_PIXELS_PER_BYTE + 4096) {
            throw new ImageFormatException("GIF image data is too short for a " + width + "x" + height + " image");
        }
    }

    /** The data sub-blocks from {@code pos} joined, and the position after their terminator. */
    private static byte[] subBlocks(byte[] data, int[] pos) {
        Parser.ByteBuilder out = new Parser.ByteBuilder();
        int p = pos[0];
        while (p < data.length) {
            int size = u8(data, p++);
            if (size == 0) {
                pos[0] = p;
                return out.toArray();
            }
            if (p + size > data.length) {
                throw new ImageFormatException("truncated GIF data");
            }
            out.add(data, p, size);
            p += size;
        }
        throw new ImageFormatException("truncated GIF data");
    }

    /**
     * Decodes GIF LZW (codes packed from the least significant bit) to {@code count} indexes; codes
     * past them are ignored and missing ones are 0.
     */
    static byte[] lzw(byte[] data, int minSize, int count) {
        byte[] out = new byte[count];
        int n = 0;
        int clear = 1 << minSize;
        int end = clear + 1;
        // The table as prefix codes and last bytes, with each entry's first byte and length.
        int[] prefix = new int[4096];
        byte[] last = new byte[4096];
        byte[] first = new byte[4096];
        int[] length = new int[4096];
        for (int i = 0; i < clear; i++) {
            last[i] = (byte) i;
            first[i] = (byte) i;
            length[i] = 1;
        }
        int next = clear + 2;
        int size = minSize + 1;
        int previous = -1;
        int bits = 0;
        int nbits = 0;
        for (byte b : data) {
            bits |= (b & 0xFF) << nbits;
            nbits += 8;
            while (nbits >= size) {
                int code = bits & ((1 << size) - 1);
                bits >>>= size;
                nbits -= size;
                if (code == clear) {
                    next = clear + 2;
                    size = minSize + 1;
                    previous = -1;
                    continue;
                }
                if (code == end) {
                    return out;
                }
                int entry;
                if (code < next) {
                    entry = code;
                    if (previous >= 0 && next < 4096) {
                        prefix[next] = previous;
                        last[next] = first[code];
                        first[next] = first[previous];
                        length[next] = length[previous] + 1;
                        next++;
                    }
                } else if (code == next && previous >= 0) {
                    if (next < 4096) {
                        prefix[next] = previous;
                        last[next] = first[previous];
                        first[next] = first[previous];
                        length[next] = length[previous] + 1;
                        next++;
                    }
                    entry = code;
                } else {
                    throw new ImageFormatException("corrupt GIF image data");
                }
                // Write the entry backwards from its last byte, keeping what fits.
                int len = length[entry];
                int at = n + len - 1;
                for (int c = entry; ; c = prefix[c]) {
                    if (at < count) {
                        out[at] = last[c];
                    }
                    if (length[c] == 1) {
                        break;
                    }
                    at--;
                }
                n += len;
                if (n >= count) {
                    return out;
                }
                previous = entry;
                if (next == 1 << size && size < 12) {
                    size++;
                }
            }
        }
        return out;
    }

    static Image gif(byte[] data) {
        if (data.length < 13) {
            throw new ImageFormatException("truncated GIF header");
        }
        int flags = u8(data, 10);
        int pos = 13;
        byte[] palette = new byte[0];
        if ((flags & 0x80) != 0) {
            int size = 3 << ((flags & 7) + 1);
            if (pos + size > data.length) {
                throw new ImageFormatException("truncated GIF color table");
            }
            palette = Arrays.copyOfRange(data, pos, pos + size);
            pos += size;
        }
        Integer transparent = null;
        while (pos < data.length) {
            int kind = u8(data, pos++);
            if (kind == 0x3B) { // trailer
                break;
            }
            if (kind == 0x21) { // extension: label, then sub-blocks
                if (pos >= data.length) {
                    break;
                }
                int label = u8(data, pos);
                int[] at = {pos + 1};
                byte[] body = subBlocks(data, at);
                pos = at[0];
                if (label == 0xF9 && body.length >= 4) { // graphic control
                    transparent = (body[0] & 1) != 0 ? Integer.valueOf(body[3] & 0xFF) : null;
                }
                continue;
            }
            if (kind != 0x2C) {
                throw new ImageFormatException(String.format("unknown GIF block 0x%02x", kind));
            }
            if (pos + 9 > data.length) {
                throw new ImageFormatException("truncated GIF image descriptor");
            }
            int width = le16(data, pos + 4);
            int height = le16(data, pos + 6);
            int imageFlags = u8(data, pos + 8);
            pos += 9;
            if ((imageFlags & 0x80) != 0) {
                int size = 3 << ((imageFlags & 7) + 1);
                if (pos + size > data.length) {
                    throw new ImageFormatException("truncated GIF color table");
                }
                palette = Arrays.copyOfRange(data, pos, pos + size);
                pos += size;
            }
            if (palette.length == 0) {
                throw new ImageFormatException("GIF image has no color table");
            }
            checkSize(width, height, 1, "GIF");
            if (pos >= data.length) {
                throw new ImageFormatException("truncated GIF image data");
            }
            int minSize = u8(data, pos);
            if (minSize < 2 || minSize > 8) {
                throw new ImageFormatException("bad GIF LZW code size " + minSize);
            }
            int[] at = {pos + 1};
            byte[] body = subBlocks(data, at);
            checkGifData(width, height, body.length);
            byte[] indexes = lzw(body, minSize, width * height);
            if ((imageFlags & 0x40) != 0) { // interlaced: rows 0, 8, ...; 4, 12, ...; 2, 6, ...; 1, 3, ...
                byte[] ordered = new byte[indexes.length];
                int i = 0;
                for (int[] pass : new int[][] {{0, 8}, {4, 8}, {2, 4}, {1, 2}}) {
                    for (int y = pass[0]; y < height; y += pass[1]) {
                        System.arraycopy(indexes, i * width, ordered, y * width, width);
                        i++;
                    }
                }
                indexes = ordered;
            }
            PdfDictionary d = indexed(width, height, palette);
            if (transparent != null) {
                d.put("Mask", PdfArray.of(transparent, transparent)); // color key masking (8.9.6.4)
            }
            return new Image(width, height, new PdfStream(Image.deflate(indexes), d), null);
        }
        throw new ImageFormatException("GIF has no image");
    }

    // -- BMP ----------------------------------------------------------------

    static Image bmp(byte[] data) {
        if (data.length < 26) {
            throw new ImageFormatException("truncated BMP header");
        }
        long offset = le32(data, 10);
        long header = le32(data, 14);
        if (!(header == 12 || header == 40 || header == 52 || header == 56 || header == 108 || header == 124)
                || data.length < 14 + header) {
            throw new ImageFormatException("unsupported BMP header size " + header);
        }
        long width;
        long height;
        int bits;
        long compression;
        long used;
        if (header == 12) {
            width = le16(data, 18);
            height = le16(data, 20);
            bits = le16(data, 24);
            compression = 0;
            used = 0;
        } else {
            width = (int) le32(data, 18);
            height = (int) le32(data, 22);
            bits = le16(data, 28);
            compression = le32(data, 30);
            used = le32(data, 46);
        }
        boolean topDown = height < 0;
        height = Math.abs(height);
        if (bits != 1 && bits != 4 && bits != 8 && bits != 16 && bits != 24 && bits != 32) {
            throw new ImageFormatException("unsupported BMP bit depth " + bits);
        }
        if (!(compression == 0 || compression == 1 || compression == 2 || compression == 3 || compression == 6)
                || (compression == 1 && bits != 8) || (compression == 2 && bits != 4)
                || ((compression == 3 || compression == 6) && bits != 16 && bits != 32)) {
            throw new ImageFormatException("unsupported BMP compression " + compression + " at " + bits + " bits");
        }
        checkSize(width, height, 3, "BMP");
        int w = (int) width;
        int h = (int) height;

        // Channel masks: in the header from version 2 on, else after it for BITFIELDS.
        long[] masks = null;
        if (bits == 16 || bits == 32) {
            if (compression == 3 || compression == 6) {
                int at = header >= 52 ? 54 : (int) (14 + header);
                int count = header >= 56 || compression == 6 ? 4 : 3;
                if (data.length < at + 4 * count) {
                    throw new ImageFormatException("truncated BMP channel masks");
                }
                masks = new long[4];
                for (int i = 0; i < count; i++) {
                    masks[i] = le32(data, at + 4 * i);
                }
            } else if (bits == 16) {
                masks = new long[] {0x7C00, 0x03E0, 0x001F, 0};
            } else {
                masks = new long[] {0xFF0000, 0x00FF00, 0x0000FF, 0};
            }
        }

        byte[] palette = null;
        if (bits <= 8) {
            int entry = header == 12 ? 3 : 4;
            int at = (int) (14 + header);
            long wanted = Math.min(Math.min(used != 0 ? used : 1L << bits, 1L << bits), 256);
            int count = (int) Math.min(wanted, Math.max(0, (data.length - at) / entry));
            if (count == 0) {
                throw new ImageFormatException("BMP palette is missing");
            }
            palette = new byte[3 * count];
            for (int i = 0; i < count; i++) {
                palette[3 * i] = data[at + i * entry + 2];
                palette[3 * i + 1] = data[at + i * entry + 1];
                palette[3 * i + 2] = data[at + i * entry];
            }
        }

        if (offset > data.length) {
            throw new ImageFormatException("BMP pixel data is missing");
        }
        int start = (int) offset;
        // Each row's bytes (or, for palette images, one index a byte), from the top.
        List<byte[]> rows = new ArrayList<>(h);
        if (compression == 1 || compression == 2) {
            byte[] indexes = rle(data, start, w, h, bits);
            for (int y = 0; y < h; y++) {
                rows.add(Arrays.copyOfRange(indexes, y * w, (y + 1) * w));
            }
        } else {
            long stride = (width * bits + 31) / 32 * 4;
            if (data.length - start < stride * h) {
                throw new ImageFormatException("BMP pixel data is too short");
            }
            for (int y = 0; y < h; y++) {
                int from = (int) (start + y * stride);
                byte[] row = Arrays.copyOfRange(data, from, (int) (from + stride));
                rows.add(bits < 8 ? unpack(row, w, bits) : row);
            }
        }
        if (!topDown) {
            java.util.Collections.reverse(rows);
        }

        if (bits <= 8) {
            byte[] indexes = new byte[w * h];
            for (int y = 0; y < h; y++) {
                System.arraycopy(rows.get(y), 0, indexes, y * w, w);
            }
            return new Image(w, h, new PdfStream(Image.deflate(indexes), indexed(w, h, palette)), null);
        }

        byte[] color = new byte[w * h * 3];
        byte[] alpha = masks != null && masks[3] != 0 ? new byte[w * h] : null;
        if (bits == 24) {
            for (int y = 0; y < h; y++) {
                byte[] row = rows.get(y);
                for (int x = 0; x < w; x++) {
                    int o = (y * w + x) * 3;
                    color[o] = row[3 * x + 2];
                    color[o + 1] = row[3 * x + 1];
                    color[o + 2] = row[3 * x];
                }
            }
        } else {
            long[][] channels = new long[4][];
            for (int c = 0; c < 4; c++) {
                channels[c] = channel(masks[c]);
            }
            int size = bits / 8;
            int i = 0;
            for (int y = 0; y < h; y++) {
                byte[] row = rows.get(y);
                for (int x = 0; x < w; x++) {
                    long value = size == 2 ? le16(row, 2 * x) : le32(row, 4 * x);
                    for (int c = 0; c < 3; c++) {
                        color[3 * i + c] = (byte) scaled(value, channels[c]);
                    }
                    if (alpha != null) {
                        alpha[i] = (byte) scaled(value, channels[3]);
                    }
                    i++;
                }
            }
        }
        PdfDictionary d = Image.imageDict(w, h, new PdfName("DeviceRGB"), 8);
        d.put("Filter", new PdfName("FlateDecode"));
        PdfStream smask = null;
        if (alpha != null && !allOpaque(alpha)) {
            PdfDictionary soft = Image.imageDict(w, h, new PdfName("DeviceGray"), 8);
            soft.put("Filter", new PdfName("FlateDecode"));
            smask = new PdfStream(Image.deflate(alpha), soft);
        }
        return new Image(w, h, new PdfStream(Image.deflate(color), d), smask);
    }

    private static boolean allOpaque(byte[] alpha) {
        for (byte a : alpha) {
            if (a != (byte) 255) {
                return false;
            }
        }
        return true;
    }

    /** A channel mask's mask, shift and largest value. */
    private static long[] channel(long mask) {
        if (mask == 0) {
            return new long[] {0, 0, 0};
        }
        int shift = Long.numberOfTrailingZeros(mask);
        return new long[] {mask, shift, mask >>> shift};
    }

    /** A channel of {@code value}, scaled to 0..255 and rounded (0 if the channel is absent). */
    private static int scaled(long value, long[] channel) {
        long top = channel[2];
        if (top == 0) {
            return 0;
        }
        return (int) ((((value & channel[0]) >>> channel[1]) * 255 + top / 2) / top);
    }

    /** A row of 1- or 4-bit indexes as one byte each. */
    private static byte[] unpack(byte[] row, int width, int bits) {
        byte[] out = new byte[width];
        int perByte = 8 / bits;
        int ones = (1 << bits) - 1;
        for (int x = 0; x < width; x++) {
            int b = row[x / perByte] & 0xFF;
            out[x] = (byte) ((b >> (8 - bits * (x % perByte + 1))) & ones);
        }
        return out;
    }

    /**
     * Decodes RLE8 or RLE4 to one index a byte, rows from the bottom; pixels not set are 0, and
     * pixels outside the image are dropped.
     */
    private static byte[] rle(byte[] data, int start, int width, int height, int bits) {
        byte[] out = new byte[width * height];
        long x = 0;
        long y = 0;
        int pos = start;
        int n = data.length;
        while (pos + 1 < n && y < height) {
            int count = u8(data, pos);
            int value = u8(data, pos + 1);
            pos += 2;
            if (count != 0) { // a run: one index (RLE8) or two alternating (RLE4)
                int a = bits == 4 ? value >> 4 : value;
                int b = bits == 4 ? value & 15 : value;
                for (int k = 0; k < count; k++) {
                    if (x < width) {
                        out[(int) (y * width + x)] = (byte) ((k & 1) == 0 ? a : b);
                    }
                    x++;
                }
            } else if (value == 0) { // end of line
                x = 0;
                y++;
            } else if (value == 1) { // end of bitmap
                break;
            } else if (value == 2) { // delta
                if (pos + 1 >= n) {
                    break;
                }
                x += u8(data, pos);
                y += u8(data, pos + 1);
                pos += 2;
            } else { // an absolute run of `value` indexes, padded to a 16-bit boundary
                int length = bits == 8 ? value : (value + 1) / 2;
                int available = Math.max(0, Math.min(length, n - pos));
                int chunk = pos;
                pos += length + (length & 1);
                for (int k = 0; k < value; k++) {
                    int index;
                    if (bits == 8) {
                        index = k < available ? u8(data, chunk + k) : 0;
                    } else {
                        index = (k >> 1) < available ? (u8(data, chunk + (k >> 1)) >> ((k & 1) != 0 ? 0 : 4)) & 15 : 0;
                    }
                    if (x < width) {
                        out[(int) (y * width + x)] = (byte) index;
                    }
                    x++;
                }
            }
        }
        return out;
    }
}
