package io.github.robertncl.pdflib;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeout;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** Pages of other documents, and copies of its own, put into an existing document. */
class InsertPagesTest {

    // Built the same way in the Python and .NET suites: the edits of edited(), whole and incremental.
    private static final Map<String, List<String>> SHA256 = Map.of(
            "fields", List.of("b9e059c4ef99d94d6777359e12e77a0c65410b3ff3a77b11afb5d40f2a635500",
                    "0f80a09d404bce38dc7960869bc3fffd9bd7ac340b9c64c2c246c569dd407abb"),
            "flat", List.of("577bf5023b4001c7b84d1f101278f8b7448f76514d2fc4c5533ab86929e01912",
                    "d075a13b9f566b49b45fb95611d53f2e5298eb1239e731d7cca553007a5683d2"),
            "tagged", List.of("cc5f3c9d9296250577f5a443fc8f856e069afeb28ed5fd86dad1f410172d798a",
                    "f80c87b92d95ba224d276e4fcfa257e9fd5b5c24f232598ffa0236dbe078cb9c"),
            "own", List.of("9062d0af5db8a462ba5b0544b077c3fd5200723bffda139114e2dd584510c8aa",
                    "1637be30a81f74a6a506c8fa86764f4509c3d7d8f8aa1bab8e5728dfc6839df3"),
            "many", List.of("c29a64ad36e8616567440eba865ea875117b6f7e758cbff191100078e95d72b4",
                    "3213cbe9fc12638ded71ee7a9c6190fa37a8d2cb908c04c412ac2abc775939df"));

    private static PdfReader read(String name) throws Exception {
        return new PdfReader(Files.readAllBytes(Path.of("..", "testdata").resolve(name)));
    }

    private static SharedObjectsTest.Pdf pdf(int pages, String tree) {
        SharedObjectsTest.Pdf pdf = new SharedObjectsTest.Pdf();
        pdf.pages = pages;
        pdf.tree = tree;
        return pdf;
    }

    private static byte[] edited(String name, boolean incremental) throws Exception {
        Editor editor = new Editor(read(switch (name) {
            case "fields", "flat" -> "form-fields.pdf";
            case "tagged" -> "tags/report.pdf";
            default -> "page-tree.pdf";
        }));
        switch (name) {
            case "fields" -> {
                editor.insertPages(1, read("form-fields.pdf"), 2, 0);
                EditPage page = editor.page(1);
                page.drawText("on top", 20, 20);
                page.getUnder().drawRect(0, 0, 50, 50, Paint.rgb(0, 0, 0), Paint.rgb(1, 1, 0), 1);
                page.addTextField("name_2", 20, 40, 100, 20, "new");
                editor.page(0).addPageLink(10, 10, 20, 20, page);
                editor.page(2).rotate(90);
            }
            case "flat" -> {
                editor.insertPages(3, read("form-fields.pdf"), 0);
                editor.flattenFields();
            }
            case "tagged" -> {
                editor.setTagged(true);
                editor.insertPages(1, read("tags/letter.pdf"));
                try (MarkedContent mark = editor.page(1).mark("Note")) {
                    editor.page(1).drawText("seen", 20, 20);
                }
                editor.page(0).drawText("first", 20, 20);
            }
            case "own" -> {
                editor.insertPages(6, editor.getReader(), 4, 0);
                editor.deletePage(0);
            }
            default -> {
                editor.insertPages(6, read("form-fields.pdf"), 1, 1);
                editor.insertPages(0, read("tags/report.pdf"));
                editor.insertPages(5, read("page-tree.pdf"), 0, 3);
                editor.movePage(0, 8);
                editor.deletePage(1);
            }
        }
        return editor.toBytes(incremental);
    }

    @Test
    void sameInEveryLanguage() throws Exception {
        for (Map.Entry<String, List<String>> sample : SHA256.entrySet()) {
            for (int i = 0; i < 2; i++) {
                assertEquals(sample.getValue().get(i), HexFormat.of().formatHex(
                        MessageDigest.getInstance("SHA-256").digest(edited(sample.getKey(), i == 1))), sample.getKey());
            }
            PdfReader one = new PdfReader(edited(sample.getKey(), false));
            PdfReader two = new PdfReader(edited(sample.getKey(), true));
            assertEquals(EditorPagesTest.texts(one), EditorPagesTest.texts(two));
            assertEquals(EditorPagesTest.outline(one.getOutline()), EditorPagesTest.outline(two.getOutline()));
            assertEquals(EditorPagesTest.fields(one), EditorPagesTest.fields(two));
            assertEquals(AssemblerTagsTest.tree(one), AssemblerTagsTest.tree(two));
        }
    }

