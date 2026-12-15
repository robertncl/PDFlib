package io.github.robertncl.pdflib;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * Edits an existing document: draws over or under the content of its pages, rotates pages, adds
 * links and changes the document information, then saves the result whole or as an incremental
 * update.
 *
 * <p>Implemented from ISO 32000-1:2008: incremental updates (7.5.6), page attributes and
 * inheritance (7.7.3.3, 7.7.3.4), form XObjects (8.10) and link annotations (12.5.6.5).
 *
 * <pre>{@code
 * Editor editor = new Editor(new PdfReader(Path.of("report.pdf")));
 * EditPage page = editor.page(0);
 * page.drawText("DRAFT", 200, 400, "Helvetica-Bold", 72, new Color(1, 0, 0));
 * page.rotate(90);
 * editor.getInfo().setTitle("Report (draft)");
 * editor.save(Path.of("report-draft.pdf"), true);
 * }</pre>
 *
 * <p>What is drawn on a page goes into a form XObject with its own resources, so its font and
 * image names cannot clash with the page's. The page's own content is wrapped in {@code q} and
 * {@code Q}, so whatever graphics state it leaves behind does not move or color the new drawing.
 * Resources shared with other pages are copied, not changed.
 */
public final class Editor implements PageOwner {

    private static final int MAX_INHERIT_DEPTH = 64;
    private static final double[] DEFAULT_BOX = {0, 0, 612, 792}; // US Letter, for a page without a MediaBox

    private final PdfReader reader;
    private final DocumentInfo info = new DocumentInfo();
    private final List<PdfReference> refs;
    private final TreeMap<Integer, EditPage> pages = new TreeMap<>();
    private final Map<Font, String> fonts = new LinkedHashMap<>(); // font -> resource name, in order of first use
    private final Map<TrueTypeFont, Map<Integer, String>> glyphs = new HashMap<>(); // what each TrueType font draws
    private final Map<Image, String> images = new IdentityHashMap<>(); // image -> resource name
    private final List<Image> imageOrder = new ArrayList<>();

    public Editor(PdfReader reader) {
        if (reader.isEncrypted()) {
            throw new PdfUnsupportedException("editing encrypted documents is not supported yet");
        }
        this.reader = reader;
        this.refs = reader.getPageReferences();
    }

    public PdfReader getReader() {
        return reader;
    }

    /** The document information: fields set here replace the document's; the others are kept. */
    public DocumentInfo getInfo() {
        return info;
    }

    public int getPageCount() {
        return refs.size();
    }

    /** A page attribute, from the page or the nearest page tree node that has it (7.7.3.4). */
    static PdfObject inherited(PdfReader reader, PdfDictionary page, String key) {
        PdfObject node = page;
        Set<Integer> seen = new HashSet<>();
        for (int i = 0; i < MAX_INHERIT_DEPTH; i++) {
            if (!(node instanceof PdfDictionary dict)) {
                break;
            }
            if (dict.containsKey(key)) {
                return reader.resolve(dict.get(key));
            }
            if (!(dict.get("Parent") instanceof PdfReference parent) || !seen.add(parent.getNumber())) {
                break;
            }
            node = reader.resolve(parent);
        }
        return PdfNull.INSTANCE;
    }

    private static Double number(PdfObject obj) {
        if (obj instanceof PdfInteger i) {
            return (double) i.getValue();
        }
        if (obj instanceof PdfReal r) {
            return r.getValue();
        }
        return null;
    }

    /** The page at {@code index} (from zero), to draw on, rotate or add links to. */
    public EditPage page(int index) {
        if (index < 0 || index >= refs.size()) {
            throw new IndexOutOfBoundsException(
                    "page index " + index + " is out of range for a document of " + refs.size() + " pages");
        }
        EditPage page = pages.get(index);
        if (page == null) {
            PdfReference ref = refs.get(index);
            if (ref == null) {
                throw new PdfUnsupportedException("the page is not an indirect object, so it cannot be replaced");
            }
            PdfDictionary dictionary = reader.getPages().get(index);
            double[] corners = DEFAULT_BOX.clone();
            if (inherited(reader, dictionary, "MediaBox") instanceof PdfArray box && box.size() == 4) {
                Double[] values = new Double[4];
                boolean ok = true;
                for (int i = 0; i < 4; i++) {
                    values[i] = number(reader.resolve(box.get(i)));
                    ok &= values[i] != null;
                }
                if (ok) {
                    corners = new double[] {Math.min(values[0], values[2]), Math.min(values[1], values[3]),
                        Math.max(values[0], values[2]), Math.max(values[1], values[3])};
                }
            }
            if (corners[2] - corners[0] <= 0 || corners[3] - corners[1] <= 0) {
                throw new PdfSyntaxException("page " + index + " has an empty media box");
            }
            int rotation = inherited(reader, dictionary, "Rotate") instanceof PdfInteger r
                    ? (int) (Math.floorMod(r.getValue(), 360L) / 90 * 90) : 0;
            page = new EditPage(this, index, ref, dictionary, corners, rotation);
            pages.put(index, page);
        }
        return page;
    }

