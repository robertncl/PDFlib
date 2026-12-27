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
 * and a missing {@code endobj}. An object that is damaged otherwise is an error; the
 * reader then reads it once more and leaves out what makes no sense.
 */
public final class Parser {

    /** Arrays and dictionaries nested deeper than this are rejected, so hostile input cannot exhaust the stack. */
    public static final int MAX_DEPTH = 256;

    /** An indirect object as parsed: {@code n g obj ... endobj}. */
    public record IndirectObject(int number, int generation, PdfObject object) {
    }

    private final byte[] data;
    private final Function<PdfReference, PdfObject> resolve;
    private final int end;
    private int pos;
    private int depth;
    /**
     * How many more objects there may be in arrays and dictionaries, and escapes and parentheses in
     * strings and names: what has to be read piece by piece.
     */
    long left = Long.MAX_VALUE;
    /** Whether this is a content stream, or a CMap: words in an array that are not objects are left out. */
    boolean content;
    /** Whether to leave out what is not an object, for an object that cannot be read otherwise. */
    boolean lenient;
    /** Whether {@link #parseIndirect} came past the object's header. */
    boolean inObject;

    /** Reads again from {@code pos}, in lenient mode. What may still be read stays what is left. */
    void reset(int pos) {
        this.pos = pos;
        depth = 0;
        lenient = true;
    }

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
        this(data, pos, resolve, data.length);
    }

    /**
     * @param limit where the data ends for this parser. The reader sets it to the start of the
     *     next object, so that a damaged object, such as an unterminated string, cannot make each
     *     of many objects scan the rest of the file.
     */
    public Parser(byte[] data, int pos, Function<PdfReference, PdfObject> resolve, int limit) {
        this.data = data;
        this.pos = pos;
        this.resolve = resolve;
        this.end = Math.max(0, Math.min(limit, data.length));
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
        int n = end;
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
        return pos >= end;
    }

    /** Reads a run of regular characters (a number or keyword); empty if none. */
    public String readToken() {
        skipWhitespace();
        int start = pos;
        while (pos < end && isRegular(at(pos))) {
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
        if (pos >= end) {
            throw error("unexpected end of data");
        }
        int c = at(pos);
        switch (c) {
            case '/':
                return parseName();
            case '(':
                return parseLiteralString();
            case '<':
                if (pos + 1 < end && at(pos + 1) == '<') {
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
        if (number == OUT_OF_RANGE) {
            throw new PdfSyntaxException("number out of range: " + clip(token), start);
        }
        if (number instanceof PdfInteger && ((PdfInteger) number).getValue() > 0) {
            PdfReference ref = tryReference(((PdfInteger) number).getValue());
            if (ref != null) {
                return ref;
            }
        }
        return number;
    }

    /**
     * An object in an array of a content stream, or null for a word that is not one: an operator,
     * or a sign alone. There are no references.
     */
    private PdfObject parseWord() {
        String token = readToken();
        return switch (token) {
            case "true" -> PdfBoolean.TRUE;
            case "false" -> PdfBoolean.FALSE;
            case "null" -> PdfNull.INSTANCE;
            default -> {
                PdfObject number = parseNumber(token);
                yield number == OUT_OF_RANGE ? new PdfReal(0) : number;
            }
        };
    }

    /** Words that an array or a dictionary cannot go on after. */
    private static boolean isEndWord(String token) {
        return token.equals("endobj") || token.equals("stream") || token.equals("endstream");
    }

    private static int digits(String token, int from) {
        int to = from;
        while (to < token.length() && token.charAt(to) >= '0' && token.charAt(to) <= '9') {
            to++;
        }
        return to;
    }

    /**
     * In lenient mode: the object here, or null for something that is not one, which is passed over
     * unless it is a word that ends the object.
     */
    PdfObject parseDamaged() {
        skipWhitespace();
        if (pos >= end) {
            throw error("unexpected end of data");
        }
        int c = at(pos);
        if (c == '/' || c == '(' || c == '<' || c == '[') {
            return parseObject();
        }
        if (isDelimiter(c)) {
            pos++;
            return null;
        }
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
        if (isEndWord(token)) {
            pos = start;
            return null;
        }
        PdfObject number = parseNumber(token);
        if (number == null) { // one with something else around it, such as --5, 1.2.3 or 20endobj
            int from = 0;
            while (from < token.length() && (token.charAt(from) == '+' || token.charAt(from) == '-')) {
                from++;
            }
            int to = digits(token, from);
            if (to < token.length() && token.charAt(to) == '.') {
                to = digits(token, to + 1);
            }
            String digits = token.substring(from, to);
            if (digits.isEmpty() || digits.equals(".")) {
                return null;
            }
            if (to < token.length() && Character.toLowerCase(token.charAt(to)) >= 'a'
                    && Character.toLowerCase(token.charAt(to)) <= 'z') { // a word without white space before it
                pos = start + to;
            }
            number = parseNumber((token.substring(0, from).indexOf('-') >= 0 ? "-" : "") + digits);
        } else if (number instanceof PdfInteger integer && integer.getValue() > 0) {
            PdfReference ref = tryReference(integer.getValue());
            return ref != null ? ref : number;
        }
        return number == OUT_OF_RANGE ? new PdfReal(0) : number;
    }

    /** In lenient mode, whether an array or a dictionary ends here for want of its own end. */
    private boolean cutOff() {
        if (pos >= end) {
            return true;
        }
        int saved = pos;
        String token = at(saved) == 'e' || at(saved) == 's' ? readToken() : "";
        pos = saved;
        return isEndWord(token);
    }

    private boolean atDictionaryEnd() {
        return at(pos) == '>' && pos + 1 < end && at(pos + 1) == '>';
    }

    /** After an integer, looks ahead for {@code g R}; rewinds if it is not there. */
    private PdfReference tryReference(long number) {
        int saved = pos;
        String generation = readToken();
        if (lenient) { // the R may stick to the generation, or to what follows it
            int to = Math.min(5, digits(generation, 0));
            boolean attached = to < generation.length() && generation.charAt(to) == 'R';
            if (to > 0 && (attached || to == generation.length())
                    && Integer.parseInt(generation.substring(0, to)) <= 65535 && number <= Integer.MAX_VALUE) {
                int value = Integer.parseInt(generation.substring(0, to));
                if (attached) {
                    pos += to + 1 - generation.length();
                    return new PdfReference((int) number, value);
                }
                skipWhitespace();
                if (pos < end && at(pos) == 'R') {
                    pos++;
                    return new PdfReference((int) number, value);
                }
            }
            pos = saved;
            return null;
        }
        if (isDigits(generation) && generation.length() <= 5 && Integer.parseInt(generation) <= 65535
                && readToken().equals("R") && number <= Integer.MAX_VALUE) {
            return new PdfReference((int) number, Integer.parseInt(generation));
        }
        pos = saved;
        return null;
    }

    /** What {@link #parseNumber} returns for a number too large for a double. */
    static final PdfObject OUT_OF_RANGE = PdfNull.INSTANCE;

    /**
     * Parses {@code [+-]digits[.digits]}: either side of the point may be empty, not both.
     * Returns null if the token is not a number, and {@link #OUT_OF_RANGE} if it is too large
     * for a double.
     */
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
                // too large for a 64-bit integer: read as a real, below
            }
        }
        double value = Double.parseDouble(token);
        return Double.isFinite(value) ? new PdfReal(value) : OUT_OF_RANGE;
    }

    private PdfName parseName() {
        int start = pos;
        pos++; // skip '/'
        byte[] raw = new byte[16];
        int length = 0;
        boolean nullByte = false;
        while (pos < end && isRegular(at(pos))) {
            int c = at(pos);
            int value;
            if (c == '#') {
                count();
            }
            if (c == '#' && pos + 2 < end && hexValue(at(pos + 1)) >= 0 && hexValue(at(pos + 2)) >= 0) {
                value = hexValue(at(pos + 1)) * 16 + hexValue(at(pos + 2));
                pos += 3;
            } else {
                value = c;
                pos++;
            }
            if (value == 0 && lenient) {
                continue;
            }
            if (length == raw.length) {
                raw = Arrays.copyOf(raw, length * 2);
            }
            nullByte |= value == 0;
            raw[length++] = (byte) value;
        }
        if (nullByte) {
            throw new PdfSyntaxException("a name cannot contain a null byte (#00)", start);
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
        int n = end;
        int start = pos;
        pos++; // skip '('
        ByteBuilder out = new ByteBuilder();
        int depthOfParens = 1;
        while (true) {
            if (pos >= n) {
                throw new PdfSyntaxException("unterminated string", start);
            }
            int c = at(pos++);
            if (c == ')' && depthOfParens == 1) {
                return new PdfString(out.toArray());
            }
            if (c == '\\' || c == '(' || c == ')' || c == '\r') {
                count();
            }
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
                depthOfParens--;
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
            if (pos >= end) {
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
            } else if (!isWhitespace(c) && !lenient) {
                throw new PdfSyntaxException("invalid character '" + (char) c + "' in hex string", pos - 1);
            }
        }
        if (high >= 0) {
            out.add(high * 16); // a missing final digit is taken as 0
        }
        return new PdfString(out.toArray(), true);
    }

    void count() {
        if (--left < 0) {
            throw error("too much to read piece by piece");
        }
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
            if (lenient && (cutOff() || atDictionaryEnd())) {
                depth--;
                return array;
            }
            if (pos >= end) {
                throw new PdfSyntaxException("unterminated array", start);
            }
            int c = at(pos);
            if (c == ']') {
                pos++;
                depth--;
                return array;
            }
            count();
            if (lenient) {
                PdfObject item = parseDamaged();
                if (item != null) {
                    array.add(item);
                }
            } else if (!content || c == '/' || c == '(' || c == '<' || c == '[') {
                array.add(parseObject());
            } else if (isDelimiter(c)) {
                pos++;
            } else {
                PdfObject word = parseWord();
                if (word != null) {
                    array.add(word);
                }
            }
        }
    }

    private PdfDictionary parseDictionary() {
        enter();
        int start = pos;
        pos += 2; // skip '<<'
        PdfDictionary dictionary = new PdfDictionary();
        while (true) {
            skipWhitespace();
            if (lenient && cutOff()) {
                depth--;
                return dictionary;
            }
            if (pos >= end) {
                throw new PdfSyntaxException("unterminated dictionary", start);
            }
            if (atDictionaryEnd()) {
                pos += 2;
                depth--;
                return dictionary;
            }
            if (at(pos) != '/' && lenient) {
                count();
                parseDamaged();
                continue;
            }
            if (at(pos) != '/') {
                throw error("dictionary key is not a name");
            }
            count();
            PdfName key = parseName();
            if (lenient) {
                if (!atEnd() && !atDictionaryEnd()) {
                    PdfObject value = parseDamaged();
                    if (value != null) {
                        dictionary.put(key.getValue(), value);
                    }
                }
                continue;
            }
            dictionary.put(key.getValue(), parseObject());
        }
    }

    // -- indirect objects --------------------------------------------------

    /** Parses {@code n g obj ... endobj}. */
    public IndirectObject parseIndirect() {
        return parseIndirect(-1);
    }

    /**
     * Parses {@code n g obj ... endobj}. With {@code expected} zero or more, a header for another
     * object number is an error, raised before the object itself is read.
     */
    public IndirectObject parseIndirect(long expected) {
        int start = pos;
        long number = readInt();
        long generation = readInt();
        if (number < 0 || number > Integer.MAX_VALUE || generation < 0 || generation > 65535) {
            throw new PdfSyntaxException("bad object number", start);
        }
        if (expected >= 0 && number != expected) {
            throw new PdfSyntaxException("expected object " + expected + ", found " + number, start);
        }
        expectKeyword("obj");
        inObject = true;
        PdfObject obj = !lenient ? parseObject() : atEnd() ? null : parseDamaged();
        if (obj == null) {
            obj = PdfNull.INSTANCE;
        }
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
        int n = end;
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
            Parser check = new Parser(data, end, null, n);
            if (check.readToken().equals("endstream")) {
                pos = check.pos;
                return new PdfStream(Arrays.copyOfRange(data, start, end), dictionary);
            }
        }

        // Length is missing or wrong: the data runs up to the endstream keyword.
        int found = indexOf(data, "endstream".getBytes(StandardCharsets.US_ASCII), start, n);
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
        return indexOf(haystack, needle, from, haystack.length);
    }

    /** The first occurrence of {@code needle} that lies wholly before {@code to}. */
    static int indexOf(byte[] haystack, byte[] needle, int from, int to) {
        outer:
        for (int i = Math.max(0, from); i <= Math.min(to, haystack.length) - needle.length; i++) {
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
