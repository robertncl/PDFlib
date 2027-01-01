package io.github.robertncl.pdflib;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BiPredicate;
import java.util.function.Consumer;
import java.util.function.Predicate;

/**
 * Pages that an {@link Editor} moves, deletes and adds. The page tree (ISO 32000-1:2008, 7.7.3)
 * becomes one node with every page, which then states itself what it inherited from the nodes
 * between. What belongs to a deleted page leaves the document with it: its annotations, their form
 * fields (12.7.3), the bookmarks (12.3.3) and named destinations (12.3.2.3) that open it, and its
 * content in the structure tree (14.7). Every other reference to the page becomes null. Each page
 * keeps its page label (12.4.2).
 */
final class PageArranger {

    private static final int MAX_NODES = 1_000_000; // read of the form, of a name or number tree, and of the structure tree
    private static final int MAX_INHERIT_DEPTH = 64;
    private static final PdfName WIDGET = new PdfName("Widget");

    /** The document as the edit leaves it. */
    interface Output {
        PdfObject current(PdfObject obj);

        void put(PdfReference ref, PdfObject obj);

        PdfReference add(PdfObject obj);
    }

    /** A page: its index in the file (null for a new one) and its reference (null if it is no object of its own). */
    record Slot(Integer source, PdfReference ref) {
    }

    /** A bookmark, a form field or a structure element, with what is in it. */
    private static final class Node {
        PdfDictionary dictionary;
        final PdfReference ref;
        final Node parent;
        List<Object> kids = new ArrayList<>(); // nodes, and objects that are none
        Integer page; // an element's: the object number of the page its content is on; a bookmark's: the page's index
        Double top;
        boolean lost; // something in it is gone
        boolean changed; // it is to be written again
        boolean gone;
        long visible; // a bookmark's: how many below it show when it is open

        Node(PdfDictionary dictionary, PdfReference ref, Node parent, Integer page) {
            this.dictionary = dictionary;
            this.ref = ref;
            this.parent = parent;
            this.page = page;
        }

        PdfObject written() {
            return ref != null ? ref : dictionary;
        }
    }

    private record PageLabel(PageLabelStyle style, String prefix, long number) {
    }

    record Pair(PdfObject key, PdfObject value) {
    }

    private record Bookmarks(Node node, int depth) {
    }

    private final PdfReader reader;
    private final List<Slot> order;
    private final Output out;
    private final Consumer<PdfObject> copied;
    private final PdfReference catalogRef;
    private final PdfDictionary catalog;
    private final List<PdfReference> refs;
    private final Set<Integer> deleted = new HashSet<>();
    private final Set<Integer> gone = new HashSet<>(); // the deleted pages, by object number
    private final Map<Integer, PdfReference> dropped = new LinkedHashMap<>(); // their annotations
    private final Set<Integer> listed = new HashSet<>(); // the annotations of the pages that stay
    private final Set<Long> keys = new HashSet<>(); // of the deleted pages and annotations, in the parent tree
    private final OutlineReader destinations;

    PageArranger(PdfReader reader, List<Slot> order, Output out, Consumer<PdfObject> copied) {
        this.reader = reader;
        this.order = order;
        this.out = out;
        this.copied = copied;
        catalogRef = (PdfReference) reader.getTrailer().get("Root");
        catalog = copy(out.current(catalogRef));
        refs = reader.getPageReferences();
        Set<Integer> kept = new HashSet<>();
        order.forEach(slot -> kept.add(slot.source()));
        for (int i = 0; i < refs.size(); i++) {
            if (!kept.contains(i)) {
                deleted.add(i);
                if (refs.get(i) != null) {
                    gone.add(refs.get(i).getNumber());
                }
            }
        }
        destinations = new OutlineReader(reader);
    }

    private static PdfDictionary copy(PdfObject d) {
        return new PdfDictionary(((PdfDictionary) d).entries());
    }

