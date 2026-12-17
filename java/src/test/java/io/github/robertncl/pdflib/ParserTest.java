package io.github.robertncl.pdflib;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class ParserTest {

    static byte[] b(String latin1) {
        return latin1.getBytes(StandardCharsets.ISO_8859_1);
    }

    static PdfObject parse(String latin1) {
        return new Parser(b(latin1)).parseObject();
    }

    static PdfString str(String latin1) {
        return new PdfString(b(latin1));
    }

    @Test
    void keywords() {
        assertSame(PdfBoolean.TRUE, parse("true"));
        assertSame(PdfBoolean.FALSE, parse("false"));
        assertSame(PdfNull.INSTANCE, parse("null"));
    }

    @Test
    void numbers() {
        // Examples from ISO 32000-1 7.3.3, plus 64-bit limits shared with Python and .NET.
        assertEquals(new PdfInteger(0), parse("0"));
        assertEquals(new PdfInteger(17), parse("+17"));
        assertEquals(new PdfInteger(-98), parse("-98"));
        assertEquals(new PdfReal(34.5), parse("34.5"));
        assertEquals(new PdfReal(-3.62), parse("-3.62"));
        assertEquals(new PdfReal(123.6), parse("+123.6"));
        assertEquals(new PdfReal(4.0), parse("4."));
        assertEquals(new PdfReal(-0.002), parse("-.002"));
        assertEquals(new PdfReal(0.0), parse("0.0"));
        assertEquals(new PdfInteger(Long.MAX_VALUE), parse("9223372036854775807"));
        assertEquals(new PdfReal(9223372036854775808.0), parse("9223372036854775808"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"1.2.3", "--5", ".", "-", "12abc", "obj"})
    void badTokens(String text) {
        assertThrows(PdfSyntaxException.class, () -> parse(text));
    }

    @Test
    void literalStrings() {
        // Examples from ISO 32000-1 7.3.4.2.
        assertEquals(str("This is a string"), parse("(This is a string)"));
        assertEquals(str("Strings may contain balanced parentheses ( ) and\nspecial characters (*!&}^% and so on)."),
                parse("(Strings may contain balanced parentheses ( ) and\nspecial characters (*!&}^% and so on).)"));
        assertEquals(str(""), parse("()"));
        assertEquals(str("These two strings are the same."), parse("(These \\\ntwo strings \\\r\nare the same.)"));
        assertEquals(str("This string has an end-of-line at the end of it.\n"),
                parse("(This string has an end-of-line at the end of it.\n)"));
    }

    @Test
    void literalStringEscapes() {
        assertEquals(str("\n\r\t\b\f()\\"), parse("(\\n\\r\\t\\b\\f\\(\\)\\\\)"));
        assertEquals(str("A0x\u00053ÿÿ"), parse("(\\101\\60x\\0053\\377\\777)"));
        assertEquals(str("q"), parse("(\\q)"));
    }

    @Test
    void literalStringEndOfLineNormalized() {
        assertEquals(str("a\nb\nc\nd"), parse("(a\r\nb\rc\nd)"));
    }

    @Test
    void hexStrings() {
        assertEquals(str("Nov shmoz ka pop."), parse("<4E6F762073686D6F7A206B6120706F702E>"));
        assertEquals(str("\u0090\u001f£"), parse("<90 1f a3>"));
        assertEquals(str("\u0090\u001f "), parse("<901FA>"));
        assertEquals(str(""), parse("<>"));
        assertTrue(((PdfString) parse("<AB>")).isHex());
        assertThrows(PdfSyntaxException.class, () -> parse("<4G>"));
    }

    @Test
    void names() {
        // Examples from ISO 32000-1 Table 4.
        assertEquals(new PdfName("Name1"), parse("/Name1"));
        assertEquals(new PdfName("A;Name_With-Various***Characters?"), parse("/A;Name_With-Various***Characters?"));
        assertEquals(new PdfName("1.2"), parse("/1.2"));
        assertEquals(new PdfName("$$"), parse("/$$"));
        assertEquals(new PdfName("@pattern"), parse("/@pattern"));
        assertEquals(new PdfName(".notdef"), parse("/.notdef"));
        assertEquals(new PdfName("lime Green"), parse("/lime#20Green"));
        assertEquals(new PdfName("paired()parentheses"), parse("/paired#28#29parentheses"));
        assertEquals(new PdfName("The_Key_of_F#_Minor"), parse("/The_Key_of_F#23_Minor"));
        assertEquals(new PdfName("AB"), parse("/A#42"));
        assertEquals(new PdfName(""), parse("/"));
        assertEquals(new PdfName("Café"), parse("/Caf#C3#A9"));
        assertEquals(new PdfName("Café"), parse("/Caf#E9")); // not UTF-8: bytes kept as Latin-1
        assertEquals(new PdfName("A#4"), parse("/A#4"));
    }

    @Test
    void arrays() {
        assertEquals(PdfArray.of(549, 3.14, false, str("Ralph"), new PdfName("SomeName")),
                parse("[549 3.14 false (Ralph) /SomeName]"));
        assertEquals(new PdfArray(), parse("[]"));
        assertEquals(PdfArray.of(PdfArray.of(1), PdfArray.of(2)), parse("[[1][2]]"));
        assertEquals(PdfArray.of(1, 2, 3), parse("[1 2 3]"));
    }

    @Test
    void references() {
        assertEquals(new PdfReference(12, 0), parse("12 0 R"));
        assertEquals(PdfArray.of(new PdfReference(1), new PdfReference(2, 3), 4, 5), parse("[1 0 R 2 3 R 4 5]"));
        // Object number 0 is never a reference target, so "0 0 R" is not a reference.
        assertThrows(PdfSyntaxException.class, () -> parse("[0 0 R]"));
    }

    @Test
    void dictionaries() {
        PdfDictionary d = (PdfDictionary) parse("<< /Type /Example /Subtype /DictionaryExample /Version 0.01 "
                + "/IntegerItem 12 /StringItem (a string) /Subdictionary << /Item1 0.4 /Item2 true "
                + "/LastItem (not!) /VeryLastItem (OK) >> >>");
        assertEquals(new PdfName("Example"), d.get("Type"));
        assertEquals(new PdfReal(0.01), d.get("Version"));
        assertEquals(str("OK"), ((PdfDictionary) d.get("Subdictionary")).get("VeryLastItem"));
        assertEquals(new PdfDictionary(), parse("<<>>"));
        assertEquals(new PdfDictionary().put("A", new PdfName("B")).put("C", PdfArray.of(1)), parse("<</A/B/C[1]>>"));
        assertFalse(((PdfDictionary) parse("<< /Gone null >>")).containsKey("Gone"));
    }

    @Test
    void dictionaryKeyMustBeName() {
        assertThrows(PdfSyntaxException.class, () -> parse("<< (key) 1 >>"));
    }

    @Test
    void commentsAreWhitespace() {
        assertEquals(PdfArray.of(1, 2), parse("% comment\n[1 % inside\n 2]"));
        assertEquals(str("100% literal"), parse("(100% literal)"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"(unterminated", "<414", "[1 2", "<< /A 1", ""})
    void unterminated(String text) {
        assertThrows(PdfSyntaxException.class, () -> parse(text));
    }

    @Test
    void indirectObject() {
        Parser.IndirectObject obj = new Parser(b("12 0 obj\n(Brillig)\nendobj")).parseIndirect();
        assertEquals(new Parser.IndirectObject(12, 0, str("Brillig")), obj);
    }

    @Test
    void streamWithCorrectLength() {
        PdfObject obj = new Parser(b("1 0 obj\n<< /Length 5 >>\nstream\r\nhello\r\nendstream\nendobj")).parseIndirect().object();
        assertInstanceOf(PdfStream.class, obj);
        assertEquals("hello", new String(((PdfStream) obj).getData(), StandardCharsets.ISO_8859_1));
    }

    @Test
    void streamWithWrongLengthUsesEndstream() {
        PdfStream obj = (PdfStream) new Parser(b("1 0 obj\n<< /Length 99 >>\nstream\nhello world\nendstream\nendobj"))
                .parseIndirect().object();
        assertEquals("hello world", new String(obj.getData(), StandardCharsets.ISO_8859_1));
    }

    @Test
    void streamWithIndirectLength() {
        byte[] data = b("1 0 obj\n<< /Length 2 0 R >>\nstream\nab\nendstream\nendobj");
        PdfStream obj = (PdfStream) new Parser(data, 0, ref -> new PdfInteger(2)).parseIndirect().object();
        assertEquals("ab", new String(obj.getData(), StandardCharsets.ISO_8859_1));
        obj = (PdfStream) new Parser(data).parseIndirect().object();
        assertEquals("ab", new String(obj.getData(), StandardCharsets.ISO_8859_1));
    }

    @Test
    void missingEndobjIsTolerated() {
        Parser parser = new Parser(b("1 0 obj 42 2 0 obj 43 endobj"));
        assertEquals(new Parser.IndirectObject(1, 0, new PdfInteger(42)), parser.parseIndirect());
        assertEquals(new Parser.IndirectObject(2, 0, new PdfInteger(43)), parser.parseIndirect());
    }

    @Test
    void nestingLimit() {
        assertNotNull(parse("[".repeat(256) + "]".repeat(256)));
        assertThrows(PdfSyntaxException.class, () -> parse("[".repeat(257) + "]".repeat(257)));
        assertThrows(PdfSyntaxException.class, () -> parse("<</A ".repeat(300)));
    }

    @Test
    void readInt() {
        assertEquals(5, new Parser(b(" +5 ")).readInt());
        for (String text : new String[] {"+-5", "5.0", "x", "99999999999999999999"}) {
            assertThrows(PdfSyntaxException.class, () -> new Parser(b(text)).readInt());
        }
    }

    @Test
    void nullByteInNameIsASyntaxError() {
        assertThrows(PdfSyntaxException.class, () -> parse("/A#00B"));
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 1, 2, 3})
    void numbersTooLargeForADouble(int which) {
        String nines = "9".repeat(400);
        String text = new String[] {nines, "-" + nines, nines + ".5", "9".repeat(5000)}[which];
        assertThrows(PdfSyntaxException.class, () -> parse(text));
    }

    @Test
    void longIntegerIsReadAsAReal() {
        assertEquals(new PdfReal(1e30), parse("1" + "0".repeat(30)));
        assertEquals(new PdfInteger(7), parse("0".repeat(40) + "7")); // leading zeros do not count
        assertEquals(new PdfInteger(7), parse("0".repeat(5000) + "7"));
        assertEquals(new PdfInteger(-7), parse("-" + "0".repeat(5000) + "7"));
    }

    @Test
    void limitEndsTheData() {
        byte[] data = b("(abc) (def)");
        assertEquals(str("abc"), new Parser(data, 0, null, 5).parseObject());
        assertThrows(PdfSyntaxException.class, () -> new Parser(data, 6, null, 9).parseObject());
        assertThrows(PdfSyntaxException.class, () -> new Parser(b("<< /A 1 >>"), 0, null, 9).parseObject());
    }

    @Test
    void streamEndstreamSearchStopsAtLimit() {
        String text = "1 0 obj << >> stream\nab\n2 0 obj 5 endobj endstream";
        byte[] data = b(text);
        assertThrows(PdfSyntaxException.class,
                () -> new Parser(data, 0, null, text.indexOf("2 0 obj")).parseIndirect());
        PdfStream stream = (PdfStream) new Parser(data).parseIndirect().object();
        assertTrue(new String(stream.getData(), StandardCharsets.ISO_8859_1).startsWith("ab"));
    }

    @Test
    void parseIndirectChecksTheNumberFirst() {
        PdfSyntaxException e = assertThrows(PdfSyntaxException.class,
                () -> new Parser(b("1 0 obj (never read")).parseIndirect(2));
        assertTrue(e.getMessage().contains("expected object 2"));
    }
}
