package io.github.robertncl.pdflib;

import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.UnaryOperator;

/**
 * The structure tree that goes into a new document with the pages it describes: the elements of one source.
 * Internal: used by {@link Assembler}.
 *
 * <p>An element of a structure tree (ISO 32000-1, 14.7) is copied if some of its content is on a copied page, with
 * the elements above it, and with only that content. An element without any content, such as an empty table cell,
 * goes with the content before it in the element it is in, or else after it. An element that has content on other
 * pages too is cut: it does not keep its title, texts and attached files, nor a table's summary and user properties,
 * as they can say what is on the pages that are left out.
 *
 * <p>Each call that adds pages gets its own elements, so that the reading order of the result follows its pages.
 * What the trees name is kept apart: the later of two types, classes or IDs that have one name but not one meaning
 * gets a new name. The parent tree (14.7.4.4) is made anew.
 */
final class TagCopier {

    private static final int MAX_NODES = 1_000_000; // in a tree: one with more is not copied
    private static final int MAX_DEPTH = 200;
    private static final int MAX_TEXT = 200; // longer names, IDs and languages keep what they are, as many elements may share one
    private static final int MAX_LOOK = 100; // objects in an attribute class that is compared with another
    private static final int MAX_SPACES = 100; // namespaces
    private static final int MAX_HOLES = 5000; // places without content in the parent tree for each part, beyond the usual
    private static final int NONE = -1;

    /** An element of a structure tree, or some content of one. */
    private static final class Node {
        final int parent; // its index, or NONE
        final int page; // the object number of the page that its content is on
        final PdfDictionary dictionary; // null for content
        int number = NONE; // of an element's object
        int depth;
        int end; // the index after the last node in it
        int count; // how much content is in it; 1 for content
        int mcid = NONE; // NONE if the content is an object, such as an annotation
        int target = NONE; // the object number of that object, or of the form that has the marked content

        Node(int parent, int page, PdfDictionary dictionary) {
            this.parent = parent;
            this.page = page;
            this.dictionary = dictionary;
        }
    }

    private record Item(PdfObject object, int parent, int page) {
    }

    /** The structure tree of a document, read once however many documents its pages go to. */
    static final class Tree {

        private final PdfReader reader;
        private final List<Node> nodes = new ArrayList<>(); // each element before what is in it, in reading order
        private int count; // how much content there is
        private final Set<Integer> numbers = new HashSet<>(); // the object numbers of the elements
        private final Map<Integer, List<Integer>> pages = new HashMap<>(); // the content on each page, by object number
        private final Map<Integer, List<Integer>> followers = new HashMap<>(); // elements without content, by what they go with
        private final PdfDictionary root;
        private final PdfDictionary roleMap;
        private final PdfDictionary classMap;
        private final PdfString language;
        private final List<Integer> spaces = new ArrayList<>(); // namespaces (ISO 32000-2, 14.7.4)
        private final Map<String, String> roles = new HashMap<>();

        Tree(PdfReader reader) {
            this.reader = reader;
            PdfDictionary catalog = reader.getCatalog();
            root = dictionary(catalog.get("StructTreeRoot"));
            language = reader.resolve(catalog.get("Lang")) instanceof PdfString s && s.getValue().length <= MAX_TEXT ? s : null;
            roleMap = dictionary(root.get("RoleMap"));
            classMap = dictionary(root.get("ClassMap"));
            if (reader.resolve(root.get("Namespaces")) instanceof PdfArray listed) {
                for (PdfObject item : listed.items().subList(0, Math.min(listed.size(), MAX_SPACES))) {
                    if (item instanceof PdfReference ref) {
                        spaces.add(ref.getNumber());
                    }
                }
            }
            if (read()) {
                place();
            } else {
                nodes.clear();
                numbers.clear();
            }
        }

        PdfString language() {
            return language;
        }

        /** Whether the tree has something in it, but nothing that could be read. */
        boolean isUnreadable() {
            return nodes.isEmpty() && root.containsKey("K")
                    && !(reader.resolve(root.get("K")) instanceof PdfArray kids && kids.size() == 0);
        }

        private PdfDictionary dictionary(PdfObject obj) {
            return reader.resolve(obj) instanceof PdfDictionary d ? d : new PdfDictionary();
        }

        private boolean isNumber(PdfObject mcid) {
            return mcid instanceof PdfInteger i && i.getValue() >= 0 && i.getValue() <= Integer.MAX_VALUE;
        }

