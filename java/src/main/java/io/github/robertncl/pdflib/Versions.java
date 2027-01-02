package io.github.robertncl.pdflib;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;

/**
 * What changed in a document after it was signed (ISO 32000-1, 12.8.2.2 and 12.8.2.4).
 *
 * <p>A signature stays valid when an incremental update is appended to the file (7.5.6): it is for the
 * version before the update, which the file still holds. So a reader that shows the newest version has
 * to find out what the updates did. Here both versions are opened and compared, object by object, from
 * the catalog down. What differs is sorted by what it means (a field filled in, an annotation, other
 * content of a page...) and by whether the signatures allow it. What the file holds besides, which
 * nothing refers to, is not seen and is no change.
 */
final class Versions {

    private static final long STEPS = 1_000_000; // values compared at most, and so many more for each byte of the file
    private static final long STEPS_PER_BYTE = 4;
    private static final int READ_ONLY = 1; // the field flag (Table 221)
    // The attributes that pages inherit (Table 30).
    private static final List<String> PAGE_ATTRIBUTES = List.of("Resources", "MediaBox", "CropBox", "Rotate");
    private static final Set<String> VALUE = Set.of("RV", "I"); // go with a field's value, besides V
    private static final Set<String> LOOK = Set.of("AP", "AS", "DA", "M"); // change when a field is filled in
    private static final PdfName SIG = new PdfName("Sig");

    private final PdfReader old;
    private final PdfReader now;
    private final Graph graph;
    private final Certification level;
    private final boolean filling;
    private final FieldLock lock;
    private final Form oldForm;
    private final Form newForm;
    private final List<PdfReader.PageEntry> oldPages;
    private final List<PdfReader.PageEntry> newPages;
    // The page that lists each annotation, and the annotations of each page.
    private final Map<Integer, Integer> oldPlaces = new HashMap<>();
    private final Map<Integer, Integer> newPlaces = new HashMap<>();
    private final List<List<PdfObject>> oldAnnotations;
    private final List<List<PdfObject>> newAnnotations;
    // The object numbers of the pages, 0 for those that are no objects.
    private final List<Integer> oldNumbers;
    private final List<Integer> newNumbers;
    private final List<Check> checks = new ArrayList<>(); // what is compared, in order

    /**
     * Something that is compared: the comparisons that it takes, the change it is if one finds a
     * difference, and other comparisons: if one of those does, that says enough.
     */
    private record Check(List<Integer> nodes, DocumentChange change, List<Integer> unless) {
    }

    static List<DocumentChange> changesSince(PdfReader reader, SignatureInfo signature) {
        if (!signature.intact()) {
            throw new IllegalArgumentException("the signature is not for a version of the document: "
                    + (signature.problem() != null ? signature.problem() : "its bytes are not intact"));
        }
        if (signature.coversDocument()) {
            return List.of();
        }
        PdfReader old = reader.version(signature.signedLength());
        List<DocumentChange> changes = old.isRepaired() || reader.isRepaired() ? null
                : new Versions(old, reader, signature.name()).run();
        if (old.isRepaired() || reader.isRepaired()) { // perhaps while it was read
            throw new PdfSyntaxException("a version of the document is damaged, so the versions cannot be compared");
        }
        return changes;
    }

    /**
     * Compares values of two versions of a document, with all that they refer to. Each pair of objects is
     * compared once; then what refers to a pair that differs, differs as well.
     */
    private static final class Graph {
        private record Pair(int old, int now) {
        }

        private record Todo(int node, int old, int now) {
        }

        private record Values(PdfObject old, PdfObject now) {
        }

        private final PdfReader old;
        private final PdfReader now;
        /** Objects that are compared by themselves: a reference to one is the same if its number is. */
        final Set<Integer> apart = new HashSet<>();
        private final Map<Pair, Integer> pairs = new HashMap<>();
        private final List<List<Integer>> above = new ArrayList<>(); // of each comparison, those that it is a part of
        private final List<Boolean> differs = new ArrayList<>();
        private final Deque<Todo> todo = new ArrayDeque<>();
        private long left;

