package io.github.robertncl.pdflib;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

/** Push buttons, comb fields, and the scripts and calculations of fields. */
class FieldScriptsTest {

    private static final Path DATA = Path.of("..", "testdata");

    // Built the same way in the Python and .NET suites.
    private static final String FORM_SHA256 = "534928774f1a037344f6be19c5c6ee325e63d751077032b1dd060bf49276800c";
    private static final String FILLED_SHA256 = "5423898ae7b867c30af1dc472824e04a4a8df68f1ed755c6e61662ffb59cb76a";
    private static final String DRAWN_SHA256 = "9f7a5787e3e4b52a5e8d4a6d6adb54f59b027e815260afd31546fed05318426c";

    private static FieldOptions options() {
        return new FieldOptions();
    }

    private static TrueTypeFont font(String name) throws Exception {
        return TrueTypeFont.open(DATA.resolve(name));
    }

    private static byte[] sample() throws Exception {
        TrueTypeFont font = font("font-complex.ttf");
        Document doc = new Document();
        doc.setCompress(false);
        Page first = doc.addPage();
        Page page = doc.addPage();
        FieldScripts money = FieldScripts.number(2, "$");
        page.addTextField("price", 72, 700, 90, 20, "10", options().align(Page.Align.RIGHT).scripts(money));
        page.addComboBox("postage", 72, 670, 90, 20, List.of("2.5", "5"), "2.5",
                options().editable(true).scripts(money.plus(FieldScripts.range(0.0, 100.0))));
        first.addTextField("total", 72, 640, 90, 20, "12.5", options().readOnly(true)
                .scripts(money.plus(FieldScripts.calculation("sum", List.of("price", "postage")))));
        page.addTextField("double", 72, 640, 90, 20, "",
                options().scripts(new FieldScripts(null, null, null, "event.value = 2;")));
        page.addTextField("code", 72, 600, 200, 24, "AB12WiM",
                options().maxLength(10).comb(true).border(new Color(0, 0, 0.5)));
        page.addTextField("small", 72, 570, 70, 24, "iM2", options().maxLength(10).comb(true).size(0)
                .align(Page.Align.RIGHT).background(new Color(1, 1, 0.75)));
        page.addTextField("middle", 72, 540, 200, 14, "AB1",
                options().maxLength(10).comb(true).size(0).align(Page.Align.CENTER).border(null));
        page.addTextField("marks", 72, 510, 200, 24, "a\u0301e1", options().font(font).maxLength(5).comb(true));
        page.addTextField("hebrew", 72, 480, 200, 24, "\u05d0\u05b8(\u05d1)12",
                options().font(font).maxLength(8).comb(true).align(Page.Align.RIGHT));
        page.addTextField("empty", 72, 450, 200, 24, "", options().maxLength(1).comb(true));
        page.addPushButton("send", 72, 400, 90, 24, "Send",
                Action.submitForm("https://example.com/form", "xfdf", null, false, false),
                options().background(new Color(0.875, 0.875, 0.875)).tooltip("Send the form"));
        page.addPushButton("clear", 180, 400, 90, 24, "Clear", Action.resetForm(List.of("price"), false),
                options().size(0).color(new Color(1, 0, 0)));
        page.addPushButton("first", 290, 400, 60, 24, "(1)", Action.goTo(first, 500.0), options().font(font).border(null));
        page.addPushButton("bare", 360, 400, 60, 24, "", null);
        return doc.toBytes();
    }

    private static byte[] fill(byte[] data) throws Exception {
        Editor editor = new Editor(new PdfReader(data));
        editor.setField("code", "0123456789");
        editor.setField("small", "");
        editor.setField("hebrew", "\u05d1\u05d0", font("font-complex.ttf"));
        Page page = editor.page(0);
        page.addTextField("last", 72, 600, 90, 20, "",
                options().scripts(FieldScripts.calculation("maximum", List.of("total", "double"))));
        page.addPushButton("go", 72, 570, 90, 20, "Go", Action.goTo(editor.page(1)));
        return editor.toBytes();
    }

    /** What flattening draws for fields without appearances: here, for those in a standard font. */
    private static byte[] draw(byte[] data) {
        Editor editor = new Editor(new PdfReader(replace(data, "/AP ", "/XP ")));
        editor.setField("marks", "1");
        editor.setField("hebrew", "1");
        editor.flattenFields();
        return editor.toBytes();
    }

    private static byte[] replace(byte[] data, String from, String to) {
        String text = new String(data, StandardCharsets.ISO_8859_1);
        assertTrue(text.contains(from));
        return text.replace(from, to).getBytes(StandardCharsets.ISO_8859_1);
    }

