package io.github.robertncl.pdflib;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.Consumer;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** Pages moved, deleted and added in an existing document. */
class EditorPagesTest {

    // Built the same way in the Python and .NET suites: the edits of edited(), whole and incremental.
    private static final Map<String, List<String>> SHA256 = Map.of(
            "delete", List.of("6f6029ae0b6f24bcf70539809a08417dacdec24708c539332c79e03d0aff4ee9",
                    "95ef3451d602d7caa121d80f513de3a21a3b798c3489d4d4effab70a88f35a6e"),
            "move", List.of("cd602fef51bf66d4cf5620c4c102334039c7d92b791df8e86c0d5dc0d8bed6fd",
                    "c1f39ba445f6bec79bea6d4b126ee18172f81c56ee7d1d92f785fa9685d3808f"),
            "select", List.of("fcc85fb293020dc63647d762f5d516b37c6899f9e3b78af36b8ef75957771298",
                    "83d287300f8aa1765c0b7ce02e95c53c15f82e97bbaf04a4ebb29f581b11305b"),
            "insert", List.of("a226fe1bf4d75ffe687ecc0f18e8d98d8a3f2c406a5e10e7d925084ba8851b3e",
                    "8d96896dbefc680584a2bdca68b73cec25420c7570e7ca9025ed11a2e1e9ba61"),
            "tagged", List.of("08c32a4a3951243887be90624963a2349abeba64720d19482483294fd3be9a36",
                    "b94f3190ec369aeebc7ddd01b9b51fd26c162846825f210aa551534282a7acf4"));

    private static byte[] pages() throws Exception {
        return Files.readAllBytes(Path.of("..", "testdata", "page-tree.pdf"));
    }

    private static Editor open() throws Exception {
        return new Editor(new PdfReader(pages()));
    }

    private static byte[] edited(String name, boolean incremental) throws Exception {
        Editor editor = open();
        switch (name) {
            case "delete" -> editor.deletePage(1);
            case "move" -> {
                editor.movePage(0, 5);
                editor.movePage(3, 1);
            }
            case "select" -> {
                editor.selectPages(List.of(5, 2, 0));
                editor.page(1).drawText("drawn", 20, 100);
            }
            case "insert" -> {
                EditPage first = editor.insertPage(0);
                first.drawText("cover", 72, 700);
                first.addPageLink(72, 690, 40, 20, editor.page(3));
                first.addTextField("new", 72, 600, 100, 20, "typed");
                editor.insertPage(7, 100.5, 50).rotate(90);
            }
            default -> {
                editor.setTagged(true);
                editor.deletePage(2);
                editor.insertPage(1, 200, 100).drawText("new second", 20, 50);
                editor.movePage(4, 0);
            }
        }
        return editor.toBytes(incremental);
    }

    @Test
    void sameInEveryLanguage() throws Exception {
        for (var entry : SHA256.entrySet()) {
            assertEquals(entry.getValue().get(0), SignatureTest.sha256(edited(entry.getKey(), false)), entry.getKey());
            assertEquals(entry.getValue().get(1), SignatureTest.sha256(edited(entry.getKey(), true)), entry.getKey());
        }
    }

    static List<String> texts(PdfReader reader) {
        return IntStream.range(0, reader.getPages().size()).mapToObj(reader::extractText).toList();
    }

    static Map<String, List<Integer>> fields(PdfReader reader) {
        return reader.getFields().stream().collect(Collectors.toMap(FormField::name,
                f -> f.widgets().stream().map(FieldWidget::page).toList(), (a, b) -> a, TreeMap::new));
    }

    static String outline(List<OutlineItem> items) {
        return items.stream().map(i -> i.title() + " " + i.page() + (i.children().isEmpty() ? "" : " (" + outline(i.children()) + ")"))
                .collect(Collectors.joining(", "));
    }

    private static List<String> parts(PdfReader reader) {
        return reader.getStructure().get(0).children().stream().map(reader::structureText).toList();
    }

