package io.github.robertncl.pdflib;

import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Copies pages, with everything they use, from a {@link PdfReader} into a file that is written.
 * Internal: the public API is {@link Assembler} and {@link Editor#insertPages}, which has its own writer.
 *
 * <p>The copy follows references from the page (content streams, resources, annotations) and
 * gives every object it reaches a new number in the output, copying each object once. It does
 * not follow the page's Parent, nor references to pages, page tree nodes or the catalog that
 * are not being copied (such as link targets), which become null; otherwise one page would pull
 * in the whole source document. {@link FormCopier} and {@link TagCopier} say what is copied of the
 * form and of the structure tree. Stream lengths are not copied: the writer sets them.
 *
 * <p>Copying is iterative (a work queue, not recursion), so long chains of references cannot
 * exhaust the stack.
 */
final class PageCopier {

    /** Page attributes a page can inherit from its ancestors in the page tree (7.7.3.4). */
    static final List<String> INHERITABLE = List.of("Resources", "MediaBox", "CropBox", "Rotate");

    private static final int MAX_INHERIT_DEPTH = 64;

    private static final Set<PdfName> SKIPPED_TYPES =
            Set.of(new PdfName("Page"), new PdfName("Pages"), new PdfName("Catalog"), new PdfName("StructElem"),
                    new PdfName("StructTreeRoot"));

    private static final Set<String> KEYS = Set.of("StructParent", "StructParents"); // in the source's parent tree, not copied

    private final PdfReader reader;
    private final Forms.Objects writer;
    private final Map<Integer, PdfReference> map = new HashMap<>();
    private final ArrayDeque<int[]> queue = new ArrayDeque<>(); // {source number, new number}
    // Resources in a page tree node itself: written as one object for all the pages that inherit them.
    private final Map<PdfObject, PdfReference> shared = new IdentityHashMap<>();

    private FormCopier fields; // the form fields to copy, or null
    FieldLooks looks; // draws the widgets that have no appearance, or an outdated one, if they are to be flattened
    private TagCopier tags; // the structure elements to copy, or null

    // The keys in the parent tree (14.7.4.4) of forms with marked content and of annotations and XObjects that
    // are content themselves, by the source's object number, and those of them that are copied.
    final Map<Integer, Integer> formKeys = new HashMap<>();
    final Map<Integer, Integer> objectKeys = new HashMap<>();
    final Set<Integer> keyed = new HashSet<>();

    /** Whether the pages go into the reader's own document: then the copies use the streams and layers it has. */
    boolean within;

    PageCopier(PdfReader reader, Forms.Objects writer) {
        this.reader = reader;
        this.writer = writer;
    }

    /** Says that the source page will be copied to {@code target}, so references to it point to the copy. */
    void registerPage(PdfReference source, PdfReference target) {
        if (source != null) {
            map.putIfAbsent(source.getNumber(), target); // a page copied twice: links go to the first copy
        }
    }

    void setFields(FormCopier fields) {
        this.fields = fields;
    }

    void setTags(TagCopier tags) {
        this.tags = tags;
    }

    /** Reserves the copy of an object (its number may be null) that the caller writes. */
    PdfReference registerObject(Integer number) {
        PdfReference ref = writer.reserve();
        if (number != null) {
            map.putIfAbsent(number, ref);
        }
        return ref;
    }

    /** Says that references to an object go to {@code target} from now on. */
    void mapObject(int number, PdfReference target) {
        map.put(number, target);
    }

    PdfReference copyOf(Integer number) {
        return number == null ? null : map.get(number);
    }

    PdfReader reader() {
        return reader;
    }

    /** Those of these objects of the source that have a copy. */
    Set<Integer> copied(Set<Integer> numbers) {
        Set<Integer> shorter = new HashSet<>(numbers.size() < map.size() ? numbers : map.keySet());
        shorter.retainAll(numbers.size() < map.size() ? map.keySet() : numbers);
        return shorter;
    }

    /** Copies an object that is no part of a page, with what it uses. */
    PdfObject copyObject(PdfObject obj) {
        PdfObject copy = copyDirect(obj);
        drain();
        return copy;
    }

    /** Writes a copy that the caller changed. */
    void write(PdfReference target, PdfObject copy) {
        writer.set(target, copy);
    }

    /**
     * Copies {@code page} into the object {@code target} (reserved in the writer), under {@code parent}.
     * {@code parentKey} is its key in the parent tree if it has tags, else null.
     */
    void copyPage(PdfDictionary page, PdfReference target, PdfReference parent, Integer parentKey) {
        PdfDictionary merged = new PdfDictionary();
        for (Map.Entry<String, PdfObject> entry : page.entries().entrySet()) {
            if (!entry.getKey().equals("Parent")) {
                merged.put(entry.getKey(), entry.getValue());
            }
        }
        Map<String, PdfObject> together = new LinkedHashMap<>();
        for (String key : INHERITABLE) {
            if (!merged.containsKey(key)) {
                PdfObject inherited = inherited(page, key);
                if (inherited != null && isShort(inherited)) {
                    merged.put(key, inherited);
                } else if (inherited != null) {
                    together.put(key, inherited);
                }
            }
        }
        if (!merged.containsKey("MediaBox") && !together.containsKey("MediaBox")) {
            merged.put("MediaBox", PdfArray.of(0, 0, 612, 792)); // required; US Letter if missing
        }
        merged.put("Type", new PdfName("Page"));
        PdfDictionary copy = (PdfDictionary) copyDirect(merged);
        together.forEach((key, value) -> {
            PdfReference ref = shared.get(value);
            if (ref == null) {
                ref = writer.reserve();
                shared.put(value, ref);
                writer.set(ref, copyDirect(value));
            }
            copy.put(key, ref);
        });
        copy.put("Parent", parent);
        if (parentKey != null) {
            copy.put("StructParents", parentKey);
        }
        writer.set(target, copy);
        drain();
    }

    /** Whether every page can have its own copy of a value: it is a number, a reference or a box. */
    private static boolean isShort(PdfObject value) {
        List<PdfObject> items = value instanceof PdfArray array ? array.items() : List.of(value);
        return items.size() <= 4 && items.stream().allMatch(
                item -> item instanceof PdfNull || item instanceof PdfInteger || item instanceof PdfReal || item instanceof PdfReference);
    }

    private PdfObject inherited(PdfDictionary page, String key) {
        Set<Integer> seen = new HashSet<>();
        PdfDictionary node = page;
        for (int i = 0; i < MAX_INHERIT_DEPTH; i++) {
            if (!(node.get("Parent") instanceof PdfReference parentRef) || !seen.add(parentRef.getNumber())) {
                return null;
            }
            if (!(reader.resolve(parentRef) instanceof PdfDictionary parent)) {
                return null;
            }
            if (parent.containsKey(key)) {
                return parent.get(key);
            }
            node = parent;
        }
        return null;
    }

    private PdfObject copyReference(PdfReference ref) {
        PdfReference mapped = map.get(ref.getNumber());
        if (mapped != null) {
            return mapped;
        }
        PdfObject target = reader.get(ref);
        if (target == PdfNull.INSTANCE || (fields != null && fields.leftOut(ref.getNumber()))) {
            return PdfNull.INSTANCE;
        }
        if (target instanceof PdfDictionary dict && dict.get("Type") instanceof PdfName type && SKIPPED_TYPES.contains(type)) {
            return PdfNull.INSTANCE; // a page that is not being copied, the source page tree or catalog, or the structure tree
        }
        if (tags != null && tags.isElement(ref.getNumber())) {
            return PdfNull.INSTANCE; // an element that is not being copied
        }
        if (within && (target instanceof PdfStream && !formKeys.containsKey(ref.getNumber())
                && !objectKeys.containsKey(ref.getNumber()) || reader.layerTree().isGroup(ref.getNumber()))) {
            return ref;
        }
        PdfReference created = writer.reserve();
        map.put(ref.getNumber(), created);
        queue.add(new int[] {ref.getNumber(), created.getNumber()});
        return created;
    }

    /** Copies a direct object; references in it are queued, not followed now. */
    PdfObject copyDirect(PdfObject obj) {
        if (obj instanceof PdfReference ref) {
            return copyReference(ref);
        }
        if (obj instanceof PdfStream stream) {
            PdfDictionary dictionary = new PdfDictionary();
            for (Map.Entry<String, PdfObject> entry : stream.getDictionary().entries().entrySet()) {
                if (!entry.getKey().equals("Length") && !KEYS.contains(entry.getKey())) {
                    dictionary.put(entry.getKey(), copyDirect(entry.getValue()));
                }
            }
            return new PdfStream(stream.getData(), dictionary);
        }
        if (obj instanceof PdfDictionary dict) {
            PdfDictionary copy = new PdfDictionary();
            // A widget annotation's Parent is its form field: following it would pull in the whole
            // AcroForm field tree. FormCopier says which fields are copied.
            boolean widget = new PdfName("Widget").equals(dict.get("Subtype"));
            // Named destinations are not copied, so a link by name gets the page itself.
            String named = new PdfName("Link").equals(dict.get("Subtype")) ? "Dest"
                    : new PdfName("GoTo").equals(dict.get("S")) ? "D" : null;
            FieldLooks.Drawn drawn = widget && looks != null ? looks.draw(dict) : null;
            for (Map.Entry<String, PdfObject> entry : dict.entries().entrySet()) {
                if (widget && entry.getKey().equals("Parent") || drawn != null && entry.getKey().equals("AP") || KEYS.contains(entry.getKey())) {
                    continue;
                }
                copy.put(entry.getKey(), copyDirect(entry.getKey().equals(named)
                        ? reader.explicitDestination(entry.getValue()) : entry.getValue()));
            }
            if (drawn != null && drawn.look() != null) {
                copy.put("AP", new PdfDictionary().put("N", drawn.look()));
            }
            return copy;
        }
        if (obj instanceof PdfArray array) {
            PdfArray copy = new PdfArray();
            for (PdfObject item : array.items()) {
                copy.add(copyDirect(item));
            }
            return copy;
        }
        return obj; // numbers, strings, names, booleans and null are immutable
    }

    void drain() {
        while (!queue.isEmpty()) {
            int[] next = queue.poll();
            PdfObject field = fields != null ? fields.copyWidget(next[0]) : null;
            PdfObject copy = field != null ? field : copyDirect(reader.get(next[0]));
            putKey(copy, "StructParents", next[0], formKeys);
            putKey(copy, "StructParent", next[0], objectKeys);
            writer.set(new PdfReference(next[1], 0), copy);
        }
    }

    private void putKey(PdfObject copy, String name, int number, Map<Integer, Integer> keys) {
        PdfDictionary d = copy instanceof PdfStream stream ? stream.getDictionary() : copy instanceof PdfDictionary dict ? dict : null;
        if (d != null && keys.containsKey(number)) {
            d.put(name, keys.get(number));
            keyed.add(number);
        }
    }
}
