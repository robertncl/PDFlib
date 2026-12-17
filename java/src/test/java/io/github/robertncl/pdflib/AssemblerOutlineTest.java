package io.github.robertncl.pdflib;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.interactive.documentnavigation.outline.PDOutlineItem;
import org.junit.jupiter.api.Test;

class AssemblerOutlineTest {

    static final String OUTLINE_SAMPLE_SHA256 = "e0c932ac3b3ed31d0ab17104e610d915bd1a0c8a3d9924176020a66192dfaa88";

    /** Three pages with bookmarks: built the same way in the Python and .NET suites. */
    static PdfReader bookmarked() {
        Document doc = new Document();
        List<Page> pages = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            Page page = doc.addPage();
            page.drawText("Page " + (i + 1), 72, 700);
            pages.add(page);
        }
        Bookmark one = doc.addBookmark("Chapter 1", pages.get(0));
        one.add("Section 1.1", pages.get(1), 500.0, true);
        Bookmark two = doc.addBookmark("Chapter 2", pages.get(2), null, false);
        two.add("Section 2.1", pages.get(2), 300.0, true);
        doc.addBookmark("Árvíztűrő", pages.get(1));
        return new PdfReader(doc.toBytes());
    }

    /** Built the same way in the Python and .NET suites; see OUTLINE_SAMPLE_SHA256. */
    static byte[] outlineSample() {
        PdfReader source = bookmarked();
        Assembler out = new Assembler();
        out.addPages(source);
        out.addPages(source, 2, 1);
        out.addPages(source, new int[] {0}, false);
        return out.toBytes();
    }

    static List<String> flat(List<OutlineItem> items) {
        List<String> out = new ArrayList<>();
        java.util.ArrayDeque<Object[]> stack = new java.util.ArrayDeque<>();
        for (int i = items.size() - 1; i >= 0; i--) {
            stack.push(new Object[] {items.get(i), 0});
        }
        while (!stack.isEmpty()) {
            Object[] next = stack.pop();
            OutlineItem item = (OutlineItem) next[0];
            int depth = (Integer) next[1];
            out.add(depth + " " + item.title() + " " + item.page() + " " + item.top() + " " + item.open());
            for (int i = item.children().size() - 1; i >= 0; i--) {
                stack.push(new Object[] {item.children().get(i), depth + 1});
            }
        }
        return out;
    }

    @Test
    void bookmarksAreKept() {
        PdfReader reader = new PdfReader(outlineSample());
        assertEquals(6, reader.getPages().size());
        // Items without children read as closed: only a parent has a Count to say otherwise.
        assertEquals(List.of(
                "0 Chapter 1 0 null true", "1 Section 1.1 1 500.0 false",
                "0 Chapter 2 2 null false", "1 Section 2.1 2 300.0 false",
                "0 Árvíztűrő 1 null false",
                "0 Chapter 1 4 null true", "1 Section 1.1 4 500.0 false",
                "0 Chapter 2 3 null false", "1 Section 2.1 3 300.0 false",
                "0 Árvíztűrő 4 null false"), flat(reader.getOutline()));
    }

    @Test
    void outlineSampleIsIdenticalAcrossLanguages() throws Exception {
        byte[] hash = MessageDigest.getInstance("SHA-256").digest(outlineSample());
        assertEquals(OUTLINE_SAMPLE_SHA256, HexFormat.of().formatHex(hash));
    }

    @Test
    void pdfboxAgrees() throws Exception {
        try (PDDocument pdf = Loader.loadPDF(outlineSample())) {
            List<String> titles = new ArrayList<>();
            List<PDOutlineItem> top = new ArrayList<>();
            for (PDOutlineItem item : pdf.getDocumentCatalog().getDocumentOutline().children()) {
                titles.add(item.getTitle());
                top.add(item);
            }
            assertEquals(List.of("Chapter 1", "Chapter 2", "Árvíztűrő", "Chapter 1", "Chapter 2", "Árvíztűrő"), titles);
            assertEquals(3, pdf.getPages().indexOf(top.get(4).findDestinationPage(pdf)));
            assertEquals(4, pdf.getPages().indexOf(top.get(3).findDestinationPage(pdf)));
        }
    }

    @Test
    void splitKeepsBookmarks() {
        List<byte[]> parts = Assembler.split(bookmarked(), 1);
        assertEquals(List.of("0 Chapter 1 0 null false"), flat(new PdfReader(parts.get(0)).getOutline()));
        assertEquals(List.of("0 Chapter 1 0 null true", "1 Section 1.1 0 500.0 false", "0 Árvíztűrő 0 null false"),
                flat(new PdfReader(parts.get(1)).getOutline()));
        assertEquals(List.of("0 Chapter 2 0 null false", "1 Section 2.1 0 300.0 false"),
                flat(new PdfReader(parts.get(2)).getOutline()));
    }

    /** A document whose bookmarks, nested at random, open pages in no order. */
    private static PdfReader tangled(int pageCount, long seed) {
        java.util.Random random = new java.util.Random(seed);
        Document doc = new Document();
        List<Page> pages = new ArrayList<>();
        for (int i = 0; i < pageCount; i++) {
            pages.add(doc.addPage(200, 200));
        }
        List<Bookmark> items = new ArrayList<>();
        for (int i = 0; i < pageCount * 3; i++) {
            Page page = pages.get(random.nextInt(pageCount));
            Double top = random.nextBoolean() ? null : 150.0;
            boolean open = random.nextBoolean();
            if (!items.isEmpty() && random.nextDouble() < 0.7) {
                items.add(items.get(random.nextInt(items.size())).add("B" + i, page, top, open));
            } else {
                items.add(doc.addBookmark("B" + i, page, top, open));
            }
        }
        return new PdfReader(doc.toBytes());
    }

    @Test
    void splitBookmarksMatchAddingThePages() {
        // split() works out every part's bookmarks in one walk; they must be the ones that adding
        // the part's pages gives.
        for (int size : new int[] {1, 2, 3, 7}) {
            for (long seed = 0; seed < 5; seed++) {
                PdfReader source = tangled(10, seed);
                List<byte[]> parts = Assembler.split(source, size);
                assertEquals((10 + size - 1) / size, parts.size());
                for (int i = 0; i < parts.size(); i++) {
                    Assembler out = new Assembler();
                    int end = Math.min(i * size + size, 10);
                    int[] indexes = java.util.stream.IntStream.range(i * size, end).toArray();
                    out.addPages(source, indexes);
                    org.junit.jupiter.api.Assertions.assertArrayEquals(out.toBytes(), parts.get(i));
                }
            }
        }
    }

    @Test
    void splitWithManyBookmarksIsQuick() {
        Document doc = new Document();
        for (int i = 0; i < 3000; i++) {
            doc.addBookmark(String.valueOf(i), doc.addPage(100, 100));
        }
        PdfReader source = new PdfReader(doc.toBytes());
        long start = System.nanoTime();
        List<byte[]> parts = Assembler.split(source, 1);
        assertTrue(System.nanoTime() - start < 10_000_000_000L);
        assertEquals("2999", new PdfReader(parts.get(parts.size() - 1)).getOutline().get(0).title());
    }

    @Test
    void noBookmarks() {
        PdfReader source = bookmarked();
        Assembler out = new Assembler();
        out.addPages(source, new int[] {0, 1, 2}, false);
        PdfReader reader = new PdfReader(out.toBytes());
        assertTrue(reader.getOutline().isEmpty());
        assertFalse(reader.getCatalog().containsKey("Outlines"));
    }

    @Test
    void deepOutlineIsQuick() {
        Document doc = new Document();
        Page page = doc.addPage();
        Bookmark item = doc.addBookmark("0", page);
        for (int i = 1; i < 5000; i++) {
            item = item.add(String.valueOf(i), page);
        }
        PdfReader source = new PdfReader(doc.toBytes());
        long start = System.nanoTime();
        PdfReader reader = new PdfReader(Assembler.merge(List.of(source, source), null));
        assertTrue(System.nanoTime() - start < 5_000_000_000L);
        assertEquals(128, flat(reader.getOutline()).size());
    }
}