    @Test
    void delete() throws Exception {
        for (boolean incremental : new boolean[] {false, true}) {
            byte[] data = edited("delete", incremental);
            PdfReader reader = new PdfReader(data);
            assertEquals(List.of("Page 1", "Page 3", "Page 4", "Page 5", "Page 6"), texts(reader));
            assertEquals(List.of("i", "A-7", "A-8", "A-9", "B"), reader.getPageLabels());
            assertEquals(Map.of("both", List.of(1), "group.b", List.of(1)), fields(reader));
            assertEquals("One 0 (Two 1 (Two B 1)), Four null", outline(reader.getOutline()));
            assertEquals(List.of("Page 1", "Page 3", "Page 4"), parts(reader));
            assertFalse(reader.getCatalog().containsKey("OpenAction"));
            String text = new String(data, StandardCharsets.ISO_8859_1);
            assertEquals(incremental, text.contains("a note on page two"));
            assertEquals(incremental, text.startsWith(new String(pages(), StandardCharsets.ISO_8859_1)));
        }
    }

    @Test
    void pagesKeepWhatTheyHad() throws Exception {
        PdfReader reader = new PdfReader(edited("move", false));
        assertEquals(List.of("Page 2", "Page 5", "Page 3", "Page 4", "Page 6", "Page 1"), texts(reader));
        assertEquals(List.of("ii", "A-9", "A-7", "A-8", "B", "i"), reader.getPageLabels());
        assertEquals(Map.of("both", List.of(0, 2), "group.a", List.of(0), "group.b", List.of(2), "own", List.of(0)), fields(reader));
        assertEquals("One 5 (Two 0 (Two A 0, Two B 2), Three 0), Four null", outline(reader.getOutline()));
        assertEquals(List.of("Page 2 Page 3", "Page 4", "Page 1"), parts(reader));
        Editor editor = new Editor(reader);
        assertArrayEquals(new double[] {0, 0, 210, 310}, editor.page(0).getBox());
        assertArrayEquals(new double[] {0, 0, 400, 400}, editor.page(4).getBox());
        assertEquals(List.of(0, 270, 90, 90, 270, 90), IntStream.range(0, 6).mapToObj(i -> editor.page(i).getRotation()).toList());
        assertInstanceOf(PdfReference.class, reader.getPages().get(0).get("Resources"));
    }

    @Test
    void selectInsertAndTag() throws Exception {
        PdfReader selected = new PdfReader(edited("select", false));
        assertEquals(List.of("Page 6", "Page 3\ndrawn", "Page 1"), texts(selected));
        assertEquals(List.of("B", "A-7", "i"), selected.getPageLabels());
        PdfReader inserted = new PdfReader(edited("insert", true));
        assertEquals(List.of("cover", "Page 1", "Page 2", "Page 3", "Page 4", "Page 5", "Page 6", ""), texts(inserted));
        assertEquals(List.of("", "i", "ii", "A-7", "A-8", "A-9", "B", ""), inserted.getPageLabels());
        Editor editor = new Editor(inserted);
        assertArrayEquals(new double[] {0, 0, 595.28, 841.89}, editor.page(0).getBox());
        assertEquals(0, editor.page(0).getRotation());
        assertEquals(List.of(0), fields(inserted).get("new"));
        assertEquals(List.of("Page 1", "new second", "Page 2", "Page 4"), parts(new PdfReader(edited("tagged", false))));
    }

    @Test
    void indexIsTheCurrentPlace() throws Exception {
        Editor editor = open();
        EditPage third = editor.page(2);
        EditPage added = editor.insertPage(0);
        assertEquals(List.of(7, 3, 0), List.of(editor.getPageCount(), third.getIndex(), added.getIndex()));
        assertSame(third, editor.page(3));
        editor.movePage(3, 6);
        assertEquals(6, third.getIndex());
        editor.deletePage(6);
        assertThrows(IllegalStateException.class, third::getIndex);
        editor.deletePage(0);
        assertEquals(List.of("Page 1", "Page 2", "Page 4", "Page 5", "Page 6"), texts(new PdfReader(editor.toBytes())));
    }

    @Test
    void putBackChangesNothing() throws Exception {
        Editor editor = open();
        editor.movePage(1, 4);
        editor.insertPage(2);
        editor.deletePage(2);
        editor.movePage(4, 1);
        assertArrayEquals(open().toBytes(), editor.toBytes());
    }

