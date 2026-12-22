package io.github.robertncl.pdflib;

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

/** Adds the elements an {@link Editor} makes to the structure tree a document has. */
final class StructureEdit {

    private static final int MAX_NODES = 1_000_000; // of an existing tree
    private static final int MAX_KEY = 2_000_000_000; // in its parent tree

    /** Where the changed objects go. */
    interface Output {
        PdfReference add(PdfObject obj);

        PdfReference reserve();

        void set(PdfReference ref, PdfObject obj);

        void replace(PdfReference ref, PdfObject obj);

        /** An object as this edit leaves it. */
        PdfObject current(PdfObject obj);
    }

    private final PdfReader reader;
    private final Structure.Tags tags;
    private final Map<String, String> fileRoles;
    /** The key in the parent tree of each page's drawing over or under it. */
    final Map<Page, Integer> parentKeys = new IdentityHashMap<>();
    /** The forms of that drawing. */
    final Map<Page, PdfReference> streams = new IdentityHashMap<>();
    final Structure.AnnotationKeys keys;
    private int budget = MAX_NODES;

    StructureEdit(PdfReader reader, Structure.Tags tags, Map<String, String> fileRoles) {
        this.reader = reader;
        this.tags = tags;
        this.fileRoles = fileRoles;
        this.keys = new Structure.AnnotationKeys(nextKey());
    }

    /** Takes a key in the parent tree for the marked content drawn on {@code page}. */
    void takeKey(Page page) {
        parentKeys.put(page, keys.next++);
    }

    /** The first key the parent tree does not use (14.7.4.4). */
    private int nextKey() {
        PdfDictionary root = (PdfDictionary) reader.resolve(reader.getCatalog().get("StructTreeRoot"));
        long highest = reader.resolve(root.get("ParentTreeNextKey")) instanceof PdfInteger given && given.getValue() > 0
                && given.getValue() <= MAX_KEY ? given.getValue() - 1 : -1;
        Deque<PdfObject> stack = new ArrayDeque<>();
        if (root.get("ParentTree") != null) {
            stack.push(root.get("ParentTree"));
        }
        Set<Integer> seen = new HashSet<>();
        long nodes = 0;
        while (!stack.isEmpty()) {
            PdfObject entry = stack.pop();
            if (entry instanceof PdfReference ref && !seen.add(ref.getNumber())) {
                continue;
            }
            if (!(reader.resolve(entry) instanceof PdfDictionary node)) {
                continue;
            }
            nodes++;
            if (reader.resolve(node.get("Kids")) instanceof PdfArray kids) {
                nodes += kids.size();
                kids.forEach(stack::push);
            }
            if (reader.resolve(node.get("Nums")) instanceof PdfArray nums) {
                nodes += nums.size();
                for (int i = 0; i < nums.size(); i += 2) {
                    if (reader.resolve(nums.get(i)) instanceof PdfInteger key) {
                        highest = Math.max(highest, key.getValue());
                    }
                }
            }
            if (nodes > MAX_NODES) {
                throw new PdfSyntaxException("the parent tree has more than " + MAX_NODES + " entries");
            }
        }
        if (highest >= MAX_KEY) {
            throw new PdfSyntaxException("the parent tree leaves no room for new keys");
        }
        return (int) highest + 1;
    }

    /** The index of the first page that {@code item}, a kid in the tree, has content on, or null. */
    private Integer firstPage(PdfObject item, Map<Integer, Integer> pages) {
        Deque<PdfObject> stack = new ArrayDeque<>(List.of(item));
        Set<Integer> seen = new HashSet<>();
        while (!stack.isEmpty() && budget > 0) {
            budget--;
            PdfObject entry = stack.pop();
            if (entry instanceof PdfReference ref && !seen.add(ref.getNumber())) {
                continue;
            }
            if (reader.resolve(entry) instanceof PdfDictionary d) {
                if (d.get("Pg") instanceof PdfReference pg && pages.containsKey(pg.getNumber())) {
                    return pages.get(pg.getNumber());
                }
                PdfObject kids = reader.resolve(d.get("K"));
                if (kids instanceof PdfArray array) {
                    budget -= array.size();
                    for (int i = array.size() - 1; i >= 0; i--) {
                        stack.push(array.get(i));
                    }
                } else if (kids instanceof PdfDictionary) {
                    stack.push(d.get("K"));
                }
            }
        }
        return null;
    }

    private static List<PdfObject> items(Output out, PdfObject k) {
        PdfObject value = out.current(k);
        if (value instanceof PdfArray array) {
            return new ArrayList<>(array.items());
        }
        return new ArrayList<>(k == null || value == PdfNull.INSTANCE ? List.of() : List.of(k));
    }