        Graph(PdfReader old, PdfReader now) {
            this.old = old;
            this.now = now;
            left = STEPS + STEPS_PER_BYTE * now.rawData().length;
        }

        /** Begins a comparison, which {@link #finish} completes: its number, for {@link #differs(List)}. */
        int compare(PdfObject before, PdfObject after) {
            int node = node(false);
            values(node, before == null ? PdfNull.INSTANCE : before, after == null ? PdfNull.INSTANCE : after);
            return node;
        }

        /** A comparison that finds a difference. */
        int mark() {
            return node(true);
        }

        boolean differs(List<Integer> nodes) {
            return nodes.stream().anyMatch(differs::get);
        }

        private int node(boolean different) {
            differs.add(different);
            above.add(new ArrayList<>());
            return differs.size() - 1;
        }

        private static PdfObject get(PdfReader reader, int number) {
            try {
                return reader.get(number);
            } catch (PdfException e) {
                return null;
            }
        }

        void finish() {
            while (!todo.isEmpty()) {
                Todo next = todo.pop();
                PdfObject a = get(old, next.old);
                PdfObject b = get(now, next.now);
                if (a != null && b != null) {
                    values(next.node, a, b);
                } else if (a != null || b != null || !old.sameEntry(now, next.old, next.now)) {
                    differs.set(next.node, true); // if neither can be read, they are the same in the same place
                }
            }
            Deque<Integer> stack = new ArrayDeque<>();
            for (int i = 0; i < differs.size(); i++) {
                if (differs.get(i)) {
                    stack.push(i);
                }
            }
            while (!stack.isEmpty()) {
                for (int node : above.get(stack.pop())) {
                    if (!differs.get(node)) {
                        differs.set(node, true);
                        stack.push(node);
                    }
                }
            }
        }

        void spend(long steps) {
            left -= steps;
            if (left < 0) {
                throw new PdfUnsupportedException("the versions of the document take too long to compare");
            }
        }

        private void values(int node, PdfObject before, PdfObject after) {
            Deque<Values> stack = new ArrayDeque<>();
            stack.push(new Values(before, after));
            while (!stack.isEmpty()) {
                spend(1);
                Values next = stack.pop();
                PdfObject a = next.old;
                PdfObject b = next.now;
                if (a instanceof PdfReference refA && b instanceof PdfReference refB) {
                    if (refA.getNumber() == refB.getNumber() && apart.contains(refA.getNumber())) {
                        continue;
                    }
                    Pair key = new Pair(refA.getNumber(), refB.getNumber());
                    Integer pair = pairs.get(key);
                    if (pair == null) {
                        pair = node(false);
                        pairs.put(key, pair);
                        todo.push(new Todo(pair, key.old, key.now));
                    }
                    above.get(pair).add(node);
                    continue;
                }
                try {
                    a = old.resolve(a);
                    b = now.resolve(b);
                } catch (PdfException e) {
                    differs.set(node, true);
                    return;
                }
                boolean same = true;
                if (a instanceof PdfStream streamA && b instanceof PdfStream streamB) {
                    same = Arrays.equals(streamA.raw(), streamB.raw());
                    if (same) {
                        entries(stack, streamA.getDictionary(), streamB.getDictionary(), "Length");
                    }
                } else if (a instanceof PdfDictionary dictA && b instanceof PdfDictionary dictB) {
                    entries(stack, dictA, dictB, null);
                } else if (a instanceof PdfArray arrayA && b instanceof PdfArray arrayB
                        && arrayA.size() == arrayB.size()) {
                    spend(arrayA.size());
                    for (int i = 0; i < arrayA.size(); i++) {
                        stack.push(new Values(arrayA.get(i), arrayB.get(i)));
                    }
                } else {
                    same = a.equals(b);
                }
                if (!same) {
                    differs.set(node, true);
                    return;
                }
            }
        }