    @Test
    void wrongArguments() throws Exception {
        Editor editor = open();
        for (Executable wrong : List.<Executable>of(() -> editor.deletePage(6), () -> editor.deletePage(-1),
                () -> editor.movePage(0, 6), () -> editor.movePage(6, 0), () -> editor.insertPage(7), () -> editor.page(6),
                () -> editor.selectPages(List.of(0, 6)))) {
            assertThrows(IndexOutOfBoundsException.class, wrong);
        }
        assertThrows(IllegalArgumentException.class, () -> editor.selectPages(List.of(1, 1)));
        assertThrows(IllegalArgumentException.class, () -> editor.insertPage(0, 0, 10));
        assertThrows(IllegalArgumentException.class, () -> editor.insertPage(0, Double.NaN, 10));
        editor.selectPages(List.of());
        assertThrows(IllegalStateException.class, editor::toBytes);
    }

    @Test
    void whatADeletedPageWasNeededFor() throws Exception {
        Editor linked = open();
        linked.page(0).addPageLink(0, 0, 10, 10, linked.page(2));
        linked.deletePage(2);
        assertThrows(IllegalStateException.class, linked::toBytes);
        Editor tagged = open();
        tagged.setTagged(true);
        tagged.page(2).drawText("tagged", 10, 10);
        assertThrows(IllegalStateException.class, () -> tagged.deletePage(2));
        assertThrows(IllegalStateException.class, () -> tagged.selectPages(List.of(0)));
    }

    @Test
    void signing() throws Exception {
        Editor editor = new Editor(new PdfReader(SignatureTest.contract()));
        editor.insertPage(0);
        editor.sign(SignatureTest.signer(), new SignatureOptions().page(1).rect(72, 560, 220, 60).time(SignatureTest.TIME));
        editor.movePage(1, 0);
        assertThrows(IllegalStateException.class, () -> editor.deletePage(0));
        PdfReader reader = new PdfReader(editor.toBytes(true));
        assertTrue(reader.getSignatures().get(0).valid());
        assertEquals(List.of(0), fields(reader).get("Signature1"));

        SharedObjectsTest.Pdf empty = new SharedObjectsTest.Pdf().put(5, "<</Subtype/Widget/Rect[0 0 9 9]/FT/Sig/T(here)>>")
                .put(11, "<</Type/Page/Parent 2 0 R/MediaBox[0 0 200 200]/Annots[5 0 R]>>");
        empty.catalog = "/AcroForm<</Fields[5 0 R]>>";
        empty.pages = 2;
        Editor signed = new Editor(empty.open());
        signed.sign(SignatureTest.signer(), new SignatureOptions().field("here").time(SignatureTest.TIME));
        signed.deletePage(1);
        assertThrows(IllegalStateException.class, signed::toBytes);

        Editor certify = new Editor(new PdfReader(SignatureTest.contract()));
        certify.sign(SignatureTest.signer(), new SignatureOptions().time(SignatureTest.TIME).certify(Certification.ANNOTATIONS));
        Editor certified = new Editor(new PdfReader(certify.toBytes()));
        certified.insertPage(0);
        assertThrows(PdfPermissionException.class, () -> certified.toBytes(true));
        assertEquals(2, new PdfReader(certified.toBytes()).getPages().size());
    }

    @Test
    void permissions() {
        for (int permission : new int[] {Permission.MODIFY, Permission.ASSEMBLE, Permission.PRINT | Permission.ANNOTATE}) {
            Document doc = new Document();
            IntStream.range(0, 3).forEach(i -> doc.addPage());
            doc.encrypt("user", "owner", permission);
            byte[] data = doc.toBytes();
            for (String password : List.of("user", "owner")) {
                Editor editor = new Editor(new PdfReader(data, password));
                editor.movePage(0, 2);
                editor.deletePage(1);
                if (password.equals("user") && (permission & Permission.ANNOTATE) != 0) {
                    assertThrows(PdfPermissionException.class, editor::toBytes);
                } else {
                    assertEquals(2, new PdfReader(editor.toBytes(), "user").getPages().size());
                }
            }
        }
    }

    @Test
    void damagedPageTree() {
        for (String tree : List.of("10 0 R", "<</Type/Pages/Kids[10 0 R]/Count 1>>")) {
            Editor editor = new Editor(new SharedObjectsTest.Pdf().put(1, "<</Type/Catalog/Pages " + tree + ">>").open());
            editor.insertPage(1, 100, 100);
            for (boolean incremental : new boolean[] {false, true}) {
                PdfReader reader = new PdfReader(editor.toBytes(incremental));
                assertEquals(2, reader.getPages().size());
                assertEquals(new PdfName("Page"), reader.getPages().get(0).get("Type"));
            }
        }
    }

