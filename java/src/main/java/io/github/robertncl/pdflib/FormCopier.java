package io.github.robertncl.pdflib;

import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.Predicate;
import java.util.regex.Pattern;

/**
 * The form fields of one document that go into a new one with the pages they are on. Internal: used by
 * {@link Assembler}.
 *
 * <p>A field (ISO 32000-1:2008, 12.7.3) is copied if one of its widgets is on a copied page, with the fields
 * above it and with only those of its widgets. Fields at the top of two documents may have the same name; the
 * later one gets a new name, or the two would be one field (12.7.3.2). Their fonts come along, and what they
 * took from the form dictionary itself (12.7.2) is written in them.
 *
 * <p>A signature that is already made covers the document it was made in, so its field is not copied: the page
 * shows its picture only.
 */
final class FormCopier {

    private static final int MAX_DEPTH = 64;
    private static final int MAX_NODES = 100_000;
    private static final int MAX_KIDS = 5 * MAX_NODES; // counting an array of kids for every field that names it
    // In bytes. Longer names are not compared and longer default appearances not copied from the form: many
    // fields may share one.
    private static final int MAX_TEXT = 1000;
    private static final Set<PdfName> NOT_FIELDS = Set.of(new PdfName("Page"), new PdfName("Pages"), new PdfName("Catalog"));
    private static final PdfName SIGNATURE = new PdfName("Sig");
    private static final PdfName BUTTON = new PdfName("Btn");
    private static final Pattern WHITESPACE = Pattern.compile("[\\x00\\t\\n\\x0c\\r ]+"); // white-space characters (7.2.2)
    private static final Set<String> FIELD_KEYS = Set.of("FT", "T", "TU", "TM", "Ff", "V", "DV", "Lock", "SV"); // not of a widget itself
    private static final Set<String> WIDGET_KEYS = Set.of("MK", "H", "DA", "Q", "DR", "A", "AA"); // not of other annotations that are only seen

    /**
     * A field, or a widget of one: the number of its object, or null; its parent's index, or null; its place in
     * the parent's kids; how many entries its own array of kids has; its type (FT) and whether it has a value,
     * its own or inherited.
     */
    private record Node(PdfDictionary dictionary, Integer number, Integer parent, int place, int kids, PdfObject type,
            boolean filled) {

        boolean signed() {
            return filled && SIGNATURE.equals(type);
        }
    }

    /** The form of a document, read once however many documents its pages go to. */
    static final class Tree {

        private record Pending(PdfObject item, Integer parent, int place, int depth) {
        }

        private final PdfReader reader;
        private final List<Node> nodes = new ArrayList<>(); // each before its kids, in the order of the form
        private final Map<Integer, Integer> index = new HashMap<>(); // in nodes, by object number
        private final Map<Integer, Integer> calculated = new HashMap<>(); // places in the calculation order, by index in nodes
        private final PdfDictionary fonts;
        private final PdfObject appearance;
        private final PdfObject align;
        private final boolean needAppearances;
        private final Map<PdfString, String> names = new IdentityHashMap<>(); // fonts by default appearance

        Tree(PdfReader reader) {
            this.reader = reader;
            PdfDictionary form = reader.resolve(reader.getCatalog().get("AcroForm")) instanceof PdfDictionary acro
                    ? acro : new PdfDictionary();
            fonts = reader.resolve(form.get("DR")) instanceof PdfDictionary resources
                    && reader.resolve(resources.get("Font")) instanceof PdfDictionary f ? f : new PdfDictionary();
            appearance = reader.resolve(form.get("DA"));
            align = reader.resolve(form.get("Q"));
            needAppearances = reader.resolve(form.get("NeedAppearances")) instanceof PdfBoolean b && b.getValue();
            read(form);
            if (!nodes.isEmpty() && reader.resolve(form.get("CO")) instanceof PdfArray order) {
                for (int place = 0; place < order.size(); place++) {
                    if (order.get(place) instanceof PdfReference ref && index.containsKey(ref.getNumber())) {
                        calculated.putIfAbsent(index.get(ref.getNumber()), place);
                    }
                }
            }
        }