    void write() {
        writeLabels();
        writeTree();
        if (!deleted.isEmpty()) {
            dropAnnotations();
            for (int i = 0; i < refs.size(); i++) {
                if (deleted.contains(i) && refs.get(i) != null) {
                    out.put(refs.get(i), PdfNull.INSTANCE);
                }
            }
            pruneFields();
            pruneOutline();
            pruneDestinations();
            pruneStructure();
        }
        int last = -1;
        for (Slot slot : order) {
            if (slot.source() != null) {
                if (slot.source() < last) {
                    orderStructure();
                    break;
                }
                last = slot.source();
            }
        }
        Map<String, PdfObject> old = ((PdfDictionary) out.current(catalogRef)).entries();
        if (old.size() != catalog.size()
                || old.entrySet().stream().anyMatch(entry -> catalog.get(entry.getKey()) != entry.getValue())) {
            out.put(catalogRef, catalog);
        }
    }

    /** Replaces the dictionary that {@code holder} has as {@code key}, which is {@code entry}. */
    private void save(PdfObject entry, PdfDictionary holder, String key, PdfDictionary value) {
        if (entry instanceof PdfReference ref) {
            out.put(ref, value);
        } else {
            holder.put(key, value);
        }
    }

    // -- the page tree --------------------------------------------------------

    private void writeTree() {
        PdfObject entry = catalog.get("Pages");
        PdfDictionary root;
        PdfReference rootRef;
        if (entry instanceof PdfReference ref && out.current(entry) instanceof PdfDictionary old
                && refs.stream().noneMatch(page -> page != null && page.getNumber() == ref.getNumber())) {
            root = copy(old);
            rootRef = ref;
        } else { // damaged: the tree is no object of its own, or it is a page itself
            root = new PdfDictionary();
            rootRef = out.add(PdfNull.INSTANCE);
            catalog.put("Pages", rootRef);
        }
        Map<PdfObject, PdfReference> shared = new IdentityHashMap<>(); // resources in the tree itself
        PdfArray kids = new PdfArray();
        for (Slot slot : order) {
            PdfReference ref = slot.ref();
            PdfDictionary d = (PdfDictionary) (ref != null ? out.current(ref) : reader.pageList().get(slot.source()));
            if (ref != null && d.get("Parent") instanceof PdfReference parent
                    && parent.getNumber() == rootRef.getNumber()) {
                kids.add(ref); // it still inherits what it did
                continue;
            }
            if (ref == null) {
                copied.accept(d);
            }
            d = copy(d);
            if (ref == null) {
                d.remove("StructParents"); // it may be that of an equal page, and no element can name this one
            }
            if (slot.source() == null) { // a new page takes nothing from the tree
                if (root.containsKey("CropBox") && !d.containsKey("CropBox")) {
                    d.put("CropBox", d.get("MediaBox"));
                }
                if (root.containsKey("Rotate") && !d.containsKey("Rotate")) {
                    d.put("Rotate", 0);
                }
            } else {
                for (String key : PageCopier.INHERITABLE) {
                    PdfObject value = d.containsKey(key) ? null : inherited(d, key);
                    if (value == null) {
                        continue;
                    }
                    PdfReference own = shared.get(value);
                    if (own == null) {
                        copied.accept(value);
                        if (value instanceof PdfDictionary) {
                            own = out.add(value);
                            shared.put(value, own);
                        }
                    }
                    d.put(key, own != null ? own : value);
                }
            }
            d.put("Parent", rootRef);
            if (ref == null) {
                ref = out.add(d);
            } else {
                out.put(ref, d);
            }
            kids.add(ref);
        }
        root.put("Type", new PdfName("Pages"));
        root.put("Kids", kids);
        root.put("Count", kids.size());
        root.remove("Parent");
        out.put(rootRef, root);
    }

