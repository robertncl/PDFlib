package io.github.robertncl.pdflib;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

/**
 * Takes out of the structure tree what repeats page content that a {@link Redactor} removed: the
 * words ({@link Redactor#WORDS}) of the elements it was in, and of those around them; the removed
 * annotations; and the originals of redacted forms.
 */
final class StructureRedactor {

    private static final int MAX_NODES = 1_000_000;

    /** A structure element being looked at: its dictionary, and its kids as they will be. */
    private static final class Element {
        PdfDictionary dictionary;
        final PdfReference ref; // null if it is no object of its own
        final Element parent;
        Integer page; // the object number of the page its content is on
        final List<Object> kids = new ArrayList<>(); // PdfObject, or Element for one that is no object of its own
        boolean touched; // whether something in it was removed
        boolean changed; // whether its kids changed

        Element(PdfDictionary dictionary, PdfReference ref, Element parent, Integer page) {
            this.dictionary = dictionary;
            this.ref = ref;
            this.parent = parent;
            this.page = page;
        }
    }

    private final PdfReader reader;
    private final Map<Integer, Redactor.Traces> pages;
    private final Redactor.Traces anywhere = new Redactor.Traces(); // those of all the pages
    private final Set<Integer> removed;
    private final Consumer<PdfObject> copied;
    private final Set<Integer> seen = new HashSet<>();
    private final List<Element> elements = new ArrayList<>();
    private int nodes;

    private StructureRedactor(PdfReader reader, Map<Integer, Redactor.Traces> pages, Set<Integer> removed,
            Consumer<PdfObject> copied) {
        this.reader = reader;
        this.pages = pages;
        this.removed = removed;
        this.copied = copied;
        for (Redactor.Traces traces : pages.values()) {
            anywhere.hitMarks.addAll(traces.hitMarks);
            traces.replaced.forEach(anywhere.replaced::putIfAbsent);
        }
    }

    /**
     * {@code pages} are the redacted pages, by object number, and {@code removed} the object numbers
     * of the annotations taken off them. {@code copied} counts what is copied of the file's objects.
     * Changed objects go to {@code replace}; returns a changed tree root that is no object of its
     * own, else null.
     */
    static PdfDictionary redact(PdfReader reader, Map<Integer, Redactor.Traces> pages, Set<Integer> removed,
            Consumer<PdfObject> copied, BiConsumer<PdfReference, PdfDictionary> replace) {
        PdfObject rootRef = reader.getCatalog().get("StructTreeRoot");
        if (!(reader.resolve(rootRef) instanceof PdfDictionary root)) {
            return null;
        }
        StructureRedactor tree = new StructureRedactor(reader, pages, removed, copied);
        PdfReference ref = rootRef instanceof PdfReference r ? r : null;
        if (ref != null) {
            tree.seen.add(ref.getNumber());
        }
        tree.visit(new Element(root, ref, null, null));
        tree.visitLost(root.get("ParentTree"));
        return tree.rewrite(replace);
    }

    private void count() {
        if (++nodes > MAX_NODES) {
            throw new PdfSyntaxException("the structure tree has more than " + MAX_NODES + " nodes: too many to redact");
        }
    }

    private static Integer number(PdfObject obj, Integer otherwise) {
        return obj instanceof PdfReference ref ? (Integer) ref.getNumber() : otherwise;
    }

    /** What redacting {@code page} left, or null; content that does not say its page may be on any. */
    private Redactor.Traces on(Integer page) {
        return page == null ? anywhere : pages.get(page);
    }

    private void visit(Element top) {
        Deque<Element> stack = new ArrayDeque<>(List.of(top));
        elements.add(top);
        while (!stack.isEmpty()) {
            Element element = stack.pop();
            element.page = number(element.dictionary.get("Pg"), element.page);
            PdfObject k = element.dictionary.get("K");
            if (k == null) {
                continue;
            }
            for (PdfObject item : reader.resolve(k) instanceof PdfArray array ? array.items() : List.of(k)) {
                count();
                PdfObject obj = reader.resolve(item);
                boolean hit = false;
                Object kid = item;
                if (obj instanceof PdfDictionary && !(item instanceof PdfReference)) {
                    copied.accept(obj); // an array that elements share is written with each of them
                }
                if (obj instanceof PdfInteger mcid) {
                    hit = isHit(on(element.page), 0, mcid.getValue());
                } else if (obj instanceof PdfDictionary d) {
                    String type = reader.resolve(d.get("Type")) instanceof PdfName name ? name.getValue() : "";
                    if (type.equals("MCR") || type.equals("OBJR")) {
                        boolean marked = type.equals("MCR");
                        String entry = marked ? "Stm" : "Obj";
                        int target = number(d.get(entry), 0);
                        Redactor.Traces traces = on(number(d.get("Pg"), element.page));
                        if (marked && reader.resolve(d.get("MCID")) instanceof PdfInteger mcid) {
                            hit = isHit(traces, target, mcid.getValue());
                        }
                        Optional<PdfReference> copy = traces != null ? traces.replaced.get(target) : null;
                        boolean gone = !marked && removed.contains(target);
                        if (!marked && (gone || copy != null)) {
                            hit = true;
                        }
                        if (copy != null || gone) {
                            element.changed = true;
                            kid = copy != null && copy.isPresent()
                                    ? new PdfDictionary(d.entries()).put(entry, copy.get()) : null;
                        }
                    } else {
                        PdfReference ref = item instanceof PdfReference r ? r : null;
                        if (ref == null || seen.add(ref.getNumber())) {
                            Element child = new Element(d, ref, element, element.page);
                            elements.add(child);
                            stack.push(child);
                            if (ref == null) {
                                kid = child;
                            }
                        }
                    }
                }
                if (kid != null) {
                    element.kids.add(kid);
                }
                for (Element up = hit ? element : null; up != null && !up.touched; up = up.parent) {
                    up.touched = true;
                }
            }
        }
    }

