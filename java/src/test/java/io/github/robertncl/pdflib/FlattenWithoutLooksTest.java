package io.github.robertncl.pdflib;

import static io.github.robertncl.pdflib.SharedObjectsTest.refs;
import static io.github.robertncl.pdflib.SharedObjectsTest.stream;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

/** Flattening fields that have no appearance in the file: a viewer draws those from their values (12.7.3.3). */
class FlattenWithoutLooksTest {

    private static final String MK = "/MK<</BC[0 0 1]/BG[.9 1 .9]>>";

    /** Each with what a viewer shows. */
    private static final String[][] FIELDS = {
            {"/FT/Tx/T(plain)/V(Plain value)/DA(/Helv 10 Tf 1 0 0 rg)", "Plain value"},
            {"/FT/Tx/T(right)/V(Right)/Q 2/DA(/Cour 0 Tf 0 g)" + MK, "Right"},
            {"/FT/Tx/T(lines)/V(one\\r\\ntwo\\rthree\\nfour)/Ff 4096/DA(/Helv 3 Tf 0 g)", "one two three four"},
            {"/FT/Tx/T(line)/V(tab\\tand\\r\\nend)", "tab and end"},
            {"/FT/Tx/T(secret)/V(abc)/Ff 8192", "***"},
            {"/FT/Tx/T(empty)", ""},
            {"/FT/Tx/T(framed)" + MK, ""},
            {"/FT/Tx/T(turned)/V(Turned)/MK<</R 90/BC[0]>>", "Turned"},
            {"/FT/Ch/T(combo)/Ff 131072/Opt[[(a)(First)][(b)(Second)]]/V(b)", "Second"},
            {"/FT/Ch/T(typed)/Ff 393216/Opt[(x)]/V(Typed)", "Typed"},
            {"/FT/Ch/T(same)/Ff 131072/Opt[[(a)(One)][(a)(Two)][(a)(Three)]]/V(a)/I[2]", "Three"},
            {"/FT/Ch/T(wrong)/Ff 131072/Opt[[(a)(Uno)][(b)(Due)]]/V(a)/I[1]", "Uno"},
            {"/FT/Ch/T(list)/Ff 2097152/Opt[(L0)(L1)(L2)(L3)(L4)(L5)]/V[(L1)(L3)]/TI 1/DA(/Helv 6 Tf 0 g)", "L1 L2 L3"},
            {"/FT/Btn/T(check)/AS/Yes", ""},
            {"/FT/Btn/T(unchecked)/AS/Off/V/Yes" + MK, ""},
            {"/FT/Btn/T(radio)/Ff 32768/V/r", ""},
            {"/FT/Btn/T(push)/Ff 65536/MK<</CA(Press)/BG[.8]>>", "Press"},
            {"/FT/Btn/T(icon)/Ff 65536/MK<</CA(Icon)/TP 1>>", ""},
            {"/FT/Sig/T(sig)", ""},
            {"/FT/Tx/T(hidden)/V(Hidden)/F 2", ""},
            {"/FT/Tx/T(state)/V(No state)/AP<</N<</On 90 0 R>>>>", ""}, // it has appearances, but none for its state
            {"/Parent 80 0 R/T(kid)", "Inherited"},
    };

    private static PdfReader form(String[][] fields, Map<Integer, String> extra) {
        SharedObjectsTest.Pdf pdf = new SharedObjectsTest.Pdf();
        int count = fields.length;
        pdf.catalog = "/AcroForm<</Fields[" + refs(20, 19 + count) + " 80 0 R]/DA(/Helv 8 Tf 0 g)/DR<</Font<</Cour 81 0 R>>>>>>";
        pdf.page = "/Annots[" + refs(20, 20 + count) + "]";
        pdf.put(20, count, i -> {
            int x = 10 + 95 * (i % 2);
            int y = 10 + i / 2 * 17;
            return "<</Type/Annot/Subtype/Widget/Rect[" + x + " " + y + " " + (x + 90) + " " + (y + 15) + "]" + fields[i][0] + ">>";
        });
        pdf.put(80, "<</T(above)/FT/Tx/V(Inherited)/Kids[" + (19 + count) + " 0 R]>>");
        pdf.put(81, "<</Type/Font/Subtype/Type1/BaseFont/Courier>>").put(90, stream("/Subtype/Form/BBox[0 0 1 1]", ""));
        extra.forEach(pdf::put);
        return new PdfReader(pdf.bytes());
    }

    private static byte[] flattened(PdfReader reader) {
        Editor editor = new Editor(reader);
        editor.flattenFields();
        return editor.toBytes();
    }

