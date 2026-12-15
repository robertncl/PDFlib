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
 * (outlines, named destinations, forms, the structure tree) are not copied. Pages of an encrypted
 * source are copied decrypted; call {@link #encrypt} to encrypt the result.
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
    private boolean compress;
    private boolean objectStreams;
    private final List<Selected> pages = new ArrayList<>();
    private Object[] encryption; // user password, owner password, permissions

    public Assembler() {
        this("1.7");
    }

    public Assembler(String version) {
        new PdfWriter(version); // validates the version
        this.version = version;
    }

    /** Whether streams are compressed when written; see {@link PdfWriter#setCompress}. */
    public boolean isCompress() {
        return compress;
    }

    /** Compresses streams that have no filter with FlateDecode; see {@link PdfWriter#setCompress}. */
    public void setCompress(boolean compress) {
        this.compress = compress;
    }

    /** Whether objects go into object streams; see {@link PdfWriter#setObjectStreams}. */
    public boolean isObjectStreams() {
        return objectStreams;
    }

    /**
     * Uses object streams and a cross-reference stream; see {@link PdfWriter#setObjectStreams}.
     *
     * @throws IllegalArgumentException if the version is older than 1.5
     */
    public void setObjectStreams(boolean objectStreams) {
        if (objectStreams) {
            PdfWriter.checkObjectStreams(version);
        }
        this.objectStreams = objectStreams;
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
        return reader.getPages().size();
    }

    /**
     * Encrypts the file when it is written, with AES-256; see
     * {@link PdfWriter#encrypt(String, String, int)}. New keys are made each time it is written.
     */
    public void encrypt(String userPassword, String ownerPassword, int permissions) {
        encryption = new Object[] {userPassword == null ? "" : userPassword, ownerPassword, permissions};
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
        PdfWriter writer = new PdfWriter(version, compress);
        writer.setObjectStreams(objectStreams);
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
        if (encryption != null) {
            writer.encrypt((String) encryption[0], (String) encryption[1], (Integer) encryption[2]);
        }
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
        return merge(readers, info, false);
    }

    /** Returns one document holding every page of {@code readers}, in order, compressed if asked. */
    public static byte[] merge(List<PdfReader> readers, DocumentInfo info, boolean compress) {
        return merge(readers, info, compress, false);
    }

    /** As {@link #merge(List, DocumentInfo, boolean)}, with object streams if asked. */
    public static byte[] merge(List<PdfReader> readers, DocumentInfo info, boolean compress, boolean objectStreams) {
        Assembler out = new Assembler();
        out.setCompress(compress);
        out.setObjectStreams(objectStreams);
        for (PdfReader reader : readers) {
            out.addPages(reader);
        }
        return out.toBytes(info);
    }

    /** Returns {@code reader}'s pages as documents of {@code size} pages each (the last may have fewer). */
    public static List<byte[]> split(PdfReader reader, int size) {
        return split(reader, size, false);
    }

    /** Returns {@code reader}'s pages as documents of {@code size} pages each, compressed if asked. */
    public static List<byte[]> split(PdfReader reader, int size, boolean compress) {
        return split(reader, size, compress, false);
    }

    /** As {@link #split(PdfReader, int, boolean)}, with object streams if asked. */
    public static List<byte[]> split(PdfReader reader, int size, boolean compress, boolean objectStreams) {
        if (size < 1) {
            throw new IllegalArgumentException("size must be at least 1");
        }
        int count = reader.getPages().size();
        List<byte[]> parts = new ArrayList<>();
        for (int start = 0; start < count; start += size) {
            Assembler out = new Assembler();
            out.setCompress(compress);
            out.setObjectStreams(objectStreams);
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