    private static boolean isHit(Redactor.Traces traces, int form, long mcid) {
        return traces != null && traces.hitMarks.contains(new TextExtractor.Mark(form, mcid));
    }

    /** Looks at elements the tree has lost, that the parent tree still leads to. */
    private void visitLost(PdfObject parentTree) {
        Deque<PdfObject> trees = new ArrayDeque<>();
        List<PdfReference> lost = new ArrayList<>();
        Set<Integer> arrays = new HashSet<>(); // of those, by object number
        if (parentTree != null) {
            trees.push(parentTree);
        }
        while (!trees.isEmpty()) {
            PdfObject entry = trees.pop();
            count();
            if (entry instanceof PdfReference ref && !seen.add(ref.getNumber())) {
                continue;
            }
            if (!(reader.resolve(entry) instanceof PdfDictionary node)) {
                continue;
            }
            if (reader.resolve(node.get("Kids")) instanceof PdfArray kids) {
                for (PdfObject kid : kids) {
                    count();
                    trees.push(kid);
                }
            }
            if (reader.resolve(node.get("Nums")) instanceof PdfArray nums) {
                for (PdfObject item : nums) {
                    count();
                    if (reader.resolve(item) instanceof PdfArray owners) {
                        if (item instanceof PdfReference ref && !arrays.add(ref.getNumber())) {
                            continue;
                        }
                        owners.forEach(owner -> {
                            if (owner instanceof PdfReference ref) {
                                lost.add(ref);
                            }
                        });
                    } else if (item instanceof PdfReference ref) {
                        lost.add(ref);
                    }
                }
            }
        }
        for (PdfReference ref : lost) {
            count();
            if (!seen.contains(ref.getNumber()) && reader.resolve(ref) instanceof PdfDictionary d) {
                seen.add(ref.getNumber());
                visit(new Element(d, ref, null, null));
            }
        }
    }

    private PdfDictionary rewrite(BiConsumer<PdfReference, PdfDictionary> replace) {
        PdfDictionary root = null;
        for (int i = elements.size() - 1; i >= 0; i--) { // kids before the elements they are in
            Element element = elements.get(i);
            if (!element.touched && !element.changed) {
                continue;
            }
            PdfDictionary d = element.touched ? Redactor.withoutWords(element.dictionary)
                    : new PdfDictionary(element.dictionary.entries());
            if (element.touched && d.containsKey("A")) {
                copied.accept(reader.resolve(d.get("A")));
                PdfObject attributes = withoutDescribed(d.get("A"));
                if (attributes == null) {
                    d.remove("A");
                } else {
                    d.put("A", attributes);
                }
            }
            PdfArray kids = new PdfArray();
            for (Object kid : element.kids) {
                kids.add(kid instanceof Element e ? e.dictionary : (PdfObject) kid);
            }
            if (kids.size() == 0) {
                d.remove("K");
            } else {
                d.put("K", kids.size() == 1 ? kids.get(0) : kids);
            }
            element.dictionary = d;
            if (element.ref != null) {
                replace.accept(element.ref, d);
            } else if (element.parent != null) {
                element.parent.changed = true;
            } else {
                root = d;
            }
        }
        return root;
    }

    /**
     * An element's attributes (14.7.5) without a table's summary, a field's description and user
     * properties, which can repeat its content; null if none are left.
     */
    private PdfObject withoutDescribed(PdfObject a) {
        PdfArray array = reader.resolve(a) instanceof PdfArray items ? items : null;
        PdfArray kept = new PdfArray();
        for (PdfObject item : array != null ? array.items() : List.of(a)) {
            PdfObject value = reader.resolve(item);
            if (value instanceof PdfStream stream) {
                value = stream.getDictionary();
            }
            if (value instanceof PdfDictionary d) {
                if (new PdfName("UserProperties").equals(reader.resolve(d.get("O")))) {
                    continue;
                }
                if (d.containsKey("Summary") || d.containsKey("Desc")) {
                    PdfDictionary copy = new PdfDictionary(d.entries());
                    copy.remove("Summary");
                    copy.remove("Desc");
                    kept.add(copy);
                    continue;
                }
            }
            kept.add(item);
        }
        return array != null ? kept : kept.size() == 0 ? null : kept.get(0);
    }
}
