package io.github.robertncl.pdflib;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.function.Function;

/**
 * Parses PDF objects from bytes (ISO 32000-1:2008, sections 7.2 and 7.3).
 *
 * <p>The parser accepts a few common deviations from the spec, as other readers
 * do: a stream keyword followed by a lone CR, a stream whose Length is wrong,
 * and a missing {@code endobj}.
 */
public final class Parser {

    /** Arrays and dictionaries nested deeper than this are rejected, so hostile input cannot exhaust the stack. */
    public static final int MAX_DEPTH = 256;

    /** An indirect object as parsed: {@code n g obj ... endobj}. */
    public record IndirectObject(int number, int generation, PdfObject object) {
    }

    private final byte[] data;
    private final Function<PdfReference, PdfObject> resolve;
    private int pos;
    private int depth;

    public Parser(byte[] data) {
        this(data, 0, null);
    }

    public Parser(byte[] data, int pos) {
        this(data, pos, null);
    }

    /**
     * @param resolve looks up a stream's Length when it is an indirect reference;
     *     without it, such streams are delimited by searching for {@code endstream}
     */
    public Parser(byte[] data, int pos, Function<PdfReference, PdfObject> resolve) {
        this.data = data;
        this.pos = pos;
        this.resolve = resolve;
    }

    public int getPosition() {
        return pos;
    }

    public void setPosition(int pos) {
        this.pos = pos;
    }

    static boolean isWhitespace(int c) {
        return c == 0 || c == '\t' || c == '\n' || c == '\f' || c == '\r' || c == ' ';
    }

    static boolean isDelimiter(int c) {
        return c == '(' || c == ')' || c == '<' || c == '>' || c == '[' || c == ']'
                || c == '{' || c == '}' || c == '/' || c == '%';
    }

    static boolean isRegular(int c) {
        return !isWhitespace(c) && !isDelimiter(c);
    }

    private static int hexValue(int c) {
        if (c >= '0' && c <= '9') {
            return c - '0';
        }
        if (c >= 'a' && c <= 'f') {
            return c - 'a' + 10;
        }
        if (c >= 'A' && c <= 'F') {
            return c - 'A' + 10;
        }
        return -1;
    }

