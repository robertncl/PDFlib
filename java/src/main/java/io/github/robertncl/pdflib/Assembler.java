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
 * to another copied page are kept; links to pages left out become null. Bookmarks are kept: the
 * entries that open a copied page, and those above them, point to the copies. Form fields are kept with
 * the pages they are on, and so is the structure tree of a tagged source: the elements with content on
 * them. The layers that the pages use keep their settings: whether each is hidden, say. Links by name get the page itself, since named destinations are not copied; nor are other
 * document-level features, such as attachments. Pages of an encrypted source are copied decrypted; call
 * {@link #encrypt} to encrypt the result.
 *
 * <pre>{@code
 * Assembler out = new Assembler();
 * out.addPages(new PdfReader(Path.of("a.pdf")));            // every page
 * out.addPages(new PdfReader(Path.of("b.pdf")), 2, 0);      // third page, then first
 * out.save(Path.of("combined.pdf"));
 * }</pre>
 */
public final class Assembler {

    // Each addPages call that keeps bookmarks: its reader, its first page's position, its pages.
    private record OutlineSource(PdfReader reader, int first, int[] indexes) {
    }

    private final List<OutlineSource> outlines = new ArrayList<>();

    // Each addPages call that keeps tags: its first page's position, and that after its last.
    private record Tagged(int first, int end) {
    }

    private final List<Tagged> tagged = new ArrayList<>();

    private record Selected(PdfReader reader, int index, boolean forms) {
    }

    private final String version;
    private boolean compress;
    private boolean objectStreams;
    private final List<Selected> pages = new ArrayList<>();
    private Object[] encryption; // user password, owner password, permissions
    private List<OutlineItem> splitOutline = List.of(); // bookmarks that split() worked out for this part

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

    /** Appends every page of {@code reader}, in order, with its bookmarks. */
    public void addPages(PdfReader reader) {
        int[] all = new int[checkedCount(reader)];
        for (int i = 0; i < all.length; i++) {
            all[i] = i;
        }
        addPages(reader, all, true);
    }

    /**
     * Appends pages of {@code reader} by zero-based index, with their bookmarks. A page may be
     * added more than once.
     */
    public void addPages(PdfReader reader, int... indexes) {
        addPages(reader, indexes, true);
    }

    /**
     * Appends pages of {@code reader} by zero-based index. With {@code bookmarks}, the reader's
     * bookmarks for these pages are added to the result's: those that open one of them, pointing
     * to its first copy here, and those above them (which open their first entry's page if their
     * own page is left out). A bookmark's view becomes the top of its page at the height it gave, or the whole page.
     */
    public void addPages(PdfReader reader, int[] indexes, boolean bookmarks) {
        addPages(reader, indexes, bookmarks, true);
    }

    /**
     * As {@link #addPages(PdfReader, int[], boolean)}. With {@code forms}, as there, the form fields on these
     * pages stay fields, each with the widgets it has on them. One at the top of the form that is called as a
     * field of another reader's gets a new name: {@code name_2}, {@code name_3} and so on. A signed signature
     * field is shown, but is no field any more: its signature is of the source file. Without {@code forms},
     * all of the fields are only shown.
     */
    public void addPages(PdfReader reader, int[] indexes, boolean bookmarks, boolean forms) {
        addPages(reader, indexes, bookmarks, forms, true);
    }

    /**
     * As {@link #addPages(PdfReader, int[], boolean, boolean)}. With {@code tags}, as there, the structure tree
     * of a tagged reader is kept: its elements with content on these pages, and those above them. One that has
     * content on other pages too is kept without its title, texts and attached files, a table's summary and user
     * properties, as they can say what is there. The elements of each call come after those of the call
     * before it. A type, attribute class or ID that another reader has for something else gets a new name, as
     * fields do. The result says that it is tagged ({@code MarkInfo}) if all of its pages come with tags.
     */
    public void addPages(PdfReader reader, int[] indexes, boolean bookmarks, boolean forms, boolean tags) {
        int count = checkedCount(reader);
        for (int index : indexes) {
            if (index < 0 || index >= count) {
                throw new IndexOutOfBoundsException(
                        "page index " + index + " is out of range for a document of " + count + " pages");
            }
        }
        if (bookmarks && indexes.length > 0) {
            outlines.add(new OutlineSource(reader, pages.size(), indexes.clone()));
        }
        if (tags && indexes.length > 0) {
            tagged.add(new Tagged(pages.size(), pages.size() + indexes.length));
        }
        for (int index : indexes) {
            pages.add(new Selected(reader, index, forms));
        }
    }

    /** The result's bookmarks: for each addPages call, its reader's bookmarks renumbered to positions in the result. */
    private List<OutlineItem> outline() {
        Map<PdfReader, List<OutlineItem>> read = new IdentityHashMap<>();
        List<OutlineItem> out = new ArrayList<>(splitOutline);
        for (OutlineSource source : outlines) {
            List<OutlineItem> items = read.computeIfAbsent(source.reader(), PdfReader::getOutline);
            Map<Integer, Integer> position = new java.util.HashMap<>();
            for (int offset = 0; offset < source.indexes().length; offset++) {
                position.putIfAbsent(source.indexes()[offset], source.first() + offset);
            }
            out.addAll(renumber(items, position));
        }
        return out;
    }

    /**
     * Copies of the items that open a page in {@code position}, or have such an item below them,
     * with pages renumbered; done without recursion, so deep outlines cannot overflow the stack.
     */
    static List<OutlineItem> renumber(List<OutlineItem> items, Map<Integer, Integer> position) {
        Map<OutlineItem, OutlineItem> kept = new IdentityHashMap<>();
        java.util.ArrayDeque<Object[]> stack = new java.util.ArrayDeque<>();
        for (int i = items.size() - 1; i >= 0; i--) {
            stack.push(new Object[] {items.get(i), false});
        }
        while (!stack.isEmpty()) {
            Object[] next = stack.pop();
            OutlineItem item = (OutlineItem) next[0];
            if (!(Boolean) next[1]) {
                stack.push(new Object[] {item, true});
                for (int i = item.children().size() - 1; i >= 0; i--) {
                    stack.push(new Object[] {item.children().get(i), false});
                }
                continue;
            }
            List<OutlineItem> children = new ArrayList<>();
            for (OutlineItem child : item.children()) {
                if (kept.get(child) != null) {
                    children.add(kept.get(child));
                }
            }
            Integer page = item.page() == null ? null : position.get(item.page());
            if (page != null) {
                kept.put(item, new OutlineItem(item.title(), page, item.top(), item.open(), children));
            } else if (!children.isEmpty()) {
                // Its own page is left out: it opens its first entry's page instead (whole page).
                kept.put(item, new OutlineItem(item.title(), children.get(0).page(), null, item.open(), children));
            }
        }
        List<OutlineItem> out = new ArrayList<>();
        for (OutlineItem item : items) {
            if (kept.get(item) != null) {
                out.add(kept.get(item));
            }
        }
        return out;
    }

    private static int checkedCount(PdfReader reader) {
        return reader.walkPages().size();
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
     * then the form fields that have kids, then each page's objects in the order the copy reaches
     * them, then the rest of the form, the structure tree, the layers above those of the pages, the
     * catalog and info.
     */
    public byte[] toBytes(DocumentInfo info) {
        if (pages.isEmpty()) {
            throw new IllegalStateException("a document needs at least one page");
        }
        PdfWriter writer = new PdfWriter(version, compress);
        writer.setObjectStreams(objectStreams);
        Forms.Objects objects = Forms.Objects.of(writer);
        PdfReference rootPages = writer.reserve();
        List<PdfReference> targets = new ArrayList<>();
        for (int i = 0; i < pages.size(); i++) {
            targets.add(writer.reserve());
        }
        Map<PdfReader, PageCopier> copiers = new IdentityHashMap<>();
        Map<PdfReader, List<PdfReader.PageEntry>> trees = new IdentityHashMap<>();
        Map<PdfReader, List<FormCopier.FormPage>> sources = new IdentityHashMap<>();
        List<PdfReader> readers = new ArrayList<>(); // in the order of their first pages
        for (int i = 0; i < pages.size(); i++) {
            Selected selected = pages.get(i);
            PageCopier copier = copiers.computeIfAbsent(selected.reader(), r -> new PageCopier(r, objects));
            List<PdfReader.PageEntry> tree = trees.computeIfAbsent(selected.reader(), PdfReader::walkPages);
            copier.registerPage(tree.get(selected.index()).reference(), targets.get(i));
            sources.computeIfAbsent(selected.reader(), r -> {
                readers.add(r);
                return new ArrayList<>();
            }).add(new FormCopier.FormPage(tree.get(selected.index()).page(), selected.forms()));
        }
        FormCopier.Merged form = new FormCopier.Merged(objects);
        for (PdfReader reader : readers) {
            if (sources.get(reader).stream().anyMatch(FormCopier.FormPage::forms)) {
                form.add(reader, copiers.get(reader), sources.get(reader));
            }
        }
        TagCopier.Merged tags = new TagCopier.Merged(objects);
        for (Tagged call : tagged) {
            PdfReader reader = pages.get(call.first()).reader();
            List<TagCopier.TagPage> added = new ArrayList<>();
            for (int i = call.first(); i < call.end(); i++) {
                PdfReference source = trees.get(reader).get(pages.get(i).index()).reference();
                if (source != null) {
                    added.add(new TagCopier.TagPage(pages.get(i).index(), source.getNumber(), targets.get(i)));
                }
            }
            tags.add(reader, copiers.get(reader), added);
        }
        for (int i = 0; i < pages.size(); i++) {
            Selected selected = pages.get(i);
            PdfDictionary page = trees.get(selected.reader()).get(selected.index()).page();
            copiers.get(selected.reader()).copyPage(page, targets.get(i), rootPages, tags.pageKey(targets.get(i)));
        }
        writer.set(rootPages, new PdfDictionary()
                .put("Type", new PdfName("Pages"))
                .put("Kids", new PdfArray(targets))
                .put("Count", targets.size()));
        PdfDictionary catalogDict = new PdfDictionary()
                .put("Type", new PdfName("Catalog"))
                .put("Pages", rootPages);
        List<OutlineItem> items = outline();
        if (!items.isEmpty()) {
            catalogDict.put("Outlines", Document.writeOutline(writer, items, OutlineItem::title, OutlineItem::open,
                    OutlineItem::children,
                    item -> item.page() == null ? null : Document.destination(targets.get(item.page()), item.top())));
            catalogDict.put("PageMode", new PdfName("UseOutlines"));
        }
        PdfReference formRef = form.write();
        if (formRef != null) {
            catalogDict.put("AcroForm", formRef);
        }
        tags.write(targets.size(), catalogDict);
        Layers.Settings layers = LayerCopier.copied(readers.stream().map(copiers::get).toList(), LayerCopier.VIEW);
        if (layers != null) {
            catalogDict.put("OCProperties", layers.properties());
        }
        PdfReference catalog = writer.add(catalogDict);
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
        int count = reader.walkPages().size();
        List<List<OutlineItem>> outlines = splitOutline(reader.getOutline(), count, size);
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
            out.addPages(reader, indexes, false);
            out.splitOutline = outlines.get(start / size);
            parts.add(out.toBytes());
        }
        return parts;
    }

    /**
     * The bookmarks of each part of {@link #split}, as {@code renumber} gives them for the part's
     * pages, found in one walk of the tree: renumbering the whole tree for every part would take
     * time proportional to parts times bookmarks.
     */
    private static List<List<OutlineItem>> splitOutline(List<OutlineItem> items, int count, int size) {
        // In post-order: for each item, its copy in each part that keeps it, by part.
        Map<OutlineItem, Map<Integer, OutlineItem>> kept = new IdentityHashMap<>();
        java.util.ArrayDeque<Object[]> stack = new java.util.ArrayDeque<>();
        for (int i = items.size() - 1; i >= 0; i--) {
            stack.push(new Object[] {items.get(i), false});
        }
        while (!stack.isEmpty()) {
            Object[] next = stack.pop();
            OutlineItem item = (OutlineItem) next[0];
            if (!(Boolean) next[1]) {
                stack.push(new Object[] {item, true});
                for (int i = item.children().size() - 1; i >= 0; i--) {
                    stack.push(new Object[] {item.children().get(i), false});
                }
                continue;
            }
            Map<Integer, List<OutlineItem>> children = new java.util.LinkedHashMap<>();
            for (OutlineItem child : item.children()) {
                kept.get(child).forEach((part, copy) -> children.computeIfAbsent(part, k -> new ArrayList<>()).add(copy));
            }
            Integer own = item.page() != null && item.page() >= 0 && item.page() < count ? item.page() / size : null;
            Map<Integer, OutlineItem> copies = new java.util.LinkedHashMap<>();
            if (own != null) {
                copies.put(own, new OutlineItem(item.title(), item.page() - own * size, item.top(), item.open(),
                        children.getOrDefault(own, List.of())));
            }
            children.forEach((part, below) -> {
                if (!part.equals(own)) {
                    // Its own page is in another part: here it opens its first entry's page (whole page).
                    copies.put(part, new OutlineItem(item.title(), below.get(0).page(), null, item.open(), below));
                }
            });
            kept.put(item, copies);
        }
        List<List<OutlineItem>> parts = new ArrayList<>();
        for (int start = 0; start < count; start += size) {
            parts.add(new ArrayList<>());
        }
        for (OutlineItem item : items) {
            kept.get(item).forEach((part, copy) -> parts.get(part).add(copy));
        }
        return parts;
    }
}