        /** Reads the nodes. Returns false if there are too many. */
        private boolean read() {
            long count = 0;
            Set<PdfDictionary> seen = Collections.newSetFromMap(new IdentityHashMap<>());
            ArrayDeque<Item> stack = new ArrayDeque<>();
            stack.push(new Item(root.get("K"), NONE, NONE));
            while (!stack.isEmpty()) {
                Item item = stack.pop();
                PdfObject obj = reader.resolve(item.object());
                if (obj instanceof PdfArray array) { // K: there are no arrays in it
                    count += array.size();
                    if (count > MAX_NODES) {
                        return false;
                    }
                    for (int i = array.size() - 1; i >= 0; i--) {
                        if (!(reader.resolve(array.get(i)) instanceof PdfArray)) {
                            stack.push(new Item(array.get(i), item.parent(), item.page()));
                        }
                    }
                    continue;
                }
                boolean inside = item.parent() >= 0;
                if (inside && isNumber(obj)) {
                    addContent(item.parent(), item.page(), obj, NONE);
                }
                if (!(obj instanceof PdfDictionary d)) {
                    continue;
                }
                int own = d.get("Pg") instanceof PdfReference pg ? pg.getNumber() : item.page();
                PdfObject kind = reader.resolve(d.get("Type"));
                if (kind.equals(new PdfName("MCR"))) {
                    PdfObject mcid = reader.resolve(d.get("MCID"));
                    if (inside && isNumber(mcid)) {
                        addContent(item.parent(), own, mcid, d.get("Stm") instanceof PdfReference form ? form.getNumber() : NONE);
                    }
                } else if (kind.equals(new PdfName("OBJR"))) {
                    if (inside && d.get("Obj") instanceof PdfReference target) {
                        if (own == NONE && reader.resolve(target) instanceof PdfDictionary annotation
                                && annotation.get("P") instanceof PdfReference on) {
                            own = on.getNumber();
                        }
                        addContent(item.parent(), own, null, target.getNumber());
                    }
                } else if (reader.resolve(d.get("S")) instanceof PdfName) {
                    int depth = inside ? nodes.get(item.parent()).depth + 1 : 0;
                    int number = item.object() instanceof PdfReference ref ? ref.getNumber() : NONE;
                    if (depth >= MAX_DEPTH || numbers.contains(number) || !seen.add(d)) {
                        continue;
                    }
                    if (number != NONE) {
                        numbers.add(number);
                    }
                    if (d.containsKey("K")) {
                        stack.push(new Item(d.get("K"), nodes.size(), own));
                    }
                    Node node = new Node(item.parent(), own, d);
                    node.number = number;
                    node.depth = depth;
                    nodes.add(node);
                }
            }
            return true;
        }

        private void addContent(int parent, int page, PdfObject mcid, int target) {
            Node node = new Node(parent, page, null);
            node.mcid = mcid instanceof PdfInteger i ? (int) i.getValue() : NONE;
            node.target = target;
            nodes.add(node);
        }

        /** Finds what is on each page, and which content the elements without any go with. */
        private void place() {
            int n = nodes.size();
            boolean[] full = new boolean[n + 1]; // whether a node has content; the last is the root
            full[n] = true;
            int[] following = new int[n]; // the first content after each node
            int after = NONE;
            for (int i = n - 1; i >= 0; i--) {
                Node node = nodes.get(i);
                following[i] = after;
                node.end = Math.max(node.end, i + 1);
                if (node.dictionary == null) {
                    full[i] = true;
                    node.count = 1;
                    after = i;
                }
                if (node.parent >= 0) {
                    Node above = nodes.get(node.parent);
                    above.end = Math.max(above.end, node.end);
                    above.count += node.count;
                    full[node.parent] |= full[i];
                } else {
                    count += node.count;
                }
            }
            int before = NONE;
            for (int i = 0; i < n; i++) {
                Node node = nodes.get(i);
                if (node.dictionary == null) {
                    before = i;
                    if (node.page != NONE) {
                        pages.computeIfAbsent(node.page, k -> new ArrayList<>()).add(i);
                    }
                } else if (!full[i] && full[node.parent < 0 ? n : node.parent]) {
                    int near = before > node.parent ? before : following[i];
                    if (near >= 0) {
                        followers.computeIfAbsent(near, k -> new ArrayList<>()).add(i);
                    }
                }
            }
        }

        /** An entry of the mark information dictionary (14.7.1). */
        private boolean flag(String key) {
            return reader.resolve(dictionary(reader.getCatalog().get("MarkInfo")).get(key)) instanceof PdfBoolean b && b.getValue();
        }

        private String role(String name) {
            return roles.computeIfAbsent(name, n -> StructureReader.resolveRole(reader, roleMap, n));
        }

        /** The bytes of a class's attributes, or null if they refer to other objects or are long. */
        private PdfString look(String name) {
            PdfObject value = reader.resolve(classMap.get(name));
            ArrayDeque<PdfObject> stack = new ArrayDeque<>(List.of(value));
            int count = 0;
            while (!stack.isEmpty()) {
                PdfObject item = stack.pop();
                count++;
                if (item instanceof PdfReference || item instanceof PdfStream || count + stack.size() > MAX_LOOK
                        || item instanceof PdfString s && s.getValue().length > MAX_TEXT
                        || item instanceof PdfName n && n.getValue().length() > MAX_TEXT) {
                    return null;
                }
                if (item instanceof PdfDictionary d) {
                    d.entries().values().forEach(stack::push);
                } else if (item instanceof PdfArray a) {
                    a.items().forEach(stack::push);
                }
            }
            return new PdfString(value.toBytes());
        }
    }

    /** A copied page: its index in the source, its object number there, and its copy. */
    record TagPage(int index, int number, PdfReference copy) {
    }