    /** What {@code page} has as {@code key} from the nodes above it, as it stands there. */
    private PdfObject inherited(PdfDictionary page, String key) {
        Set<Integer> seen = new HashSet<>();
        PdfObject node = page;
        for (int i = 0; i < MAX_INHERIT_DEPTH; i++) {
            if (!(node instanceof PdfDictionary d && d.get("Parent") instanceof PdfReference parent)
                    || !seen.add(parent.getNumber())) {
                return null;
            }
            node = reader.resolve(parent);
            if (node instanceof PdfDictionary above && above.containsKey(key)) {
                return above.get(key);
            }
        }
        return null;
    }

    // -- page labels ----------------------------------------------------------

    private void writeLabels() {
        PdfObject entry = catalog.get("PageLabels");
        if (!(reader.resolve(entry) instanceof PdfDictionary)) {
            return; // the pages are numbered from 1 wherever they are
        }
        int count = refs.size();
        List<Navigation.LabelRange> ranges = Navigation.labelRanges(reader, count);
        List<PageLabel> old = new ArrayList<>();
        for (int i = 0; i < ranges.size(); i++) {
            Navigation.LabelRange range = ranges.get(i);
            int end = i + 1 < ranges.size() ? ranges.get(i + 1).first() : count;
            for (int page = range.first(); page < end; page++) {
                old.add(new PageLabel(range.style(), range.prefix(), range.start() + page - range.first()));
            }
        }
        List<Navigation.Label> labels = new ArrayList<>();
        PageLabel last = null;
        for (int i = 0; i < order.size(); i++) {
            Integer source = order.get(i).source();
            PageLabel label = source != null ? old.get(source) : new PageLabel(null, "", 1);
            if (last == null || label.style != last.style || !label.prefix.equals(last.prefix)
                    || label.style != null && label.number != last.number + 1) {
                labels.add(new Navigation.Label(i, label.style, label.prefix,
                        label.style != null ? (int) Math.min(label.number, Integer.MAX_VALUE) : 1));
            }
            last = label;
        }
        save(entry, catalog, "PageLabels", Navigation.pageLabelsTree(labels));
    }

    // -- what belongs to deleted pages ----------------------------------------

    private void dropAnnotations() {
        Set<PdfObject> read = Collections.newSetFromMap(new IdentityHashMap<>()); // the lists: pages can share one
        for (Slot slot : order) {
            PdfObject page = slot.ref() != null ? out.current(slot.ref()) : reader.pageList().get(slot.source());
            if (out.current(((PdfDictionary) page).get("Annots")) instanceof PdfArray annots && read.add(annots)) {
                for (PdfObject item : annots) {
                    if (item instanceof PdfReference ref) {
                        listed.add(ref.getNumber());
                    }
                }
            }
        }
        for (int i = 0; i < refs.size(); i++) {
            if (!deleted.contains(i)) {
                continue;
            }
            PdfDictionary page = reader.pageList().get(i);
            if (refs.get(i) != null) {
                key(page, "StructParents");
            }
            if (out.current(page.get("Annots")) instanceof PdfArray annots && read.add(annots)) {
                for (PdfObject item : annots) {
                    if (item instanceof PdfReference ref && listed.contains(ref.getNumber())) {
                        continue;
                    }
                    key(out.current(item), "StructParent");
                    if (item instanceof PdfReference ref) {
                        dropped.put(ref.getNumber(), ref);
                    }
                }
            }
        }
        dropped.values().forEach(ref -> out.put(ref, PdfNull.INSTANCE));
    }

    private void key(PdfObject holder, String name) {
        if (holder instanceof PdfDictionary d && out.current(d.get(name)) instanceof PdfInteger key) {
            keys.add(key.getValue());
        }
    }

    private boolean isGone(PdfObject obj) {
        return obj instanceof PdfReference ref && gone.contains(ref.getNumber());
    }

    private boolean isDropped(PdfReference ref) {
        return ref != null && dropped.containsKey(ref.getNumber());
    }