    @Override
    public String fontResource(Font font, String text) {
        return Font.use(fonts, glyphs, font, text);
    }

    @Override
    public String imageResource(Image image) {
        String resource = images.get(image);
        if (resource == null) {
            resource = "Im" + (images.size() + 1);
            images.put(image, resource);
            imageOrder.add(image);
        }
        return resource;
    }

    @Override
    public void checkPage(Page page) {
        if (!(page instanceof EditPage) || page.owner() != this) {
            throw new IllegalArgumentException("the page belongs to another document");
        }
    }

    // -- the changes ------------------------------------------------------------

    private record Replaced(PdfReference ref, PdfObject obj) {
    }

    /** The objects to write; see {@link #changes}. */
    private static final class Changes {
        final int start;
        final TreeMap<Integer, Replaced> replaced = new TreeMap<>();
        final List<PdfObject> added = new ArrayList<>();
        PdfObject info;

        Changes(int start) {
            this.start = start;
        }

        PdfReference add(PdfObject obj) {
            added.add(obj);
            return new PdfReference(start + added.size() - 1, 0);
        }
    }

    /**
     * The objects to write: replaced pages (by number), new objects (numbered from {@code start},
     * in this order: fonts, images, then for each changed page its forms, content and links, then
     * the information dictionary), and the trailer's Info entry.
     */
    private Changes changes(int start) {
        Changes c = new Changes(start);
        List<EditPage> changed = new ArrayList<>();
        for (EditPage page : pages.values()) {
            if (page.changed()) {
                changed.add(page);
            }
        }
        Map<Font, PdfReference> fontRefs = new HashMap<>();
        Map<Image, PdfReference> imageRefs = new IdentityHashMap<>();
        if (!changed.isEmpty()) {
            for (Font font : fonts.keySet()) {
                fontRefs.put(font, Font.write(c::add, font, glyphs));
            }
            for (Image image : imageOrder) {
                PdfStream xobject = image.getXObject();
                if (image.getSMask() != null) {
                    xobject = new PdfStream(xobject.getData(), new PdfDictionary(xobject.getDictionary().entries()));
                    xobject.getDictionary().put("SMask", c.add(image.getSMask()));
                }
                imageRefs.put(image, c.add(xobject));
            }
        }

        for (EditPage page : changed) {
            PdfDictionary d = new PdfDictionary(page.dictionary().entries());
            List<Page> layers = new ArrayList<>();
            List<String> prefixes = new ArrayList<>();
            if (page.getUnder().getContent().getData().length > 0) {
                layers.add(page.getUnder());
                prefixes.add("Under");
            }
            if (page.getContent().getData().length > 0) {
                layers.add(page);
                prefixes.add("Over");
            }
            if (!layers.isEmpty()) {
                PdfDictionary resources = inherited(reader, d, "Resources") instanceof PdfDictionary r
                        ? new PdfDictionary(r.entries()) : new PdfDictionary();
                PdfDictionary xobjects = reader.resolve(resources.get("XObject")) instanceof PdfDictionary x
                        ? new PdfDictionary(x.entries()) : new PdfDictionary();
                Map<String, String> names = new HashMap<>();
                for (int i = 0; i < layers.size(); i++) {
                    Page layer = layers.get(i);
                    PdfDictionary own = new PdfDictionary();
                    if (!layer.fontMap().isEmpty()) {
                        PdfDictionary fontDict = new PdfDictionary();
                        layer.fontMap().forEach((resource, font) -> fontDict.put(resource, fontRefs.get(font)));
                        own.put("Font", fontDict);
                    }
                    if (!layer.getImages().isEmpty()) {
                        PdfDictionary imageDict = new PdfDictionary();
                        layer.getImages().forEach((resource, image) -> imageDict.put(resource, imageRefs.get(image)));
                        own.put("XObject", imageDict);
                    }
                    double[] box = page.getBox();
                    PdfReference form = c.add(new PdfStream(layer.getContent().getData(), new PdfDictionary()
                            .put("Type", new PdfName("XObject")).put("Subtype", new PdfName("Form"))
                            .put("BBox", PdfArray.of(box[0], box[1], box[2], box[3])).put("Resources", own)));
                    String prefix = prefixes.get(i);
                    int n = 1;
                    while (xobjects.containsKey(prefix + n)) {
                        n++;
                    }
                    names.put(prefix, prefix + n);
                    xobjects.put(prefix + n, form);
                }
                resources.put("XObject", xobjects);
                d.put("Resources", resources);
                String before = names.containsKey("Under") ? "q /" + names.get("Under") + " Do Q\nq\n" : "q\n";
                String after = "\nQ\n" + (names.containsKey("Over") ? "q /" + names.get("Over") + " Do Q\n" : "");
                PdfObject contents = d.get("Contents");
                PdfObject resolved = reader.resolve(contents);
                List<PdfObject> items = new ArrayList<>();
                if (resolved instanceof PdfArray array) {
                    for (PdfObject item : array) {
                        items.add(item);
                    }
                } else if (resolved instanceof PdfStream) {
                    // Content streams are indirect objects (7.7.3.3); a direct one becomes one.
                    items.add(contents instanceof PdfReference ? contents : c.add(resolved));
                }
                PdfArray newContents = new PdfArray();
                newContents.add(c.add(new PdfStream(before.getBytes(StandardCharsets.ISO_8859_1))));
                items.forEach(newContents::add);
                newContents.add(c.add(new PdfStream(after.getBytes(StandardCharsets.ISO_8859_1))));
                d.put("Contents", newContents);
            }
            if (page.rotated()) {
                d.put("Rotate", page.getRotation());
            }
            if (!page.getLinks().isEmpty() || !page.getAnnotations().isEmpty()) {
                PdfArray annots = new PdfArray();
                if (reader.resolve(d.get("Annots")) instanceof PdfArray existing) {
                    for (PdfObject item : existing) {
                        annots.add(item);
                    }
                }
                for (Page.Link link : page.getLinks()) {
                    double[] r = link.rect();
                    PdfDictionary annot = new PdfDictionary()
                            .put("Type", new PdfName("Annot"))
                            .put("Subtype", new PdfName("Link"))
                            .put("Rect", PdfArray.of(r[0], r[1], r[2], r[3]))
                            .put("Border", PdfArray.of(0, 0, 0));
                    if (link.uri() != null) {
                        annot.put("A", new PdfDictionary().put("S", new PdfName("URI"))
                                .put("URI", new PdfString(link.uri().getBytes(StandardCharsets.US_ASCII))));
                    } else {
                        annot.put("Dest", Document.destination(((EditPage) link.target()).ref(), link.top()));
                    }
                    annots.add(c.add(annot));
                }
                for (PdfReference ref : Annotation.write(c::add, page.getAnnotations())) {
                    annots.add(ref);
                }
                d.put("Annots", annots);
            }
            c.replaced.put(page.ref().getNumber(), new Replaced(page.ref(), d));
        }

        c.info = reader.getTrailer().get("Info");
        PdfDictionary fields = info.toDictionary();
        if (fields != null) {
            PdfDictionary merged = reader.resolve(c.info) instanceof PdfDictionary existing
                    ? new PdfDictionary(existing.entries()) : new PdfDictionary();
            fields.entries().forEach(merged::put);
            c.info = c.add(merged);
        }
        return c;
    }

