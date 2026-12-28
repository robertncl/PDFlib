package io.github.robertncl.pdflib;

import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Copies pages, with everything they use, from a {@link PdfReader} into a {@link PdfWriter}.
 * Internal: the public API is {@link Assembler}.
 *
 * <p>The copy follows references from the page (content streams, resources, annotations) and
 * gives every object it reaches a new number in the output, copying each object once. It does
 * not follow the page's Parent, nor references to pages, page tree nodes or the catalog that
 * are not being copied (such as link targets), which become null; otherwise one page would pull
 * in the whole source document. Stream lengths are not copied: the writer sets them.
 *
 * <p>Copying is iterative (a work queue, not recursion), so long chains of references cannot
 * exhaust the stack.
 */
final class PageCopier {

    /** Page attributes a page can inherit from its ancestors in the page tree (7.7.3.4). */
    static final List<String> INHERITABLE = List.of("Resources", "MediaBox", "CropBox", "Rotate");

    private static final int MAX_INHERIT_DEPTH = 64;

    private static final Set<PdfName> SKIPPED_TYPES =
            Set.of(new PdfName("Page"), new PdfName("Pages"), new PdfName("Catalog"));

    private final PdfReader reader;
    private final PdfWriter writer;
    private final Map<Integer, PdfReference> map = new HashMap<>();
    private final ArrayDeque<int[]> queue = new ArrayDeque<>(); // {source number, new number}
    // Resources in a page tree node itself: written as one object for all the pages that inherit them.
    private final Map<PdfDictionary, PdfReference> shared = new IdentityHashMap<>();

    private FormCopier fields; // the form fields to copy, or null

    PageCopier(PdfReader reader, PdfWriter writer) {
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

    /** Reserves the copy of an object (its number may be null) that the caller writes. */
    PdfReference registerObject(Integer number) {
        PdfReference ref = writer.reserve();
        if (number != null) {
            map.putIfAbsent(number, ref);
        }
        return ref;
    }

    PdfReference copyOf(Integer number) {
        return number == null ? null : map.get(number);
    }

    /** Copies {@code page} into the object {@code target} (reserved in the writer), under {@code parent}. */
    void copyPage(PdfDictionary page, PdfReference target, PdfReference parent) {
        PdfDictionary merged = new PdfDictionary();
        for (Map.Entry<String, PdfObject> entry : page.entries().entrySet()) {
            if (!entry.getKey().equals("Parent")) {
                merged.put(entry.getKey(), entry.getValue());
            }
        }
        PdfDictionary resources = null;
        for (String key : INHERITABLE) {
            if (!merged.containsKey(key)) {
                PdfObject inherited = inherited(page, key);
                if (key.equals("Resources") && inherited instanceof PdfDictionary direct) {
                    resources = direct;
                } else if (inherited != null) {
                    merged.put(key, inherited);
                }
            }
        }
        if (!merged.containsKey("MediaBox")) {
            merged.put("MediaBox", PdfArray.of(0, 0, 612, 792)); // required; US Letter if missing
        }
        merged.put("Type", new PdfName("Page"));
        PdfDictionary copy = (PdfDictionary) copyDirect(merged);
        if (resources != null) {
            PdfReference ref = shared.get(resources);
            if (ref == null) {
                ref = writer.reserve();
                shared.put(resources, ref);
                writer.set(ref, copyDirect(resources));
            }
            copy.put("Resources", ref);
        }
        copy.put("Parent", parent);
        writer.set(target, copy);
        drain();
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
            return PdfNull.INSTANCE; // a page that is not being copied, the source page tree or catalog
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
                if (!entry.getKey().equals("Length")) {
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
            for (Map.Entry<String, PdfObject> entry : dict.entries().entrySet()) {
                if (widget && entry.getKey().equals("Parent")) {
                    continue;
                }
                copy.put(entry.getKey(), copyDirect(entry.getKey().equals(named)
                        ? reader.explicitDestination(entry.getValue()) : entry.getValue()));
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
            writer.set(new PdfReference(next[1], 0), field != null ? field : copyDirect(reader.get(next[0])));
        }
    }
}
