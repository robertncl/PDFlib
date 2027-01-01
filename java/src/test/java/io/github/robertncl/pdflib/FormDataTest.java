package io.github.robertncl.pdflib;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeout;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.fdf.FDFDocument;
import org.apache.pdfbox.pdmodel.fdf.FDFField;
import org.junit.jupiter.api.Test;

/** FDF and XFDF: files as other programs write them, and the data of forms written, read and filled in again. */
class FormDataTest {

    private static final Path DATA = Path.of("..", "testdata");
    private static final Path SAMPLES = DATA.resolve("form-data");

    /** The same bytes in the Python and .NET suites: the data as FDF, as XFDF, and the form filled in with it. */
    private static final String FDF_SHA256 = "567246c4c86758ca7f02e8827be01c518aae64eac78466d01a77ad09ff669508";
    private static final String XFDF_SHA256 = "47e13b621a13731ea9733513b1c818cb89459e520b410619e144e583ea0c4453";
    private static final String FILLED_SHA256 = "4d5ac9cecffe9cf82d7412b90b656703cf08c37d0d192ee32b6986b53980ea3b";

    /** Data with everything that needs care; built the same way in every language. */
    private static FormData made() {
        FormData data = new FormData().set("name", "Zoë <&> \"q\"\r\n\t]]>").set("a.b", "1").set("a", "2")
                .set("a.c.d", "x", "y").set("empty").set("none", "").set("..odd", "z")
                .set(String.join(".", Collections.nCopies(70, "deep")), "\uD83D\uDE00").set("agree", "Yes");
        data.getStates().add("agree");
        data.setFile("påske.pdf");
        return data;
    }

    private static byte[] bytes(String text) {
        return text.getBytes(StandardCharsets.ISO_8859_1);
    }

    @Test
    void samples() throws Exception {
        StringBuilder out = new StringBuilder();
        for (String name : List.of("tree.fdf", "flat.fdf", "tree.xfdf", "utf16.xfdf")) {
            FormData data = FormData.open(SAMPLES.resolve(name));
            out.append(name).append(": ").append(data.getFile()).append('\n');
            data.getValues().forEach((field, values) -> {
                StringBuilder line = new StringBuilder(field).append(data.getStates().contains(field) ? "/" : "").append(" =");
                values.forEach(v -> line.append(" [").append(v).append(']'));
                out.append(line.toString().replace("\r", "\\r").replace("\n", "\\n")).append('\n');
            });
        }
        assertEquals(Files.readString(SAMPLES.resolve("values.txt")).replace("\r\n", "\n"), out.toString());
    }

    @Test
    void identicalAcrossLanguages() throws Exception {
        FormData data = made();
        byte[] fdf = data.toFdf();
        byte[] xfdf = data.toXfdf();
        assertEquals(FDF_SHA256, SignatureTest.sha256(fdf));
        assertEquals(XFDF_SHA256, SignatureTest.sha256(xfdf));
        FormData back = FormData.read(fdf);
        assertEquals(data.getValues(), back.getValues());
        assertEquals(Set.of("agree"), back.getStates());
        assertEquals("påske.pdf", back.getFile());
        back = FormData.read(xfdf);
        assertEquals(data.getValues(), back.getValues());
        assertEquals("påske.pdf", back.getFile());
    }

    private static void collect(List<FDFField> fields, String parent, List<String> out) throws Exception {
        for (FDFField field : fields) {
            String name = parent + field.getPartialFieldName();
            if (field.getKids() != null) {
                collect(field.getKids(), name + ".", out);
            } else {
                out.add(name + "=" + field.getValue());
            }
        }
    }