    @Test
    void fieldsGetNamesThatAreFree() throws Exception {
        PdfReader reader = new PdfReader(edited("fields", false));
        assertEquals("{choice=[0, 3, 4], choice_2=[2, 1], group.first=[0], group.inner.second=[3], group.inner.third=[4], "
                + "group_2.first=[2], group_2.inner.third=[1], name=[0], name_2=[1], name_3=[2], nowhere=[null], "
                + "signed=[0], unsigned=[3]}", EditorPagesTest.fields(reader).toString());
        PdfDictionary form = (PdfDictionary) reader.resolve(reader.getCatalog().get("AcroForm"));
        PdfDictionary resources = (PdfDictionary) reader.resolve(form.get("DR"));
        assertTrue(((PdfDictionary) reader.resolve(resources.get("Font"))).keySet()
                .containsAll(Set.of("Helv", "My Font", "Unused", "My Font_2")));
        assertEquals(new PdfInteger(3), form.get("SigFlags"));
        Editor editor = new Editor(reader); // and now they can be filled in
        editor.setField("name_3", "Bea");
        assertEquals("Bea", new PdfReader(editor.toBytes()).getFields().stream()
                .filter(f -> f.name().equals("name_3")).findFirst().orElseThrow().value());
    }

    @Test
    void fieldsOfInsertedPagesAreFlattenedToo() throws Exception {
        PdfReader reader = new PdfReader(edited("flat", false));
        assertFalse(reader.getCatalog().containsKey("AcroForm"));
        assertTrue(reader.getFields().isEmpty());
        assertArrayEquals(TextExtractor.pageContent(reader, reader.getPages().get(0)),
                TextExtractor.pageContent(reader, reader.getPages().get(3)));
        for (int i = 0; i < 4; i++) {
            assertTrue(reader.getAnnotations(i).stream().noneMatch(a -> a.subtype().equals("Widget")));
        }
    }

    @Test
    void tagsArePutWhereThePagesAre() throws Exception {
        PdfReader reader = new PdfReader(edited("tagged", false));
        AssemblerTagsTest.check(reader);
        assertEquals("Document[Heading=H1[0.0] Body=P[0.1 4.0] Unknown=Other[] Table[TR[TH#h1[0.2] TH#h2[0.3]] TR[TD[0.4] TD[3.0]] "
                + "TR[TD[3.1] TD[]]] Note#n1[3.2] Figure[3.0x Caption[3.1x]] Link[0@] P[0.0x] Heading_3=H2[1.0] "
                + "Table[Caption_2=P[1.3] TR[TH#h1_2[1.1] TD[1.2]]] Note[1.0x] Unknown_2=P[2.0] Body=P[4.2 Form[4@]]]",
                AssemblerTagsTest.tree(reader));
        assertEquals(List.of("de", "de", "en", "de-AT"),
                reader.getStructure().get(0).children().stream().map(StructureElement::language).toList().subList(8, 12));
    }

    @Test
    void copiesOfTheDocumentsOwnPages() throws Exception {
        PdfReader reader = new PdfReader(edited("own", false));
        assertEquals(List.of("Page 2", "Page 3", "Page 4", "Page 5", "Page 6", "Page 5", "Page 1"), EditorPagesTest.texts(reader));
        assertEquals(List.of("ii", "A-7", "A-8", "A-9", "B", "", ""), reader.getPageLabels());
        assertTrue(EditorPagesTest.outline(reader.getOutline()).endsWith(", One 6"));
        // The copies use the images of the document, and links on them open its pages.
        byte[] source = pdf(2, "")
                .put(5, SharedObjectsTest.stream("/Type/XObject/Subtype/Image/Width 100/Height 100/BitsPerComponent 8/ColorSpace/DeviceGray",
                        "x".repeat(10_000)))
                .put(10, "<</Type/Page/Parent 2 0 R/MediaBox[0 0 9 9]/Resources<</XObject<</I 5 0 R>>>>/Annots[6 0 R 7 0 R]>>")
                .put(6, "<</Subtype/Link/Rect[0 0 1 1]/Dest[11 0 R/Fit]>>")
                .put(7, "<</Subtype/Link/Rect[0 0 1 1]/Dest[10 0 R/Fit]>>").bytes();
        Editor editor = new Editor(new PdfReader(source));
        for (int i = 0; i < 5; i++) {
            editor.insertPages(2, editor.getReader(), 0);
        }
        byte[] out = editor.toBytes();
        assertTrue(out.length < source.length + 4000);
        PdfReader copied = new PdfReader(out);
        List<List<Integer>> places = new ArrayList<>();
        for (int page : new int[] {0, 2, 6}) {
            List<Integer> links = new ArrayList<>();
            for (PdfObject link : (PdfArray) copied.resolve(copied.getPages().get(page).get("Annots"))) {
                links.add(copied.getPageReferences().indexOf(((PdfArray) ((PdfDictionary) copied.resolve(link)).get("Dest")).get(0)));
            }
            places.add(links);
        }
        assertEquals(List.of(List.of(1, 0), List.of(1, 2), List.of(1, 2)), places); // of several copies, they open the first
    }

