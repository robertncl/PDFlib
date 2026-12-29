package io.github.robertncl.pdflib;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTimeout;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** The settings of the layers that copied pages use, kept by merge, split and insertPages. */
class LayerSettingsTest {

    private static final List<String> PLAN = List.of("Base", "-Base/Walls", "-Base/Grid!", "Services", "Services/Pipes",
            "English", "-French");

    private static PdfReader read(String name) throws IOException {
        return new PdfReader(Path.of("..", "testdata", "layers", name));
    }

    private static byte[] built(String name) throws IOException {
        PdfReader drawing = read("drawing.pdf");
        PdfReader notes = read("notes.pdf");
        if (name.equals("merge")) {
            return Assembler.merge(List.of(drawing, notes), null);
        }
        if (name.equals("split")) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            Assembler.split(drawing, 1).forEach(out::writeBytes);
            return out.toByteArray();
        }
        if (name.equals("insert")) {
            Editor editor = new Editor(drawing);
            editor.insertPages(1, notes);
            return editor.toBytes();
        }
        Editor editor = new Editor(notes);
        editor.insertPages(1, drawing, 1, 0);
        editor.insertPages(0, notes, 1);
        editor.setLayerVisible(0, true);
        try (var scope = editor.page(0).layer(editor.addLayer("New", false))) {
            editor.page(0).drawText("new", 20, 20);
        }
        return editor.toBytes(true);
    }

    /** Each layer's name, after a - if it is hidden, with a ! if it is locked, under the name of the one above it. */
    private static List<String> layers(byte[] data) {
        List<LayerInfo> listed = new PdfReader(data).getLayers();
        return listed.stream().map(x -> (x.visible() ? "" : "-")
                + (x.parent() == null ? "" : listed.get(x.parent()).name() + "/") + x.name() + (x.locked() ? "!" : "")).toList();
    }

    private static List<String> join(List<String> first, String... more) {
        List<String> all = new ArrayList<>(first);
        all.addAll(List.of(more));
        return all;
    }

    @ParameterizedTest
    @CsvSource({ // as in the Python and .NET suites
        "merge, ce59a103fde7d261a437c6a1c593e977fb9ca502860bd5ea420ab9f15d29a166",
        "split, 7e3ae5fb0bbcc061f8b4830d6b7ae814595e9ed42f9c36a6e586aeba1b16ef1b",
        "insert, 8c276bb99b7717952dca46552e779cb02d55e759d59023608877de6065dab03e",
        "update, 5023d491c209821283fdf5690efab3da37f9da67d475fd7d1135255353fdab24"})
    void sameInEveryLanguage(String name, String expected) throws Exception {
        assertEquals(expected, SignatureTest.sha256(built(name)));
    }

    @Test
    void merge() throws IOException {
        byte[] data = built("merge");
        assertEquals(join(PLAN, "Draft", "Construction", "-Remarks", "Base", "-Sketch"), layers(data));
        PdfReader reader = new PdfReader(data);
        PdfDictionary properties = (PdfDictionary) reader.getCatalog().get("OCProperties");
        assertEquals("<< /Name (Layers) /Order [7 0 R [8 0 R 9 0 R] 24 0 R [11 0 R] [25 0 R 12 0 R 13 0 R] 17 0 R 16 0 R 19 0 R "
                + "20 0 R 21 0 R] /OFF [8 0 R 9 0 R 13 0 R 19 0 R 21 0 R] /Locked [9 0 R] /RBGroups [[12 0 R 13 0 R]] /AS ["
                + "<< /Event /View /OCGs [17 0 R] /Category [/Zoom] >> << /Event /View /OCGs [17 0 R] /Category [/View] >> "
                + "<< /Event /Print /OCGs [8 0 R 17 0 R] /Category [/Print] >>] >>",
                new String(properties.get("D").toBytes(), java.nio.charset.StandardCharsets.ISO_8859_1));
        PdfReference sketch = (PdfReference) ((PdfArray) properties.get("OCGs")).get(11);
        assertEquals(PdfArray.of(new PdfName("Design"), new PdfName("View")),
                ((PdfDictionary) reader.resolve(sketch)).get("Intent")); // so that it stays hidden
    }

    @Test
    void splitKeepsWhatEachPartUses() throws IOException {
        List<List<String>> parts = Assembler.split(read("drawing.pdf"), 1).stream().map(LayerSettingsTest::layers).toList();
        assertEquals(List.of(PLAN.subList(0, 3), PLAN.subList(3, 7), List.of("Base", "Draft", "Construction")), parts);
    }

    @Test
    void oneReaderHasItsLayersOnce() throws IOException {
        Assembler out = new Assembler();
        PdfReader reader = read("drawing.pdf");
        out.addPages(reader, 0, 0);
        out.addPages(reader, 1);
        assertEquals(PLAN, layers(out.toBytes()));
        Document doc = new Document();
        doc.addPage();
        byte[] without = Assembler.merge(List.of(new PdfReader(doc.toBytes())), null);
        assertFalse(new PdfReader(without).getCatalog().containsKey("OCProperties"));
    }

    @Test
    void insert() throws IOException {
        assertEquals(join(PLAN, "Draft", "-Construction", "-Unused!", "-Remarks", "Base", "-Sketch"), layers(built("insert")));
        List<String> expected = new ArrayList<>(List.of("Remarks", "Base", "-Sketch", "-New"));
        expected.addAll(PLAN); // those of the document itself only once
        assertEquals(expected, layers(built("update")));
    }

    @Test
    void aConfigurationForNothing() throws IOException {
        SharedObjectsTest.Pdf pdf = new SharedObjectsTest.Pdf().put(3, "<</Type/OCG/Name(own)>>");
        pdf.catalog = "/OCProperties<</OCGs[3 0 R]/D<</Intent[]>>>>";
        Editor editor = new Editor(new PdfReader(pdf.bytes()));
        editor.insertPages(1, read("drawing.pdf"), 0);
        assertEquals(List.of("own", "Base", "-Base/Walls", "-Base/Grid!"), layers(editor.toBytes()));
    }

    @Test
    void whatCannotBeReadIsMissing() {
        SharedObjectsTest.Pdf pdf = new SharedObjectsTest.Pdf().put(3, "<</Type/OCG/Name(x)>>")
                .put(5, "<</Name(" + "x".repeat(200_000));
        pdf.catalog = "/OCProperties<</OCGs[3 0 R" + " 5 0 R".repeat(20_000) + "]/D<</OFF[3 0 R]/AS 5 0 R>>>>";
        pdf.page = "/Resources<</Properties<</a 3 0 R>>>>";
        assertTimeout(Duration.ofSeconds(5), () -> assertEquals(List.of("-x"),
                layers(Assembler.merge(List.of(new PdfReader(pdf.bytes())), null))));
    }

    /** Long arrays and strings that much refers to: written as often as that, they would be very long. */
    private static byte[] hostile(int count, String name) {
        SharedObjectsTest.Pdf pdf = new SharedObjectsTest.Pdf().put(3, "[" + SharedObjectsTest.refs(5000, 5000 + count) + "]")
                .put(4, "(" + name + ")").put(5, "[4 0 R " + "5 0 R 3 0 R ".repeat(count) + "]")
                .put(6, "<</Event/View/Category[/View/Zoom]/OCGs 3 0 R>>").put(7, "[" + "/View".repeat(count) + "]")
                .put(9, "<</Length 0>>stream\n\nendstream")
                .put(5000, count, i -> "<</Type/OCG/Name 4 0 R/Intent 7 0 R>>");
        pdf.catalog = "/OCProperties<</OCGs 3 0 R/D<</Intent/All/OFF 3 0 R/Locked 3 0 R/RBGroups[" + "3 0 R ".repeat(count)
                + "]/AS[" + "6 0 R <</Event/Print/Category 7 0 R/OCGs 3 0 R>>".repeat(count)
                + "]/Order[" + "[4 0 R 3 0 R]5 0 R".repeat(count) + "]>>>>";
        pdf.pages = count;
        pdf.page = "/Contents 9 0 R/Resources<</Properties<</p0 5000 0 R/p1 5001 0 R/p2 5002 0 R/p3 5003 0 R>>>>";
        return pdf.bytes();
    }

    @Test
    void hostileSettingsAreQuick() {
        byte[] data = hostile(2000, "n".repeat(120_000));
        byte[] pages = hostile(1000, "n");
        assertTimeout(Duration.ofSeconds(10), () -> {
            assertTrue(Assembler.merge(List.of(new PdfReader(data)), null).length < 2 * data.length);
            List<byte[]> parts = Assembler.split(new PdfReader(pages), 1);
            assertTrue(parts.stream().allMatch(part -> part.length < 8000));
            assertEquals(List.of("-n!", "-n!", "-n!", "-n!"), layers(parts.get(999)));
        });
    }
}
