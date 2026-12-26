package io.github.robertncl.pdflib;

import java.util.ArrayList;
import java.util.List;

/**
 * Reads the operations of a content stream one at a time (ISO 32000-1:2008, 7.8.2): an operator
 * and the operands before it. CMaps (9.7.5) are written the same way.
 */
final class ContentReader {

    /**
     * The most objects before one operator, with those in arrays and dictionaries, and with what
     * else is read piece by piece: escapes and parentheses in strings and names, and stray
     * delimiters. Operators take six operands at most, and strings of text come in arrays of
     * hundreds; a small file can hold a hundred million.
     */
    static final int MAX_OPERANDS = 1 << 20;

    private static final byte[] END_IMAGE = {'E', 'I'};

    private final byte[] data;
    private final Parser parser;
    private boolean done;

    /** The operator. */
    String operator;
    /** Its operands; for an inline image ({@code BI ... ID ... EI}), the image dictionary. */
    List<PdfObject> operands;
    /** Where the operation starts in the data: at its first operand, or its operator. */
    int start;
    /** Where its operator ends, or the image data for {@code BI}. */
    int end;
    /** How many objects the operands are, with those inside them, and what else counts for {@link #MAX_OPERANDS}. */
    int size;

    ContentReader(byte[] data) {
        this.data = data;
        this.parser = new Parser(data);
        parser.content = true;
    }

    /** Reads the next operation. False at the end, and quietly at malformed data, as viewers do. */
    boolean next() {
        if (done) {
            return false;
        }
        try {
            if (read()) {
                return true;
            }
        } catch (PdfException e) {
            // what came before counts
        }
        done = true;
        return false;
    }

    private boolean read() {
        parser.left = MAX_OPERANDS;
        operands = new ArrayList<>();
        start = -1;
        while (true) {
            parser.skipWhitespace();
            int pos = parser.getPosition();
            if (pos >= data.length) {
                return false;
            }
            if (start < 0) {
                start = pos;
            }
            int c = data[pos] & 0xFF;
            if (c == '/' || c == '(' || c == '<' || c == '[') {
                add(parser.parseObject());
                continue;
            }
            if (c == ')' || c == '>' || c == ']' || c == '{' || c == '}') {
                parser.count();
                parser.setPosition(pos + 1); // a stray delimiter
                continue;
            }
            String token = parser.readToken();
            PdfObject number = Parser.parseNumber(token);
            if (number != null) {
                add(number == Parser.OUT_OF_RANGE ? new PdfReal(0) : number);
                continue;
            }
            switch (token) {
                case "true" -> add(PdfBoolean.TRUE);
                case "false" -> add(PdfBoolean.FALSE);
                case "null" -> add(PdfNull.INSTANCE);
                default -> {
                    if (token.equals("BI")) {
                        operands = List.of(inlineImage());
                    }
                    operator = token;
                    end = parser.getPosition();
                    size = (int) (MAX_OPERANDS - parser.left);
                    return true;
                }
            }
        }
    }

    private void add(PdfObject operand) {
        parser.count();
        operands.add(operand);
    }

    /** Reads an inline image's dictionary and skips its data, up to and including EI (8.9.7). */
    private PdfDictionary inlineImage() {
        PdfDictionary image = new PdfDictionary();
        while (true) {
            parser.skipWhitespace();
            if (parser.getPosition() >= data.length) {
                throw new PdfSyntaxException("inline image without ID");
            }
            if (data[parser.getPosition()] == '/') {
                parser.count();
                PdfObject key = parser.parseObject();
                PdfObject value = parser.parseObject();
                image.put(((PdfName) key).getValue(), value);
                continue;
            }
            if (!parser.readToken().equals("ID")) {
                throw new PdfSyntaxException("inline image without ID");
            }
            break;
        }
        int pos = parser.getPosition() + 1; // one white-space byte follows ID
        // The data ends at EI with white space before it and white space or the end after it.
        while (true) {
            int found = Parser.indexOf(data, END_IMAGE, pos);
            if (found < 0) {
                parser.setPosition(data.length);
                return image;
            }
            int before = found > 0 ? data[found - 1] & 0xFF : ' ';
            int after = found + 2 < data.length ? data[found + 2] & 0xFF : ' ';
            if (Parser.isWhitespace(before) && Parser.isWhitespace(after)) {
                parser.setPosition(found + 2);
                return image;
            }
            pos = found + 1;
        }
    }
}
