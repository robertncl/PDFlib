package io.github.robertncl.pdflib;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

class PdfObjectTest {

    private static String s(PdfObject obj) {
        return new String(obj.toBytes(), StandardCharsets.ISO_8859_1);
    }

    private static byte[] bytes(int... values) {
        byte[] out = new byte[values.length];
        for (int i = 0; i < values.length; i++) {
            out[i] = (byte) values[i];
        }
        return out;
    }

    @Test
    void nullAndBooleans() {
        assertEquals("null", s(PdfNull.INSTANCE));
        assertEquals("true", s(PdfBoolean.TRUE));
        assertEquals("false", s(PdfBoolean.FALSE));
    }

    @Test
    void integers() {
        assertEquals("0", s(new PdfInteger(0)));
        assertEquals("-17", s(new PdfInteger(-17)));
        assertEquals("1099511627776", s(new PdfInteger(1L << 40)));
    }

    // These vectors are shared with the Python and .NET test suites.
    @ParameterizedTest
    @CsvSource({
        "0.0, 0", "-0.0, 0", "1.0, 1", "0.1, 0.1", "-2.5, -2.5",
        "3.14159265, 3.141593", "123456.5, 123456.5", "1e10, 10000000000",
        "1e-7, 0", "-1e-7, 0", "0.0000016, 0.000002", "0.123456789, 0.123457",
        "0.0078125, 0.007812", "0.0234375, 0.023438",
    })
    void realFormatting(double value, String expected) {
        assertEquals(expected, PdfReal.format(value));
        assertEquals(expected, s(new PdfReal(value)));
    }

    @ParameterizedTest
    @ValueSource(doubles = {Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY, Double.NaN})
    void realRejectsNonFinite(double value) {
        assertThrows(IllegalArgumentException.class, () -> new PdfReal(value));
    }

    @Test
    void literalStringEscapes() {
        assertEquals("(Hello)", s(new PdfString("Hello".getBytes(StandardCharsets.US_ASCII))));
        assertEquals("(a\\(b\\)c\\\\d)", s(new PdfString("a(b)c\\d".getBytes(StandardCharsets.US_ASCII))));
        assertEquals("(line1\\nline2\\r\\t\\b\\f)",
                s(new PdfString("line1\nline2\r\t\b\f".getBytes(StandardCharsets.US_ASCII))));
        assertArrayEquals(bytes('(', 0, 0xFF, ')'), new PdfString(bytes(0, 0xFF)).toBytes());
    }

    @Test
    void hexString() {
        assertEquals("<00ABFF>", s(new PdfString(bytes(0, 0xAB, 0xFF), true)));
        assertEquals("<>", s(new PdfString(new byte[0], true)));
        assertEquals(new PdfString(bytes('x'), true), new PdfString(bytes('x')));
    }

    @Test
    void textString() {
        assertArrayEquals("Plain".getBytes(StandardCharsets.US_ASCII), PdfString.text("Plain").getValue());
        assertArrayEquals(bytes(0xFE, 0xFF, 0, 'C', 0, 'a', 0, 'f', 0, 0xE9), PdfString.text("Café").getValue());
    }

    @Test
    void names() {
        assertEquals("/Type", s(new PdfName("Type")));
        assertEquals("/", s(new PdfName("")));
        // Examples from ISO 32000-1 Table 4.
        assertEquals("/A;Name_With-Various***Characters?", s(new PdfName("A;Name_With-Various***Characters?")));
        assertEquals("/lime#20Green", s(new PdfName("lime Green")));
        assertEquals("/paired#28#29parentheses", s(new PdfName("paired()parentheses")));
        assertEquals("/The_Key_of_F#23_Minor", s(new PdfName("The_Key_of_F#_Minor")));
        assertEquals("/Caf#C3#A9", s(new PdfName("Café")));
        assertThrows(IllegalArgumentException.class, () -> new PdfName("a\0b"));
    }

    @Test
    void reference() {
        assertEquals("12 0 R", s(new PdfReference(12)));
        assertEquals("3 2 R", s(new PdfReference(3, 2)));
        assertThrows(IllegalArgumentException.class, () -> new PdfReference(0));
    }

    @Test
    void array() {
        PdfArray array = PdfArray.of(1, 2.5, new PdfName("X"), bytes('s'), null, true, List.of(3));
        assertEquals("[1 2.5 /X (s) null true [3]]", s(array));
        assertEquals("[]", s(new PdfArray()));
        array.add(new PdfReference(4));
        assertEquals(new PdfReference(4), array.get(7));
        assertEquals(8, array.size());
    }

    @Test
    void dictionary() {
        Map<Object, Object> map = new LinkedHashMap<>();
        map.put("Type", new PdfName("Page"));
        map.put(new PdfName("Count"), 3);
        PdfDictionary dict = new PdfDictionary(map);
        assertEquals("<< /Type /Page /Count 3 >>", s(dict));
        assertEquals("<< >>", s(new PdfDictionary()));
        assertEquals(new PdfInteger(3), dict.get("Count"));
        assertTrue(dict.containsKey("Type"));
        assertFalse(dict.containsKey("Missing"));
    }

    @Test
    void dictionaryNullRemovesEntry() {
        PdfDictionary dict = new PdfDictionary().put("A", 1).put("B", 2);
        dict.put("A", null).put("B", PdfNull.INSTANCE);
        assertEquals(0, dict.size());
    }

    @Test
    void nestedStructures() {
        PdfDictionary dict = new PdfDictionary()
                .put("Kids", PdfArray.of(new PdfReference(3), new PdfReference(4)))
                .put("Inner", new PdfDictionary().put("Key", new PdfName("V")));
        assertEquals("<< /Kids [3 0 R 4 0 R] /Inner << /Key /V >> >>", s(dict));
    }

    @Test
    void fromRefusesAmbiguousString() {
        assertThrows(IllegalArgumentException.class, () -> PdfObject.from("Catalog"));
        assertThrows(IllegalArgumentException.class, () -> PdfObject.from(new Object()));
    }

    @Test
    void streamMustBeIndirect() {
        PdfStream stream = new PdfStream(bytes('a', 'b', 'c'));
        assertThrows(IllegalStateException.class, stream::toBytes);
        assertThrows(IllegalStateException.class, () -> PdfArray.of(stream).toBytes());
    }

    @Test
    void streamBodySetsLength() {
        PdfStream stream = new PdfStream("BT ET".getBytes(StandardCharsets.US_ASCII),
                new PdfDictionary().put("Filter", new PdfName("None")));
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        stream.writeIndirect(out);
        assertEquals("<< /Filter /None /Length 5 >>\nstream\nBT ET\nendstream",
                out.toString(StandardCharsets.ISO_8859_1));
    }
}