        private void entries(Deque<Values> stack, PdfDictionary before, PdfDictionary after, String without) {
            spend(before.size() + after.size());
            before.entries().forEach((key, value) -> {
                if (!key.equals(without)) {
                    PdfObject other = after.get(key);
                    stack.push(new Values(value, other == null ? PdfNull.INSTANCE : other));
                }
            });
            after.entries().forEach((key, value) -> {
                if (!before.containsKey(key) && !key.equals(without)) {
                    stack.push(new Values(PdfNull.INSTANCE, value));
                }
            });
        }
    }

    /** The fields of a version's form: by object number, or by name those that are no objects. */
    private static final class Form {
        final Map<Object, Forms.Node> nodes = new LinkedHashMap<>();
        final Set<Integer> numbers = new HashSet<>(); // of the fields and their widgets

        Form(PdfReader reader) {
            for (Forms.Node node : Forms.fieldNodes(reader)) {
                nodes.putIfAbsent(node.ref != null ? (Object) node.ref.getNumber() : node.name, node);
                if (node.ref != null) {
                    numbers.add(node.ref.getNumber());
                }
                for (Forms.Widget widget : node.widgets) {
                    if (widget.ref() != null) {
                        numbers.add(widget.ref().getNumber());
                    }
                }
            }
        }
    }

    private Versions(PdfReader old, PdfReader now, String name) {
        this.old = old;
        this.now = now;
        graph = new Graph(old, now);
        Signatures.Certified certified = Signatures.certification(old);
        level = certified != null ? certified.allowed() : Certification.ANNOTATIONS;
        filling = level != Certification.NO_CHANGES;
        oldForm = new Form(old);
        newForm = new Form(now);
        PdfDictionary signature = oldForm.nodes.values().stream().filter(node -> node.name.equals(name)
                && node.inherited.get("V") instanceof PdfDictionary).findFirst()
                .map(node -> (PdfDictionary) node.inherited.get("V")).orElseThrow(() -> new PdfSyntaxException(
                        "the signed version of the document does not have the signature"));
        lock = Signatures.lock(old, signature);
        oldPages = old.walkPages();
        newPages = now.walkPages();
        oldAnnotations = annotations(old, oldPages, oldPlaces);
        newAnnotations = annotations(now, newPages, newPlaces);
        oldNumbers = numbers(oldPages);
        newNumbers = numbers(newPages);
    }

    private static List<Integer> numbers(List<PdfReader.PageEntry> pages) {
        return pages.stream().map(page -> page.reference() != null ? page.reference().getNumber() : 0).toList();
    }

    private List<DocumentChange> run() {
        addCommon(oldNumbers, newNumbers);
        graph.apart.remove(0);
        addCommon(oldForm.numbers, newForm.numbers);
        addCommon(oldPlaces.keySet(), newPlaces.keySet());
        addCommon(old.getTrailer().get("Root"), now.getTrailer().get("Root"));
        for (String key : List.of("AcroForm", "StructTreeRoot")) {
            addCommon(old.getCatalog().get(key), now.getCatalog().get(key));
        }
        List<Element> elements = new ArrayList<>();
        int added = elements(elements);
        comparePages();
        compareFields();
        compareForm();
        compareStructure(elements, added);
        compareDocument();
        graph.finish();
        return checks.stream().filter(check -> graph.differs(check.nodes) && !graph.differs(check.unless))
                .map(Check::change).toList();
    }

    private void addCommon(Collection<Integer> before, Collection<Integer> after) {
        Set<Integer> both = new HashSet<>(before);
        both.retainAll(new HashSet<>(after));
        graph.apart.addAll(both);
    }

    private void addCommon(PdfObject before, PdfObject after) {
        if (before instanceof PdfReference a && after instanceof PdfReference b && a.getNumber() == b.getNumber()) {
            graph.apart.add(a.getNumber());
        }
    }

    private void check(List<Integer> nodes, ChangeKind kind, String action, String name, Integer page,
            boolean allowed, List<Integer> unless) {
        checks.add(new Check(nodes, new DocumentChange(kind, action, name, page, allowed), unless));
    }

    private void check(List<Integer> nodes, ChangeKind kind, String action, String name, Integer page,
            boolean allowed) {
        check(nodes, kind, action, name, page, allowed, List.of());
    }