    private static boolean isDigits(String text) {
        if (text.isEmpty()) {
            return false;
        }
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c < '0' || c > '9') {
                return false;
            }
        }
        return true;
    }

    PdfSyntaxException error(String message) {
        return new PdfSyntaxException(message, pos);
    }

    private int at(int index) {
        return data[index] & 0xFF;
    }

    // -- lexical level ---------------------------------------------------

    /** Skips white-space characters and comments. */
    public void skipWhitespace() {
        int n = data.length;
        while (pos < n) {
            int c = at(pos);
            if (isWhitespace(c)) {
                pos++;
            } else if (c == '%') {
                while (pos < n && at(pos) != '\n' && at(pos) != '\r') {
                    pos++;
                }
            } else {
                break;
            }
        }
    }

    public boolean atEnd() {
        skipWhitespace();
        return pos >= data.length;
    }

    /** Reads a run of regular characters (a number or keyword); empty if none. */
    public String readToken() {
        skipWhitespace();
        int start = pos;
        while (pos < data.length && isRegular(at(pos))) {
            pos++;
        }
        return new String(data, start, pos - start, StandardCharsets.ISO_8859_1);
    }

    public void expectKeyword(String keyword) {
        int start = pos;
        String token = readToken();
        if (!token.equals(keyword)) {
            throw new PdfSyntaxException("expected '" + keyword + "', found '" + clip(token) + "'", start);
        }
    }

    public long readInt() {
        int start = pos;
        String token = readToken();
        String digits = token.startsWith("+") || token.startsWith("-") ? token.substring(1) : token;
        if (!isDigits(digits)) {
            throw new PdfSyntaxException("expected an integer, found '" + clip(token) + "'", start);
        }
        try {
            return Long.parseLong(token);
        } catch (NumberFormatException e) {
            throw new PdfSyntaxException("integer out of range: " + clip(token), start);
        }
    }

    private static String clip(String token) {
        return token.length() > 20 ? token.substring(0, 20) : token;
    }

    // -- objects -----------------------------------------------------------

    /** Parses one direct object (which may be an {@code n g R} reference). */
    public PdfObject parseObject() {
        skipWhitespace();
        if (pos >= data.length) {
            throw error("unexpected end of data");
        }
        int c = at(pos);
        switch (c) {
            case '/':
                return parseName();
            case '(':
                return parseLiteralString();
            case '<':
                if (pos + 1 < data.length && at(pos + 1) == '<') {
                    return parseDictionary();
                }
                return parseHexString();
            case '[':
                return parseArray();
            default:
                if (isDelimiter(c)) {
                    throw error("unexpected '" + (char) c + "'");
                }
                return parseTokenObject();
        }
    }

    private PdfObject parseTokenObject() {
        int start = pos;
        String token = readToken();
        switch (token) {
            case "true":
                return PdfBoolean.TRUE;
            case "false":
                return PdfBoolean.FALSE;
            case "null":
                return PdfNull.INSTANCE;
            default:
                break;
        }
        PdfObject number = parseNumber(token);
        if (number == null) {
            throw new PdfSyntaxException("unexpected '" + clip(token) + "'", start);
        }
        if (number instanceof PdfInteger && ((PdfInteger) number).getValue() > 0) {
            PdfReference ref = tryReference(((PdfInteger) number).getValue());
            if (ref != null) {
                return ref;
            }
        }
        return number;
    }

    /** After an integer, looks ahead for {@code g R}; rewinds if it is not there. */
    private PdfReference tryReference(long number) {
        int saved = pos;
        String generation = readToken();
        if (isDigits(generation) && generation.length() <= 5 && Integer.parseInt(generation) <= 65535
                && readToken().equals("R") && number <= Integer.MAX_VALUE) {
            return new PdfReference((int) number, Integer.parseInt(generation));
        }
        pos = saved;
        return null;
    }

    /** Parses {@code [+-]digits[.digits]}: either side of the point may be empty, not both. */
    static PdfObject parseNumber(String token) {
        String body = token.startsWith("+") || token.startsWith("-") ? token.substring(1) : token;
        int dot = body.indexOf('.');
        String whole = dot < 0 ? body : body.substring(0, dot);
        String fraction = dot < 0 ? "" : body.substring(dot + 1);
        if ((whole.isEmpty() && fraction.isEmpty())
                || (!whole.isEmpty() && !isDigits(whole))
                || (!fraction.isEmpty() && !isDigits(fraction))) {
            return null;
        }
        if (dot < 0) {
            try {
                return new PdfInteger(Long.parseLong(token));
            } catch (NumberFormatException e) {
                return new PdfReal(Double.parseDouble(token)); // too large for a 64-bit integer
            }
        }
        return new PdfReal(Double.parseDouble(token));
    }

    private PdfName parseName() {
        pos++; // skip '/'
        byte[] raw = new byte[16];
        int length = 0;
        while (pos < data.length && isRegular(at(pos))) {
            int c = at(pos);
            int value;
            if (c == '#' && pos + 2 < data.length && hexValue(at(pos + 1)) >= 0 && hexValue(at(pos + 2)) >= 0) {
                value = hexValue(at(pos + 1)) * 16 + hexValue(at(pos + 2));
                pos += 3;
            } else {
                value = c;
                pos++;
            }
            if (length == raw.length) {
                raw = Arrays.copyOf(raw, length * 2);
            }
            raw[length++] = (byte) value;
        }
        return new PdfName(decodeName(Arrays.copyOf(raw, length)));
    }

    /** Names are byte sequences, normally UTF-8. Other bytes are kept as Latin-1. */
    static String decodeName(byte[] raw) {
        try {
            return StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(raw))
                    .toString();
        } catch (CharacterCodingException e) {
            return new String(raw, StandardCharsets.ISO_8859_1);
        }
    }

    private PdfString parseLiteralString() {
        int n = data.length;
        int start = pos;
        pos++; // skip '('
        ByteBuilder out = new ByteBuilder();
        int depthOfParens = 1;
        while (true) {
            if (pos >= n) {
                throw new PdfSyntaxException("unterminated string", start);
            }
            int c = at(pos++);
            if (c == '\\') {
                if (pos >= n) {
                    throw new PdfSyntaxException("unterminated string", start);
                }
                int e = at(pos++);
                switch (e) {
                    case 'n': out.add('\n'); break;
                    case 'r': out.add('\r'); break;
                    case 't': out.add('\t'); break;
                    case 'b': out.add('\b'); break;
                    case 'f': out.add('\f'); break;
                    case '(': case ')': case '\\': out.add(e); break;
                    case '\r':
                        if (pos < n && at(pos) == '\n') {
                            pos++;
                        }
                        break;
                    case '\n':
                        break;
                    default:
                        if (e >= '0' && e <= '7') { // \ddd, one to three octal digits
                            int value = e - '0';
                            for (int i = 0; i < 2 && pos < n && at(pos) >= '0' && at(pos) <= '7'; i++) {
                                value = value * 8 + at(pos++) - '0';
                            }
                            out.add(value & 0xFF); // high-order overflow is ignored
                        } else {
                            out.add(e); // an unknown escape: the backslash is ignored
                        }
                }
            } else if (c == '(') {
                depthOfParens++;
                out.add(c);
            } else if (c == ')') {
                if (--depthOfParens == 0) {
                    return new PdfString(out.toArray());
                }
                out.add(c);
            } else if (c == '\r') { // any end-of-line marker reads as a single LF
                if (pos < n && at(pos) == '\n') {
                    pos++;
                }
                out.add('\n');
            } else {
                out.add(c);
            }
        }
    }

    private PdfString parseHexString() {
        int start = pos;
        pos++; // skip '<'
        ByteBuilder out = new ByteBuilder();
        int high = -1;
        while (true) {
            if (pos >= data.length) {
                throw new PdfSyntaxException("unterminated hex string", start);
            }
            int c = at(pos++);
            if (c == '>') {
                break;
            }
            int value = hexValue(c);
            if (value >= 0) {
                if (high < 0) {
                    high = value;
                } else {
                    out.add(high * 16 + value);
                    high = -1;
                }
            } else if (!isWhitespace(c)) {
                throw new PdfSyntaxException("invalid character '" + (char) c + "' in hex string", pos - 1);
            }
        }
        if (high >= 0) {
            out.add(high * 16); // a missing final digit is taken as 0
        }
        return new PdfString(out.toArray(), true);
    }

    private void enter() {
        if (++depth > MAX_DEPTH) {
            throw error("arrays and dictionaries nested too deeply");
        }
    }

    private PdfArray parseArray() {
        enter();
        int start = pos;
        pos++; // skip '['
        PdfArray array = new PdfArray();
        while (true) {
            skipWhitespace();
            if (pos >= data.length) {
                throw new PdfSyntaxException("unterminated array", start);
            }
            if (at(pos) == ']') {
                pos++;
                depth--;
                return array;
            }
            array.add(parseObject());
        }
    }

    private PdfDictionary parseDictionary() {
        enter();
        int start = pos;
        pos += 2; // skip '<<'
        PdfDictionary dictionary = new PdfDictionary();
        while (true) {
            skipWhitespace();
            if (pos >= data.length) {
                throw new PdfSyntaxException("unterminated dictionary", start);
            }
            if (at(pos) == '>' && pos + 1 < data.length && at(pos + 1) == '>') {
                pos += 2;
                depth--;
                return dictionary;
            }
            if (at(pos) != '/') {
                throw error("dictionary key is not a name");
            }
            PdfName key = parseName();
            dictionary.put(key.getValue(), parseObject());
        }
    }

    // -- indirect objects --------------------------------------------------

    /** Parses {@code n g obj ... endobj}. */
    public IndirectObject parseIndirect() {
        int start = pos;
        long number = readInt();
        long generation = readInt();
        if (number < 0 || number > Integer.MAX_VALUE || generation < 0 || generation > 65535) {
            throw new PdfSyntaxException("bad object number", start);
        }
        expectKeyword("obj");
        PdfObject obj = parseObject();
        int saved = pos;
        String token = readToken();
        if (token.equals("stream")) {
            if (!(obj instanceof PdfDictionary)) {
                throw new PdfSyntaxException("stream keyword after a non-dictionary", saved);
            }
            obj = parseStreamBody((PdfDictionary) obj);
            saved = pos;
            token = readToken();
        }
        if (!token.equals("endobj")) {
            pos = saved; // tolerate a missing endobj
        }
        return new IndirectObject((int) number, (int) generation, obj);
    }

    private PdfStream parseStreamBody(PdfDictionary dictionary) {
        int n = data.length;
        // The keyword is followed by CRLF or LF; a lone CR is tolerated.
        if (pos + 1 < n && at(pos) == '\r' && at(pos + 1) == '\n') {
            pos += 2;
        } else if (pos < n && (at(pos) == '\n' || at(pos) == '\r')) {
            pos++;
        }
        int start = pos;

        long length = declaredLength(dictionary);
        if (length >= 0 && length <= n - start) {
            int end = start + (int) length;
            Parser check = new Parser(data, end);
            if (check.readToken().equals("endstream")) {
                pos = check.pos;
                return new PdfStream(Arrays.copyOfRange(data, start, end), dictionary);
            }
        }

        // Length is missing or wrong: the data runs up to the endstream keyword.
        int found = indexOf(data, "endstream".getBytes(StandardCharsets.US_ASCII), start);
        if (found < 0) {
            throw new PdfSyntaxException("stream has no endstream", start);
        }
        int end = found;
        if (end > start && at(end - 1) == '\n') {
            end--;
            if (end > start && at(end - 1) == '\r') {
                end--;
            }
        } else if (end > start && at(end - 1) == '\r') {
            end--;
        }
        pos = found + "endstream".length();
        return new PdfStream(Arrays.copyOfRange(data, start, end), dictionary);
    }

    private long declaredLength(PdfDictionary dictionary) {
        PdfObject length = dictionary.get("Length");
        if (length instanceof PdfReference && resolve != null) {
            length = resolve.apply((PdfReference) length);
        }
        return length instanceof PdfInteger ? ((PdfInteger) length).getValue() : -1;
    }

    static int indexOf(byte[] haystack, byte[] needle, int from) {
        outer:
        for (int i = Math.max(0, from); i <= haystack.length - needle.length; i++) {
            for (int j = 0; j < needle.length; j++) {
                if (haystack[i + j] != needle[j]) {
                    continue outer;
                }
            }
            return i;
        }
        return -1;
    }

    static int lastIndexOf(byte[] haystack, byte[] needle, int from) {
        outer:
        for (int i = haystack.length - needle.length; i >= Math.max(0, from); i--) {
            for (int j = 0; j < needle.length; j++) {
                if (haystack[i + j] != needle[j]) {
                    continue outer;
                }
            }
            return i;
        }
        return -1;
    }

    /** A growable byte array. */
    static final class ByteBuilder {
        private byte[] bytes = new byte[32];
        private int size;

        void add(int b) {
            if (size == bytes.length) {
                bytes = Arrays.copyOf(bytes, size * 2);
            }
            bytes[size++] = (byte) b;
        }

        void add(byte[] values, int offset, int length) {
            while (size + length > bytes.length) {
                bytes = Arrays.copyOf(bytes, bytes.length * 2);
            }
            System.arraycopy(values, offset, bytes, size, length);
            size += length;
        }

        int size() {
            return size;
        }

        byte[] toArray() {
            return Arrays.copyOf(bytes, size);
        }
    }
}
