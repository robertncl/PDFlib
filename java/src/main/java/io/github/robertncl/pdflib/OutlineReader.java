package io.github.robertncl.pdflib;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Reads a document's outline (ISO 32000-1, 12.3.3) and the destinations it opens (12.3.2).
 *
 * <p>Untrusted files: each outline item and name tree node is read at most once, so a loop ends
 * the walk; the outline is read at most {@link #MAX_DEPTH} levels deep and at most
 * {@link #MAX_ITEMS} items in all.
 */
final class OutlineReader {

    static final int MAX_DEPTH = 64;
    static final int MAX_ITEMS = 100_000;
    private static final int MAX_NAME_TREE_DEPTH = 32;

    /** An item being built: the parts of an {@link OutlineItem} and its children so far. */
    private static final class Node {
        final String title;
        final Integer page;
        final Double top;
        final boolean open;
        final List<Node> children = new ArrayList<>();

        Node(String title, Integer page, Double top, boolean open) {
            this.title = title;
            this.page = page;
            this.top = top;
            this.open = open;
        }
    }

    private record Pending(PdfObject first, List<Node> siblings, int depth) {
    }

    private final PdfReader reader;
    private final Map<Integer, Integer> pageIndex = new HashMap<>();
    private final Set<Integer> seen = new HashSet<>();
    private int count;
    private Map<PdfString, PdfObject> names;

    OutlineReader(PdfReader reader) {
        this.reader = reader;
        List<PdfReference> refs = reader.getPageReferences();
        for (int i = 0; i < refs.size(); i++) {
            if (refs.get(i) != null) {
                pageIndex.putIfAbsent(refs.get(i).getNumber(), i);
            }
        }
    }

    List<OutlineItem> read() {
        if (!(reader.resolve(reader.getCatalog().get("Outlines")) instanceof PdfDictionary outlines)) {
            return List.of();
        }
        List<Node> top = new ArrayList<>();
        Deque<Pending> stack = new ArrayDeque<>();
        stack.push(new Pending(outlines.get("First"), top, 0));
        while (!stack.isEmpty()) {
            Pending next = stack.pop();
            PdfObject node = next.first();
            List<Pending> pending = new ArrayList<>();
            while (node != null && count < MAX_ITEMS) {
                if (node instanceof PdfReference ref) {
                    if (!seen.add(ref.getNumber())) {
                        break; // a loop
                    }
                }
                if (!(reader.resolve(node) instanceof PdfDictionary item)) {
                    break;
                }
                count++;
                Node entry = item(item);
                next.siblings().add(entry);
                if (next.depth() + 1 < MAX_DEPTH && item.get("First") != null) {
                    pending.add(new Pending(item.get("First"), entry.children, next.depth() + 1));
                }
                node = item.get("Next");
            }
            // Read children after their siblings; the order within each list is kept.
            for (int i = pending.size() - 1; i >= 0; i--) {
                stack.push(pending.get(i));
            }
        }
        return build(top);
    }

    /** Turns the nodes into items, without recursion: items may be up to MAX_DEPTH deep. */
    private static List<OutlineItem> build(List<Node> nodes) {
        List<OutlineItem> result = new ArrayList<>();
        for (Node node : nodes) {
            result.add(new OutlineItem(node.title, node.page, node.top, node.open, build(node.children)));
        }
        return result;
    }

    private Node item(PdfDictionary item) {
        PdfObject title = reader.resolve(item.get("Title"));
        PdfObject count = reader.resolve(item.get("Count"));
        Object[] dest = destination(item);
        return new Node(title instanceof PdfString s ? s.toText() : "", (Integer) dest[0], (Double) dest[1],
                count instanceof PdfInteger c && c.getValue() > 0);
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

    /** The page index and top of an item's destination, either of them null. */
    Object[] destination(PdfDictionary item) {
        PdfObject dest = reader.resolve(item.get("Dest"));
        if (!(dest instanceof PdfArray || dest instanceof PdfName || dest instanceof PdfString)) {
            if (reader.resolve(item.get("A")) instanceof PdfDictionary action
                    && new PdfName("GoTo").equals(reader.resolve(action.get("S")))) {
                dest = reader.resolve(action.get("D"));
            }
        }
        if (dest instanceof PdfName || dest instanceof PdfString) {
            dest = named(dest);
        }
        if (dest instanceof PdfDictionary d) { // a named destination may be a dictionary with D (12.3.2.3)
            dest = reader.resolve(d.get("D"));
        }
        if (!(dest instanceof PdfArray array) || array.size() < 2) {
            return new Object[] {null, null};
        }
        Integer page = array.get(0) instanceof PdfReference ref ? pageIndex.get(ref.getNumber()) : null;
        PdfObject kind = reader.resolve(array.get(1));
        Double top = null;
        if (new PdfName("XYZ").equals(kind) && array.size() > 3) {
            top = number(reader.resolve(array.get(3)));
        } else if ((new PdfName("FitH").equals(kind) || new PdfName("FitBH").equals(kind)) && array.size() > 2) {
            top = number(reader.resolve(array.get(2)));
        }
        return new Object[] {page, top};
    }

    /** The array that {@code name} stands for (12.3.2.3), or {@code dest} if it stands for none. */
    PdfObject explicit(PdfObject dest, PdfObject name) {
        PdfObject found = named(name);
        if (found instanceof PdfDictionary d) {
            found = reader.resolve(d.get("D"));
        }
        if (!(found instanceof PdfArray array) || array.items().size() < 2 || !(array.items().get(0) instanceof PdfReference)) {
            return dest;
        }
        PdfArray out = PdfArray.of(array.items().get(0));
        for (int i = 1; i < Math.min(6, array.items().size()); i++) { // at most FitR and its four numbers
            PdfObject item = reader.resolve(array.items().get(i));
            out.add(item instanceof PdfName n && n.getValue().length() <= 100 || item instanceof PdfInteger
                    || item instanceof PdfReal ? item : PdfNull.INSTANCE);
        }
        return out;
    }

    private PdfObject named(PdfObject name) {
        PdfDictionary catalog = reader.getCatalog();
        if (name instanceof PdfName n) {
            // PDF 1.1: the catalog's Dests dictionary.
            return reader.resolve(catalog.get("Dests")) instanceof PdfDictionary dests
                    ? reader.resolve(dests.get(n.getValue())) : null;
        }
        if (names == null) {
            names = new HashMap<>();
            if (reader.resolve(catalog.get("Names")) instanceof PdfDictionary nameDict) {
                readNameTree(nameDict.get("Dests"));
            }
        }
        return reader.resolve(names.get(name));
    }

    private record TreeNode(PdfObject node, int depth) {
    }

    /** Collects a name tree's entries (7.9.6) once, so each lookup is quick. */
    private void readNameTree(PdfObject root) {
        Deque<TreeNode> stack = new ArrayDeque<>();
        stack.push(new TreeNode(root, 0));
        Set<Integer> visited = new HashSet<>();
        Set<PdfArray> lists = Collections.newSetFromMap(new IdentityHashMap<>()); // those read: nodes can share one
        while (!stack.isEmpty()) {
            TreeNode next = stack.pop();
            if (next.node() instanceof PdfReference ref && !visited.add(ref.getNumber())) {
                continue;
            }
            if (!(reader.resolve(next.node()) instanceof PdfDictionary node)) {
                continue;
            }
            if (reader.resolve(node.get("Names")) instanceof PdfArray pairs && lists.add(pairs)) {
                for (int i = 0; i + 1 < pairs.size(); i += 2) {
                    if (reader.resolve(pairs.get(i)) instanceof PdfString key) {
                        names.putIfAbsent(key, pairs.get(i + 1));
                    }
                }
            }
            if (reader.resolve(node.get("Kids")) instanceof PdfArray kids && next.depth() < MAX_NAME_TREE_DEPTH
                    && lists.add(kids)) {
                for (int i = kids.size() - 1; i >= 0; i--) {
                    stack.push(new TreeNode(kids.get(i), next.depth() + 1));
                }
            }
        }
    }
}