    private void found(ChangeKind kind, String action, String name, Integer page, boolean allowed) {
        check(List.of(graph.mark()), kind, action, name, page, allowed);
    }

    /** Compares an entry of a dictionary, which is a change by itself. */
    private void entry(PdfDictionary before, PdfDictionary after, String key, ChangeKind kind, Integer page,
            boolean allowed) {
        PdfObject a = before.get(key);
        PdfObject b = after.get(key);
        String action = a == null ? "added" : b == null ? "removed" : "changed";
        check(List.of(graph.compare(a, b)), kind, action, key, page, allowed);
    }

    private static Set<String> names(PdfDictionary a, PdfDictionary b) {
        Set<String> names = new TreeSet<>(a.keySet());
        names.addAll(b.keySet());
        return names;
    }

    // -- pages and annotations ------------------------------------------------------

    private List<List<PdfObject>> annotations(PdfReader reader, List<PdfReader.PageEntry> pages,
            Map<Integer, Integer> places) {
        List<List<PdfObject>> out = new ArrayList<>();
        for (int index = 0; index < pages.size(); index++) {
            List<PdfObject> items = reader.resolve(pages.get(index).page().get("Annots")) instanceof PdfArray annots
                    ? annots.items() : List.of();
            graph.spend(items.size());
            for (PdfObject item : items) {
                if (item instanceof PdfReference ref) {
                    places.putIfAbsent(ref.getNumber(), index);
                }
            }
            out.add(items);
        }
        return out;
    }

    private void comparePages() {
        if (!oldNumbers.equals(newNumbers)) {
            found(ChangeKind.PAGE, "changed", "", null, false);
        }
        Map<Integer, Integer> indexes = new HashMap<>();
        for (int i = 0; i < newNumbers.size(); i++) {
            indexes.putIfAbsent(newNumbers.get(i), i);
        }
        for (int before = 0; before < oldNumbers.size(); before++) {
            int number = oldNumbers.get(before);
            Integer after = indexes.get(number);
            if (number == 0) { // no object of its own: the page in the same place
                after = before < newNumbers.size() && newNumbers.get(before) == 0 ? before : null;
            }
            if (after == null) {
                continue;
            }
            PdfDictionary a = oldPages.get(before).page();
            PdfDictionary b = newPages.get(after).page();
            List<Integer> nodes = new ArrayList<>();
            for (String key : PAGE_ATTRIBUTES) {
                nodes.add(graph.compare(TextExtractor.inherited(old, a, key), TextExtractor.inherited(now, b, key)));
            }
            for (String key : names(a, b)) {
                if (PAGE_ATTRIBUTES.contains(key) || key.equals("Annots") || key.equals("Parent")
                        || key.equals("LastModified") || key.equals("Tabs") && !a.containsKey(key)) {
                    continue; // the editor says Tabs of a tagged page when it adds an annotation
                }
                nodes.add(graph.compare(a.get(key), b.get(key)));
            }
            check(nodes, ChangeKind.PAGE, "changed", "", after, false);
            entry(a, b, "LastModified", ChangeKind.METADATA, after, filling);
            compareAnnotations(oldAnnotations.get(before), newAnnotations.get(after), after);
        }
    }

    private record Annotations(PdfObject old, PdfObject now) {
    }

    private static Map<Integer, PdfObject> byNumber(List<PdfObject> items) {
        Map<Integer, PdfObject> out = new LinkedHashMap<>();
        for (PdfObject item : items) {
            if (item instanceof PdfReference ref) {
                out.put(ref.getNumber(), item);
            }
        }
        return out;
    }