    private int firstNewNumber() {
        int size = reader.getTrailer().get("Size") instanceof PdfInteger s ? (int) s.getValue() : 1;
        List<Integer> numbers = reader.getObjectNumbers();
        return Math.max(size, numbers.isEmpty() ? 1 : numbers.get(numbers.size() - 1) + 1);
    }

    // -- writing --------------------------------------------------------------

    /** The edited document, written anew with only the objects it still uses. */
    public byte[] toBytes() {
        return toBytes(false);
    }

    /**
     * The edited document. With {@code incremental}, the original file is kept byte for byte and
     * the changes are appended to it as an update (7.5.6), which keeps earlier versions and
     * signatures intact; otherwise the document is written anew, with only the objects it still
     * uses.
     */
    public byte[] toBytes(boolean incremental) {
        Changes c = changes(firstNewNumber());
        return incremental ? incremental(c) : whole(c);
    }

    public void save(Path path, boolean incremental) throws IOException {
        Files.write(path, toBytes(incremental));
    }

    private PdfDictionary trailer(int size, PdfObject infoRef) {
        PdfDictionary trailer = new PdfDictionary().put("Size", size).put("Root", reader.getTrailer().get("Root"));
        if (infoRef != null) {
            trailer.put("Info", infoRef);
        }
        PdfObject fileId = reader.getTrailer().get("ID");
        if (fileId != null) {
            trailer.put("ID", fileId);
        }
        return trailer;
    }