    /** The elements for pages that were added together: a copy of each page at most. */
    private static final class Part {
        final TagCopier source;
        final Map<Integer, PdfReference> pages = new LinkedHashMap<>(); // the copies, by the object numbers in the source
        final Map<Integer, Integer> order; // the places of the pages, if the source has them in another order
        final List<Integer> content = new ArrayList<>(); // indexes
        final Map<Integer, PdfReference> refs = new LinkedHashMap<>(); // the elements in the result, by index
        final Map<Integer, List<Integer>> kids = new HashMap<>(); // what each element here has; NONE: those at the top
        final Map<String, String> ids = new HashMap<>(); // new ones, by the old
        Set<Integer> cut = Set.of(); // the elements here that have content on other pages too, by index
        final Map<PdfObject, PdfReference> changed = new IdentityHashMap<>(); // attributes with new IDs, by the old; null: as before
        final Map<PdfObject, PdfReference> bare = new IdentityHashMap<>(); // the same, for elements that are cut

        Part(TagCopier source, List<TagPage> copies) {
            this.source = source;
            boolean inOrder = true;
            Map<Integer, Integer> places = new HashMap<>();
            for (int i = 0; i < copies.size(); i++) {
                pages.put(copies.get(i).number(), copies.get(i).copy());
                places.put(copies.get(i).number(), i);
                inOrder &= i == 0 || copies.get(i - 1).index() < copies.get(i).index();
            }
            order = inOrder ? null : places;
        }

        int place(Node content) {
            return order == null ? 0 : order.get(content.page);
        }
    }

    private final Merged merged;
    private final PdfReader reader;
    private final PageCopier copier;
    private final Tree tree;
    private final Map<String, PdfName> types = new HashMap<>(); // the names in the result
    private final Map<String, PdfName> classes = new HashMap<>();
    private final Map<PdfObject, PdfReference> classLists = new IdentityHashMap<>(); // changed ones, by the old; null: as before

    private TagCopier(Merged merged, PdfReader reader, PageCopier copier) {
        this.merged = merged;
        this.reader = reader;
        this.copier = copier;
        this.tree = reader.tagTree();
    }

    /** Whether the object is an element of the source. */
    boolean isElement(int number) {
        return tree.numbers.contains(number);
    }

    /** Chooses the content on pages that are added together. */
    private void add(List<TagPage> pages) {
        List<List<TagPage>> copies = new ArrayList<>(); // a page may be there more than once
        Map<Integer, Integer> times = new HashMap<>();
        for (TagPage page : pages) {
            int time = times.merge(page.number(), 1, Integer::sum) - 1;
            if (time == copies.size()) {
                copies.add(new ArrayList<>());
            }
            copies.get(time).add(page);
        }
        for (List<TagPage> copy : copies) {
            Part part = new Part(this, copy);
            choose(part);
            if (!part.content.isEmpty()) {
                merged.parts.add(part);
            }
        }
    }

    private void choose(Part part) {
        List<Node> elsewhere = new ArrayList<>(); // not on the page itself
        part.pages.forEach((number, target) -> {
            for (int i : tree.pages.getOrDefault(number, List.of())) {
                Node node = tree.nodes.get(i);
                if (node.target == NONE) {
                    merged.pageKeys.computeIfAbsent(target.getNumber(), k -> merged.nextKey++);
                } else if (keys(node).containsKey(node.target)) {
                    continue; // it is copied once, so only the first part has it
                } else {
                    elsewhere.add(node);
                }
                part.content.add(i);
            }
        });
        for (Node node : elsewhere) {
            keys(node).computeIfAbsent(node.target, k -> merged.nextKey++);
        }
        Collections.sort(part.content);
    }

    private Map<Integer, Integer> keys(Node node) {
        return node.mcid == NONE ? copier.objectKeys : copier.formKeys;
    }

    /** Finds a part's elements, when the pages are copied. */
    private void arrange(Part part) {
        if (part.order != null) { // the first pages first, so that an element is met with its first page
            part.content.sort(Comparator.comparing(i -> part.place(tree.nodes.get(i)))); // keeps the order on a page
        }
        TreeMap<Integer, Integer> kept = new TreeMap<>(); // each node's place: that of the first page it has content on
        for (int i : part.content) {
            Node node = tree.nodes.get(i);
            if (node.target != NONE && !copier.keyed.contains(node.target)) {
                continue; // the copy of the page does not have it
            }
            int place = part.place(node);
            keep(kept, i, place);
            for (int first : tree.followers.getOrDefault(i, List.of())) {
                keep(kept, first, place);
                for (int k = first; k < tree.nodes.get(first).end; k++) {
                    kept.put(k, place);
                }
            }
        }
        Map<String, PdfReference> ids = new LinkedHashMap<>();
        for (int i : kept.keySet()) {
            Node node = tree.nodes.get(i);
            part.kids.computeIfAbsent(node.parent, k -> new ArrayList<>()).add(i);
            if (node.dictionary != null) {
                PdfReference ref = copier.registerObject(node.number == NONE ? null : node.number);
                part.refs.put(i, ref);
                if (reader.resolve(node.dictionary.get("ID")) instanceof PdfString id && id.getValue().length <= MAX_TEXT) {
                    ids.putIfAbsent(key(id), ref);
                }
            }
        }
        if (part.order != null) {
            part.kids.values().forEach(below -> below.sort(Comparator.comparing(kept::get)));
        }
        part.cut = cut(part);
        merged.takeIds(ids, part);
    }