    /** Compares the annotations of a page but for the widgets of fields, which are compared with those. */
    private void compareAnnotations(List<PdfObject> oldItems, List<PdfObject> newItems, int page) {
        Map<Integer, PdfObject> before = byNumber(oldItems);
        Map<Integer, PdfObject> after = byNumber(newItems);
        List<Annotations> pairs = new ArrayList<>();
        before.forEach((number, item) -> {
            if (!oldForm.numbers.contains(number)) {
                pairs.add(new Annotations(item, after.get(number)));
            }
        });
        after.forEach((number, item) -> {
            if (!before.containsKey(number) && !newForm.numbers.contains(number)) {
                pairs.add(new Annotations(null, item));
            }
        });
        List<PdfObject> directA = oldItems.stream().filter(item -> !(item instanceof PdfReference)).toList();
        List<PdfObject> directB = newItems.stream().filter(item -> !(item instanceof PdfReference)).toList();
        for (int i = 0; i < Math.max(directA.size(), directB.size()); i++) {
            pairs.add(new Annotations(i < directA.size() ? directA.get(i) : null,
                    i < directB.size() ? directB.get(i) : null));
        }
        for (Annotations pair : pairs) {
            PdfObject a = read(old, pair.old);
            PdfObject b = read(now, pair.now);
            int node = a == null || b == null ? graph.mark() : graph.compare(a, b); // null: one cannot be read
            PdfObject shown = b instanceof PdfDictionary ? b : a;
            String name = shown instanceof PdfDictionary d && d.get("Subtype") instanceof PdfName subtype
                    ? PdfName.text(subtype.getValue()) : "";
            boolean widget = name.equals("Widget");
            check(List.of(node), widget ? ChangeKind.FIELD : ChangeKind.ANNOTATION,
                    pair.old == null ? "added" : pair.now == null ? "removed" : "changed", widget ? "" : name, page,
                    !widget && level == Certification.ANNOTATIONS);
        }
    }

    private static PdfObject read(PdfReader reader, PdfObject obj) {
        try {
            return obj == null ? PdfNull.INSTANCE : reader.resolve(obj);
        } catch (PdfException e) {
            return null;
        }
    }

    // -- the form ---------------------------------------------------------------------

    private static boolean isSigned(Forms.Node node) {
        return SIG.equals(node.inherited.get("FT")) && node.inherited.get("V") instanceof PdfDictionary;
    }

    private void compareFields() {
        Set<Integer> parents = new HashSet<>();
        newForm.nodes.forEach((key, node) -> {
            Integer page = node.widgets.stream().filter(widget -> widget.ref() != null)
                    .map(widget -> newPlaces.get(widget.ref().getNumber())).filter(Objects::nonNull).findFirst()
                    .orElse(null);
            Forms.Node before = oldForm.nodes.get(key);
            if (before != null) {
                compareField(before, node, page, parents);
            } else if (isSigned(node)) {
                signed(List.of(graph.mark()), node, page, true);
            } else {
                found(ChangeKind.FIELD, "added", node.name, page, false);
            }
        });
        oldForm.nodes.forEach((key, node) -> {
            if (!newForm.nodes.containsKey(key)) {
                found(ChangeKind.FIELD, "removed", node.name, null, false);
            }
        });
    }

    /** A signature or time stamp that was added. */
    private void signed(List<Integer> nodes, Forms.Node node, Integer page, boolean allowed) {
        boolean stamp = new PdfName("ETSI.RFC3161").equals(
                now.resolve(((PdfDictionary) node.inherited.get("V")).get("SubFilter")));
        boolean seen = false;
        for (Forms.Widget widget : node.widgets) {
            double[] rect = Forms.rectOf(now, widget.dictionary());
            seen |= rect != null && rect[0] < rect[2] && rect[1] < rect[3];
        }
        // One that is seen changes the page, which only the level for signatures allows.
        check(nodes, stamp ? ChangeKind.TIMESTAMP : ChangeKind.SIGNATURE, "added", node.name, page,
                allowed && (stamp && !seen || filling));
    }

    private record Dictionaries(PdfDictionary old, PdfDictionary now, boolean isField) {
    }

