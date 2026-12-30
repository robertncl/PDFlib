package io.github.robertncl.pdflib;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * The structure tree a document has, while elements are added to it: in the document's one {@code Document}
 * element, if that is how it is made, or else at the top of the tree.
 */
final class TreeEdit {

    /** An element to add, and the index of the page that it begins on (null if it is on none). */
    record Placed(Integer page, PdfReference element) {
    }

    private final StructureEdit.Output out;
    private final PdfObject entry; // the tree in the catalog
    private final PdfDictionary tree;
    private final PdfReference treeRef;
    private final PdfDictionary parent; // what the elements are added to
    private final PdfReference parentRef;
    private final List<PdfObject> kids; // what it has
    private int budget = StructureEdit.MAX_NODES;

    /** {@code roles} are the document's own structure types, with the standard types they stand for. */
    TreeEdit(PdfReader reader, Map<String, String> roles, StructureEdit.Output out) {
        this.out = out;
        PdfReference catalogRef = (PdfReference) reader.getTrailer().get("Root");
        entry = ((PdfDictionary) out.current(catalogRef)).get("StructTreeRoot");
        tree = new PdfDictionary(((PdfDictionary) out.current(entry)).entries());
        if (entry instanceof PdfReference ref) {
            treeRef = ref;
        } else { // a root that is no object of its own becomes one
            treeRef = out.reserve();
            out.put(catalogRef, new PdfDictionary(((PdfDictionary) out.current(catalogRef)).entries())
                    .put("StructTreeRoot", treeRef));
        }
        List<PdfObject> highest = items(tree.get("K"));
        if (highest.size() == 1 && highest.get(0) instanceof PdfReference topRef
                && out.current(topRef) instanceof PdfDictionary top && out.current(top.get("S")) instanceof PdfName name
                && (name.getValue().equals("Document") || "Document".equals(roles.get(name.getValue())))) {
            parent = new PdfDictionary(top.entries());
            parentRef = topRef;
            kids = items(parent.get("K"));
        } else {
            parent = tree;
            parentRef = treeRef;
            kids = highest;
        }
    }

    PdfDictionary tree() {
        return tree;
    }

    PdfDictionary parent() {
        return parent;
    }

    PdfReference parentRef() {
        return parentRef;
    }

    private List<PdfObject> items(PdfObject k) {
        PdfObject value = out.current(k);
        if (value instanceof PdfArray array) {
            return new ArrayList<>(array.items());
        }
        return new ArrayList<>(k == null || value == PdfNull.INSTANCE ? List.of() : List.of(k));
    }

    /** The index of the first page that {@code item}, a kid in the tree, has content on, or null. */
    private Integer firstPage(PdfObject item, Map<Integer, Integer> pages) {
        Deque<PdfObject> stack = new ArrayDeque<>(List.of(item));
        Set<Integer> seen = new HashSet<>();
        while (!stack.isEmpty() && budget > 0) {
            budget--;
            PdfObject next = stack.pop();
            if (next instanceof PdfReference ref && !seen.add(ref.getNumber())) {
                continue;
            }
            if (out.current(next) instanceof PdfDictionary d) {
                if (d.get("Pg") instanceof PdfReference pg && pages.containsKey(pg.getNumber())) {
                    return pages.get(pg.getNumber());
                }
                PdfObject below = out.current(d.get("K"));
                if (below instanceof PdfArray array) {
                    budget -= array.size();
                    for (int i = array.size() - 1; i >= 0; i--) {
                        stack.push(array.get(i));
                    }
                } else if (below instanceof PdfDictionary) {
                    stack.push(d.get("K"));
                }
            }
        }
        return null;
    }

    /**
     * Adds elements, each after what was there of its page. {@code numbers} are the indexes of all pages by
     * object number.
     */
    void place(List<Placed> elements, Map<Integer, Integer> numbers) {
        if (elements.isEmpty()) {
            return;
        }
        // The last kid that begins on each page or before it: new elements go after it, in their order.
        TreeMap<Integer, Integer> last = new TreeMap<>();
        int first = kids.size(); // the first kid of the first page
        for (int i = 0; i < kids.size(); i++) {
            Integer page = firstPage(kids.get(i), numbers);
            if (page != null) {
                if (last.isEmpty() || page < last.firstKey()) {
                    first = i;
                }
                last.merge(page, i, Math::max);
            }
        }
        int highest = -1;
        for (Map.Entry<Integer, Integer> e : last.entrySet()) {
            highest = Math.max(highest, e.getValue());
            e.setValue(highest);
        }
        Map<Integer, List<PdfObject>> placed = new HashMap<>();
        for (Placed element : elements) {
            int at = kids.size();
            if (element.page() != null && !last.isEmpty()) {
                Map.Entry<Integer, Integer> before = last.floorEntry(element.page());
                at = before != null ? before.getValue() + 1 : first;
            }
            placed.computeIfAbsent(at, i -> new ArrayList<>()).add(element.element());
        }
        PdfArray all = new PdfArray();
        for (int i = 0; i <= kids.size(); i++) {
            placed.getOrDefault(i, List.of()).forEach(all::add);
            if (i < kids.size()) {
                all.add(kids.get(i));
            }
        }
        parent.put("K", all);
    }

    /** Adds to a dictionary of the tree, such as the role map. */
    void addEntries(String key, PdfDictionary entries) {
        if (entries.size() > 0) {
            PdfDictionary all = out.current(tree.get(key)) instanceof PdfDictionary old
                    ? new PdfDictionary(old.entries()) : new PdfDictionary();
            entries.entries().forEach(all::put);
            tree.put(key, all);
        }
    }

    /**
     * Adds to the parent tree: keys that are above those it has, each with its value. {@code nextKey} is the
     * first that is free then.
     */
    void addParents(PdfArray nums, int nextKey) {
        if (nums.size() == 0) {
            return;
        }
        PdfObject oldRef = tree.get("ParentTree");
        PdfDictionary old = out.current(oldRef) instanceof PdfDictionary d ? d : null;
        PdfDictionary parents = old != null ? new PdfDictionary(old.entries()) : new PdfDictionary();
        PdfArray list = new PdfArray();
        if (out.current(parents.get("Kids")) instanceof PdfArray) {
            items(parents.get("Kids")).forEach(list::add);
            PdfArray limits = new PdfArray();
            limits.add(nums.get(0));
            limits.add(nums.get(nums.size() - 2));
            list.add(out.add(new PdfDictionary().put("Limits", limits).put("Nums", nums)));
            parents.put("Kids", list);
        } else {
            items(parents.get("Nums")).forEach(list::add);
            nums.forEach(list::add);
            parents.put("Nums", list);
        }
        if (oldRef instanceof PdfReference ref && old != null) {
            out.put(ref, parents);
        } else {
            tree.put("ParentTree", parents);
        }
        tree.put("ParentTreeNextKey", nextKey);
    }

    void write() {
        if (parent != tree) {
            out.put(parentRef, parent);
        }
        out.put(treeRef, tree);
    }
}
