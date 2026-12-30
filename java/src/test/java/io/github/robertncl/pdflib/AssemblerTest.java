package io.github.robertncl.pdflib;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeout;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.text.PDFTextStripper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class AssemblerTest {

    static final Path TESTDATA = Path.of("..", "testdata");

    /** Same as the Python and .NET suites' merge sample. */
    static final String MERGE_SAMPLE_SHA256 = "61a5cac2f88b16f0413717e8b1337721452c3b9b41f5c1231ab30b53c65efc33";

    /** A document whose pages say "Page A", "Page B", ... and share one font and one image. */
    static PdfReader lettered(int count) throws Exception {
        Document doc = new Document();
        Image image = Image.open(TESTDATA.resolve("rgb.png"));
        for (int i = 0; i < count; i++) {
            Page page = doc.addPage(300, 200);
            page.drawText("Page " + (char) ('A' + i), 20, 150);
            page.drawImage(image, 20, 20, 30.0, null);
        }
        return new PdfReader(doc.toBytes());
    }

    /** Each page's text, as PDFBox extracts it. */
    static List<String> texts(byte[] data) throws Exception {
        List<String> result = new ArrayList<>();
        try (PDDocument doc = Loader.loadPDF(data)) {
            PDFTextStripper stripper = new PDFTextStripper();
            for (int i = 1; i <= doc.getNumberOfPages(); i++) {
                stripper.setStartPage(i);
                stripper.setEndPage(i);
                result.add(stripper.getText(doc).strip());
            }
        }
        return result;
    }

    static PdfReader classic() throws Exception {
        return new PdfReader(TESTDATA.resolve("classic.pdf"));
    }

    @Test
    void merge() throws Exception {
        byte[] data = Assembler.merge(List.of(lettered(2), lettered(3)), null);
        assertEquals(List.of("Page A", "Page B", "Page A", "Page B", "Page C"), texts(data));
        PdfReader reader = new PdfReader(data);
        assertFalse(reader.isRepaired());
        int images = 0;
        int fonts = 0;
        for (int number : reader.getObjectNumbers()) {
            PdfObject obj = reader.get(number);
            if (obj instanceof PdfStream s && new PdfName("Image").equals(s.getDictionary().get("Subtype"))) {
                images++;
            } else if (obj instanceof PdfDictionary d && new PdfName("Font").equals(d.get("Type"))) {
                fonts++;
            }
        }
        assertEquals(2, images); // one per source document, shared by its pages
        assertEquals(2, fonts);
    }

    @Test
    void split() throws Exception {
        List<List<String>> parts = new ArrayList<>();
        for (byte[] part : Assembler.split(lettered(3), 1)) {
            parts.add(texts(part));
        }
        assertEquals(List.of(List.of("Page A"), List.of("Page B"), List.of("Page C")), parts);
        parts.clear();
        for (byte[] part : Assembler.split(lettered(5), 2)) {
            parts.add(texts(part));
        }
        assertEquals(List.of(List.of("Page A", "Page B"), List.of("Page C", "Page D"), List.of("Page E")), parts);
        PdfReader one = lettered(1);
        assertThrows(IllegalArgumentException.class, () -> Assembler.split(one, 0));
    }

    @Test
    void onePageDoesNotPullInTheOthers() throws Exception {
        Assembler out = new Assembler();
        out.addPages(lettered(3), 1);
        // Pages root, page, content, font, image, catalog.
        assertEquals(6, new PdfReader(out.toBytes()).getObjectNumbers().size());
        assertEquals(List.of("Page B"), texts(out.toBytes()));
    }

    @Test
    void selectReorderAndRepeat() throws Exception {
        Assembler out = new Assembler();
        PdfReader source = lettered(3);
        out.addPages(source, 2, 0, 0);
        assertEquals(3, out.getPageCount());
        assertEquals(List.of("Page C", "Page A", "Page A"), texts(out.toBytes()));
        assertThrows(IndexOutOfBoundsException.class, () -> out.addPages(source, 3));
        assertThrows(IndexOutOfBoundsException.class, () -> out.addPages(source, -1));
        assertEquals(3, out.getPageCount());
        assertThrows(IllegalStateException.class, () -> new Assembler().toBytes());
    }

    @Test
    void inheritedAttributesAreCopied() throws Exception {
        Assembler out = new Assembler();
        out.addPages(classic());
        List<PdfDictionary> pages = new PdfReader(out.toBytes()).getPages();
        assertEquals(PdfArray.of(0, 0, 612, 792), pages.get(0).get("MediaBox")); // from the source page tree
        assertEquals(new PdfInteger(90), pages.get(1).get("Rotate"));
        assertEquals(new PdfReal(300.25), ((PdfArray) pages.get(1).get("MediaBox")).items().get(3)); // its own
        assertInstanceOf(PdfReference.class, pages.get(0).get("Parent"));
    }

    static PdfReader handMade(List<Object> objects) {
        PdfWriter writer = new PdfWriter();
        List<PdfReference> refs = new ArrayList<>();
        for (int i = 0; i < objects.size(); i++) {
            refs.add(writer.reserve());
        }
        for (int i = 0; i < objects.size(); i++) {
            writer.set(refs.get(i), objects.get(i));
        }
        return new PdfReader(writer.toBytes(refs.get(0), null));
    }

    static PdfReference r(int n) {
        return new PdfReference(n);
    }

    static PdfDictionary dict(Object... keysAndValues) {
        PdfDictionary d = new PdfDictionary();
        for (int i = 0; i < keysAndValues.length; i += 2) {
            d.put((String) keysAndValues[i], keysAndValues[i + 1]);
        }
        return d;
    }

    static PdfName n(String name) {
        return new PdfName(name);
    }

    @Test
    void linksBetweenPages() throws Exception {
        // 1 catalog, 2 pages, 3-5 pages, 6 link to page 5, 7 link to page 4.
        PdfReader source = handMade(List.of(
                dict("Type", n("Catalog"), "Pages", r(2)),
                dict("Type", n("Pages"), "Kids", PdfArray.of(r(3), r(4), r(5)), "Count", 3, "MediaBox", PdfArray.of(0, 0, 100, 100)),
                dict("Type", n("Page"), "Parent", r(2), "Annots", PdfArray.of(r(6))),
                dict("Type", n("Page"), "Parent", r(2), "Annots", PdfArray.of(r(7))),
                dict("Type", n("Page"), "Parent", r(2)),
                dict("Type", n("Annot"), "Subtype", n("Link"), "Rect", PdfArray.of(0, 0, 1, 1), "P", r(3),
                        "Dest", PdfArray.of(r(5), n("Fit"))),
                dict("Type", n("Annot"), "Subtype", n("Link"), "Rect", PdfArray.of(0, 0, 1, 1), "P", r(4),
                        "Dest", PdfArray.of(r(4), n("Fit")))));
        Assembler out = new Assembler();
        out.addPages(source, 0, 2, 1);
        PdfReader reader = new PdfReader(out.toBytes());
        List<PdfReference> refs = reader.getPageReferences();
        PdfDictionary link0 = (PdfDictionary) reader.resolve(((PdfArray) reader.getPages().get(0).get("Annots")).items().get(0));
        assertEquals(refs.get(1), ((PdfArray) link0.get("Dest")).items().get(0)); // source page 3 is now the second
        assertEquals(refs.get(0), link0.get("P"));
        // Only pages 1 and 2: the link to the left-out page becomes null.
        out = new Assembler();
        out.addPages(source, 0, 1);
        reader = new PdfReader(out.toBytes());
        link0 = (PdfDictionary) reader.resolve(((PdfArray) reader.getPages().get(0).get("Annots")).items().get(0));
        assertEquals(PdfNull.INSTANCE, ((PdfArray) link0.get("Dest")).items().get(0));
        PdfDictionary link1 = (PdfDictionary) reader.resolve(((PdfArray) reader.getPages().get(1).get("Annots")).items().get(0));
        assertEquals(reader.getPageReferences().get(1), ((PdfArray) link1.get("Dest")).items().get(0));
    }

    @Test
    void widgetDoesNotPullInTheFormFieldTree() throws Exception {
        // 1 catalog, 2 pages, 3 page, 4 widget, 5 its field, 6 the AcroForm, 7 another field.
        PdfReader source = handMade(List.of(
                dict("Type", n("Catalog"), "Pages", r(2), "AcroForm", r(6)),
                dict("Type", n("Pages"), "Kids", PdfArray.of(r(3)), "Count", 1, "MediaBox", PdfArray.of(0, 0, 100, 100)),
                dict("Type", n("Page"), "Parent", r(2), "Annots", PdfArray.of(r(4))),
                dict("Type", n("Annot"), "Subtype", n("Widget"), "Rect", PdfArray.of(0, 0, 1, 1), "P", r(3),
                        "Parent", r(5)),
                dict("FT", n("Tx"), "T", new PdfString("name".getBytes()), "Kids", PdfArray.of(r(4)), "Form", r(6)),
                dict("Fields", PdfArray.of(r(5), r(7))),
                dict("FT", n("Tx"), "T", new PdfString("other".getBytes()))));
        Assembler out = new Assembler();
        out.addPages(source, new int[] {0}, true, false);
        PdfReader reader = new PdfReader(out.toBytes());
        PdfDictionary widget = (PdfDictionary) reader.resolve(((PdfArray) reader.getPages().get(0).get("Annots")).items().get(0));
        assertEquals(n("Widget"), widget.get("Subtype"));
        assertFalse(widget.containsKey("Parent"));
        for (int number : reader.getObjectNumbers()) {
            assertFalse(reader.get(number) instanceof PdfDictionary d && d.containsKey("FT"));
        }
        // With the form, only the field that is on the page comes along.
        PdfReader merged = new PdfReader(Assembler.merge(List.of(source), null));
        assertEquals(List.of("name"), merged.getFields().stream().map(FormField::name).toList());
    }

    @Test
    void cyclesAndLongChains() throws Exception {
        // Resources whose form XObject uses the same resources (a cycle), and a chain of 5000
        // arrays each referring to the next.
        int chainStart = 6;
        List<Object> objects = new ArrayList<>(List.of(
                dict("Type", n("Catalog"), "Pages", r(2)),
                dict("Type", n("Pages"), "Kids", PdfArray.of(r(3)), "Count", 1),
                dict("Type", n("Page"), "Parent", r(2), "MediaBox", PdfArray.of(0, 0, 10, 10), "Resources", r(4)),
                dict("XObject", dict("Fm1", r(5))),
                new PdfStream(new byte[0], dict("Type", n("XObject"), "Subtype", n("Form"),
                        "BBox", PdfArray.of(0, 0, 1, 1), "Resources", r(4), "Chain", r(chainStart)))));
        for (int number = chainStart; number < chainStart + 4999; number++) {
            objects.add(PdfArray.of(r(number + 1)));
        }
        objects.add(PdfArray.of(7));
        Assembler out = new Assembler();
        out.addPages(handMade(objects));
        PdfReader reader = new PdfReader(out.toBytes());
        PdfDictionary page = reader.getPages().get(0);
        PdfDictionary resources = (PdfDictionary) reader.resolve(page.get("Resources"));
        PdfStream form = (PdfStream) reader.resolve(((PdfDictionary) resources.get("XObject")).get("Fm1"));
        assertEquals(page.get("Resources"), form.getDictionary().get("Resources"));
        PdfObject item = form.getDictionary().get("Chain");
        for (int i = 0; i < 5000; i++) {
            item = ((PdfArray) reader.resolve(item)).items().get(0);
        }
        assertEquals(new PdfInteger(7), item);
    }

    @Test
    void lengthsAreRewritten() throws Exception {
        // classic.pdf's first content stream has an indirect Length.
        Assembler out = new Assembler();
        out.addPages(classic(), 0);
        PdfReader reader = new PdfReader(out.toBytes());
        PdfStream content = (PdfStream) reader.resolve(reader.getPages().get(0).get("Contents"));
        assertInstanceOf(PdfInteger.class, content.getDictionary().get("Length"));
        PdfReader original = classic();
        assertEquals(new String(original.decodeStream((PdfStream) original.resolve(original.getPages().get(0).get("Contents")))),
                new String(reader.decodeStream(content)));
    }

    @Test
    void infoAndSave(@TempDir Path dir) throws Exception {
        Assembler out = new Assembler();
        out.addPages(lettered(1));
        DocumentInfo info = new DocumentInfo();
        info.setTitle("Merged");
        out.save(dir.resolve("out.pdf"), info);
        assertEquals(PdfString.text("Merged"), new PdfReader(dir.resolve("out.pdf")).getInfo().get("Title"));
    }

    static byte[] mergeSample() throws Exception {
        Assembler out = new Assembler();
        out.addPages(new PdfReader(TESTDATA.resolve("classic.pdf")));
        out.addPages(new PdfReader(TESTDATA.resolve("xref-stream.pdf")));
        out.addPages(new PdfReader(TESTDATA.resolve("incremental.pdf")));
        out.addPages(new PdfReader(TESTDATA.resolve("classic.pdf")), 1, 0);
        DocumentInfo info = new DocumentInfo();
        info.setTitle("Merged");
        return out.toBytes(info);
    }

    @Test
    void mergeSampleIsIdenticalAcrossLanguages() throws Exception {
        byte[] data = mergeSample();
        try (PDDocument doc = Loader.loadPDF(data)) {
            assertEquals(6, doc.getNumberOfPages());
        }
        byte[] hash = MessageDigest.getInstance("SHA-256").digest(data);
        assertEquals(MERGE_SAMPLE_SHA256, HexFormat.of().formatHex(hash));
    }

    @Test
    void linksByName() {
        SharedObjectsTest.Pdf pdf = new SharedObjectsTest.Pdf().put(7, "<</Names[(b)[11 0 R/XYZ null 5(x)](c)<</D[12 0 R/Fit]>>]>>")
                .put(10, "<</Type/Page/Parent 2 0 R/MediaBox[0 0 9 9]/Annots[<</Subtype/Link/Dest(b)>><</Subtype/Link/A<</S/GoTo/D(c)>>>><</Subtype/Link/Dest/old>><</Subtype/Link/Dest(none)>>]>>");
        pdf.catalog = "/Names<</Dests 7 0 R>>/Dests<</old[10 0 R/FitR 1 2 3 4 5 6]>>";
        pdf.pages = 3;
        Assembler out = new Assembler();
        out.addPages(pdf.open(), 1, 0); // without the third page
        PdfReader reader = new PdfReader(out.toBytes());
        List<PdfObject> links = ((PdfArray) reader.resolve(reader.getPages().get(1).get("Annots"))).items();
        int first = reader.getPageReferences().get(0).getNumber();
        int second = reader.getPageReferences().get(1).getNumber();
        assertEquals("[" + first + " 0 R, /XYZ, null, 5, null]", ((PdfDictionary) links.get(0)).get("Dest").toString());
        assertEquals("[null, /Fit]", ((PdfDictionary) ((PdfDictionary) links.get(1)).get("A")).get("D").toString());
        assertEquals("[" + second + " 0 R, /FitR, 1, 2, 3, 4]", ((PdfDictionary) links.get(2)).get("Dest").toString());
        assertTrue(((PdfDictionary) links.get(3)).get("Dest") instanceof PdfString); // there is no such name
    }

    /** Pages, bookmarks and links that share long values, each one in the file only once. */
    private static byte[] sharing(int count) {
        String ones = " 1".repeat(count);
        String name = "n".repeat(60 * count);
        SharedObjectsTest.Pdf pdf = new SharedObjectsTest.Pdf()
                .put(3, "<</Type/Page/Parent 2 0 R/Annots[" + "<</Subtype/Link/Dest(b)/Rect[0 0 1 1]>>".repeat(count) + "]>>")
                .put(6, "<</First 5000 0 R/Last " + (4999 + count) + " 0 R/Count " + count + ">>").put(7, "(" + name + ")")
                .put(8, "<</Names[(b)[10 0 R/" + name + ones + "]]>>")
                .put(2, "<</Type/Pages/Kids[3 0 R " + SharedObjectsTest.refs(10, 10 + count) + "]/Count " + (count + 1)
                        + "/MediaBox[0 0 9 9" + ones + "]/CropBox[0 0 [" + ones + "] 9]/Rotate(" + name
                        + ")/Resources<</Font<</F 1>>>>>>")
                .put(10, count, i -> "<</Type/Page/Parent 2 0 R>>")
                .put(5000, count, i -> "<</Title 7 0 R/Parent 6 0 R/Dest[" + (10 + i % 3) + " 0 R/Fit]"
                        + (i + 1 < count ? "/Next " + (5001 + i) + " 0 R" : "") + ">>");
        pdf.catalog = "/Outlines 6 0 R/Names<</Dests 8 0 R>>";
        pdf.pages = 0;
        return pdf.bytes();
    }

    @Test
    void longValuesAreSharedAndQuick() throws Exception {
        assertEquals("88035d0a0a0588ad7b52df3b56ae626903b5a7fd2fd80e19043b9b45803487c9", // as in the Python and .NET suites
                SignatureTest.sha256(Assembler.merge(List.of(new PdfReader(sharing(3))), null)));
        byte[] data = sharing(3000);
        assertTimeout(Duration.ofSeconds(10), () -> {
            PdfReader reader = new PdfReader(data);
            byte[] merged = Assembler.merge(List.of(reader), null);
            assertTrue(merged.length < 5 * data.length);
            assertTrue(Assembler.split(reader, 1000).stream().mapToInt(part -> part.length).sum() < 5 * data.length);
            List<OutlineItem> items = new PdfReader(merged).getOutline();
            assertEquals(3000, items.size());
            assertEquals("n".repeat(180_000), items.get(2999).title());
        });
    }
}