    /**
     * The elements of a part that have content on other pages too. One without any content counts as
     * the element it is in, or as cut if it says that it is on another page.
     */
    private Set<Integer> cut(Part part) {
        TreeMap<Integer, Integer> here = new TreeMap<>(Map.of(NONE, 0)); // how much content of each element is on the pages
        for (int number : part.pages.keySet()) {
            for (int i : tree.pages.getOrDefault(number, List.of())) {
                int above = tree.nodes.get(i).parent;
                for (int at = above; !here.containsKey(at); at = tree.nodes.get(at).parent) {
                    here.put(at, 0);
                }
                here.merge(above, 1, Integer::sum);
            }
        }
        for (int i : List.copyOf(here.descendingKeySet())) {
            if (i != NONE) {
                here.merge(tree.nodes.get(i).parent, here.get(i), Integer::sum);
            }
        }
        Set<Integer> cut = new HashSet<>();
        if (here.get(NONE) < tree.count) {
            cut.add(NONE);
        }
        for (int i : part.refs.keySet()) { // each after the one it is in
            Node node = tree.nodes.get(i);
            if (node.count > 0 ? here.getOrDefault(i, 0) < node.count : cut.contains(node.parent)
                    || node.dictionary.get("Pg") instanceof PdfReference page && !part.pages.containsKey(page.getNumber())) {
                cut.add(i);
            }
        }
        return cut;
    }

    private void keep(Map<Integer, Integer> kept, int node, int place) {
        for (int at = node; at >= 0 && !kept.containsKey(at); at = tree.nodes.get(at).parent) {
            kept.put(at, place);
        }
    }

    /** Writes a part's elements, when all parts are arranged. Returns those at the top. */
    private List<PdfReference> write(Part part) {
        part.refs.forEach((i, ref) -> { // of several copies of an element, the part's own is referred to
            if (tree.nodes.get(i).number != NONE) {
                copier.mapObject(tree.nodes.get(i).number, ref);
            }
        });
        part.refs.forEach((i, ref) -> merged.writer.set(ref, copy(part, i, ref)));
        copier.drain();
        return part.kids.getOrDefault(NONE, List.of()).stream().map(part.refs::get).toList();
    }

    private PdfDictionary copy(Part part, int index, PdfReference ref) {
        Node node = tree.nodes.get(index);
        boolean cut = part.cut.contains(index);
        PdfDictionary d = new PdfDictionary();
        for (Map.Entry<String, PdfObject> entry : node.dictionary.entries().entrySet()) {
            if (cut && Redactor.WORDS.contains(entry.getKey())) {
                continue;
            }
            PdfObject value = entry.getValue();
            PdfObject changed = switch (entry.getKey()) {
                case "S" -> type(value, node.dictionary.containsKey("NS"));
                case "ID" -> reader.resolve(value) instanceof PdfString id && part.ids.containsKey(key(id))
                        ? id(part.ids.get(key(id))) : null;
                case "A" -> attributes(part, value, cut);
                case "C" -> classList(value);
                case "P", "K", "Pg" -> PdfNull.INSTANCE;
                default -> null;
            };
            d.put(entry.getKey(), changed != null ? changed : copier.copyDirect(value));
        }
        d.put("P", node.parent >= 0 ? part.refs.get(node.parent) : merged.root);
        if (node.parent < 0 && !d.containsKey("Lang") && merged.languagesDiffer && tree.language != null) {
            d.put("Lang", tree.language);
        }
        if (part.pages.containsKey(node.page)) {
            d.put("Pg", part.pages.get(node.page));
        }
        PdfArray items = new PdfArray();
        for (int kid : part.kids.getOrDefault(index, List.of())) {
            Node content = tree.nodes.get(kid);
            items.add(content.dictionary != null ? part.refs.get(kid) : content(part, content, node, ref));
        }
        if (items.size() > 0) {
            d.put("K", items.size() == 1 ? items.get(0) : items);
        }
        return d;
    }

    /** What an element has for some content of its. Notes the element for the parent tree. */
    private PdfObject content(Part part, Node content, Node element, PdfReference ref) {
        PdfReference page = part.pages.get(content.page);
        if (content.mcid == NONE) {
            merged.parentObjects.putIfAbsent(copier.objectKeys.get(content.target), ref);
            return new PdfDictionary().put("Type", new PdfName("OBJR")).put("Pg", page).put("Obj", copier.copyOf(content.target));
        }
        int key = content.target == NONE ? merged.pageKeys.get(page.getNumber()) : copier.formKeys.get(content.target);
        merged.parents.computeIfAbsent(key, k -> new TreeMap<>()).putIfAbsent(content.mcid, ref);
        if (content.target == NONE && content.page == element.page) {
            return new PdfInteger(content.mcid);
        }
        PdfDictionary d = new PdfDictionary().put("Type", new PdfName("MCR")).put("Pg", page);
        if (content.target != NONE) {
            d.put("Stm", copier.copyOf(content.target));
        }
        return d.put("MCID", content.mcid);
    }

