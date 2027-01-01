package io.github.robertncl.pdflib;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.zip.DataFormatException;
import java.util.zip.Inflater;

/**
 * Stream filters (decoding), from ISO 32000-1:2008 section 7.4.
 *
 * <p>Supported: FlateDecode and LZWDecode (with PNG and TIFF predictors),
 * ASCIIHexDecode, ASCII85Decode, RunLengthDecode, CCITTFaxDecode, DCTDecode, JBIG2Decode and JPXDecode,
 * and BrotliDecode, which the PDF Association adds to PDF 2.0;
 * Crypt passes data through, because the reader decrypts streams before decoding them. Others throw
 * {@link PdfUnsupportedException}: see {@link PageImage} for getting those images out as they are.
 * {@link #flateEncode} compresses data for writing.
 */
public final class Filters {

    public static final List<String> SUPPORTED_FILTERS =
            List.of("FlateDecode", "LZWDecode", "ASCIIHexDecode", "ASCII85Decode", "RunLengthDecode",
                    "CCITTFaxDecode", "DCTDecode", "JBIG2Decode", "JPXDecode", "BrotliDecode");

    /**
     * The most bytes one filter may produce (256 MiB). A few kilobytes of Flate data can
     * expand to gigabytes, so decoding stops here instead of exhausting memory on a hostile
     * file. Pass a different limit to {@link #decode(byte[], PdfObject, PdfObject, int)}.
     */
    public static final int MAX_DECODED_SIZE = 256 * 1024 * 1024;

    /** The most filters a stream may have. Files use one or two; many streams can share an array of thousands. */
    public static final int MAX_FILTERS = 32;

    // Full names and the abbreviations allowed in inline images (8.9.7).
    private static final Map<String, String> ALIASES = Map.of(
            "Fl", "FlateDecode",
            "AHx", "ASCIIHexDecode",
            "A85", "ASCII85Decode",
            "RL", "RunLengthDecode",
            "LZW", "LZWDecode",
            "DCT", "DCTDecode",
            "CCF", "CCITTFaxDecode");

    private static final List<String> PREDICTOR_KEYS = List.of("Predictor", "Colors", "BitsPerComponent", "Columns");

    private Filters() {
    }

    /**
     * Applies a stream's filters, in order, to {@code data}.
     *
     * @param filters the stream's Filter entry (a name or an array of names), or null
     * @param parms the stream's DecodeParms entry (a dictionary, or an array with one
     *     dictionary or null per filter), or null. Both must already be resolved, and so must the
     *     JBIG2Globals stream of JBIG2Decode's.
     */
    public static byte[] decode(byte[] data, PdfObject filters, PdfObject parms) {
        return decode(data, filters, parms, MAX_DECODED_SIZE);
    }

    /**
     * Like {@link #decode(byte[], PdfObject, PdfObject)}, but throws
     * {@link PdfSyntaxException} if any filter would produce more than {@code maxSize} bytes.
     */
    public static byte[] decode(byte[] data, PdfObject filters, PdfObject parms, int maxSize) {
        return decodeWith(data, filters, parms, maxSize, entry -> entry instanceof PdfStream s
                ? new Jbig2.Shared(decode(s.getData(), s.getDictionary().get("Filter"),
                        s.getDictionary().get("DecodeParms"), maxSize), maxSize)
                : null);
    }

    /** The same, with a function for what a {@code JBIG2Globals} entry defines. */
    static byte[] decodeWith(byte[] data, PdfObject filters, PdfObject parms, int maxSize,
            Function<PdfObject, Jbig2.Shared> shared) {
        List<PdfObject> names = asList(filters);
        if (names.size() > MAX_FILTERS) {
            throw new PdfSyntaxException("a stream has more than " + MAX_FILTERS + " filters");
        }
        List<PdfObject> parmList = asList(parms);
        for (int i = 0; i < names.size(); i++) {
            if (!(names.get(i) instanceof PdfName)) {
                throw new PdfSyntaxException("filter is not a name: " + names.get(i));
            }
            PdfObject parm = i < parmList.size() ? parmList.get(i) : null;
            data = decodeOne(data, ((PdfName) names.get(i)).getValue(),
                    parm instanceof PdfDictionary ? (PdfDictionary) parm : null, maxSize, shared);
        }
        return data;
    }