    private void compareField(Forms.Node before, Forms.Node after, Integer page, Set<Integer> parents) {
        List<Integer> value = new ArrayList<>();
        List<Integer> look = new ArrayList<>();
        List<Integer> rest = new ArrayList<>();
        value.add(graph.compare(before.inherited.get("V"), after.inherited.get("V")));
        look.add(graph.compare(before.inherited.get("DA"), after.inherited.get("DA")));
        for (String key : List.of("FT", "Q", "Opt", "MaxLen")) {
            rest.add(graph.compare(before.inherited.get(key), after.inherited.get(key)));
        }
        int flags = Forms.flags(before.inherited.get("Ff"));
        int newFlags = Forms.flags(after.inherited.get("Ff"));
        if (!before.name.equals(after.name) || newFlags != flags && newFlags != (flags | READ_ONLY)) {
            rest.add(graph.mark());
        }
        List<Dictionaries> pairs = new ArrayList<>();
        pairs.add(new Dictionaries(before.dictionary, after.dictionary, true));
        if (!widgets(before).equals(widgets(after))) {
            rest.add(graph.mark());
        }
        for (int i = 0; i < Math.min(before.widgets.size(), after.widgets.size()); i++) {
            Forms.Widget a = before.widgets.get(i);
            Forms.Widget b = after.widgets.get(i);
            if (a.ref() != null && !Objects.equals(place(a.ref(), oldPlaces, oldNumbers),
                    place(a.ref(), newPlaces, newNumbers))) {
                rest.add(graph.mark()); // on another page
            }
            if (a.dictionary() != before.dictionary || b.dictionary() != after.dictionary) {
                pairs.add(new Dictionaries(a.dictionary(), b.dictionary(), false));
            }
        }
        PdfDictionary a = before.dictionary;
        PdfDictionary b = after.dictionary;
        while (true) { // the fields that it is below
            int aboveA = a.get("Parent") instanceof PdfReference ref ? ref.getNumber() : 0;
            int aboveB = b.get("Parent") instanceof PdfReference ref ? ref.getNumber() : 0;
            if (aboveA != aboveB) {
                rest.add(graph.mark());
                break;
            }
            if (aboveA == 0 || !parents.add(aboveA)) {
                break;
            }
            if (!(old.get(aboveA) instanceof PdfDictionary nextA)
                    || !(now.get(aboveB) instanceof PdfDictionary nextB)) {
                break;
            }
            a = nextA;
            b = nextB;
            pairs.add(new Dictionaries(a, b, true));
        }
        for (Dictionaries pair : pairs) {
            for (String key : names(pair.old, pair.now)) {
                if (key.equals("Kids") || key.equals("Parent") || pair.isField && Forms.INHERITED.contains(key)) {
                    continue;
                }
                List<Integer> part = VALUE.contains(key) ? value : LOOK.contains(key) ? look : rest;
                part.add(graph.compare(pair.old.get(key), pair.now.get(key)));
            }
        }
        if (isSigned(before)) {
            rest.addAll(value);
            rest.addAll(look);
            check(rest, ChangeKind.FIELD, "changed", after.name, page, false);
            return;
        }
        check(rest, ChangeKind.FIELD, "changed", after.name, page, false);
        if (newFlags != flags) { // read-only now, as programs make the fields that a signature locks
            check(List.of(graph.mark()), ChangeKind.FIELD, "changed", after.name, page, filling, rest);
        }
        boolean unlocked = lock == null || !lock.covers(before.name);
        if (isSigned(after)) {
            signed(value, after, page, unlocked);
            return;
        }
        boolean allowed = unlocked && filling;
        check(value, ChangeKind.FIELD_VALUE, isEmpty(before) ? "added" : isEmpty(after) ? "removed" : "changed",
                after.name, page, allowed);
        check(look, ChangeKind.FIELD_APPEARANCE, "changed", after.name, page, allowed, value);
    }

    private static boolean isEmpty(Forms.Node node) {
        PdfObject value = node.inherited.get("V");
        return value == null || value == PdfNull.INSTANCE;
    }

    private static List<Integer> widgets(Forms.Node node) {
        return node.widgets.stream().map(widget -> widget.ref() != null ? widget.ref().getNumber() : 0).toList();
    }

    /** The page that lists a widget: its object number, or its index if it is no object; null if none does. */
    private static List<Integer> place(PdfReference ref, Map<Integer, Integer> places, List<Integer> numbers) {
        Integer index = places.get(ref.getNumber());
        if (index == null) {
            return null;
        }
        int number = numbers.get(index);
        return List.of(number, number != 0 ? 0 : index);
    }