        private void read(PdfDictionary form) {
            if (!(reader.resolve(form.get("Fields")) instanceof PdfArray fields)) {
                return;
            }
            long kidsRead = fields.size();
            Deque<Pending> stack = new ArrayDeque<>();
            for (int place = fields.size() - 1; place >= 0; place--) {
                stack.push(new Pending(fields.get(place), null, place, 0));
            }
            while (!stack.isEmpty() && nodes.size() < MAX_NODES) {
                Pending next = stack.pop();
                Integer number = next.item() instanceof PdfReference ref ? ref.getNumber() : null;
                if ((number != null && index.containsKey(number)) || !(reader.resolve(next.item()) instanceof PdfDictionary d)
                        || (d.get("Type") instanceof PdfName type && NOT_FIELDS.contains(type))) {
                    continue;
                }
                Node above = next.parent() != null ? nodes.get(next.parent()) : null;
                PdfObject type = d.containsKey("FT") ? reader.resolve(d.get("FT")) : above != null ? above.type() : null;
                boolean filled = d.containsKey("V") ? reader.resolve(d.get("V")) != PdfNull.INSTANCE
                        : above != null && above.filled();
                PdfArray kids = reader.resolve(d.get("Kids")) instanceof PdfArray array ? array : new PdfArray();
                kidsRead += kids.size();
                if (kidsRead > MAX_KIDS) {
                    break;
                }
                if (number != null) {
                    index.put(number, nodes.size());
                }
                if (next.depth() + 1 < MAX_DEPTH) {
                    for (int i = kids.size() - 1; i >= 0; i--) {
                        stack.push(new Pending(kids.get(i), nodes.size(), i, next.depth() + 1));
                    }
                }
                nodes.add(new Node(d, number, next.parent(), next.place(), kids.size(), type, filled));
            }
        }

        /** The resource name of the font in a default appearance string (12.7.3.3), or null. */
        private String fontName(PdfObject appearance) {
            if (!(appearance instanceof PdfString text) || text.getValue().length > MAX_TEXT) {
                return null;
            }
            if (!names.containsKey(text)) {
                List<String> tokens = tokens(text);
                int at = fontAt(tokens);
                names.put(text, at >= 0 ? name(tokens.get(at)) : null);
            }
            return names.get(text);
        }
    }

    private static List<String> tokens(PdfString appearance) {
        String text = new String(appearance.getValue(), StandardCharsets.ISO_8859_1);
        return new ArrayList<>(Arrays.stream(WHITESPACE.split(text)).filter(t -> !t.isEmpty()).toList());
    }

    /** Where the name of the font is: {@code /Name size Tf}, the last if there are more; -1 if there is none. */
    private static int fontAt(List<String> tokens) {
        for (int i = tokens.size() - 1; i > 1; i--) {
            if (tokens.get(i).equals("Tf") && tokens.get(i - 2).startsWith("/")) {
                return i - 2;
            }
        }
        return -1;
    }

    /** The name a word of a default appearance string is, or null. */
    static String name(String token) {
        try {
            return new Parser(token.getBytes(StandardCharsets.ISO_8859_1)).parseObject() instanceof PdfName name
                    ? name.getValue() : null;
        } catch (PdfException e) {
            return null;
        }
    }

    /** A page to copy, and whether its fields are kept. */
    record FormPage(PdfDictionary page, boolean forms) {
    }

    private final PdfReader reader;
    private final PageCopier copier;
    private final Tree tree;
    private final TreeSet<Integer> kept = new TreeSet<>();
    private final Set<Integer> shown = new HashSet<>(); // widgets on pages that are copied without their fields
    private final List<Integer> top = new ArrayList<>();
    private final TreeMap<Integer, List<Integer>> kids = new TreeMap<>();
    private final Map<Integer, PdfReference> above = new LinkedHashMap<>(); // the fields that have kids, written when the pages are
    private final Map<Integer, Map<String, PdfObject>> changes = new HashMap<>(); // what is different in the copies