    /**
     * An element's type (14.7.3), with a new name if another document has it for something else, or null for a copy.
     * One in a namespace keeps its name: that says what it is.
     */
    private PdfObject type(PdfObject value, boolean inSpace) {
        String name = ((PdfName) reader.resolve(value)).getValue();
        if (name.length() > MAX_TEXT) {
            return null;
        }
        if (inSpace) {
            merged.addRole(name, tree.role(name));
            return null;
        }
        PdfName to = types.computeIfAbsent(name, n -> {
            String role = tree.role(n).length() <= MAX_TEXT ? tree.role(n) : n;
            if (!Structure.STANDARD_TYPES.contains(role) && !role.equals(n)) { // another document can have a type of that name
                role = merged.typeName(role, role, tree);
            }
            return new PdfName(merged.typeName(n, role, tree));
        });
        return to.getValue().equals(name) ? null : to;
    }

    /**
     * An element's attribute classes (14.7.5.2), a name or an array of names and revision numbers, or null
     * if they do not have new names.
     */
    private PdfObject classList(PdfObject value) {
        PdfObject old = reader.resolve(value);
        if (!(old instanceof PdfArray array)) {
            PdfObject now = old instanceof PdfName name ? className(name) : old;
            return now != old ? now : null;
        }
        if (!classLists.containsKey(old)) {
            classLists.put(old, changed(array, item -> item instanceof PdfName name ? className(name)
                    : item instanceof PdfInteger ? item : PdfNull.INSTANCE));
        }
        return classLists.get(old);
    }

    /**
     * A new array of what {@code now} gives for each item, or null if that is the item itself for all. An item
     * that stays is copied as it is in the array: many arrays can refer to one long name.
     */
    private PdfReference changed(PdfArray array, UnaryOperator<PdfObject> now) {
        List<PdfObject> items = new ArrayList<>();
        List<PdfObject> changed = new ArrayList<>();
        boolean any = false;
        for (PdfObject item : array) {
            PdfObject was = reader.resolve(item);
            PdfObject to = now.apply(was);
            items.add(item);
            changed.add(to != was ? to : null);
            any |= to != was;
        }
        if (!any) {
            return null;
        }
        PdfArray list = new PdfArray();
        for (int i = 0; i < items.size(); i++) {
            list.add(changed.get(i) != null ? changed.get(i) : copier.copyDirect(items.get(i)));
        }
        return merged.writer.add(list);
    }

    private PdfName className(PdfName name) {
        if (!tree.classMap.containsKey(name.getValue()) || name.getValue().length() > MAX_TEXT) {
            return name;
        }
        PdfName now = classes.computeIfAbsent(name.getValue(), n -> new PdfName(merged.className(n, this)));
        return now.equals(name) ? name : now;
    }

    /** An element's attributes, a dictionary or an array (14.7.5), or null if they are as before: see {@link #attribute}. */
    private PdfObject attributes(Part part, PdfObject value, boolean cut) {
        PdfObject old = reader.resolve(value);
        if (part.ids.isEmpty() && !cut) {
            return null;
        }
        if (!(old instanceof PdfArray array)) {
            return attribute(part, old, cut);
        }
        Map<PdfObject, PdfReference> done = cut ? part.bare : part.changed;
        if (!done.containsKey(old)) {
            List<PdfObject> found = new ArrayList<>();
            for (PdfObject item : array) {
                found.add(attribute(part, reader.resolve(item), cut));
            }
            PdfReference ref = null;
            if (found.stream().anyMatch(now -> now != null)) {
                PdfArray list = new PdfArray();
                for (int i = 0; i < array.size(); i++) {
                    if (found.get(i) == PdfNull.INSTANCE || i > 0 && found.get(i - 1) == PdfNull.INSTANCE
                            && reader.resolve(array.get(i)) instanceof PdfInteger) {
                        continue; // left out, with its revision number
                    }
                    list.add(found.get(i) != null ? found.get(i) : copier.copyDirect(array.get(i)));
                }
                ref = merged.writer.add(list);
            }
            done.put(old, ref);
        }
        return done.get(old);
    }

    /**
     * Some attributes, if they have new Headers or are of an element that is cut and say what is in it; else
     * null. Then a table's summary and a field's description are left out, and user properties are PdfNull.
     */
    private PdfObject attribute(Part part, PdfObject old, boolean cut) {
        if (!((cut && old instanceof PdfStream stream ? stream.getDictionary() : old) instanceof PdfDictionary d)) {
            return null;
        }
        if (cut && new PdfName("UserProperties").equals(reader.resolve(d.get("O")))) {
            return PdfNull.INSTANCE;
        }
        PdfReference headers = headers(part, d);
        boolean says = cut && (d.containsKey("Summary") || d.containsKey("Desc"));
        if (headers == null && !says) {
            return null;
        }
        Map<PdfObject, PdfReference> done = says ? part.bare : part.changed;
        if (!done.containsKey(old)) {
            PdfDictionary copy = new PdfDictionary();
            d.entries().forEach((key, value) -> {
                boolean without = headers != null && key.equals("Headers") || says && (key.equals("Summary") || key.equals("Desc"));
                copy.put(key, without ? PdfNull.INSTANCE : copier.copyDirect(value));
            });
            if (headers != null) {
                copy.put("Headers", headers);
            }
            done.put(old, merged.writer.add(copy));
        }
        return done.get(old);
    }

