package io.github.robertncl.pdflib;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

/**
 * Builds a document from pages of other documents: merging and splitting.
 *
 * <p>Each page is copied with everything it uses: its content streams, fonts, images,
 * annotations and the attributes it inherits from the source page tree. An object shared by
 * several copied pages of one source (a font, an image) is copied once. Links from a copied page
 * to another copied page are kept; links to pages left out become null. Document-level features
 * (outlines, named destinations, forms, the structure tree) are not copied.
 *
 * <pre>{@code
 * Assembler out = new Assembler();
 * out.addPages(new PdfReader(Path.of("a.pdf")));            // every page
 * out.addPages(new PdfReader(Path.of("b.pdf")), 2, 0);      // third page, then first
 * out.save(Path.of("combined.pdf"));
 * }</pre>
 */
public final class Assembler {

    private record Selected(PdfReader reader, int index) {
    }

    private final String version;
    private final List<Selected> pages = new ArrayList<>();

    public Assembler() {
        this("1.7");
    }

    public Assembler(String version) {
        new PdfWriter(version); // validates the version
        this.version = version;
    }

    public int getPageCount() {
        return pages.size();
    }

    /** Appends every page of {@code reader}, in order. */
    public void addPages(PdfReader reader) {
        int count = checkedCount(reader);
        for (int i = 0; i < count; i++) {
            pages.add(new Selected(reader, i));
        }
    }

    /** Appends pages of {@code reader} by zero-based index. A page may be added more than once. */
    public void addPages(PdfReader reader, int... indexes) {
        int count = checkedCount(reader);
        for (int index : indexes) {
            if (index < 0 || index >= count) {
                throw new IndexOutOfBoundsException(
                        "page index " + index + " is out of range for a document of " + count + " pages");
            }
        }
        for (int index : indexes) {
            pages.add(new Selected(reader, index));
        }
    }

    private static int checkedCount(PdfReader reader) {
        if (reader.isEncrypted()) {
            throw new PdfUnsupportedException("copying pages from encrypted documents is not supported yet");
        }
        return reader.getPages().size();
    }

    public byte[] toBytes() {
        return toBytes(null);
    }

    /**
     * Writes the document. Objects are numbered in a fixed order: the page tree root, the pages,
     * then each page's objects in the order the copy reaches them, then the catalog and info.
     */
    public byte[] toBytes(DocumentInfo info) {
        if (pages.isEmpty()) {
            throw new IllegalStateException("a document needs at least one page");
        }
        PdfWriter writer = new PdfWriter(version);
        PdfReference rootPages = writer.reserve();
        List<PdfReference> targets = new ArrayList<>();
        for (int i = 0; i < pages.size(); i++) {
            targets.add(writer.reserve());
        }
        Map<PdfReader, PageCopier> copiers = new IdentityHashMap<>();
        Map<PdfReader, List<PdfReader.PageEntry>> trees = new IdentityHashMap<>();
        for (int i = 0; i < pages.size(); i++) {
            Selected selected = pages.get(i);
            PageCopier copier = copiers.computeIfAbsent(selected.reader(), r -> new PageCopier(r, writer));
            List<PdfReader.PageEntry> tree = trees.computeIfAbsent(selected.reader(), PdfReader::walkPages);
            copier.registerPage(tree.get(selected.index()).reference(), targets.get(i));
        }
        for (int i = 0; i < pages.size(); i++) {
            Selected selected = pages.get(i);
            PdfDictionary page = trees.get(selected.reader()).get(selected.index()).page();
            copiers.get(selected.reader()).copyPage(page, targets.get(i), rootPages);
        }
        writer.set(rootPages, new PdfDictionary()
                .put("Type", new PdfName("Pages"))
                .put("Kids", new PdfArray(targets))
                .put("Count", targets.size()));
        PdfReference catalog = writer.add(new PdfDictionary()
                .put("Type", new PdfName("Catalog"))
                .put("Pages", rootPages));
        PdfDictionary infoDict = info == null ? null : info.toDictionary();
        PdfReference infoRef = infoDict == null ? null : writer.add(infoDict);
        return writer.toBytes(catalog, infoRef);
    }

    public void save(Path path) throws IOException {
        save(path, null);
    }

    public void save(Path path, DocumentInfo info) throws IOException {
        Files.write(path, toBytes(info));
    }

    /** Returns one document holding every page of {@code readers}, in order. */
    public static byte[] merge(List<PdfReader> readers, DocumentInfo info) {
        Assembler out = new Assembler();
        for (PdfReader reader : readers) {
            out.addPages(reader);
        }
        return out.toBytes(info);
    }

    /** Returns {@code reader}'s pages as documents of {@code size} pages each (the last may have fewer). */
    public static List<byte[]> split(PdfReader reader, int size) {
        if (size < 1) {
            throw new IllegalArgumentException("size must be at least 1");
        }
        int count = reader.getPages().size();
        List<byte[]> parts = new ArrayList<>();
        for (int start = 0; start < count; start += size) {
            Assembler out = new Assembler();
            int end = Math.min(start + size, count);
            int[] indexes = new int[end - start];
            for (int i = 0; i < indexes.length; i++) {
                indexes[i] = start + i;
            }
            out.addPages(reader, indexes);
            parts.add(out.toBytes());
        }
        return parts;
    }
}