    private FormCopier(Merged form, PdfReader reader, PageCopier copier, List<FormPage> pages) {
        this.reader = reader;
        this.copier = copier;
        tree = reader.formTree();
        List<Map<PdfArray, Boolean>> read = List.of(new IdentityHashMap<>(), new IdentityHashMap<>()); // pages can share the array
        for (FormPage page : pages) {
            if (tree.nodes.isEmpty() || !(reader.resolve(page.page().get("Annots")) instanceof PdfArray annots)
                    || read.get(page.forms() ? 1 : 0).put(annots, true) != null) {
                continue;
            }
            for (PdfObject item : annots) {
                Integer i = item instanceof PdfReference ref ? tree.index.get(ref.getNumber()) : null;
                if (i != null && !page.forms()) {
                    shown.add(i);
                    continue;
                }
                while (i != null && !tree.nodes.get(i).signed() && kept.add(i)) {
                    i = tree.nodes.get(i).parent();
                }
            }
        }
        for (int i : kept) {
            Integer parent = tree.nodes.get(i).parent();
            (parent == null ? top : kids.computeIfAbsent(parent, k -> new ArrayList<>())).add(i);
        }
        for (int i : kids.keySet()) {
            above.put(i, copier.registerObject(tree.nodes.get(i).number()));
        }
        rename(form);
        useFonts(form);
        kids.forEach((i, own) -> {
            if (BUTTON.equals(tree.nodes.get(i).type()) && tree.nodes.get(i).kids() != own.size()) {
                keepOptions(i, own);
            }
        });
    }

    private void change(int i, String key, PdfObject value) {
        changes.computeIfAbsent(i, k -> new LinkedHashMap<>()).put(key, value);
    }

    /** New names for the fields at the top that are called as one of another document. */
    private void rename(Merged form) {
        Map<Integer, String> names = new LinkedHashMap<>();
        for (int i : top) {
            if (reader.resolve(tree.nodes.get(i).dictionary().get("T")) instanceof PdfString name
                    && name.getValue().length <= MAX_TEXT) {
                names.put(i, name.toText());
            }
        }
        Set<String> own = new HashSet<>(names.values());
        Map<String, PdfString> renamed = new HashMap<>();
        Set<String> added = new HashSet<>();
        names.forEach((i, text) -> {
            if (form.names.contains(text)) {
                change(i, "T", renamed.computeIfAbsent(text, t -> {
                    String name = free(t, form.lastNames, form.names::contains, own::contains);
                    added.add(name);
                    return PdfString.text(name);
                }));
            }
        });
        form.names.addAll(own);
        form.names.addAll(added);
    }

    /** The fonts of the kept fields, and what fields at the top took from the form dictionary. */
    private void useFonts(Merged form) {
        Map<String, String> names = new HashMap<>(); // in the result, by the name here
        Map<PdfObject, PdfString> appearances = new IdentityHashMap<>(); // changed ones
        for (int i : kept) {
            Node node = tree.nodes.get(i);
            PdfObject appearance = reader.resolve(node.dictionary().get("DA"));
            if (node.parent() == null) {
                if (appearance == PdfNull.INSTANCE && tree.appearance instanceof PdfString text && text.getValue().length <= MAX_TEXT) {
                    appearance = text;
                    change(i, "DA", text);
                }
                if (!node.dictionary().containsKey("Q") && (tree.align instanceof PdfInteger || form.aligned)) {
                    change(i, "Q", tree.align instanceof PdfInteger ? tree.align : new PdfInteger(0));
                }
            }
            String name = tree.fontName(appearance);
            if (name == null || !tree.fonts.containsKey(name)) {
                continue;
            }
            String to = names.computeIfAbsent(name, n -> form.font(n, this));
            if (!to.equals(name)) {
                change(i, "DA", appearances.computeIfAbsent(appearance, old -> {
                    List<String> tokens = tokens((PdfString) old);
                    tokens.set(fontAt(tokens), new String(new PdfName(to).toBytes(), StandardCharsets.ISO_8859_1));
                    return new PdfString(String.join(" ", tokens).getBytes(StandardCharsets.ISO_8859_1));
                }));
            }
        }
    }