    /** The IDs of a cell's headers (14.8.5.7), or null if there are no new ones. */
    private PdfReference headers(Part part, PdfDictionary d) {
        if (part.ids.isEmpty() || !(reader.resolve(d.get("Headers")) instanceof PdfArray headers)) {
            return null;
        }
        if (!part.changed.containsKey(headers)) {
            part.changed.put(headers, changed(headers, item -> !(item instanceof PdfString id) ? PdfNull.INSTANCE
                    : part.ids.containsKey(key(id)) ? id(part.ids.get(key(id))) : item));
        }
        return part.changed.get(headers);
    }

    /** An ID as text: a character for each byte. */
    private static String key(PdfString id) {
        return new String(id.getValue(), StandardCharsets.ISO_8859_1);
    }

    private static PdfString id(String key) {
        return new PdfString(key.getBytes(StandardCharsets.ISO_8859_1));
    }

    /** The structure tree of the result, made of those of the documents that its pages are from. */
    static final class Merged {

        private record AttributeClass(Tree tree, String name) {
        }

        private record NewClass(TagCopier source, String name) {
        }

        private final Forms.Objects writer;
        private final Map<PdfReader, TagCopier> sources = new IdentityHashMap<>();
        private final List<TagCopier> tagged = new ArrayList<>(); // the sources with elements
        private final List<Part> parts = new ArrayList<>(); // in the order of the pages
        // What the parent tree has for each key: the elements of marked content by MCID, or an element.
        private final Map<Integer, TreeMap<Integer, PdfReference>> parents = new HashMap<>();
        private final Map<Integer, PdfReference> parentObjects = new HashMap<>();
        private int pages; // how many are of tagged documents
        private final Map<Integer, Integer> pageKeys = new HashMap<>(); // by the object number of the page
        private boolean languagesDiffer;
        private PdfReference root;
        private int firstKey; // that of the elements
        private int nextKey;
        // What the types that are not standard stand for: themselves if nothing.
        private final Map<String, String> types = new LinkedHashMap<>();
        private final Map<List<String>, String> newTypes = new HashMap<>(); // by the old name and what it stands for
        private final Map<String, Integer> lastTypes = new HashMap<>(); // the number last given to a name
        private Set<String> knownTypes = Set.of(); // those the document has that the elements join
        private final Map<String, AttributeClass> classes = new HashMap<>(); // each one's document and its name there
        private final Map<String, NewClass> newClasses = new LinkedHashMap<>(); // those of them that are copied
        private final Map<String, Integer> lastClasses = new HashMap<>();
        private final TreeMap<String, PdfReference> ids = new TreeMap<>(); // a character for each byte; null: known before
        private final Map<String, Integer> lastIds = new HashMap<>();

        Merged(Forms.Objects writer) {
            this.writer = writer;
        }

        /** Says that the elements join those of a document, whose parent tree has no keys from {@code key} on. */
        void join(Tree tree, int key) {
            firstKey = key;
            nextKey = key;
            for (String name : tree.roleMap.keySet()) {
                types.put(name, tree.role(name));
            }
            for (Node node : tree.nodes) {
                if (node.dictionary == null) {
                    continue;
                }
                if (tree.reader.resolve(node.dictionary.get("S")) instanceof PdfName kind
                        && !Structure.STANDARD_TYPES.contains(kind.getValue())) {
                    types.putIfAbsent(kind.getValue(), kind.getValue());
                }
                if (tree.reader.resolve(node.dictionary.get("ID")) instanceof PdfString id && id.getValue().length <= MAX_TEXT) {
                    ids.put(key(id), null);
                }
            }
            knownTypes = new HashSet<>(types.keySet());
            tree.classMap.keySet().forEach(name -> classes.put(name, new AttributeClass(tree, name)));
        }

        /** The first key that the parent tree does not use with the elements in it. */
        int nextKey() {
            return nextKey;
        }

        /** Whether there are no elements. */
        boolean isEmpty() {
            return parts.isEmpty();
        }

        /** The elements for pages that are added together, before these are copied. */
        void add(PdfReader reader, PageCopier copier, List<TagPage> added) {
            TagCopier source = sources.get(reader);
            if (source == null) {
                source = new TagCopier(this, reader, copier);
                sources.put(reader, source);
                copier.setTags(source);
                if (!source.tree.nodes.isEmpty()) {
                    tagged.add(source);
                }
            }
            if (!source.tree.nodes.isEmpty()) {
                pages += added.size();
                source.add(added);
            }
        }

        /** The key in the parent tree for the copy of a page, or null. */
        Integer pageKey(PdfReference page) {
            return pageKeys.get(page.getNumber());
        }