    private static Runnable counter(String what) {
        int[] nodes = {0};
        return () -> {
            if (++nodes[0] > MAX_NODES) {
                throw new PdfSyntaxException(
                        "the " + what + " has more than " + MAX_NODES + " nodes: too many to delete pages");
            }
        };
    }

    private static boolean stays(Object kid) {
        return !(kid instanceof Node node && node.gone);
    }

    private static PdfArray written(List<Object> kids) {
        PdfArray array = new PdfArray();
        kids.forEach(kid -> array.add(kid instanceof Node node ? node.written() : kid));
        return array;
    }

    /**
     * Takes the fields of the deleted pages out of the form. A field that is on other pages too
     * stays there.
     */
    private void pruneFields() {
        PdfObject entry = catalog.get("AcroForm");
        if (!(out.current(entry) instanceof PdfDictionary acro)) {
            return;
        }
        Runnable count = counter("form");
        Node top = new Node(new PdfDictionary().put("Kids", acro.get("Fields")), null, null, null);
        List<Node> nodes = new ArrayList<>(List.of(top));
        Deque<Node> stack = new ArrayDeque<>(nodes);
        Set<Integer> seen = new HashSet<>();
        while (!stack.isEmpty()) {
            Node node = stack.pop();
            if (!(out.current(node.dictionary.get("Kids")) instanceof PdfArray kids)) {
                continue;
            }
            for (PdfObject item : kids) {
                count.run();
                PdfReference ref = item instanceof PdfReference r ? r : null;
                // Looked at below even if its annotation is gone: it may hold other fields.
                PdfObject obj = isDropped(ref) ? reader.resolve(item) : out.current(item);
                if (!(obj instanceof PdfDictionary d) || ref != null && !seen.add(ref.getNumber())) {
                    node.kids.add(item);
                    continue;
                }
                Node kid = new Node(d, ref, node, null);
                node.kids.add(kid);
                nodes.add(kid);
                stack.push(kid);
            }
        }
        for (int i = nodes.size() - 1; i >= 0; i--) { // kids before the fields they are in
            Node node = nodes.get(i);
            int had = node.kids.size();
            node.kids.removeIf(kid -> !stays(kid));
            node.lost = node.kids.size() < had;
            if (node == top) {
                break;
            }
            PdfDictionary d = node.dictionary;
            if (had > 0) {
                node.gone = node.kids.isEmpty();
            } else {
                node.gone = isDropped(node.ref) || WIDGET.equals(out.current(d.get("Subtype"))) && isGone(d.get("P"))
                        && !(node.ref != null && listed.contains(node.ref.getNumber()));
            }
            if (node.gone) {
                if (node.ref != null) {
                    out.put(node.ref, PdfNull.INSTANCE);
                }
            } else if (node.lost || node.changed || isDropped(node.ref)) {
                node.dictionary = copy(d).put("Kids", written(node.kids));
                if (node.ref != null) {
                    out.put(node.ref, node.dictionary);
                } else {
                    node.parent.changed = true;
                }
            }
        }
        if (!top.lost && !top.changed) {
            return;
        }
        PdfDictionary form = copy(acro);
        form.put("Fields", written(top.kids));
        if (out.current(form.get("CO")) instanceof PdfArray calculated) {
            copied.accept(calculated);
            PdfArray left = new PdfArray();
            for (PdfObject item : calculated) {
                if (!(out.current(item) instanceof PdfNull)) {
                    left.add(item);
                }
            }
            form.put("CO", left);
        }
        save(entry, catalog, "AcroForm", form);
    }