    private static List<PdfObject> asList(PdfObject value) {
        if (value == null || value instanceof PdfNull) {
            return List.of();
        }
        if (value instanceof PdfArray) {
            return ((PdfArray) value).items();
        }
        return List.of(value);
    }

    private static byte[] decodeOne(byte[] data, String name, PdfDictionary parms, int maxSize,
            Function<PdfObject, Jbig2.Shared> shared) {
        name = ALIASES.getOrDefault(name, name);
        switch (name) {
            case "FlateDecode":
                return applyPredictor(checkSize(inflate(data, maxSize + 1L), maxSize), parms);
            case "ASCIIHexDecode":
                return asciiHex(data);
            case "ASCII85Decode":
                return ascii85(data, maxSize);
            case "RunLengthDecode":
                return runLength(data, maxSize);
            case "LZWDecode":
                return applyPredictor(lzw(data, intParm(parms, "EarlyChange", 1), maxSize), parms);
            case "Crypt": // decryption has already happened in the reader (7.4.10)
                return data;
            case "CCITTFaxDecode": // 7.4.6, Table 11
                return Ccitt.decode(data, intParm(parms, "K", 0), boolParm(parms, "EndOfLine", false),
                        boolParm(parms, "EncodedByteAlign", false), intParm(parms, "Columns", 1728),
                        intParm(parms, "Rows", 0), boolParm(parms, "EndOfBlock", true),
                        boolParm(parms, "BlackIs1", false), maxSize);
            case "DCTDecode": // 7.4.8, Table 13
                return Jpeg.decode(data, parms != null && parms.get("ColorTransform") instanceof PdfInteger t
                        ? Integer.valueOf(t.getValue() == 0 ? 0 : t.getValue() == 1 ? 1 : 2) : null, maxSize);
            case "JBIG2Decode": // 7.4.7, Table 12
                return Jbig2.decode(data, parms != null ? shared.apply(parms.get("JBIG2Globals")) : null, maxSize);
            case "JPXDecode": // 7.4.9
                return Jpx.decode(data, maxSize);
            case "BrotliDecode": // with the parameters of FlateDecode
                if (parms != null) {
                    for (Map.Entry<String, PdfObject> entry : parms.entries().entrySet()) {
                        if (!PREDICTOR_KEYS.contains(entry.getKey())
                                && (entry.getValue() instanceof PdfReference || entry.getValue() instanceof PdfStream)) {
                            throw new PdfUnsupportedException(
                                    "BrotliDecode data with a dictionary of their own are not supported yet");
                        }
                    }
                }
                return applyPredictor(Brotli.decode(data, maxSize), parms);
            default:
                throw new PdfUnsupportedException("the " + name + " filter is not supported yet");
        }
    }

    /** Compresses data for a FlateDecode stream (zlib format, RFC 1950). */
    public static byte[] flateEncode(byte[] data) {
        java.util.zip.Deflater deflater = new java.util.zip.Deflater(6);
        try {
            deflater.setInput(data);
            deflater.finish();
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream(data.length / 2 + 64);
            byte[] buffer = new byte[16384];
            while (!deflater.finished()) {
                out.write(buffer, 0, deflater.deflate(buffer));
            }
            return out.toByteArray();
        } finally {
            deflater.end();
        }
    }