    @Test
    void theCatalogIsNoPage() {
        for (String tree : List.of("/Type/Pages/Kids[1 0 R 10 0 R]/Count 2", "/Type/Pages/Kids[1 0 R]/Count 1", "/Kids[[1 0 R]]")) {
            Editor editor = new Editor(new SharedObjectsTest.Pdf().put(2, "<<" + tree + ">>").open());
            assertEquals(1, editor.getReader().getPages().size()); // if the tree has none, the one that it does not name
            editor.insertPage(0, 100, 100);
            editor.deletePage(1);
            List<PdfDictionary> pages = new PdfReader(editor.toBytes()).getPages();
            assertEquals(1, pages.size());
            assertEquals(PdfArray.of(0, 0, 100, 100), pages.get(0).get("MediaBox"));
        }
    }

    private static String refs(int first) {
        return IntStream.range(first, first + 1200).mapToObj(i -> i + " 0 R").collect(Collectors.joining(" "));
    }

    @Test
    void loopsAndSharedLists() {
        SharedObjectsTest.Pdf loops = new SharedObjectsTest.Pdf().put(5, "<</First 6 0 R/Last 6 0 R>>")
                .put(6, "<</Title(a)/Next 6 0 R/First 6 0 R/Dest[10 0 R/Fit]>>").put(7, "<</T(f)/Kids[7 0 R 8 0 R]>>")
                .put(8, "<</Subtype/Widget/P 10 0 R/Parent 7 0 R/Kids[7 0 R]>>").put(20, "<</Kids[20 0 R 21 0 R]>>")
                .put(21, "<</Names[(a)[10 0 R/Fit](b)[11 0 R/Fit]]/Kids[20 0 R]>>")
                .put(22, "<</K[23 0 R 22 0 R]/ParentTree 24 0 R>>").put(23, "<</S/P/Pg 10 0 R/K[0 23 0 R 22 0 R]>>")
                .put(24, "<</Kids[24 0 R]/Nums[0 23 0 R]>>");
        loops.catalog = "/Outlines 5 0 R/AcroForm<</Fields[7 0 R]>>/Names<</Dests 20 0 R>>/StructTreeRoot 22 0 R";
        loops.pages = 2;
        Editor editor = new Editor(loops.open());
        editor.movePage(0, 1);
        editor.deletePage(1);
        PdfReader reader = new PdfReader(editor.toBytes());
        assertEquals(1, reader.getPages().size());
        assertTrue(reader.getOutline().isEmpty());

        // 1,200 fields that each have the same 1,200 kids: too many to go through.
        SharedObjectsTest.Pdf shared = new SharedObjectsTest.Pdf().put(5, "[" + refs(2000) + "]").put(2000, 1200, i -> "<</Subtype/Widget>>")
                .put(4000, 1200, i -> "<</T(f)/Kids 5 0 R>>");
        shared.catalog = "/AcroForm<</Fields[" + refs(4000) + "]>>";
        shared.pages = 2;
        Editor many = new Editor(shared.open());
        many.deletePage(0);
        assertTrue(assertThrows(PdfSyntaxException.class, many::toBytes).getMessage().contains("too many to delete pages"));
    }

    /** Object 4, the page's content, is not where the file says, and object 1 is there twice. */
    @Test
    void aCatalogThatARepairLoses() throws Exception {
        byte[] data = Files.readAllBytes(Path.of("..", "testdata", "lost-catalog.pdf"));
        List<Consumer<Editor>> edits = List.of(e -> { }, e -> e.insertPage(0), e -> e.page(0).drawLine(0, 0, 9, 9, 1, Color.BLACK));
        for (Consumer<Editor> edit : edits) {
            Editor editor = new Editor(new PdfReader(data));
            edit.accept(editor);
            for (int i = 0; i < 2; i++) {
                assertEquals("the document catalog is missing",
                        assertThrows(PdfSyntaxException.class, editor::toBytes).getMessage());
            }
        }
    }