    /**
     * The options of a button that loses widgets. They are in the order of its widgets, and the widgets' states
     * may be called by their place in it (12.7.4.2.3, 12.7.4.2.4): 0, 1 and so on.
     */
    private void keepOptions(int i, List<Integer> kids) {
        Node node = tree.nodes.get(i);
        List<Node> widgets = kids.stream().map(tree.nodes::get).toList();
        if (!(reader.resolve(node.dictionary().get("Opt")) instanceof PdfArray options) || options.size() != node.kids()) {
            return;
        }
        // Buttons may share the array. A long option is not copied for each: they keep the whole array.
        List<PdfObject> own = widgets.stream().map(widget -> options.get(widget.place())).toList();
        if (!own.stream().allMatch(o -> o instanceof PdfReference || (o instanceof PdfString s && s.getValue().length <= MAX_TEXT))) {
            return;
        }
        change(i, "Opt", new PdfArray(own));
        Map<String, String> names = new HashMap<>();
        for (int place = 0; place < widgets.size(); place++) {
            names.put(String.valueOf(widgets.get(place).place()), String.valueOf(place));
        }
        List<PdfDictionary> looks = new ArrayList<>();
        for (Node widget : widgets) {
            PdfDictionary look = widgetLook(widget, names);
            if (look == null) {
                return; // the states are called otherwise
            }
            looks.add(look);
        }
        for (int k = 0; k < widgets.size(); k++) {
            change(kids.get(k), "AP", looks.get(k));
            if (reader.resolve(widgets.get(k).dictionary().get("AS")) instanceof PdfName state && names.containsKey(state.getValue())) {
                change(kids.get(k), "AS", new PdfName(names.get(state.getValue())));
            }
        }
        for (String key : List.of("V", "DV")) {
            if (reader.resolve(node.dictionary().get(key)) instanceof PdfName value) {
                change(i, key, new PdfName(names.getOrDefault(value.getValue(), "Off"))); // the chosen one may be left out
            }
        }
    }

    /**
     * The widget's appearances with the new names of its states, or null if it has no state called by its place,
     * or more than a button needs: many widgets may share them.
     */
    private PdfDictionary widgetLook(Node widget, Map<String, String> names) {
        if (!(reader.resolve(widget.dictionary().get("AP")) instanceof PdfDictionary look) || look.size() > 3) {
            return null;
        }
        PdfDictionary out = new PdfDictionary();
        for (var entry : look.entries().entrySet()) {
            if (!List.of("N", "R", "D").contains(entry.getKey())) {
                return null;
            }
            if (!(reader.resolve(entry.getValue()) instanceof PdfDictionary states)) {
                if (!(entry.getValue() instanceof PdfReference)) {
                    return null;
                }
                out.put(entry.getKey(), entry.getValue()); // a stream
                continue;
            }
            PdfDictionary renamed = new PdfDictionary();
            for (var state : states.entries().entrySet()) {
                if (states.size() > 2 || !(state.getValue() instanceof PdfReference) || state.getKey().length() > MAX_TEXT) {
                    return null;
                }
                renamed.put(names.getOrDefault(state.getKey(), state.getKey()), state.getValue());
            }
            out.put(entry.getKey(), renamed);
        }
        return reader.resolve(look.get("N")) instanceof PdfDictionary normal && normal.containsKey(String.valueOf(widget.place()))
                ? out : null;
    }

    /** Whether the object is a field, or a widget, that is not copied. */
    boolean leftOut(int number) {
        Integer i = tree.index.get(number);
        return i != null && !kept.contains(i) && !shown.contains(i) && !tree.nodes.get(i).signed();
    }