    /**
     * LZWDecode (7.4.4.2): codes of 9 to 12 bits, most significant bit first; 256 clears the
     * table and 257 ends the data. With EarlyChange 1 (the default) codes grow a bit one entry
     * before the table needs it.
     *
     * <p>Each new table entry is one byte longer than an entry already written out, so the work is
     * bounded by the output, which {@code maxSize} caps.
     */
    static byte[] lzw(byte[] data, int earlyChange, int maxSize) {
        int early = earlyChange == 0 ? 0 : 1;
        byte[][] table = new byte[4096][];
        for (int i = 0; i < 256; i++) {
            table[i] = new byte[] {(byte) i};
        }
        int size = 258;
        Parser.ByteBuilder out = new Parser.ByteBuilder();
        int width = 9;
        byte[] previous = null;
        int buffer = 0;
        int bits = 0;
        for (byte value : data) {
            buffer = (buffer << 8) | (value & 0xFF);
            bits += 8;
            while (bits >= width) {
                bits -= width;
                int code = buffer >>> bits;
                buffer &= (1 << bits) - 1;
                if (code == 256) {
                    size = 258;
                    width = 9;
                    previous = null;
                    continue;
                }
                if (code == 257) {
                    return out.toArray();
                }
                byte[] entry;
                byte[] added = null;
                if (code < size) {
                    entry = table[code];
                    if (previous != null) {
                        added = concat(previous, entry[0]);
                    }
                } else if (code == size && previous != null) {
                    entry = concat(previous, previous[0]);
                    added = entry;
                } else {
                    throw new PdfSyntaxException("corrupt LZWDecode data: code " + code + " is not in the table");
                }
                if (added != null && size < 4096) {
                    table[size++] = added; // full: no entries are added until the next clear
                }
                out.add(entry, 0, entry.length);
                if (out.size() > maxSize) {
                    throw tooLarge(maxSize);
                }
                previous = entry;
                if (size < 4096 && size + early >= 1 << width && width < 12) {
                    width++;
                }
            }
        }
        return out.toArray(); // data that ends without code 257, as damaged files do
    }

    private static byte[] concat(byte[] head, byte last) {
        byte[] result = java.util.Arrays.copyOf(head, head.length + 1);
        result[head.length] = last;
        return result;
    }

    private static PdfSyntaxException tooLarge(int maxSize) {
        return new PdfSyntaxException("decoded stream data exceeds " + maxSize + " bytes");
    }

    private static byte[] checkSize(byte[] data, int maxSize) {
        if (data.length > maxSize) {
            throw tooLarge(maxSize);
        }
        return data;
    }

    /**
     * At most {@code limit} bytes of zlib data (RFC 1950); what comes after them is ignored.
     *
     * <p>Damaged files need what can be read: of data that is cut off, all there is; of data with a mistake in
     * it, such as a wrong checksum at the end, what the bytes before the one with the mistake give.
     *
     * @throws PdfSyntaxException if that is nothing
     */
    static byte[] inflate(byte[] data, long limit) {
        // zlib does not say how far it got, so it gets small pieces, and then single bytes of the one that fails.
        int single = data.length; // from here on
        byte[] buffer = new byte[8192];
        while (true) {
            Inflater inflater = new Inflater();
            Parser.ByteBuilder out = new Parser.ByteBuilder();
            int position = 0;
            int good = 0; // what the pieces before the last give
            try {
                while (position < data.length && out.size() < limit && !inflater.finished()) {
                    int size = position < single ? Math.min(4096, data.length - position) : 1;
                    good = out.size();
                    inflater.setInput(data, position, size);
                    int count = 1;
                    while (count > 0 && out.size() < limit) {
                        count = inflater.inflate(buffer, 0, (int) Math.min(buffer.length, limit - out.size()));
                        out.add(buffer, 0, count);
                    }
                    if (inflater.needsDictionary()) {
                        throw new DataFormatException("it needs a preset dictionary");
                    }
                    position += size;
                }
                return out.toArray();
            } catch (DataFormatException e) {
                if (position < single) {
                    single = position;
                } else if (good == 0) {
                    throw new PdfSyntaxException("corrupt FlateDecode data: " + e.getMessage());
                } else {
                    return Arrays.copyOf(out.toArray(), good);
                }
            } finally {
                inflater.end();
            }
        }
    }