        /**
         * The name in the result for a type that stands for {@code role}, which is itself if that is nothing else.
         * The names of standard types only stand for themselves here.
         */
        private String typeName(String name, String role, Tree tree) {
            if (Structure.STANDARD_TYPES.contains(name) ? name.equals(role)
                    : types.computeIfAbsent(name, n -> role).equals(role)) {
                return name;
            }
            String to = newTypes.get(List.of(name, role));
            if (to == null) {
                to = FormCopier.free(name, lastTypes, types::containsKey, tree.roleMap::containsKey);
                newTypes.put(List.of(name, role), to);
                types.put(to, role.equals(name) ? to : role);
            }
            return to;
        }

        /** What a type in a namespace stands for, for readers that do not know namespaces. */
        private void addRole(String name, String role) {
            if (!Structure.STANDARD_TYPES.contains(name) && Structure.STANDARD_TYPES.contains(role)) {
                types.putIfAbsent(name, role);
            }
        }

        /** The name in the result for a class. Documents share one that has the same attributes in both. */
        private String className(String name, TagCopier source) {
            AttributeClass other = classes.get(name);
            String to = name;
            if (other != null) {
                PdfString look = source.tree.look(name);
                if (other.tree() == source.tree && other.name().equals(name)
                        || look != null && look.equals(other.tree().look(other.name()))) {
                    return name;
                }
                to = FormCopier.free(name, lastClasses, classes::containsKey, source.tree.classMap::containsKey);
            }
            classes.put(to, new AttributeClass(source.tree, name));
            newClasses.put(to, new NewClass(source, name));
            return to;
        }

        /** Notes the IDs of a part's elements (14.7.2), with new ones for those that another part has. */
        private void takeIds(Map<String, PdfReference> own, Part part) {
            own.forEach((name, ref) -> {
                String to = name;
                if (ids.containsKey(name)) {
                    to = FormCopier.free(name, lastIds, ids::containsKey, own::containsKey);
                    part.ids.put(name, to);
                }
                ids.put(to, ref);
            });
        }

        /** Writes the tree when all pages of the result are copied, and adds the catalog's entries. */
        void write(int count, PdfDictionary catalog) {
            if (parts.isEmpty()) {
                return;
            }
            // How the catalog describes the result holds for pages without tags too.
            boolean everywhere = pages == count;
            PdfString language = tagged.get(0).tree.language;
            languagesDiffer = !everywhere || !tagged.stream().allMatch(s -> java.util.Objects.equals(s.tree.language, language));
            root = writer.reserve();
            for (Part part : parts) {
                part.source.arrange(part);
            }
            PdfArray top = new PdfArray();
            for (Part part : parts) {
                part.source.write(part).forEach(top::add);
            }
            PdfDictionary tree = new PdfDictionary()
                    .put("Type", new PdfName("StructTreeRoot"))
                    .put("K", top.size() == 1 ? top.get(0) : top)
                    .put("ParentTree", writer.add(new PdfDictionary().put("Nums", parentTree())))
                    .put("ParentTreeNextKey", nextKey);
            if (!ids.isEmpty()) {
                PdfArray names = new PdfArray();
                ids.forEach((name, ref) -> names.add(id(name)).add(ref));
                tree.put("IDTree", writer.add(new PdfDictionary().put("Names", names)));
            }
            PdfDictionary roles = newRoles();
            if (roles.size() > 0) {
                tree.put("RoleMap", roles);
            }
            if (!newClasses.isEmpty()) {
                tree.put("ClassMap", newClasses());
            }
            PdfArray spaces = newSpaces();
            if (spaces.size() > 0) {
                tree.put("Namespaces", spaces);
            }
            writer.set(root, tree);
            catalog.put("StructTreeRoot", root);
            PdfDictionary flags = new PdfDictionary();
            if (everywhere && tagged.stream().allMatch(s -> s.tree.flag("Marked"))) {
                flags.put("Marked", true);
            }
            for (String key : List.of("Suspects", "UserProperties")) {
                if (tagged.stream().anyMatch(s -> s.tree.flag(key))) {
                    flags.put(key, true);
                }
            }
            if (flags.size() > 0) {
                catalog.put("MarkInfo", flags);
            }
            if (!languagesDiffer && language != null) {
                catalog.put("Lang", language);
            }
        }