    /** Whether a destination or an action opens a deleted page. */
    private boolean opensDeleted(PdfObject obj) {
        PdfObject value = reader.resolve(obj);
        PdfDictionary d = new PdfDictionary().put("Dest", value);
        if (value instanceof PdfDictionary action) {
            d.put("A", action);
            if (action.containsKey("D") && !action.containsKey("S")) { // a named destination (12.3.2.3)
                d.put("Dest", action.get("D"));
            }
        }
        return destinations.destination(d)[0] instanceof Integer page && deleted.contains(page);
    }

    private boolean isOpen(PdfDictionary bookmark) {
        return out.current(bookmark.get("Count")) instanceof PdfInteger count && count.getValue() > 0;
    }

    /**
     * Takes the bookmarks that open deleted pages out of the outline. One with other bookmarks below
     * it stays, and opens the first one's page.
     */
    private void pruneOutline() {
        PdfObject entry = catalog.get("Outlines");
        if (!(out.current(entry) instanceof PdfDictionary outlines)) {
            return;
        }
        Node top = new Node(outlines, entry instanceof PdfReference ref ? ref : null, null, null);
        List<Node> nodes = new ArrayList<>(List.of(top));
        Deque<Bookmarks> stack = new ArrayDeque<>(List.of(new Bookmarks(top, 0)));
        Set<Integer> seen = new HashSet<>();
        while (!stack.isEmpty()) {
            Bookmarks next = stack.pop();
            PdfObject item = next.node.dictionary.get("First");
            while (item instanceof PdfReference ref && !seen.contains(ref.getNumber())) {
                seen.add(ref.getNumber());
                if (!(out.current(item) instanceof PdfDictionary d)) {
                    break;
                }
                if (nodes.size() > OutlineReader.MAX_ITEMS || next.depth == OutlineReader.MAX_DEPTH) {
                    return; // too much to read: it stays as it is, but opens deleted pages no more
                }
                Node kid = new Node(d, ref, next.node, null);
                next.node.kids.add(kid);
                nodes.add(kid);
                stack.push(new Bookmarks(kid, next.depth + 1));
                item = d.get("Next");
            }
            if (item != null && !(item instanceof PdfReference)) {
                return; // not as an outline is made
            }
        }
        for (int n = nodes.size() - 1; n >= 0; n--) { // those below before those above them
            Node node = nodes.get(n);
            int had = node.kids.size();
            List<Node> kids = node.kids.stream().map(Node.class::cast).filter(kid -> !kid.gone).toList();
            node.lost = kids.size() < had;
            PdfDictionary d = node.dictionary;
            boolean open = true;
            if (node != top) {
                open = isOpen(d);
                Object[] destination = destinations.destination(d);
                node.page = (Integer) destination[0];
                node.top = (Double) destination[1];
                boolean opensDeleted = node.page != null && deleted.contains(node.page);
                if (kids.isEmpty() && (opensDeleted || node.lost && !d.containsKey("Dest") && !d.containsKey("A"))) {
                    node.gone = true;
                    out.put(node.ref, PdfNull.INSTANCE);
                    continue;
                }
                if (opensDeleted) {
                    d = copy(d);
                    d.remove("A");
                    d.remove("Dest");
                    node.page = kids.get(0).page;
                    node.top = kids.get(0).top;
                    PdfReference ref = node.page != null ? refs.get(node.page) : null;
                    if (ref != null) {
                        d.put("Dest", Document.destination(ref, node.top));
                    }
                    node.changed = true;
                }
            }
            for (Node kid : kids) {
                node.visible += 1 + (isOpen(kid.dictionary) ? kid.visible : 0);
            }
            if (node.lost || kids.stream().anyMatch(kid -> kid.lost)) {
                node.lost = true; // so those above count again too
                d = copy(d);
                d.remove("First");
                d.remove("Last");
                d.remove("Count");
                if (!kids.isEmpty()) {
                    d.put("First", kids.get(0).ref);
                    d.put("Last", kids.get(kids.size() - 1).ref);
                    d.put("Count", open ? node.visible : -node.visible);
                }
                node.changed = true;
            }
            for (int i = 0; kids.size() < had && i < kids.size(); i++) {
                Node kid = kids.get(i);
                PdfReference before = i > 0 ? kids.get(i - 1).ref : null;
                PdfReference after = i + 1 < kids.size() ? kids.get(i + 1).ref : null;
                if (!same(kid.dictionary.get("Prev"), before) || !same(kid.dictionary.get("Next"), after)) {
                    kid.dictionary = copy(kid.dictionary);
                    kid.dictionary.remove("Prev");
                    if (before != null) {
                        kid.dictionary.put("Prev", before);
                    }
                    kid.dictionary.remove("Next");
                    if (after != null) {
                        kid.dictionary.put("Next", after);
                    }
                    out.put(kid.ref, kid.dictionary);
                }
            }
            node.kids = new ArrayList<>(kids);
            node.dictionary = d;
            if (node.changed && node != top) {
                out.put(node.ref, d);
            }
        }
        if (!top.kids.isEmpty()) {
            if (top.changed) {
                save(entry, catalog, "Outlines", top.dictionary);
            }
        } else if (top.lost) {
            catalog.remove("Outlines");
            if (new PdfName("UseOutlines").equals(out.current(catalog.get("PageMode")))) {
                catalog.remove("PageMode");
            }
        }
    }