    /**
     * Writes the new elements into the document's one {@code Document} element, if that is how it is
     * made, or else at the top of the tree: each after what was there of its page. {@code pageRefs}
     * and {@code indexes} are the edited pages' references and indexes, and {@code numbers} all pages'
     * indexes by object number.
     */
    void write(Output out, Map<Page, PdfReference> pageRefs, Map<Page, Integer> indexes, Map<Integer, Integer> numbers) {
        Structure.Element root = tags.root;
        Map<String, String> newRoles = new LinkedHashMap<>(tags.roles);
        newRoles.keySet().removeAll(fileRoles.keySet());
        if (root.kids.isEmpty() && newRoles.isEmpty()) {
            return;
        }
        PdfReference catalogRef = (PdfReference) reader.getTrailer().get("Root");
        PdfObject entry = ((PdfDictionary) out.current(catalogRef)).get("StructTreeRoot");
        PdfDictionary tree = new PdfDictionary(((PdfDictionary) out.current(entry)).entries());
        PdfReference treeRef;
        if (entry instanceof PdfReference ref) {
            treeRef = ref;
        } else { // a root that is no object of its own becomes one
            treeRef = out.reserve();
            out.replace(catalogRef, new PdfDictionary(((PdfDictionary) out.current(catalogRef)).entries())
                    .put("StructTreeRoot", treeRef));
        }

        List<PdfObject> kids = items(out, tree.get("K"));
        PdfDictionary parent = tree;
        PdfReference parentRef = treeRef;
        if (kids.size() == 1 && kids.get(0) instanceof PdfReference topRef
                && out.current(topRef) instanceof PdfDictionary top && out.current(top.get("S")) instanceof PdfName name
                && (name.getValue().equals("Document") || "Document".equals(fileRoles.get(name.getValue())))) {
            parent = new PdfDictionary(top.entries());
            parentRef = topRef;
            kids = items(out, parent.get("K"));
        }

        List<Structure.Element> elements = Structure.preorder(root);
        elements.remove(0);
        Map<Structure.Element, PdfReference> refs = new IdentityHashMap<>();
        for (Structure.Element element : elements) {
            refs.put(element, out.reserve());
        }
        refs.put(root, parentRef);
        PdfArray nums = new PdfArray();
        Structure.writeElements(elements, refs, out::set, pageRefs, parentKeys, keys, false, streams, nums, new PdfArray());

        // The last kid that begins on each page or before it: new elements go after it, in their order.
        TreeMap<Integer, Integer> last = new TreeMap<>();
        int first = kids.size(); // the first kid of the first page
        if (!root.kids.isEmpty()) {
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
        }
        Map<Integer, List<PdfObject>> placed = new HashMap<>();
        for (Object kid : root.kids) {
            Structure.Element element = (Structure.Element) kid;
            Integer page = null;
            search:
            for (Structure.Element e : Structure.preorder(element)) {
                for (Object inner : e.kids) {
                    if (inner instanceof Structure.Content c) {
                        page = indexes.get(c.page());
                        break search;
                    }
                    if (inner instanceof Structure.Place p) {
                        page = indexes.get(p.page);
                        break search;
                    }
                }
            }
            int at = kids.size();
            if (page != null && !last.isEmpty()) {
                Map.Entry<Integer, Integer> before = last.floorEntry(page);
                at = before != null ? before.getValue() + 1 : first;
            }
            placed.computeIfAbsent(at, i -> new ArrayList<>()).add(refs.get(element));
        }
        if (!placed.isEmpty()) {
            PdfArray all = new PdfArray();
            for (int i = 0; i <= kids.size(); i++) {
                placed.getOrDefault(i, List.of()).forEach(all::add);
                if (i < kids.size()) {
                    all.add(kids.get(i));
                }
            }
            parent.put("K", all);
        }
        if (!newRoles.isEmpty()) {
            PdfDictionary roles = out.current(tree.get("RoleMap")) instanceof PdfDictionary map
                    ? new PdfDictionary(map.entries()) : new PdfDictionary();
            newRoles.forEach((name, role) -> roles.put(name, new PdfName(role)));
            tree.put("RoleMap", roles);
        }
        if (nums.size() > 0) {
            PdfObject oldRef = tree.get("ParentTree");
            PdfDictionary old = out.current(oldRef) instanceof PdfDictionary d ? d : null;
            PdfDictionary parents = old != null ? new PdfDictionary(old.entries()) : new PdfDictionary();
            PdfArray list = new PdfArray();
            if (out.current(parents.get("Kids")) instanceof PdfArray) {
                items(out, parents.get("Kids")).forEach(list::add);
                PdfArray limits = new PdfArray();
                limits.add(nums.get(0));
                limits.add(nums.get(nums.size() - 2));
                list.add(out.add(new PdfDictionary().put("Limits", limits).put("Nums", nums)));
                parents.put("Kids", list);
            } else {
                items(out, parents.get("Nums")).forEach(list::add);
                nums.forEach(list::add);
                parents.put("Nums", list);
            }
            if (oldRef instanceof PdfReference ref && old != null) {
                out.replace(ref, parents);
            } else {
                tree.put("ParentTree", parents);
            }
            tree.put("ParentTreeNextKey", keys.next);
        }
        if (parent != tree) {
            out.replace(parentRef, parent);
        }
        if (treeRef == entry) {
            out.replace(treeRef, tree);
        } else {
            out.set(treeRef, tree);
        }
    }

    /** The document's role map: its own structure types, with the standard types they stand for. */
    static Map<String, String> fileRoles(PdfReader reader) {
        Map<String, String> out = new LinkedHashMap<>();
        if (reader.resolve(reader.getCatalog().get("StructTreeRoot")) instanceof PdfDictionary root
                && reader.resolve(root.get("RoleMap")) instanceof PdfDictionary map) {
            for (String name : map.keySet()) {
                String found = StructureReader.resolveRole(reader, map, name);
                if (!Structure.STANDARD_TYPES.contains(name) && Structure.STANDARD_TYPES.contains(found)) {
                    out.put(name, found);
                }
            }
        }
        return out;
    }
}
