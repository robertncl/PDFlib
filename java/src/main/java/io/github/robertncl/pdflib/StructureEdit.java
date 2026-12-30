package io.github.robertncl.pdflib;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Adds the elements an {@link Editor} makes to the structure tree a document has. */
final class StructureEdit {

    static final int MAX_NODES = 1_000_000; // of an existing tree
    private static final int MAX_KEY = 2_000_000_000; // in its parent tree

    /** The document as the edit leaves it, and where the changed objects go. */
    interface Output extends Forms.Objects, PageArranger.Output {
        @Override
        PdfReference add(PdfObject obj);
    }

    private final Structure.Tags tags;
    private final Map<String, String> fileRoles;
    /** The key in the parent tree of each page's drawing over or under it. */
    final Map<Page, Integer> parentKeys = new IdentityHashMap<>();
    /** The forms of that drawing. */
    final Map<Page, PdfReference> streams = new IdentityHashMap<>();
    final Structure.AnnotationKeys keys;

    /** {@code firstKey} is the first key that the parent tree does not use: see {@link #nextKey}. */
    StructureEdit(Structure.Tags tags, Map<String, String> fileRoles, int firstKey) {
        this.tags = tags;
        this.fileRoles = fileRoles;
        this.keys = new Structure.AnnotationKeys(firstKey);
    }

    /** Takes a key in the parent tree for the marked content drawn on {@code page}. */
    void takeKey(Page page) {
        parentKeys.put(page, keys.next++);
    }

    /** The first key the parent tree of a document does not use (14.7.4.4). */
    static int nextKey(PdfReader reader) {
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

    /** Whether nothing is to be written. */
    boolean isEmpty() {
        return tags.root.kids.isEmpty() && newRoles().size() == 0;
    }

    private PdfDictionary newRoles() {
        PdfDictionary roles = new PdfDictionary();
        tags.roles.forEach((name, role) -> {
            if (!fileRoles.containsKey(name)) {
                roles.put(name, new PdfName(role));
            }
        });
        return roles;
    }

    /**
     * Writes the new elements. Returns those at the top, as {@link TreeEdit#place} takes them, and adds to
     * {@code nums} what they add to the parent tree. {@code pageRefs} and {@code indexes} are the edited pages'
     * references and indexes.
     */
    List<TreeEdit.Placed> write(TreeEdit tree, Output out, Map<Page, PdfReference> pageRefs, Map<Page, Integer> indexes,
            PdfArray nums) {
        Structure.Element root = tags.root;
        List<Structure.Element> elements = Structure.preorder(root);
        elements.remove(0);
        Map<Structure.Element, PdfReference> refs = new IdentityHashMap<>();
        for (Structure.Element element : elements) {
            refs.put(element, out.reserve());
        }
        refs.put(root, tree.parentRef());
        Structure.writeElements(elements, refs, out::set, pageRefs, parentKeys, keys, false, streams, nums, new PdfArray());
        List<TreeEdit.Placed> top = new ArrayList<>();
        for (Object kid : root.kids) {
            Structure.Element element = (Structure.Element) kid;
            top.add(new TreeEdit.Placed(firstPage(element, indexes), refs.get(element)));
        }
        tree.addEntries("RoleMap", newRoles());
        return top;
    }

    /** The index of the page that an element begins on, or null. */
    private static Integer firstPage(Structure.Element element, Map<Page, Integer> indexes) {
        for (Structure.Element e : Structure.preorder(element)) {
            for (Object inner : e.kids) {
                if (inner instanceof Structure.Content c) {
                    return indexes.get(c.page());
                }
                if (inner instanceof Structure.Place p) {
                    return indexes.get(p.page);
                }
            }
        }
        return null;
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