    private static boolean same(PdfObject obj, PdfReference ref) {
        return obj instanceof PdfReference r ? ref != null && r.getNumber() == ref.getNumber() : ref == null;
    }

    /** The entries of a name tree ({@code key} is "Names") or a number tree ("Nums"), all of them (7.9.6). */
    private List<Pair> pairs(PdfObject root, String key) {
        return pairs(out, root, key, counter(key.equals("Names") ? "name tree" : "number tree"));
    }

    /** As {@link #pairs(PdfObject, String)}. {@code count} is called for each entry. */
    static List<Pair> pairs(Output out, PdfObject root, String key, Runnable count) {
        List<Pair> pairs = new ArrayList<>();
        Deque<PdfObject> stack = new ArrayDeque<>(List.of(root));
        Set<Integer> seen = new HashSet<>();
        while (!stack.isEmpty()) {
            PdfObject entry = stack.pop();
            if (entry instanceof PdfReference ref && !seen.add(ref.getNumber())
                    || !(out.current(entry) instanceof PdfDictionary node)) {
                continue;
            }
            if (out.current(node.get(key)) instanceof PdfArray items) {
                for (int i = 0; i + 1 < items.size(); i += 2) {
                    count.run();
                    pairs.add(new Pair(items.get(i), items.get(i + 1)));
                }
            }
            if (out.current(node.get("Kids")) instanceof PdfArray kids) {
                for (int i = kids.size() - 1; i >= 0; i--) {
                    count.run();
                    stack.push(kids.get(i));
                }
            }
        }
        return pairs;
    }

    /**
     * Takes entries out of the name or number tree that {@code holder} has as {@code name}, which
     * becomes one node. Returns whether {@code holder} itself was changed.
     */
    private boolean filter(PdfDictionary holder, String name, String key, BiPredicate<PdfObject, PdfObject> drop) {
        PdfObject entry = holder.get(name);
        if (!(out.current(entry) instanceof PdfDictionary)) {
            return false;
        }
        List<Pair> pairs = pairs(entry, key);
        PdfArray kept = new PdfArray();
        for (Pair pair : pairs) {
            if (!drop.test(pair.key, pair.value)) {
                kept.add(pair.key).add(pair.value);
            }
        }
        if (kept.size() == 2 * pairs.size()) {
            return false;
        }
        save(entry, holder, name, new PdfDictionary().put(key, kept));
        return !(entry instanceof PdfReference);
    }