    @Test
    void severalInsertions() throws Exception {
        PdfReader reader = new PdfReader(edited("many", false));
        assertEquals(List.of("100", "Page 1", "Page 2", "Page 1", "Page 4", "Page 3", "Page 4", "Report", "Page 5", "Page 6", "", ""),
                EditorPagesTest.texts(reader).stream().map(text -> text.split("\n")[0]).toList());
        assertEquals("One 1 (Two 2 (Two A 2, Two B 5), Three 2), Four null, One 3", EditorPagesTest.outline(reader.getOutline()));
        assertEquals(List.of("Document", "Sect", "Sect", "Document", "P"), // by their pages
                reader.getStructure().get(0).children().stream().map(StructureElement::type).toList());
    }

    @Test
    void withoutWhatComesAlong() throws Exception {
        Editor editor = new Editor(read("tags/report.pdf"));
        editor.insertPages(0, read("page-tree.pdf"), null, false, false, false);
        PdfReader reader = new PdfReader(editor.toBytes());
        assertEquals(9, reader.getPages().size());
        assertTrue(reader.getOutline().isEmpty());
        assertEquals(Set.of("name"), EditorPagesTest.fields(reader).keySet());
        assertEquals(read("tags/report.pdf").getStructure().get(0).children().size(), reader.getStructure().get(0).children().size());
    }

    @Test
    void intoAPlainDocument() throws Exception {
        // It has no form, outline or tags: it gets the first two. What its pages inherit is not for the new ones.
        Editor editor = new Editor(pdf(2, "/CropBox[0 0 5 5]/Rotate 90/Resources<</Font<</F 1>>>>").open());
        editor.insertPages(1, new SharedObjectsTest.Pdf().put(10, "<</Type/Page/Parent 2 0 R/MediaBox[0 0 50 60]>>").open());
        editor.insertPages(3, read("page-tree.pdf"));
        EditPage page = editor.page(1);
        page.drawText("on the bare page", 1, 1);
        assertEquals(List.of(50.0, 60.0, 0), List.of(page.getWidth(), page.getHeight(), page.getRotation()));
        PdfReader reader = new PdfReader(editor.toBytes());
        PdfDictionary bare = reader.getPages().get(1);
        assertEquals(PdfArray.of(0, 0, 50, 60), bare.get("CropBox"));
        assertEquals(new PdfInteger(0), bare.get("Rotate"));
        assertFalse(((PdfDictionary) bare.get("Resources")).containsKey("Font"));
        assertFalse(reader.getCatalog().containsKey("StructTreeRoot"));
        assertEquals(3, reader.getOutline().get(0).page());
        assertEquals(4, reader.getFields().size());
    }

    @Test
    void signingAnInsertedPage() throws Exception {
        Document document = new Document();
        document.addPage().drawText("contract", 72, 700);
        Editor editor = new Editor(new PdfReader(document.toBytes()));
        editor.insertPages(1, read("form-fields.pdf"), 0);
        editor.sign(SignatureTest.signer(), new SignatureOptions().field("name").page(1).rect(300, 20, 100, 50).time(SignatureTest.TIME));
        PdfReader reader = new PdfReader(editor.toBytes());
        assertEquals("name", reader.getSignatures().get(0).name());
        assertTrue(reader.getSignatures().get(0).valid());
        assertTrue(EditorPagesTest.fields(reader).containsKey("name_2"));
    }

    @Test
    void longValuesAndManyCallsAreQuick() throws Exception {
        byte[] data = AssemblerTest.sharing(2000);
        assertTimeout(Duration.ofSeconds(10), () -> {
            Editor editor = new Editor(new PdfReader(data));
            editor.insertPages(1, editor.getReader());
            editor.insertPages(5, new PdfReader(data));
            assertTrue(editor.toBytes().length < 8 * data.length);
            Editor many = new Editor(read("page-tree.pdf"));
            PdfReader reader = read("page-tree.pdf");
            for (int i = 0; i < 3000; i++) {
                many.insertPages(1, reader, 5);
            }
            assertEquals(3006, new PdfReader(many.toBytes()).getPages().size());
        });
    }

    @Test
    void whatIsRefused() throws Exception {
        Editor editor = new Editor(read("page-tree.pdf"));
        PdfReader other = read("page-tree.pdf");
        assertThrows(IndexOutOfBoundsException.class, () -> editor.insertPages(-1, other));
        assertThrows(IndexOutOfBoundsException.class, () -> editor.insertPages(7, other));
        assertThrows(IndexOutOfBoundsException.class, () -> editor.insertPages(0, other, 6));
        assertThrows(IndexOutOfBoundsException.class, () -> editor.insertPages(0, other, -1));
        assertEquals(6, editor.getPageCount());
        editor.insertPages(0, new SharedObjectsTest.Pdf().put(10, "<</Type/Page/Parent 2 0 R/MediaBox[0 0 0 9]>>").open());
        assertEquals("page 0 has an empty media box", // it can be there, but not be drawn on
                assertThrows(PdfSyntaxException.class, () -> editor.page(0)).getMessage());
        assertEquals(7, new PdfReader(editor.toBytes()).getPages().size());
        editor.page(1).redact(0, 0, 10, 10);
        assertEquals("pages cannot be inserted and redacted in one edit: save, then redact",
                assertThrows(IllegalStateException.class, editor::toBytes).getMessage());
    }
}
