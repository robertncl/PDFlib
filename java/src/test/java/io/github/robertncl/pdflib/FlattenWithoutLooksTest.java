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
import java.util.HashMap;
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

    /** Each with an appearance, and what a viewer shows if the form has NeedAppearances. */
    private static final String[][] OUTDATED = {
            {"/FT/Tx/T(changed)/V(New)/AP<</N 90 0 R>>", "New"},
            {"/FT/Tx/T(same)/V(O\\tld)/DA(/Helv 9 Tf 0 g)/AP<</N 90 0 R>>", "Old"},
            {"/FT/Tx/T(letter)/V<FEFF0418>/AP<</N 91 0 R>>", "И"},
            {"/FT/Tx/T(cleared)/V()/AP<</N 90 0 R>>", ""},
            {"/FT/Tx/T(secret)/V(abc)/Ff 8192/AP<</N 92 0 R>>", "***"},
            {"/FT/Tx/T(empty)/V(Value)/AP<</N 93 0 R>>", "Value"},
            {"/FT/Tx/T(broken)/V(Broken)/AP<</N 94 0 R>>", "Broken"},
            {"/FT/Tx/T(states)/V(States)/AS/On/AP<</N<</On 90 0 R>>>>", "States"},
            {"/FT/Ch/T(combo)/Ff 131072/Opt[[(a)(Old)][(b)(Two)]]/V(a)/AP<</N 90 0 R>>", "Old"},
            {"/FT/Ch/T(other)/Ff 131072/Opt[[(a)(Old)][(b)(Two)]]/V(b)/AP<</N 90 0 R>>", "Two"},
            {"/FT/Ch/T(list)/Opt[(Old)]/V(Old)/AP<</N 90 0 R>>", "Old"},
            {"/FT/Btn/T(check)/AS/On/V/Off/AP<</N<</On 90 0 R>>>>", "Old"},
            {"/FT/Btn/T(push)/Ff 65536/MK<</CA(Press)>>/AP<</N 90 0 R>>", "Old"},
            {"/FT/Sig/T(sig)/AP<</N 90 0 R>>", "Old"},
            {"/Parent 80 0 R/T(kid)/AP<</N 90 0 R>>", "Inherited"},
    };
    private static final String LOOK = "/Subtype/Form/BBox[0 0 90 15]/Resources<</Font<</F 81 0 R/U 82 0 R>>>>";
    private static final Map<Integer, String> LOOKS = Map.of(
            82, "<</Type/Font/Subtype/Type1/BaseFont/Own/ToUnicode 83 0 R>>", 83, stream("", "1 beginbfchar <01><0418> endbfchar"),
            90, stream(LOOK, "BT /F 8 Tf 2 4 Td (Old) Tj ET"), 91, stream(LOOK, "BT /U 8 Tf 2 4 Td <01> Tj ET"),
            92, stream(LOOK, "BT /F 8 Tf 2 4 Td (***) Tj ET"), 93, stream(LOOK, ""), 94, stream(LOOK + "/Filter/None", "x"), 95, "true");

    private static PdfReader form(String[][] fields, Map<Integer, String> extra) {
        return form(fields, extra, "");
    }

    private static PdfReader form(String[][] fields, Map<Integer, String> extra, String entries) {
        SharedObjectsTest.Pdf pdf = new SharedObjectsTest.Pdf();
        int count = fields.length;
        pdf.catalog = "/AcroForm<</Fields[" + refs(20, 19 + count) + " 80 0 R]/DA(/Helv 8 Tf 0 g)/DR<</Font<</Cour 81 0 R>>>>" + entries + ">>";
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

    /** With NeedAppearances, viewers draw texts and choices from their values, whatever appearance they have. */
    @Test
    void outdatedAppearances() throws Exception {
        for (String entries : List.of("", "/NeedAppearances false")) {
            List<String> shown = words(new PdfReader(flattened(form(OUTDATED, LOOKS, entries))).extractText(0));
            assertEquals(11, shown.stream().filter("Old"::equals).count());
            assertFalse(shown.contains("New"));
        }
        byte[] data = flattened(form(OUTDATED, LOOKS, "/NeedAppearances 95 0 R"));
        assertEquals(words(Arrays.stream(OUTDATED).map(f -> f[1]).collect(Collectors.joining(" "))),
                words(new PdfReader(data).extractText(0)));
        assertEquals("03bfe5051ecfbd4a4b81ce1615d4dea140e571e4283c47d51335a49b810c8a0e", sha256(data));
        Editor editor = new Editor(new PdfReader(new SharedObjectsTest.Pdf().bytes()));
        editor.insertPages(1, form(OUTDATED, LOOKS, "/NeedAppearances true"));
        editor.flattenFields();
        byte[] inserted = editor.toBytes();
        assertEquals(new PdfReader(data).extractText(0), new PdfReader(inserted).extractText(1));
        assertEquals("f8ef47b5fbde8c5bd9d0c41f13d113a5900e9d2e1a8c1e14c1777b6b18bf1e0a", sha256(inserted));
    }

    @Test
    void anOutdatedAppearanceThatCannotBeDrawn() {
        PdfReader reader = form(new String[][] {{"/FT/Tx/T(x)/V<FEFF0418>/AP<</N 90 0 R>>", ""}, {"/FT/Tx/Parent 80 0 R", ""}},
                LOOKS, "/NeedAppearances true");
        String message = assertThrows(IllegalArgumentException.class, () -> flattened(reader)).getMessage();
        assertTrue(message.startsWith("field 'x' has to be drawn anew (NeedAppearances) and cannot be drawn: Helvetica"), message);
        Editor editor = new Editor(reader);
        editor.setField("x", "Old and new");
        editor.flattenFields();
        assertEquals(List.of("Inherited", "Old", "and", "new"), words(new PdfReader(editor.toBytes()).extractText(0)));
    }

    /** The text of all appearances is read within the limits of one page; the rest is drawn anew. */
    @Test
    void appearancesThatShareMuchText() {
        Map<Integer, String> looks = new HashMap<>(LOOKS);
        looks.put(96, stream("/Subtype/Form/BBox[0 0 1 1]", "n ".repeat(300_000)));
        String[][] fields = new String[50][];
        for (int i = 0; i < 50; i++) {
            fields[i] = new String[] {"/FT/Tx/V(Old)/AP<</N " + (100 + i) + " 0 R>>", ""};
            looks.put(100 + i, stream("/Subtype/Form/BBox[0 0 90 15]/Resources<</XObject<</X 90 0 R/Y 96 0 R>>>>", "/Y Do /X Do"));
        }
        byte[] data = flattened(form(fields, looks, "/NeedAppearances true"));
        assertEquals(45, new String(data, StandardCharsets.ISO_8859_1).split("/Tx BMC", -1).length);
    }
}