    /** The copy of a widget on a copied page, or null if the object is none. */
    PdfObject copyWidget(int number) {
        Integer i = tree.index.get(number);
        return i == null ? null : copy(i);
    }

    private PdfObject copy(int i) {
        Node node = tree.nodes.get(i);
        PdfDictionary d = new PdfDictionary();
        boolean picture = node.signed() && hasPicture(node.dictionary());
        node.dictionary().entries().forEach((key, value) -> {
            if (!key.equals("Kids") && !key.equals("Parent") && !(node.signed() && FIELD_KEYS.contains(key))
                    && !(picture && WIDGET_KEYS.contains(key))) {
                d.put(key, value);
            }
        });
        if (picture) { // it has no field any more, and some viewers do not draw a widget without one
            d.put("Subtype", new PdfName("Stamp"));
        }
        changes.getOrDefault(i, Map.of()).forEach(d::put);
        PdfDictionary copy = (PdfDictionary) copier.copyDirect(d);
        if (kept.contains(i)) {
            if (node.parent() != null) {
                copy.put("Parent", above.get(node.parent()));
            }
            if (kids.containsKey(i)) {
                copy.put("Kids", new PdfArray(references(kids.get(i))));
            }
        }
        return copy;
    }

    /** Whether the widget of a signature shows something: a stamp without an appearance is drawn as a viewer likes. */
    private boolean hasPicture(PdfDictionary widget) {
        PdfReader reader = tree.reader;
        return reader.resolve(widget.get("AP")) instanceof PdfDictionary look && reader.resolve(look.get("N")) instanceof PdfStream;
    }

    private List<PdfReference> references(Collection<Integer> nodes) {
        List<PdfReference> out = new ArrayList<>();
        for (int i : nodes) {
            PdfReference ref = above.containsKey(i) ? above.get(i) : copier.copyOf(tree.nodes.get(i).number());
            if (ref != null) {
                out.add(ref);
            }
        }
        return out;
    }

    /** {@code name} with the first number, from 2, that neither the result nor the document has. */
    static String free(String name, Map<String, Integer> last, Predicate<String> taken, Predicate<String> own) {
        int number = last.getOrDefault(name, 1) + 1;
        while (taken.test(name + "_" + number) || own.test(name + "_" + number)) {
            number++;
        }
        last.put(name, number);
        return name + "_" + number;
    }

    /** What a font without a program or widths of its own looks like (9.6.2), or null for any other font. */
    private static List<PdfObject> look(PdfReader reader, PdfObject font) {
        if (!(reader.resolve(font) instanceof PdfDictionary d) || List.of("FontDescriptor", "DescendantFonts", "CharProcs",
                "Widths", "ToUnicode").stream().anyMatch(d::containsKey)) {
            return null;
        }
        List<PdfObject> look = new ArrayList<>(List.of(reader.resolve(d.get("Subtype")), reader.resolve(d.get("BaseFont"))));
        PdfObject encoding = reader.resolve(d.get("Encoding"));
        if (encoding instanceof PdfDictionary e) {
            look.add(reader.resolve(e.get("BaseEncoding")));
            PdfObject differences = reader.resolve(e.get("Differences"));
            if (differences instanceof PdfArray items) {
                items.forEach(item -> look.add(reader.resolve(item)));
            } else {
                look.add(differences);
            }
        } else {
            look.add(encoding);
        }
        return look.stream().allMatch(o -> o == PdfNull.INSTANCE || o instanceof PdfName || o instanceof PdfInteger) ? look : null;
    }

    /** The form of the result, made of those of the documents that its pages are from. */
    static final class Merged {

        private record Font(Tree tree, String name) {
        }

        private record NewFont(FormCopier source, String name) {
        }