    private record Numbered(int generation, PdfObject obj) {
    }

    private byte[] whole(Changes c) {
        TreeMap<Integer, Numbered> objects = new TreeMap<>();
        Deque<PdfObject> stack = new ArrayDeque<>();
        stack.push(reader.getTrailer().get("Root"));
        if (c.info != null) {
            stack.push(c.info);
        }
        while (!stack.isEmpty()) {
            PdfObject obj = stack.pop();
            if (obj instanceof PdfReference ref) {
                int number = ref.getNumber();
                if (objects.containsKey(number)) {
                    continue;
                }
                PdfObject target;
                int generation;
                if (number >= c.start) {
                    target = c.added.get(number - c.start);
                    generation = 0;
                } else if (c.replaced.containsKey(number)) {
                    target = c.replaced.get(number).obj();
                    generation = c.replaced.get(number).ref().getGeneration();
                } else {
                    target = reader.get(ref);
                    generation = ref.getGeneration();
                }
                if (target == PdfNull.INSTANCE) {
                    continue; // a reference to nothing means null (7.3.10)
                }
                objects.put(number, new Numbered(generation, target));
                stack.push(target);
            } else if (obj instanceof PdfDictionary d) {
                d.entries().values().forEach(stack::push);
            } else if (obj instanceof PdfArray a) {
                a.forEach(stack::push);
            } else if (obj instanceof PdfStream s) {
                s.getDictionary().entries().values().forEach(stack::push);
            }
        }

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        PdfObject.writeAscii(out, "%PDF-" + reader.getHeaderVersion() + "\n");
        out.writeBytes(new byte[] {'%', (byte) 0xE2, (byte) 0xE3, (byte) 0xCF, (byte) 0xD3, '\n'});
        int size = objects.isEmpty() ? 1 : objects.lastKey() + 1;
        Map<Integer, Integer> offsets = new HashMap<>();
        for (Map.Entry<Integer, Numbered> entry : objects.entrySet()) {
            offsets.put(entry.getKey(), out.size());
            writeObject(out, entry.getKey(), entry.getValue().generation(), entry.getValue().obj());
        }
        int xref = out.size();
        PdfObject.writeAscii(out, "xref\n0 " + size + "\n");
        // The free entries form a list: entry 0 starts it, each points to the next (7.5.4).
        Map<Integer, Integer> nextFree = new HashMap<>();
        int previous = 0;
        for (int number = 1; number < size; number++) {
            if (!offsets.containsKey(number)) {
                nextFree.put(previous, number);
                previous = number;
            }
        }
        nextFree.put(previous, 0);
        for (int number = 0; number < size; number++) {
            if (offsets.containsKey(number)) {
                PdfObject.writeAscii(out, String.format("%010d %05d n\r\n", offsets.get(number),
                        objects.get(number).generation()));
            } else {
                PdfObject.writeAscii(out, String.format("%010d %05d f\r\n", nextFree.get(number),
                        number == 0 ? 65535 : 0));
            }
        }
        PdfObject.writeAscii(out, "trailer\n");
        trailer(size, c.info).writeTo(out);
        PdfObject.writeAscii(out, "\nstartxref\n" + xref + "\n%%EOF\n");
        return out.toByteArray();
    }

    private record XrefEntry(int number, int generation, int offset) {
    }