    private static String sha(byte[] data) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
    }

    @Test
    void identicalAcrossLanguages() throws Exception {
        byte[] data = sample();
        assertEquals(FORM_SHA256, sha(data));
        assertEquals(FILLED_SHA256, sha(fill(data)));
        assertEquals(DRAWN_SHA256, sha(draw(data)));
    }

    @Test
    void readBack() throws Exception {
        PdfReader reader = new PdfReader(fill(sample()));
        for (FormField field : reader.getFields()) {
            if (field.name().equals("send")) {
                assertEquals("button", field.kind());
                assertNull(field.value());
            } else if (field.name().equals("code")) {
                assertEquals("0123456789", field.value());
                assertEquals(1 << 24, field.flags());
            }
        }
        // As they were made, whatever page they are on; those of an edit after those of the file.
        PdfDictionary form = (PdfDictionary) reader.resolve(reader.getCatalog().get("AcroForm"));
        List<PdfObject> order = new ArrayList<>();
        ((PdfArray) reader.resolve(form.get("CO"))).forEach(ref -> order.add(((PdfDictionary) reader.resolve(ref)).get("T")));
        assertEquals(List.of(PdfString.text("total"), PdfString.text("double"), PdfString.text("last")), order);
        List<String> found = reader.getActions().stream().map(a -> a.name() + " " + a.trigger() + " " + a.kind() + " "
                + (a.value() != null ? a.value() : a.target())).toList();
        assertTrue(found.contains("total calculate JavaScript AFSimple_Calculate(\"SUM\", [\"price\", \"postage\"]);"));
        assertTrue(found.contains("send click SubmitForm https://example.com/form"));
        assertTrue(found.contains("go click GoTo 1"));
    }

    @Test
    void scripts() throws Exception {
        List<FieldScripts> made = List.of(
                FieldScripts.number(2),
                FieldScripts.number(0, "1234,56", " \u20ac", true),
                FieldScripts.percent(1, "1'234.56"),
                FieldScripts.date("dd \"mmm\" yyyy\\"),
                FieldScripts.range(-1.5, 100.0),
                FieldScripts.range(null, 0.000001),
                FieldScripts.range(1_000_000.0, null),
                FieldScripts.calculation("sum", List.of("a.b", "\ud83d\ude00\u007f")),
                FieldScripts.calculation("product", List.of("x")),
                FieldScripts.calculation("average", List.of("x")),
                FieldScripts.calculation("minimum", List.of("x")),
                FieldScripts.calculation("maximum", List.of("x", "y")));
        List<String> codes = made.stream().flatMap(s -> Stream.of(s.keystroke(), s.format(), s.validate(), s.calculate()))
                .filter(Objects::nonNull).toList();
        assertEquals(Files.readAllLines(DATA.resolve("field-scripts.txt")).stream().filter(line -> !line.startsWith("#"))
                .toList(), codes);
    }

    @Test
    void wrongScripts() {
        Page page = new Document().addPage();
        FieldOptions scripted = options().scripts(FieldScripts.number(2));
        List<Executable> wrong = List.of(
                () -> new FieldScripts(null, null, null, null),
                () -> new FieldScripts(null, "", null, null),
                () -> FieldScripts.number(-1),
                () -> FieldScripts.number(11),
                () -> FieldScripts.number(2, "1 234", "", false),
                () -> FieldScripts.date(""),
                () -> FieldScripts.range(null, null),
                () -> FieldScripts.range(2.0, 1.0),
                () -> FieldScripts.range(0.0000001, null),
                () -> FieldScripts.range(Double.NaN, null),
                () -> FieldScripts.range(0.0, Double.POSITIVE_INFINITY),
                () -> FieldScripts.calculation("median", List.of("x")),
                () -> FieldScripts.calculation("sum", List.of()),
                () -> FieldScripts.calculation("sum", List.of("")),
                () -> FieldScripts.number(2).plus(FieldScripts.percent(2)),
                () -> page.addCheckbox("a", 0, 0, 10, true, scripted),
                () -> page.addListBox("a", 0, 0, 10, 10, List.of("x"), null, scripted),
                () -> page.addRadioGroup("a", List.of(new RadioButton("x", 0, 0)), null, 10, scripted),
                () -> page.addPushButton("a", 0, 0, 10, 10, "x", null, scripted));
        for (Executable make : wrong) {
            assertThrows(IllegalArgumentException.class, make);
        }
    }

    @Test
    void wrongCombsAndButtons() {
        Document doc = new Document();
        Page page = doc.addPage();
        for (FieldOptions o : List.of(options(), options().maxLength(1001), options().maxLength(5).multiline(true),
                options().maxLength(5).password(true))) {
            assertTrue(assertThrows(IllegalArgumentException.class,
                    () -> page.addTextField("a", 0, 0, 100, 20, "", o.comb(true))).getMessage().contains("comb field"));
        }
        assertThrows(IllegalArgumentException.class,
                () -> page.addTextField("a", 0, 0, 100, 20, "123", options().maxLength(2).comb(true)));
        assertThrows(IllegalArgumentException.class, () -> page.addPushButton("a", 0, 0, 100, 20, "\u4e2d", null));
        assertThrows(IllegalArgumentException.class,
                () -> page.addPushButton("a", 0, 0, 100, 20, "x", Action.goTo(new Document().addPage())));
        page.addPushButton("a", 0, 0, 100, 20, "x", null, options().required(true));
        PdfReader reader = new PdfReader(doc.toBytes());
        assertEquals(1 << 16, reader.getFields().get(0).flags());
        Editor editor = new Editor(reader);
        assertThrows(IllegalArgumentException.class, () -> editor.setField("a", "y"));
    }

    @Test
    void theLengthOfAValueIsInCharacters() throws Exception {
        Page page = new Document().addPage();
        FieldOptions o = options().font(font("font.ttf")).maxLength(2);
        String smile = "\ud83d\ude00";
        page.addTextField("a", 0, 0, 100, 20, smile + smile, o);
        page.addTextField("b", 0, 0, 100, 20, smile + smile, o.comb(true));
        assertThrows(IllegalArgumentException.class,
                () -> page.addTextField("c", 0, 0, 100, 20, smile + smile + smile, o));
    }

    @Test
    void cells() {
        assertEquals(List.of("a\u0301", "e", "1"), Forms.cells("a\u0301e1"));
        // From right to left, with the brackets turned, but for the number.
        assertEquals(List.of("1", "2", "(", "\u05d1", ")", "\u05d0\u05b8"), Forms.cells("\u05d0\u05b8(\u05d1)12"));
    }

    /** Without a length, with too much of it, in several lines or for a password: the text is as in any field. */
    @Test
    void combsOfFilesThatAreNone() {
        for (String[] change : new String[][] {{"/MaxLen 10", "/MaxLen 2147483647"}, {"/MaxLen 10", "/MaxLen 0"},
                {"/MaxLen 10", "/MaxLen -5"}, {"/MaxLen 10", "/MaxLen [1]"}, {"/Ff 16777216", "/Ff 16781312"},
                {"/Ff 16777216", "/Ff 16785408"}}) {
            Document doc = new Document();
            doc.setCompress(false);
            doc.addPage().addTextField("a", 72, 700, 200, 20, "AB", options().maxLength(10).comb(true));
            Editor editor = new Editor(new PdfReader(replace(doc.toBytes(), change[0], change[1])));
            editor.setField("a", "ABC");
            PdfReader reader = new PdfReader(editor.toBytes());
            PdfDictionary looks = (PdfDictionary) reader.resolve(reader.getFields().get(0).dictionary().get("AP"));
            String drawn = new String(((PdfStream) reader.resolve(looks.get("N"))).getData(), StandardCharsets.ISO_8859_1);
            assertTrue(drawn.contains("(ABC) Tj") || drawn.contains("(***) Tj"));
            assertFalse(drawn.contains(" l\n"));
        }
    }

    @Test
    void aTextLongerThanTheCombIsCut() {
        Document doc = new Document();
        doc.setCompress(false);
        doc.addPage().addTextField("a", 72, 700, 200, 20, "ABCDE", options().maxLength(5).comb(true));
        Editor editor = new Editor(new PdfReader(replace(replace(doc.toBytes(), "/MaxLen 5", "/MaxLen 3"), "/AP ", "/XP ")));
        editor.flattenFields();
        assertEquals("ABC", new PdfReader(editor.toBytes()).extractText(0).replaceAll("\\s", ""));
    }

    @Test
    void pdfa() throws Exception {
        for (int i = 0; i < 2; i++) {
            Document doc = new Document();
            doc.setPdfA("2B");
            doc.getInfo().setTitle("x");
            FieldOptions o = options().font(font("font.ttf"));
            if (i == 0) {
                doc.addPage().addPushButton("a", 0, 0, 100, 20, "H", Action.uri("https://example.com"), o);
            } else {
                doc.addPage().addTextField("a", 0, 0, 100, 20, "", o.scripts(FieldScripts.number(2)));
            }
            assertTrue(assertThrows(IllegalStateException.class, doc::toBytes).getMessage()
                    .contains("push buttons and scripts"));
        }
    }

    @Test
    void merged() throws Exception {
        Assembler assembler = new Assembler();
        assembler.addPages(new PdfReader(sample()));
        PdfReader reader = new PdfReader(assembler.toBytes());
        PdfDictionary form = (PdfDictionary) reader.resolve(reader.getCatalog().get("AcroForm"));
        assertEquals(2, ((PdfArray) reader.resolve(form.get("CO"))).size());
        assertEquals("event.value = 2;", reader.getActions().stream().filter(a -> a.trigger().equals("calculate")).toList()
                .get(1).value());
    }
}