    @Test
    void pdfboxReadsThem() throws Exception {
        FormData data = new FormData().set("person.name", "Zoë <&>").set("person.city", "Oslo").set("colors", "Red", "Blue")
                .set("agree", "Yes");
        data.getStates().add("agree");
        data.setFile("form.pdf");
        try (FDFDocument fdf = Loader.loadFDF(new ByteArrayInputStream(data.toFdf()))) {
            List<String> found = new ArrayList<>();
            collect(fdf.getCatalog().getFDF().getFields(), "", found);
            assertEquals(List.of("person.name=Zoë <&>", "person.city=Oslo", "colors=[Red, Blue]", "agree=Yes"), found);
            assertEquals("form.pdf", fdf.getCatalog().getFDF().getFile().getFile());
        }
        FormData single = new FormData().set("person.name", "Zoë <&>").set("person.city", "Oslo");
        try (FDFDocument xfdf = Loader.loadXFDF(new ByteArrayInputStream(single.toXfdf()))) {
            List<String> found = new ArrayList<>();
            collect(xfdf.getCatalog().getFDF().getFields(), "", found);
            assertEquals(List.of("person.name=Zoë <&>", "person.city=Oslo"), found);
        }
    }

    @Test
    void fromOneFormIntoAnother() throws Exception {
        byte[] form = FormsTest.sample().toBytes();
        FormData data = new PdfReader(form).getFormData();
        assertEquals(List.of("Ann Example"), data.getValues().get("name"));
        assertEquals(Set.of("agree", "news", "size"), data.getStates());
        assertNull(data.getFile());
        data.set("name", "Bob").set("notes", "one\rtwo\r\nthree").set("news", "Yes").set("size", "L")
                .set("country", "").set("color").set("pin", "12345").set("other", "x");
        for (byte[] file : List.of(data.toFdf(), data.toXfdf())) {
            Editor editor = new Editor(new PdfReader(form));
            assertEquals(List.of("pin", "other"), editor.setFields(FormData.read(file)));
            assertEquals(FILLED_SHA256, SignatureTest.sha256(editor.toBytes()));
        }
    }

    private static PdfReader form(String fields, String... more) {
        List<String> objects = new ArrayList<>(List.of("<</Type/Catalog/Pages 2 0 R/AcroForm<</Fields[" + fields + "]>>>>",
                "<</Type/Pages/Kids[3 0 R]/Count 1>>", "<</Type/Page/Parent 2 0 R/MediaBox[0 0 100 100]>>"));
        objects.addAll(List.of(more));
        StringBuilder out = new StringBuilder("%PDF-1.7\n");
        for (int i = 0; i < objects.size(); i++) {
            out.append(i + 1).append(" 0 obj ").append(objects.get(i)).append(" endobj\n");
        }
        return new PdfReader(bytes(out.append("trailer <</Root 1 0 R>>").toString()));
    }

    @Test
    void whatIsLeftOut() {
        PdfReader reader = form("<</FT/Tx/T(a)/V 4 0 R>><</FT/Tx/T(b)/V(x)/Ff 4>><</FT/Btn/Ff 65536/T(c)>><</FT/Sig/T(d)>>"
                + "<</FT/Tx/V(nameless)>><</FT/Tx/T(a)/V(again)>><</T(e)/V(x)>>", "<</Length 4>>stream\nlong\nendstream");
        assertEquals(Map.of("a", List.of("long")), reader.getFormData().getValues()); // a value can be a stream
    }

    @Test
    void aCheckBoxWithoutAppearances() {
        Editor editor = new Editor(form("4 0 R", "<</FT/Btn/T(a)/Subtype/Widget/Rect[0 0 9 9]>>"));
        assertEquals(List.of(), editor.setFields(new FormData().set("a", "On")));
        FormField field = new PdfReader(editor.toBytes()).getFields().get(0);
        assertEquals("On", field.value());
        assertEquals(new PdfName("On"), field.dictionary().get("AS"));
    }

