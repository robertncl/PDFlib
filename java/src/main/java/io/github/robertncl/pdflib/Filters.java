package io.github.robertncl.pdflib;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.zip.DataFormatException;
import java.util.zip.Inflater;

/**
 * Stream filters (decoding), from ISO 32000-1:2008 section 7.4.
 *
 * <p>Supported: FlateDecode (with PNG and TIFF predictors), ASCIIHexDecode,
 * ASCII85Decode and RunLengthDecode; Crypt passes data through, because the reader
 * decrypts streams before decoding them. Image codecs (DCTDecode, JPXDecode,
 * CCITTFaxDecode, JBIG2Decode) and LZWDecode throw {@link PdfUnsupportedException}.
 */
public final class Filters {

    public static final List<String> SUPPORTED_FILTERS =
            List.of("FlateDecode", "ASCIIHexDecode", "ASCII85Decode", "RunLengthDecode");

    /**
     * The most bytes one filter may produce (256 MiB). A few kilobytes of Flate data can
     * expand to gigabytes, so decoding stops here instead of exhausting memory on a hostile
     * file. Pass a different limit to {@link #decode(byte[], PdfObject, PdfObject, int)}.
     */
    public static final int MAX_DECODED_SIZE = 256 * 1024 * 1024;

    // Full names and the abbreviations allowed in inline images (8.9.7).
    private static final Map<String, String> ALIASES = Map.of(
            "Fl", "FlateDecode",
            "AHx", "ASCIIHexDecode",
            "A85", "ASCII85Decode",
            "RL", "RunLengthDecode",
            "LZW", "LZWDecode",
            "DCT", "DCTDecode",
            "CCF", "CCITTFaxDecode");

    private Filters() {
    }

    /**
     * Applies a stream's filters, in order, to {@code data}.
     *
     * @param filters the stream's Filter entry (a name or an array of names), or null
     * @param parms the stream's DecodeParms entry (a dictionary, or an array with one
     *     dictionary or null per filter), or null. Both must already be resolved.
     */
    public static byte[] decode(byte[] data, PdfObject filters, PdfObject parms) {
        return decode(data, filters, parms, MAX_DECODED_SIZE);
    }

    /**
     * Like {@link #decode(byte[], PdfObject, PdfObject)}, but throws
     * {@link PdfSyntaxException} if any filter would produce more than {@code maxSize} bytes.
     */
    public static byte[] decode(byte[] data, PdfObject filters, PdfObject parms, int maxSize) {
        List<PdfObject> names = asList(filters);
        List<PdfObject> parmList = asList(parms);
        for (int i = 0; i < names.size(); i++) {
            if (!(names.get(i) instanceof PdfName)) {
                throw new PdfSyntaxException("filter is not a name: " + names.get(i));
            }
            PdfObject parm = i < parmList.size() ? parmList.get(i) : null;
            data = decodeOne(data, ((PdfName) names.get(i)).getValue(),
                    parm instanceof PdfDictionary ? (PdfDictionary) parm : null, maxSize);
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

    private static byte[] decodeOne(byte[] data, String name, PdfDictionary parms, int maxSize) {
        name = ALIASES.getOrDefault(name, name);
        switch (name) {
            case "FlateDecode":
                return applyPredictor(flate(data, maxSize, false), parms);
            case "ASCIIHexDecode":
                return asciiHex(data);
            case "ASCII85Decode":
                return ascii85(data, maxSize);
            case "RunLengthDecode":
                return runLength(data, maxSize);
            case "Crypt": // decryption has already happened in the reader (7.4.10)
                return data;
            default:
                throw new PdfUnsupportedException("the " + name + " filter is not supported yet");
        }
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
     * Inflates at most {@code length} bytes of zlib data; anything after them is
     * ignored and never inflated.
     */
    static byte[] inflatePrefix(byte[] data, int length) {
        return flate(data, length, true);
    }

    private static byte[] flate(byte[] data, int maxSize, boolean truncate) {
        Inflater inflater = new Inflater();
        inflater.setInput(data);
        Parser.ByteBuilder out = new Parser.ByteBuilder();
        byte[] buffer = new byte[8192];
        try {
            // Returns what could be decoded from truncated data instead of failing,
            // which many damaged files need.
            while (!inflater.finished()) {
                int count = inflater.inflate(buffer);
                if (count == 0 && (inflater.needsInput() || inflater.needsDictionary())) {
                    break;
                }
                if (out.size() + (long) count > maxSize) {
                    if (!truncate) {
                        throw tooLarge(maxSize);
                    }
                    out.add(buffer, 0, maxSize - out.size());
                    break;
                }
                out.add(buffer, 0, count);
            }
        } catch (DataFormatException e) {
            throw new PdfSyntaxException("corrupt FlateDecode data: " + e.getMessage());
        } finally {
            inflater.end();
        }
        return out.toArray();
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