    private static PdfDictionary dictionary(PdfReader reader, PdfObject obj) {
        return obj != null && reader.resolve(obj) instanceof PdfDictionary d ? d : new PdfDictionary();
    }

    /** Compares what the form says for all its fields. */
    private void compareForm() {
        PdfDictionary before = dictionary(old, old.getCatalog().get("AcroForm"));
        PdfDictionary after = dictionary(now, now.getCatalog().get("AcroForm"));
        List<Integer> nodes = new ArrayList<>();
        for (String key : names(before, after)) {
            if (key.equals("Fields") || key.equals("SigFlags") || key.equals("NeedAppearances")
                    || (key.equals("DR") || key.equals("DA")) && !before.containsKey(key)) {
                continue;
            }
            if (key.equals("DR")) { // fonts for the fields that were filled in can be added
                kept(nodes, before.get(key), after.get(key), 2);
            } else {
                nodes.add(graph.compare(before.get(key), after.get(key)));
            }
        }
        check(nodes, ChangeKind.OTHER, "changed", "AcroForm", null, false);
    }

    /**
     * Compares the entries that a dictionary had, and not those that were added: to it, or to the
     * dictionaries in it, down to {@code levels}.
     */
    private void kept(List<Integer> nodes, PdfObject before, PdfObject after, int levels) {
        PdfObject a = before == null ? PdfNull.INSTANCE : old.resolve(before);
        PdfObject b = after == null ? PdfNull.INSTANCE : now.resolve(after);
        if (a instanceof PdfDictionary dictA && b instanceof PdfDictionary dictB) {
            dictA.entries().forEach((key, value) -> {
                if (levels > 1) {
                    kept(nodes, value, dictB.get(key), levels - 1);
                } else {
                    nodes.add(graph.compare(value, dictB.get(key)));
                }
            });
        } else if (a != PdfNull.INSTANCE) {
            nodes.add(graph.compare(before, after));
        }
    }

    // -- the structure of a tagged document ------------------------------------------

    private record Element(PdfDictionary old, PdfDictionary now) {
    }

    /** The kids of a structure element, which can be one without an array. */
    private static List<PdfObject> kids(PdfReader reader, PdfDictionary element) {
        PdfObject kids = element.get("K");
        PdfObject value = kids == null ? PdfNull.INSTANCE : reader.resolve(kids);
        return value instanceof PdfArray array ? array.items() : value == PdfNull.INSTANCE ? List.of() : List.of(kids);
    }

    private static boolean sameKid(PdfObject a, PdfObject b) {
        if (a instanceof PdfDictionary) {
            return b instanceof PdfDictionary;
        }
        if (a instanceof PdfReference ref) {
            return b instanceof PdfReference other && other.getNumber() == ref.getNumber();
        }
        return !(b instanceof PdfArray) && !(b instanceof PdfStream) && a.equals(b);
    }

    /**
     * Collects the structure elements of the signed version, each with what it is now: the number of kids
     * that were added, or -1 if some are gone. A reference to an element is the same if its number is.
     */
    private int elements(List<Element> pairs) {
        if (!(old.resolve(old.getCatalog().get("StructTreeRoot")) instanceof PdfDictionary first)
                || !(now.resolve(now.getCatalog().get("StructTreeRoot")) instanceof PdfDictionary second)) {
            return 0;
        }
        pairs.add(new Element(first, second));
        Set<Integer> done = new HashSet<>();
        int added = 0;
        for (int i = 0; i < pairs.size(); i++) { // which grows
            List<PdfObject> before = kids(old, pairs.get(i).old);
            List<PdfObject> after = kids(now, pairs.get(i).now);
            graph.spend(before.size() + after.size() + 1);
            added += after.size() - before.size();
            int at = 0;
            for (PdfObject kid : before) {
                while (at < after.size() && !sameKid(kid, after.get(at))) {
                    at++;
                }
                if (at == after.size()) {
                    return -1;
                }
                if (kid instanceof PdfDictionary direct) {
                    pairs.add(new Element(direct, (PdfDictionary) after.get(at)));
                } else if (kid instanceof PdfReference ref && done.add(ref.getNumber())) {
                    PdfObject a = read(old, kid);
                    PdfObject b = read(now, kid);
                    if (a instanceof PdfDictionary dictA && b instanceof PdfDictionary dictB) {
                        graph.apart.add(ref.getNumber());
                        pairs.add(new Element(dictA, dictB));
                    } else if (!Objects.equals(a, b)) {
                        return -1;
                    }
                }
                at++;
            }
        }
        return added;
    }