    private static List<String> words(String text) {
        return Arrays.stream(text.trim().split("\\s+")).sorted().toList();
    }

    private static String sha256(byte[] data) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
    }

    @Test
    void valuesAreDrawn() throws Exception {
        byte[] data = flattened(form(FIELDS, Map.of()));
        PdfReader reader = new PdfReader(data);
        assertTrue(reader.getFields().isEmpty() && reader.getAnnotations(0).isEmpty());
        assertEquals(words(Arrays.stream(FIELDS).map(f -> f[1]).collect(Collectors.joining(" "))), words(reader.extractText(0)));
        assertTrue(new String(data, StandardCharsets.ISO_8859_1).contains("/BaseFont /Courier"));
        assertEquals("a6cb2d62a826d3c4c8f073a8bcd2f86cebebfe93d1acb8c301f5ba78b1887afd", sha256(data));
    }

    @Test
    void widgetsThatAreNotSeen() {
        String looks = "/AP<</N 90 0 R>>";
        byte[] data = flattened(form(new String[][] {{"/FT/Tx/V(v4)/F 4", ""}, {"/FT/Tx/V(v2)/F 2", ""}, {"/FT/Tx/V(v32)/F 32", ""},
            {"/FT/Tx/V(v36)/F 36", ""}, {"/FT/Tx/V(v256)/F 256", ""}, {"/FT/Tx/F 36" + looks, ""}, {"/FT/Tx/F 4" + looks, ""}},
                Map.of()));
        assertEquals(List.of("v256", "v4"), words(new PdfReader(data).extractText(0)));
        assertEquals(4, new String(data, StandardCharsets.ISO_8859_1).split(" Do Q", -1).length);
    }

    @Test
    void ofInsertedPages() throws Exception {
        Editor editor = new Editor(new PdfReader(new SharedObjectsTest.Pdf().bytes()));
        editor.insertPages(1, form(FIELDS, Map.of()));
        editor.flattenFields();
        byte[] data = editor.toBytes();
        assertEquals(new PdfReader(flattened(form(FIELDS, Map.of()))).extractText(0), new PdfReader(data).extractText(1));
        assertEquals("1db44c6c371b3d307315de8a7c2e87584be48882c184f74e7d373b3d29623259", sha256(data));
    }

    /** A long text can be a stream (7.9.3). */
    @Test
    void valuesThatAreStreams() throws Exception {
        byte[] data = flattened(form(new String[][] {{"/FT/Tx/T(x)/V 91 0 R", ""},
            {"/FT/Ch/Ff 131072/T(c)/Opt[[(a)(One)][(b)(Two)]]/V 92 0 R", ""}, {"/FT/Tx/Parent 80 0 R", ""}},
                Map.of(91, stream("", "Streamed"), 92, stream("", "b"))));
        assertEquals("fe61fcc2ef0c1262eaa8459477c85e8b97ffd7878dc7938bf09d837b225cee2e", sha256(data));
    }

    @Test
    void aFieldFilledInTheSameEdit() {
        Editor editor = new Editor(form(FIELDS, Map.of()));
        editor.setField("plain", "New value");
        editor.flattenFields();
        String text = new PdfReader(editor.toBytes()).extractText(0);
        assertTrue(text.contains("New value"));
        assertFalse(text.contains("Plain"));
    }

    @Test
    void aValueTheStandardFontsCannotShow() {
        PdfReader reader = form(new String[][] {{"/FT/Tx/T(x)/V(y)", ""}, {"/Parent 80 0 R/T(kid)/V<FEFF0418>", ""}}, Map.of());
        String message = assertThrows(IllegalArgumentException.class, () -> flattened(reader)).getMessage();
        assertTrue(message.startsWith("field 'above.kid' has no appearance in the file and cannot be drawn: Helvetica"), message);
        Editor editor = new Editor(reader);
        editor.setField("above.kid", "I");
        editor.flattenFields();
        assertEquals(List.of("I", "y"), words(new PdfReader(editor.toBytes()).extractText(0)));
    }

    @Test
    void whatManyFieldsShareIsDrawnSoOften() {
        Map<Integer, String> shared = Map.of(91, "(" + "a".repeat(200_000) + ")", 92, "[" + "(abc)".repeat(150_000) + "]");
        for (String field : List.of("/FT/Tx/V 91 0 R", "/FT/Ch/V 92 0 R", "/FT/Ch/I 92 0 R")) {
            String[][] fields = new String[50][];
            Arrays.fill(fields, new String[] {field, ""});
            PdfReader reader = form(fields, shared);
            String message = assertThrows(IllegalArgumentException.class, () -> flattened(reader)).getMessage();
            assertTrue(message.contains("too much text"), message);
        }
    }
}