    private void pruneDestinations() {
        if (opensDeleted(catalog.get("OpenAction"))) {
            catalog.remove("OpenAction");
        }
        if (out.current(catalog.get("Dests")) instanceof PdfDictionary old) {
            PdfDictionary kept = new PdfDictionary();
            old.entries().forEach((name, value) -> {
                if (!opensDeleted(value)) {
                    kept.put(name, value);
                }
            });
            if (kept.size() < old.size()) {
                save(catalog.get("Dests"), catalog, "Dests", kept);
            }
        }
        PdfObject entry = catalog.get("Names");
        if (out.current(entry) instanceof PdfDictionary old) {
            PdfDictionary names = copy(old);
            if (filter(names, "Dests", "Names", (key, value) -> opensDeleted(value))) {
                save(entry, catalog, "Names", names);
            }
        }
    }

    /** Takes the content of the deleted pages out of the structure tree, with the elements it leaves empty. */
    private void pruneStructure() {
        PdfObject entry = catalog.get("StructTreeRoot");
        if (!(out.current(entry) instanceof PdfDictionary old)) {
            return;
        }
        Runnable count = counter("structure tree");
        Node top = new Node(old, entry instanceof PdfReference ref ? ref : null, null, null);
        List<Node> nodes = new ArrayList<>(List.of(top));
        Deque<Node> stack = new ArrayDeque<>(nodes);
        Set<Integer> seen = new HashSet<>();
        if (top.ref != null) {
            seen.add(top.ref.getNumber());
        }
        while (!stack.isEmpty()) {
            Node node = stack.pop();
            if (node.dictionary.get("Pg") instanceof PdfReference page) {
                node.page = page.getNumber();
            }
            PdfObject k = node.dictionary.get("K");
            if (k == null) {
                continue;
            }
            for (PdfObject item : out.current(k) instanceof PdfArray array ? array.items() : List.of(k)) {
                count.run();
                PdfObject obj = out.current(item);
                if (obj instanceof PdfInteger) {
                    if (node.page != null && gone.contains(node.page)) {
                        node.lost = true;
                        continue;
                    }
                } else if (obj instanceof PdfDictionary d && isContent(out.current(d.get("Type")))) {
                    Integer page = d.get("Pg") instanceof PdfReference p ? (Integer) p.getNumber() : node.page;
                    if (page != null && gone.contains(page)
                            || d.get("Obj") instanceof PdfReference target && isDropped(target)) {
                        node.lost = true;
                        continue;
                    }
                } else if (obj instanceof PdfDictionary d) {
                    PdfReference ref = item instanceof PdfReference r ? r : null;
                    if (ref == null || seen.add(ref.getNumber())) {
                        if (ref == null) {
                            copied.accept(d); // an array that elements share is written with each of them
                        }
                        Node kid = new Node(d, ref, node, node.page);
                        node.kids.add(kid);
                        nodes.add(kid);
                        stack.push(kid);
                        continue;
                    }
                }
                node.kids.add(item);
            }
        }
        Set<Integer> removed = new HashSet<>();
        for (int i = nodes.size() - 1; i >= 0; i--) { // kids before the elements they are in
            Node node = nodes.get(i);
            node.lost |= node.kids.removeIf(kid -> !stays(kid));
            if (node.lost && node.kids.isEmpty() && node != top) {
                node.gone = true;
                if (node.ref != null) {
                    removed.add(node.ref.getNumber());
                    out.put(node.ref, PdfNull.INSTANCE);
                }
                continue;
            }
            boolean pageGone = isGone(node.dictionary.get("Pg"));
            if (!node.lost && !node.changed && !pageGone) {
                continue;
            }
            PdfDictionary d = node.dictionary = copy(node.dictionary);
            if (pageGone) {
                d.remove("Pg");
            }
            d.remove("K");
            if (!node.kids.isEmpty()) {
                PdfArray kids = written(node.kids);
                d.put("K", kids.size() == 1 ? kids.get(0) : kids);
            }
            if (node.ref != null) {
                out.put(node.ref, d);
            } else if (node.parent != null) {
                node.parent.changed = true;
            }
        }
        PdfDictionary root = copy(top.dictionary);
        Predicate<PdfObject> lost = value -> value instanceof PdfReference ref && removed.contains(ref.getNumber());
        boolean changed = filter(root, "ParentTree", "Nums", (key, value) -> lost.test(value)
                || out.current(key) instanceof PdfInteger number && keys.contains(number.getValue()));
        changed |= filter(root, "IDTree", "Names", (key, value) -> lost.test(value));
        if (changed || top.changed || top.lost) {
            save(entry, catalog, "StructTreeRoot", root);
        }
    }