    private static Object key(PdfObject key) {
        return key instanceof PdfInteger || key instanceof PdfString ? key : null;
    }

    private void compareStructure(List<Element> elements, int added) {
        if (elements.isEmpty()) { // one of the versions has no structure, or neither has
            entry(old.getCatalog(), now.getCatalog(), "StructTreeRoot", ChangeKind.STRUCTURE, null, false);
            return;
        }
        List<Integer> nodes = new ArrayList<>();
        if (added < 0) {
            nodes.add(graph.mark());
        }
        Set<String> ofRoot = Set.of("ParentTree", "ParentTreeNextKey", "RoleMap", "ClassMap", "IDTree");
        PdfDictionary a = elements.get(0).old;
        PdfDictionary b = elements.get(0).now;
        for (Element element : elements) {
            for (String key : names(element.old, element.now)) {
                if (!key.equals("K") && !(element.old == a && ofRoot.contains(key))) {
                    nodes.add(graph.compare(element.old.get(key), element.now.get(key)));
                }
            }
        }
        kept(nodes, a.get("RoleMap"), b.get("RoleMap"), 1);
        kept(nodes, a.get("ClassMap"), b.get("ClassMap"), 1);
        for (String name : List.of("ParentTree", "IDTree")) {
            String entries = name.equals("IDTree") ? "Names" : "Nums";
            List<Navigation.Entry> before = Navigation.treeEntries(old, a.get(name), entries);
            Map<Object, PdfObject> after = new HashMap<>();
            for (Navigation.Entry entry : Navigation.treeEntries(now, b.get(name), entries)) {
                after.putIfAbsent(key(entry.key()), entry.value());
            }
            graph.spend(before.size() + after.size());
            if (before.size() >= Navigation.MAX_ENTRIES) { // not all were read
                nodes.add(graph.compare(a.get(name), b.get(name)));
            }
            for (Navigation.Entry entry : before) {
                if (key(entry.key()) != null) {
                    nodes.add(graph.compare(entry.value(), after.get(entry.key())));
                }
            }
        }
        check(nodes, ChangeKind.STRUCTURE, "changed", "StructTreeRoot", null, false);
        if (added > 0) {
            check(List.of(graph.mark()), ChangeKind.STRUCTURE, "added", "StructTreeRoot", null, true, nodes);
        }
    }

    // -- the rest -----------------------------------------------------------------------

    private void compareDocument() {
        PdfDictionary before = old.getCatalog();
        PdfDictionary after = now.getCatalog();
        entry(before, after, "DSS", ChangeKind.VALIDATION_DATA, null, true);
        for (String key : List.of("Extensions", "Version")) { // which the other additions may need
            entry(before, after, key, ChangeKind.METADATA, null, true);
        }
        // Programs that fill in a form write when they did.
        entry(before, after, "Metadata", ChangeKind.METADATA, null, filling);
        entry(old.getTrailer(), now.getTrailer(), "Info", ChangeKind.METADATA, null, filling);
        Set<String> done = Set.of("AcroForm", "DSS", "Extensions", "Metadata", "Pages", "StructTreeRoot", "Type",
                "Version");
        for (String key : names(before, after)) {
            if (!done.contains(key)) {
                entry(before, after, key, ChangeKind.OTHER, null, false);
            }
        }
        entry(old.getTrailer(), now.getTrailer(), "Encrypt", ChangeKind.OTHER, null, false);
    }
}