    private static boolean boolParm(PdfDictionary parms, String key, boolean defaultValue) {
        PdfObject value = parms == null ? null : parms.get(key);
        return value instanceof PdfBoolean b ? b.getValue() : defaultValue;
    }

    static String canonicalName(String name) {
        return ALIASES.getOrDefault(name, name);
    }

    private static int intParm(PdfDictionary parms, String key, int defaultValue) {
        PdfObject value = parms == null ? null : parms.get(key);
        if (value instanceof PdfInteger) {
            long v = ((PdfInteger) value).getValue();
            return v > Integer.MAX_VALUE || v < Integer.MIN_VALUE ? -1 : (int) v;
        }
        return defaultValue;
    }

    /** Undoes a FlateDecode/LZWDecode predictor (7.4.4.4, Table 8). */
    public static byte[] applyPredictor(byte[] data, PdfDictionary parms) {
        int predictor = intParm(parms, "Predictor", 1);
        if (predictor == 1) {
            return data;
        }
        int colors = intParm(parms, "Colors", 1);
        int bits = intParm(parms, "BitsPerComponent", 8);
        int columns = intParm(parms, "Columns", 1);
        if (colors < 1 || colors > 32 || (bits != 1 && bits != 2 && bits != 4 && bits != 8 && bits != 16)
                || columns < 1 || columns > (1 << 24)) {
            throw new PdfSyntaxException("invalid predictor parameters");
        }
        int rowLength = (int) (((long) colors * bits * columns + 7) / 8);
        int bpp = Math.max(1, (colors * bits + 7) / 8); // bytes per complete pixel

        if (predictor == 2) {
            return tiffPredictor(data, rowLength, colors, bits);
        }
        if (predictor >= 10 && predictor <= 15) {
            return pngPredictor(data, rowLength, bpp);
        }
        throw new PdfSyntaxException("unknown predictor " + predictor);
    }

    private static byte[] tiffPredictor(byte[] data, int rowLength, int colors, int bits) {
        if (bits != 8) {
            throw new PdfUnsupportedException(
                    "TIFF predictor with " + bits + " bits per component is not supported yet");
        }
        byte[] out = java.util.Arrays.copyOf(data, data.length - data.length % rowLength);
        for (int row = 0; row < out.length; row += rowLength) {
            for (int i = row + colors; i < row + rowLength; i++) {
                out[i] = (byte) (out[i] + out[i - colors]);
            }
        }
        return out;
    }

    /** Each row starts with a byte naming its PNG filter type (0-4). */
    private static byte[] pngPredictor(byte[] data, int rowLength, int bpp) {
        int stride = rowLength + 1;
        int rows = data.length / stride;
        byte[] out = new byte[rows * rowLength];
        for (int r = 0; r < rows; r++) {
            int kind = data[r * stride] & 0xFF;
            int src = r * stride + 1;
            int dst = r * rowLength;
            int prev = dst - rowLength; // the previous row's start in out, or negative for the first
            for (int i = 0; i < rowLength; i++) {
                int raw = data[src + i] & 0xFF;
                int left = i >= bpp ? out[dst + i - bpp] & 0xFF : 0;
                int up = prev >= 0 ? out[prev + i] & 0xFF : 0;
                int upLeft = prev >= 0 && i >= bpp ? out[prev + i - bpp] & 0xFF : 0;
                int value;
                switch (kind) {
                    case 0: value = raw; break;
                    case 1: value = raw + left; break;
                    case 2: value = raw + up; break;
                    case 3: value = raw + ((left + up) >> 1); break;
                    case 4: value = raw + paeth(left, up, upLeft); break;
                    default: throw new PdfSyntaxException("unknown PNG filter type " + kind);
                }
                out[dst + i] = (byte) value;
            }
        }
        return out;
    }