    private byte[] incremental(Changes c) {
        if (reader.startxref == null) {
            throw new PdfSyntaxException("the file's cross-reference information is damaged, so it cannot be "
                    + "updated in place; save it whole instead");
        }
        byte[] original = reader.rawData();
        ByteArrayOutputStream out = new ByteArrayOutputStream(original.length + 4096);
        out.writeBytes(original);
        if (original.length == 0 || original[original.length - 1] != '\n') {
            out.write('\n');
        }
        List<XrefEntry> entries = new ArrayList<>();
        for (Replaced r : c.replaced.values()) {
            entries.add(new XrefEntry(r.ref().getNumber(), r.ref().getGeneration(), out.size()));
            writeObject(out, r.ref().getNumber(), r.ref().getGeneration(), r.obj());
        }
        for (int i = 0; i < c.added.size(); i++) {
            entries.add(new XrefEntry(c.start + i, 0, out.size()));
            writeObject(out, c.start + i, 0, c.added.get(i));
        }
        int oldSize = reader.getTrailer().get("Size") instanceof PdfInteger s ? (int) s.getValue() : 0;
        int size = Math.max(c.start + c.added.size(), oldSize);
        int xref = out.size();
        if (reader.xrefIsStream) {
            // The update is a cross-reference stream too, which lists itself (7.5.8).
            int number = size;
            size++;
            entries.add(new XrefEntry(number, 0, xref));
            PdfDictionary trailer = trailer(size, c.info).put("Prev", reader.startxref);
            int width = Math.max(1, (32 - Integer.numberOfLeadingZeros(xref) + 7) / 8);
            ByteArrayOutputStream data = new ByteArrayOutputStream();
            for (XrefEntry e : entries) {
                data.write(1);
                for (int shift = 8 * (width - 1); shift >= 0; shift -= 8) {
                    data.write(e.offset() >>> shift);
                }
                data.write(e.generation() >>> 8);
                data.write(e.generation());
            }
            PdfDictionary dict = new PdfDictionary().put("Type", new PdfName("XRef"));
            trailer.entries().forEach(dict::put);
            PdfArray index = new PdfArray();
            for (int[] run : runs(entries)) {
                index.add(new PdfInteger(run[0]));
                index.add(new PdfInteger(run[1]));
            }
            dict.put("Index", index).put("W", PdfArray.of(1, width, 2));
            writeObject(out, number, 0, new PdfStream(data.toByteArray(), dict));
        } else {
            // Object 0 heads the list of free entries (7.5.4); listing it first also keeps readers
            // from guessing that the numbering is shifted.
            PdfObject.writeAscii(out, "xref\n0 1\n0000000000 65535 f\r\n");
            int position = 0;
            for (int[] run : runs(entries)) {
                PdfObject.writeAscii(out, run[0] + " " + run[1] + "\n");
                for (XrefEntry e : entries.subList(position, position + run[1])) {
                    PdfObject.writeAscii(out, String.format("%010d %05d n\r\n", e.offset(), e.generation()));
                }
                position += run[1];
            }
            PdfObject.writeAscii(out, "trailer\n");
            trailer(size, c.info).put("Prev", reader.startxref).writeTo(out);
        }
        PdfObject.writeAscii(out, "\nstartxref\n" + xref + "\n%%EOF\n");
        return out.toByteArray();
    }

    /** Runs of consecutive object numbers, as {first, count}, for xref subsections. */
    private static List<int[]> runs(List<XrefEntry> entries) {
        List<int[]> runs = new ArrayList<>();
        for (XrefEntry e : entries) {
            if (!runs.isEmpty() && runs.get(runs.size() - 1)[0] + runs.get(runs.size() - 1)[1] == e.number()) {
                runs.get(runs.size() - 1)[1]++;
            } else {
                runs.add(new int[] {e.number(), 1});
            }
        }
        return runs;
    }

    private static void writeObject(ByteArrayOutputStream out, int number, int generation, PdfObject obj) {
        PdfObject.writeAscii(out, number + " " + generation + " obj\n");
        if (obj instanceof PdfStream stream) {
            // A copy: writing fills in Length, and the reader's object stays as it was.
            new PdfStream(stream.getData(), new PdfDictionary(stream.getDictionary().entries())).writeIndirect(out);
        } else {
            obj.writeTo(out);
        }
        PdfObject.writeAscii(out, "\nendobj\n");
    }
}