    /** Whether a kid of an element is a reference to marked content or to an object. */
    private static boolean isContent(PdfObject type) {
        return new PdfName("MCR").equals(type) || new PdfName("OBJR").equals(type);
    }

    private record Placed(int place, PdfObject kid) {
    }

    /** Puts the parts of the structure tree in the order of the pages they begin on. */
    private void orderStructure() {
        PdfObject parentRef = catalog.get("StructTreeRoot");
        PdfObject parent = out.current(parentRef);
        PdfObject kids = PdfNull.INSTANCE;
        for (int i = 0; i < OutlineReader.MAX_DEPTH; i++) { // down to where the document's parts are
            PdfObject k = parent instanceof PdfDictionary d ? d.get("K") : null;
            kids = out.current(k);
            PdfObject only = kids instanceof PdfArray array && array.size() == 1 ? array.get(0) : k;
            if (kids instanceof PdfArray array && array.size() != 1 || !(only instanceof PdfReference)) {
                break;
            }
            parentRef = only;
            parent = out.current(only);
        }
        if (!(kids instanceof PdfArray parts) || parts.size() < 2 || !(parent instanceof PdfDictionary old)) {
            return;
        }
        Map<Integer, Integer> positions = new HashMap<>();
        for (int i = 0; i < order.size(); i++) {
            if (order.get(i).ref() != null) {
                positions.putIfAbsent(order.get(i).ref().getNumber(), i);
            }
        }
        long[] budget = {MAX_NODES};
        List<Placed> places = new ArrayList<>();
        boolean sorted = true;
        int last = -1;
        for (PdfObject kid : parts) {
            Integer first = firstPage(kid, positions, budget);
            int place = first != null ? first : last; // without a page, it goes with what is before it
            sorted &= place >= last;
            last = place;
            places.add(new Placed(place, kid));
        }
        if (sorted) {
            return;
        }
        places.sort(Comparator.comparingInt(Placed::place));
        PdfDictionary changed = copy(old).put("K", new PdfArray(places.stream().map(Placed::kid).toList()));
        save(parentRef, catalog, "StructTreeRoot", changed);
    }

    /** The place of the first page that {@code item}, a kid in the tree, has content on, or null. */
    private Integer firstPage(PdfObject item, Map<Integer, Integer> positions, long[] budget) {
        Deque<PdfObject> stack = new ArrayDeque<>(List.of(item));
        Set<Integer> seen = new HashSet<>();
        while (!stack.isEmpty() && budget[0] > 0) {
            budget[0]--;
            PdfObject entry = stack.pop();
            if (entry instanceof PdfReference ref && !seen.add(ref.getNumber())
                    || !(out.current(entry) instanceof PdfDictionary d)) {
                continue;
            }
            if (d.get("Pg") instanceof PdfReference page && positions.containsKey(page.getNumber())) {
                return positions.get(page.getNumber());
            }
            PdfObject kids = out.current(d.get("K"));
            if (kids instanceof PdfArray array) {
                budget[0] -= array.size();
                for (int i = array.size() - 1; i >= 0; i--) {
                    stack.push(array.get(i));
                }
            } else if (kids instanceof PdfDictionary) {
                stack.push(d.get("K"));
            }
        }
        return null;
    }
}