    /**
     * Repairing the first file, which reading page 1 does, its object turns out to be a stream that comes
     * later; the trailer of the second names page 1 as the catalog, and there is no page tree.
     */
    @ParameterizedTest
    @CsvSource({
        "lost-page.pdf, nothing, 'First|Second', 248939c619b79ceb227d8d7df2792c841ac2859d5b0031f982282aedba0341b5",
        "lost-page.pdf, insert, '|First|Second', 4b590ebfcc3968d42480b1c79fb807501dd7b397070807a7554b1f2eff330796",
        "lost-page.pdf, lost, 'Second', d73239566373afb3e9adff63cc1c256496d1b4bbf27a30396cc490d72f32a405",
        "lost-page.pdf, other, 'First', dc19df6fa4a7cc29499eb40bc26a07a607c0f1ac0e7ab36875fa610fee1649cb",
        "lost-page.pdf, draw, 'First Mark|Second', 60931a4b7843e081b726c96e2091ba68e5cb3b1018da4ed0f22576a2b4d498ec",
        "lost-page.pdf, copy, 'First|Second|First', bef71fc5b97e0c1bb745cb4235e9c1de184ffefcbd9d5aecc2975f54bf97f32a",
        "page-as-catalog.pdf, nothing, 'First|Second', 96de144b74329e18522334876293e4b0656c334a42c6b61f231d6141c07a435a",
        "page-as-catalog.pdf, insert, '|First|Second', 560dec62c6712dcde41cf2a5b274199497f77e614a0662c0a72d2b69fc14ccb8",
        "page-as-catalog.pdf, lost, 'Second', 3b19e6f6b3f31616f4fd5f5cdb0333a83627b9e1fcba13083c45553b4720a351",
        "page-as-catalog.pdf, other, 'First', 2fd2b035678f3e79c31e46592861905fe5fa0aed2786f1e98576598d97498a30",
        "page-as-catalog.pdf, draw, 'First Mark|Second', 8991562392d72815eca2d487427bc9a096a3c43b71c5643138a89344d3a1934f",
        "page-as-catalog.pdf, copy, 'First|Second|First', 13d0ef61d5ad27b39f81c1c23d2425ce9b67fa67867b5d86e2c613dd173bb66d",
    })
    void aPageThatLosesItsObjectStays(String file, String name, String texts, String hash) throws Exception {
        for (boolean readBefore : new boolean[] {false, true}) {
            PdfReader reader = new PdfReader(Files.readAllBytes(Path.of("..", "testdata", file)));
            if (readBefore) {
                assertTrue(reader.extractText(0).contains("First"));
            }
            Editor editor = new Editor(reader);
            switch (name) {
                case "insert" -> editor.insertPage(0);
                case "lost" -> editor.deletePage(0);
                case "other" -> editor.deletePage(1);
                case "draw" -> editor.page(0).drawText("Mark", 20, 20);
                case "copy" -> editor.insertPages(2, reader, 0);
                default -> assertEquals("nothing", name);
            }
            for (int i = 0; i < 2; i++) {
                byte[] data = editor.toBytes();
                PdfReader out = new PdfReader(data);
                assertEquals(texts, IntStream.range(0, out.getPages().size())
                        .mapToObj(page -> out.extractText(page).trim().replaceAll("\\s+", " "))
                        .collect(Collectors.joining("|")));
                assertEquals(new PdfName("Catalog"), out.getCatalog().get("Type"));
                assertEquals(hash, java.util.HexFormat.of().formatHex(
                        java.security.MessageDigest.getInstance("SHA-256").digest(data)));
            }
        }
    }

    /** Nothing can be added to such a file, and the catalog is not taken for a new object. */
    @Test
    void theCatalogHasTheHighestObjectNumber() {
        byte[] data = ("%PDF-1.7 2147483647 0 obj<</Type/Catalog/Pages 2 0 R>>endobj 2 0 obj<</Type/Pages/Kids[3 0 R 4 0 R]/Count 2/MediaBox[0 0 9 9]>>endobj "
                + "3 0 obj<</Type/Page/Parent 2 0 R>>endobj 4 0 obj<</Type/Page/Parent 2 0 R>>endobj trailer<</Root 2147483647 0 R>>").getBytes(StandardCharsets.ISO_8859_1);
        for (Consumer<Editor> edit : List.<Consumer<Editor>>of(e -> { }, e -> e.deletePage(0), e -> e.movePage(0, 1))) {
            Editor editor = new Editor(new PdfReader(data));
            edit.accept(editor);
            String message = assertThrows(PdfSyntaxException.class, editor::toBytes).getMessage();
            assertTrue(message.contains("leave no room for new objects"), message);
        }
    }
}