    private static int paeth(int a, int b, int c) {
        int p = a + b - c;
        int pa = Math.abs(p - a);
        int pb = Math.abs(p - b);
        int pc = Math.abs(p - c);
        if (pa <= pb && pa <= pc) {
            return a;
        }
        return pb <= pc ? b : c;
    }

    private static byte[] asciiHex(byte[] data) {
        Parser.ByteBuilder out = new Parser.ByteBuilder();
        int high = -1;
        for (byte b : data) {
            int c = b & 0xFF;
            if (c == '>') {
                break;
            }
            if (Parser.isWhitespace(c)) {
                continue;
            }
            int value = Character.digit(c, 16);
            if (value < 0 || c > 'f') {
                throw new PdfSyntaxException("invalid character '" + (char) c + "' in ASCIIHexDecode data");
            }
            if (high < 0) {
                high = value;
            } else {
                out.add(high * 16 + value);
                high = -1;
            }
        }
        if (high >= 0) {
            out.add(high * 16);
        }
        return out.toArray();
    }

    private static byte[] ascii85(byte[] data, int maxSize) {
        Parser.ByteBuilder out = new Parser.ByteBuilder();
        int start = 0;
        while (start < data.length && Parser.isWhitespace(data[start] & 0xFF)) {
            start++;
        }
        if (start + 1 < data.length && data[start] == '<' && data[start + 1] == '~') {
            start += 2;
        } else {
            start = 0;
        }
        List<Integer> group = new ArrayList<>(5);
        for (int i = start; i < data.length; i++) {
            int c = data[i] & 0xFF;
            if (Parser.isWhitespace(c)) {
                continue;
            }
            if (c == '~') { // starts the '~>' end marker
                break;
            }
            if (c == 'z') { // stands for four zero bytes
                if (!group.isEmpty()) {
                    throw new PdfSyntaxException("'z' inside an ASCII85 group");
                }
                out.add(0);
                out.add(0);
                out.add(0);
                out.add(0);
                if (out.size() > maxSize) { // checked as it goes: 'z' turns 1 byte into 4
                    throw tooLarge(maxSize);
                }
                continue;
            }
            if (c < '!' || c > 'u') {
                throw new PdfSyntaxException("invalid character '" + (char) c + "' in ASCII85Decode data");
            }
            group.add(c - '!');
            if (group.size() == 5) {
                ascii85Group(group, 4, out);
                group.clear();
                if (out.size() > maxSize) {
                    throw tooLarge(maxSize);
                }
            }
        }
        if (!group.isEmpty()) {
            if (group.size() == 1) {
                throw new PdfSyntaxException("ASCII85 data ends with a single character");
            }
            int count = group.size() - 1;
            while (group.size() < 5) {
                group.add(84);
            }
            ascii85Group(group, count, out);
        }
        return checkSize(out.toArray(), maxSize);
    }

    private static void ascii85Group(List<Integer> group, int count, Parser.ByteBuilder out) {
        long value = 0;
        for (int digit : group) {
            value = value * 85 + digit;
        }
        if (value > 0xFFFFFFFFL) {
            throw new PdfSyntaxException("ASCII85 group out of range");
        }
        for (int i = 0; i < count; i++) {
            out.add((int) (value >>> (24 - 8 * i)) & 0xFF);
        }
    }

    private static byte[] runLength(byte[] data, int maxSize) {
        Parser.ByteBuilder out = new Parser.ByteBuilder();
        int i = 0;
        int n = data.length;
        while (i < n) {
            int length = data[i++] & 0xFF;
            if (length == 128) { // end of data
                break;
            }
            if (length < 128) {
                int count = Math.min(length + 1, n - i);
                out.add(data, i, count);
                i += length + 1;
            } else {
                if (i >= n) {
                    break;
                }
                for (int k = 0; k < 257 - length; k++) {
                    out.add(data[i]);
                }
                i++;
            }
            if (out.size() > maxSize) {
                throw tooLarge(maxSize);
            }
        }
        return out.toArray();
    }
}