    @Test
    void aFontIsForText() throws Exception {
        Document doc = new Document();
        Page page = doc.addPage();
        page.addTextField("name", 10, 10, 90, 20, "");
        page.addCheckbox("agree", 10, 40, 12, false);
        Editor editor = new Editor(new PdfReader(doc.toBytes()));
        TrueTypeFont font = TrueTypeFont.open(DATA.resolve("font.ttf"));
        assertEquals(List.of(), editor.setFields(new FormData().set("name", "Hello").set("agree", "Yes"), font));
        assertTrue(new String(editor.toBytes(), StandardCharsets.ISO_8859_1).contains("/FontFile2"));
    }

    @Test
    void refusals() throws Exception {
        for (String data : List.of("", "text", "%PDF-1.4", "<svg/>", "<xfdf>",
                "%FDF-1.2\n1 0 obj<<>>endobj trailer<</Root 1 0 R>>",
                "<xfdf><fields>" + "<field name='a'>".repeat(200) + "</field>".repeat(200) + "</fields></xfdf>")) {
            assertThrows(PdfSyntaxException.class, () -> FormData.read(bytes(data)));
        }
        String flat = new String(Files.readAllBytes(SAMPLES.resolve("flat.fdf")), StandardCharsets.ISO_8859_1)
                .replace("/utf_8", "/Shift_JIS");
        String message = assertThrows(PdfUnsupportedException.class, () -> FormData.read(bytes(flat))).getMessage();
        assertTrue(message.contains("Shift_JIS"), message);
        for (String bad : List.of("\u0001", "\ufffe")) {
            FormData data = new FormData().set("a", bad);
            message = assertThrows(IllegalArgumentException.class, data::toXfdf).getMessage();
            assertTrue(message.contains("XML has no way"), message);
            assertEquals(data.getValues(), FormData.read(data.toFdf()).getValues());
        }
        assertThrows(IllegalArgumentException.class, () -> new FormData().set("", "x").toFdf());
    }

    /** No DTD is read: entities stay as they are written. */
    @Test
    void nothingOutsideIsRead() {
        FormData data = FormData.read(bytes("<!DOCTYPE xfdf [<!ENTITY a \"aaaa\"><!ENTITY b SYSTEM \"file:///etc/passwd\">]>"
                + "<xfdf><fields><field name=\"x\"><value>&a;&b;</value></field></fields></xfdf>"));
        assertEquals(Map.of("x", List.of("&a;&b;")), data.getValues());
    }

    /** Small files can give very many fields the same long value, or very long names. */
    @Test
    void sharedValuesAreQuick() {
        assertTimeout(Duration.ofSeconds(10), () -> {
            StringBuilder fields = new StringBuilder();
            for (int i = 0; i < 2000; i++) {
                fields.append("<</T(a").append(i).append(")/V 2 0 R>>");
            }
            FormData data = FormData.read(bytes("%FDF-1.2\n1 0 obj<</FDF<</Fields[" + fields + "]>>>>endobj 2 0 obj("
                    + "x".repeat(100_000) + ")endobj trailer<</Root 1 0 R>>"));
            assertEquals(2000, data.getValues().size());
            assertThrows(IllegalArgumentException.class, data::toFdf);
            assertThrows(IllegalArgumentException.class, data::toXfdf);
            String names = ("<field name='" + "n".repeat(5000) + "'>").repeat(100);
            assertThrows(PdfSyntaxException.class, () -> FormData.read(bytes("<xfdf><fields>" + names
                    + "<field name='a'/>".repeat(1000) + "</field>".repeat(100) + "</fields></xfdf>")));
            // Kids that share their kids: each is read once.
            StringBuilder tree = new StringBuilder("%FDF-1.2\n1 0 obj<</FDF<</Fields[2 0 R]>>>>endobj\n");
            for (int i = 2; i < 50; i++) {
                tree.append(String.format(Locale.ROOT, "%d 0 obj<</T(k)/Kids[%d 0 R %d 0 R]>>endobj\n", i, i + 1,
                        i + 1));
            }
            tree.append("50 0 obj<</T(z)/V(q)>>endobj trailer<</Root 1 0 R>>");
            assertEquals(1, FormData.read(bytes(tree.toString())).getValues().size());
        });
    }
}