        private final Forms.Objects writer;
        private final List<FormCopier> sources = new ArrayList<>();
        private final Set<String> names = new HashSet<>(); // of the fields at the top
        private final Map<String, Integer> lastNames = new HashMap<>(); // the number last given to a name
        private final Map<String, Integer> lastFonts = new HashMap<>();
        private final Map<String, Font> fonts = new HashMap<>(); // each one's document and its name there
        private final Map<String, NewFont> newFonts = new LinkedHashMap<>(); // those of them that are copied
        private boolean aligned; // the form has an alignment for all fields that have none

        Merged(Forms.Objects writer) {
            this.writer = writer;
        }

        /** Says that the fields join those of a document, and new ones with the names {@code others}. */
        void join(Tree tree, Set<String> others) {
            names.addAll(others);
            for (Node node : tree.nodes) {
                if (node.parent() == null && tree.reader.resolve(node.dictionary().get("T")) instanceof PdfString name
                        && name.getValue().length <= MAX_TEXT) {
                    names.add(name.toText());
                }
            }
            tree.fonts.keySet().forEach(name -> fonts.put(name, new Font(tree, name)));
            aligned = tree.align instanceof PdfInteger;
        }

        boolean isEmpty() {
            return sources.isEmpty();
        }

        /** The fields on {@code pages}, before these are copied. */
        void add(PdfReader reader, PageCopier copier, List<FormPage> pages) {
            FormCopier source = new FormCopier(this, reader, copier, pages);
            copier.setFields(source);
            sources.add(source);
        }

        /** The name in the result for a font of a document. Documents share a standard font. */
        private String font(String name, FormCopier source) {
            Font other = fonts.get(name);
            String to = name;
            if (other != null) {
                List<PdfObject> look = look(source.reader, source.tree.fonts.get(name));
                if (other.tree() == source.tree && other.name().equals(name)
                        || look != null && look.equals(look(other.tree().reader, other.tree().fonts.get(other.name())))) {
                    return name;
                }
                to = free(name, lastFonts, fonts::containsKey, source.tree.fonts::containsKey);
            }
            fonts.put(to, new Font(source.tree, name));
            newFonts.put(to, new NewFont(source, name));
            return to;
        }

        /** Writes the fields when the pages are copied. Returns the form dictionary, or null if there are no fields. */
        PdfReference write() {
            PdfDictionary form = writeFields();
            return form == null ? null : writer.add(form);
        }

        /** As {@link #write}, for a form dictionary that the caller writes. */
        PdfDictionary writeFields() {
            PdfArray fields = new PdfArray();
            PdfArray order = new PdfArray();
            boolean signatures = false;
            boolean needAppearances = false;
            for (FormCopier source : sources) {
                if (source.kept.isEmpty()) {
                    continue;
                }
                source.above.forEach((i, ref) -> writer.set(ref, source.copy(i)));
                source.references(source.top).forEach(fields::add);
                Map<Integer, Integer> calculated = source.tree.calculated;
                if (!calculated.isEmpty()) {
                    source.references(source.kept.stream().filter(calculated::containsKey)
                            .sorted(java.util.Comparator.comparing(calculated::get)).toList()).forEach(order::add);
                }
                signatures |= source.kept.stream().anyMatch(i -> SIGNATURE.equals(source.tree.nodes.get(i).type()));
                needAppearances |= source.tree.needAppearances;
            }
            if (fields.size() == 0) {
                return null;
            }
            PdfDictionary form = new PdfDictionary().put("Fields", fields);
            if (!newFonts.isEmpty()) {
                PdfDictionary d = new PdfDictionary();
                newFonts.forEach((name, font) ->
                        d.put(name, font.source().copier.copyDirect(font.source().tree.fonts.get(font.name()))));
                form.put("DR", new PdfDictionary().put("Font", d));
            }
            sources.forEach(source -> source.copier.drain());
            if (order.size() > 0) {
                form.put("CO", order);
            }
            if (needAppearances) {
                form.put("NeedAppearances", true);
            }
            if (signatures) {
                form.put("SigFlags", 1); // SignaturesExist (Table 219)
            }
            return form;
        }
    }
}