        /**
         * Writes the elements into the tree of the document they join, when all else is copied. {@code language} is
         * that document's, and {@code places} are the places of the copied pages, by object number. Returns the
         * elements at the top, each with the place of the page it begins on, and adds to {@code nums} what they add
         * to the parent tree.
         */
        List<TreeEdit.Placed> writeInto(TreeEdit edit, StructureEdit.Output out, PdfString language, Map<Integer, Integer> places,
                PdfArray nums) {
            languagesDiffer = edit.parent().containsKey("Lang") || sources.values().stream().anyMatch(
                    s -> s.tree.language != null && !s.tree.language.equals(language));
            root = edit.parentRef();
            for (Part part : parts) {
                part.source.arrange(part);
            }
            List<TreeEdit.Placed> top = new ArrayList<>();
            for (Part part : parts) {
                List<PdfReference> refs = part.source.write(part);
                List<Integer> highest = part.kids.getOrDefault(NONE, List.of());
                TreeSet<Integer> starts = new TreeSet<>(highest);
                Map<Integer, Integer> first = new HashMap<>(); // the place of the first page that each of them has content on
                for (int i : part.content) {
                    Integer at = starts.floor(i);
                    if (at == null && !starts.isEmpty()) {
                        at = starts.first();
                    }
                    first.merge(at == null ? NONE : at, places.get(part.pages.get(part.source.tree.nodes.get(i).page).getNumber()),
                            Math::min);
                }
                for (int i = 0; i < refs.size(); i++) {
                    top.add(new TreeEdit.Placed(first.get(highest.get(i)), refs.get(i)));
                }
            }
            parentTree().forEach(nums::add);
            Map<String, PdfReference> newIds = new LinkedHashMap<>();
            ids.forEach((name, ref) -> {
                if (ref != null) {
                    newIds.put(name, ref);
                }
            });
            if (!newIds.isEmpty()) {
                addIds(edit, out, newIds);
            }
            edit.addEntries("RoleMap", newRoles());
            edit.addEntries("ClassMap", newClasses());
            PdfArray spaces = newSpaces();
            if (spaces.size() > 0) {
                PdfArray all = new PdfArray();
                if (out.current(edit.tree().get("Namespaces")) instanceof PdfArray old) {
                    old.forEach(all::add);
                }
                spaces.forEach(all::add);
                edit.tree().put("Namespaces", all);
            }
            return top;
        }

        /** Adds to the tree of the elements' IDs, which becomes one node. */
        private static void addIds(TreeEdit edit, StructureEdit.Output out, Map<String, PdfReference> ids) {
            int[] count = {0};
            PdfObject entry = edit.tree().get("IDTree");
            List<PageArranger.Pair> pairs = new ArrayList<>();
            if (entry != null) {
                for (PageArranger.Pair pair : PageArranger.pairs(out, entry, "Names", () -> {
                    if (++count[0] > MAX_NODES) {
                        throw new PdfSyntaxException("the name tree has more than " + MAX_NODES + " nodes: too many to add to");
                    }
                })) {
                    if (out.current(pair.key()) instanceof PdfString name) {
                        pairs.add(new PageArranger.Pair(name, pair.value()));
                    }
                }
            }
            ids.forEach((name, ref) -> pairs.add(new PageArranger.Pair(id(name), ref)));
            pairs.sort((a, b) -> java.util.Arrays.compareUnsigned(((PdfString) a.key()).getValue(), ((PdfString) b.key()).getValue()));
            PdfArray names = new PdfArray();
            for (PageArranger.Pair pair : pairs) {
                names.add(new PdfString(((PdfString) pair.key()).getValue())).add(pair.value());
            }
            edit.tree().put("IDTree", out.add(new PdfDictionary().put("Names", names)));
        }

        /**
         * The mark information dictionary (14.7.1) of the document with what is true of the elements that join
         * it too, or null if that is not new.
         */
        PdfDictionary marks(PdfDictionary old) {
            PdfDictionary marks = new PdfDictionary(old.entries());
            boolean changed = false;
            for (String key : List.of("Suspects", "UserProperties")) {
                if (sources.values().stream().anyMatch(s -> s.tree.flag(key))) {
                    changed |= !PdfBoolean.TRUE.equals(old.get(key));
                    marks.put(key, true);
                }
            }
            return changed ? marks : null;
        }

        private PdfDictionary newRoles() {
            PdfDictionary roles = new PdfDictionary();
            types.forEach((name, role) -> {
                if (!role.equals(name) && !knownTypes.contains(name)) {
                    roles.put(name, new PdfName(role));
                }
            });
            return roles;
        }

        private PdfDictionary newClasses() {
            PdfDictionary map = new PdfDictionary();
            newClasses.forEach((name, c) -> map.put(name, c.source().copier.copyDirect(c.source().tree.classMap.get(c.name()))));
            return map;
        }

        /** The namespaces that elements are in. The last to be asked for: it ends the copying. */
        private PdfArray newSpaces() {
            PdfArray spaces = new PdfArray();
            for (TagCopier source : tagged) {
                source.copier.drain();
                for (int number : source.tree.spaces) {
                    if (source.copier.copyOf(number) != null) {
                        spaces.add(source.copier.copyOf(number));
                    }
                }
            }
            return spaces;
        }

        /** The keys and values of the parent tree, when the elements are written. */
        private PdfArray parentTree() {
            PdfArray nums = new PdfArray();
            long spare = (long) MAX_HOLES * parts.size();
            for (int key = firstKey; key < nextKey; key++) {
                TreeMap<Integer, PdfReference> content = parents.get(key);
                if (content != null) {
                    long length = content.lastKey() + 1L;
                    long plenty = 16L * content.size() + 256;
                    if (length > plenty) { // a small file can use large numbers on each page
                        length = Math.min(length, plenty + spare);
                        spare -= length - plenty;
                    }
                    PdfArray entry = new PdfArray();
                    for (int mcid = 0; mcid < length; mcid++) {
                        entry.add(content.getOrDefault(mcid, null) == null ? PdfNull.INSTANCE : content.get(mcid));
                    }
                    nums.add(key).add(entry);
                } else if (parentObjects.containsKey(key)) {
                    nums.add(key).add(parentObjects.get(key));
                }
            }
            return nums;
        }
    }
}
