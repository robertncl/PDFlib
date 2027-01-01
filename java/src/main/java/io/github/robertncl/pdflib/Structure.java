package io.github.robertncl.pdflib;

import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * Tagged PDF (ISO 32000-1 14.7 and 14.8): the structure tree, which gives a document's content its
 * reading order and its roles. In a tagged {@link Document}, each drawing call becomes one structure
 * element, in the order of the calls: text a paragraph ({@code P}), an image a {@code Figure}, a
 * table a {@code Table} of {@code TR} rows of {@code TH} and {@code TD} cells. Lines and rectangles
 * are artifacts, and so are table borders and the header rows repeated on later pages. Links, other
 * annotations and form fields are each held by a {@code Link}, {@code Annot} or {@code Form} element.
 */
final class Structure {

    /** The standard structure types (14.8.4), which need no role map. */
    static final Set<String> STANDARD_TYPES = Set.of(
            "Document", "Part", "Art", "Sect", "Div", "BlockQuote", "Caption", "TOC", "TOCI", "Index", "NonStruct",
            "Private", "P", "H", "H1", "H2", "H3", "H4", "H5", "H6", "L", "LI", "Lbl", "LBody", "Table", "TR", "TH",
            "TD", "THead", "TBody", "TFoot", "Span", "Quote", "Note", "Reference", "BibEntry", "Code", "Link", "Annot",
            "Ruby", "RB", "RT", "RP", "Warichu", "WT", "WP", "Figure", "Formula", "Form");

    private Structure() {
    }

    static void checkTag(String tag, Map<String, String> roles, boolean artifact) {
        if (tag == null || !(STANDARD_TYPES.contains(tag) || roles.containsKey(tag) || (artifact && tag.equals("Artifact")))) {
            throw new IllegalArgumentException("'" + tag + "' is not a standard structure type (14.8.4)"
                    + (artifact ? " or Artifact" : "") + "; give a type of your own a role with addRole");
        }
    }

    /** Marked content on a page: its MCID. */
    record Content(Page page, int mcid) {
    }

    /**
     * An annotation's place in the structure tree: a kid of an element that refers to the annotation
     * (an object reference, 14.7.4.3).
     */
    static final class Place {
        final Page page;

        Place(Page page) {
            this.page = page;
        }
    }

    /**
     * The place in the structure tree of an annotation being added to {@code page}, or null if its
     * document is not tagged: in {@code element}, or if that is null in the {@code tag} element open
     * now, or in a new one. A {@code Form} or {@code Annot} holds one annotation; a {@code Link} may
     * hold several, for text on several lines.
     */
    static Place place(Page page, String tag, Element element) {
        Tags tags = page.owner().tags();
        if (!tags.on) {
            return null;
        }
        if (element == null) {
            element = page.marked != null ? page.marked : tags.current();
            if (!element.role.equals(tag)
                    || (!tag.equals("Link") && element.kids.stream().anyMatch(kid -> kid instanceof Place))) {
                element = new Element(tag, element, null, null);
            }
        }
        Place made = new Place(page);
        element.kids.add(made);
        return made;
    }

    /**
     * The annotations in the structure tree as they are written: their keys in the parent tree
     * (StructParent), after those of the pages, and references.
     */
    static final class AnnotationKeys {
        record Written(int key, PdfReference ref) {
        }

        int next;
        final Map<Place, Written> written = new IdentityHashMap<>();

        AnnotationKeys(int first) {
            next = first;
        }

        /** Adds {@code annotation}, with its key if it has a place. */
        PdfReference write(Place place, PdfDictionary annotation, java.util.function.Function<PdfObject, PdfReference> add) {
            if (place == null) {
                return add.apply(annotation);
            }
            int key = next++;
            annotation.put("StructParent", key);
            PdfReference ref = add.apply(annotation);
            written.put(place, new Written(key, ref));
            return ref;
        }
    }

    /** A structure element: its type, parent, and kids, which are elements, marked content or annotations' places. */
    static final class Element {
        final String tag;
        String role; // the standard type it stands for
        final Element parent;
        final List<Object> kids = new ArrayList<>();
        final String alt;
        final Map<String, Object> attributes;

        Element(String tag, Element parent, String alt, Map<String, Object> attributes) {
            this.tag = tag;
            this.role = tag;
            this.parent = parent;
            this.alt = alt;
            this.attributes = attributes;
            if (parent != null) {
                parent.kids.add(this);
            }
        }
    }

    /** What a document and an editor share: whether they are tagged, and the elements made so far. */
    static final class Tags {
        boolean on;
        final Element root = new Element("Document", null, null, null); // the element everything is in
        final java.util.ArrayDeque<Element> groups = new java.util.ArrayDeque<>(); // open now
        final Map<String, String> roles = new LinkedHashMap<>(); // structure types of its own -> standard types

        Element current() {
            return groups.isEmpty() ? root : groups.peek();
        }

        String role(String tag) {
            return roles.getOrDefault(tag, tag);
        }

        void addRole(String name, String role) {
            if (name == null || name.isEmpty() || STANDARD_TYPES.contains(name) || name.equals("Artifact")) {
                throw new IllegalArgumentException("a structure type of your own needs a name that is not a standard one");
            }
            if (role == null || !STANDARD_TYPES.contains(role)) {
                throw new IllegalArgumentException("'" + role + "' is not a standard structure type (14.8.4)");
            }
            if (!roles.getOrDefault(name, role).equals(role)) {
                throw new IllegalArgumentException("'" + name + "' has the role '" + roles.get(name) + "' already");
            }
            roles.put(name, role);
        }

        StructureGroup group(String tag, String alt) {
            if (!on) {
                throw new IllegalStateException("the document is not tagged; call setTagged first");
            }
            checkTag(tag, roles, false);
            Element element = new Element(tag, current(), alt, null);
            element.role = role(tag);
            groups.push(element);
            return new StructureGroup(groups, element);
        }

        /** Throws IllegalStateException if a group, or marked content on a page, is still open. */
        void checkOpen(java.util.Collection<? extends Page> pages) {
            if (!groups.isEmpty()) {
                throw new IllegalStateException("a structure group is still open; close it first");
            }
            if (pages.stream().anyMatch(page -> page.marking)) {
                throw new IllegalStateException("marked content is still open on a page; close it first");
            }
        }
    }

    /** Whether drawing on {@code page} now makes structure elements. */
    static boolean tagging(Page page) {
        return page.owner().tags().on && !page.marking;
    }

    static boolean begin(Page page, String tag) {
        return begin(page, tag, null, null, null);
    }

    /**
     * Opens marked content for a new element of {@code tag} (or an artifact) on {@code page}, if
     * its document is tagged and nothing is being marked already. Returns whether something was
     * opened; the caller ends it with {@link #end}.
     */
    static boolean begin(Page page, String tag, String alt, Map<String, Object> attributes, Element parent) {
        if (!tagging(page)) {
            return false;
        }
        page.marking = true;
        if (tag.equals("Artifact")) {
            page.getContent().beginMarkedContent("Artifact");
            return true;
        }
        Element element = new Element(tag, parent != null ? parent : page.owner().tags().current(), alt,
                attributes);
        element.role = page.owner().tags().role(tag);
        int mcid = page.nextMcid++;
        element.kids.add(new Content(page, mcid));
        page.marked = element;
        page.getContent().beginMarkedContent(tag, mcid);
        return true;
    }

    /**
     * Opens marked content on {@code page} that is one more part of {@code element}, made earlier
     * (a paragraph that goes on over lines and pages), if drawing on the page is tagged.
     */
    static boolean beginPart(Page page, Element element) {
        if (!tagging(page)) {
            return false;
        }
        page.marking = true;
        int mcid = page.nextMcid++;
        element.kids.add(new Content(page, mcid));
        page.marked = element;
        page.getContent().beginMarkedContent(element.tag, mcid);
        return true;
    }

    static void end(Page page, boolean opened) {
        if (opened) {
            page.marking = false;
            page.marked = null;
            page.getContent().endMarkedContent();
        }
    }

    /** {@code root} and all in it, each before its kids; without recursion, as groups may nest deeply. */
    static List<Element> preorder(Element root) {
        List<Element> out = new ArrayList<>();
        java.util.ArrayDeque<Element> stack = new java.util.ArrayDeque<>(List.of(root));
        while (!stack.isEmpty()) {
            Element element = stack.pop();
            out.add(element);
            for (int i = element.kids.size() - 1; i >= 0; i--) {
                if (element.kids.get(i) instanceof Element e) {
                    stack.push(e);
                }
            }
        }
        return out;
    }

    /**
     * Writes {@code elements}, whose references (and those of the elements they are in) are in
     * {@code refs}. Their entries in the parent tree go to {@code nums}, and those of notes in the ID
     * tree to {@code notes}, if {@code noteIds}. {@code streams} are the forms that content drawn on a
     * page being edited is in.
     */
    static void writeElements(List<Element> elements, Map<Element, PdfReference> refs,
            java.util.function.BiConsumer<PdfReference, PdfObject> set, Map<Page, PdfReference> pageRefs,
            Map<Page, Integer> parentKeys, AnnotationKeys annotations, boolean noteIds,
            Map<Page, PdfReference> streams, PdfArray nums, PdfArray notes) {
        Map<Integer, Map<Integer, PdfReference>> byMcid = new TreeMap<>(); // parent tree key -> MCID -> element
        Map<Integer, PdfReference> byKey = new TreeMap<>(); // an annotation's parent tree key -> element
        for (Element element : elements) {
            PdfDictionary d = new PdfDictionary()
                    .put("Type", new PdfName("StructElem"))
                    .put("S", new PdfName(element.tag))
                    .put("P", refs.get(element.parent));
            if (noteIds && element.role.equals("Note")) { // in the order of the names, as the tree must be
                PdfString id = new PdfString(String.format(Locale.ROOT, "note-%08d", notes.size() / 2 + 1)
                        .getBytes(java.nio.charset.StandardCharsets.US_ASCII));
                d.put("ID", id);
                notes.add(id);
                notes.add(refs.get(element));
            }
            Page pg = null;
            for (Object kid : element.kids) {
                if (kid instanceof Content c) {
                    pg = c.page();
                    break;
                }
            }
            if (pg != null) {
                d.put("Pg", pageRefs.get(pg));
            }
            PdfArray kids = new PdfArray();
            for (Object kid : element.kids) {
                if (kid instanceof Element e) {
                    kids.add(refs.get(e));
                    continue;
                }
                if (kid instanceof Place p) {
                    AnnotationKeys.Written annotation = annotations.written.get(p);
                    byKey.put(annotation.key(), refs.get(element));
                    kids.add(new PdfDictionary().put("Type", new PdfName("OBJR")).put("Pg", pageRefs.get(p.page))
                            .put("Obj", annotation.ref()));
                    continue;
                }
                Content c = (Content) kid;
                byMcid.computeIfAbsent(parentKeys.get(c.page()), k -> new TreeMap<>()).put(c.mcid(), refs.get(element));
                if (streams.containsKey(c.page())) {
                    kids.add(new PdfDictionary().put("Type", new PdfName("MCR")).put("Pg", pageRefs.get(c.page()))
                            .put("Stm", streams.get(c.page())).put("MCID", c.mcid()));
                } else if (c.page() == pg) {
                    kids.add(new PdfInteger(c.mcid()));
                } else {
                    kids.add(new PdfDictionary().put("Type", new PdfName("MCR")).put("Pg", pageRefs.get(c.page()))
                            .put("MCID", c.mcid()));
                }
            }
            if (kids.size() == 1) {
                d.put("K", kids.get(0));
            } else if (kids.size() > 1) {
                d.put("K", kids);
            }
            if (element.alt != null) {
                d.put("Alt", PdfString.text(element.alt));
            }
            if (element.attributes != null && !element.attributes.isEmpty()) {
                PdfDictionary a = new PdfDictionary();
                element.attributes.forEach((k, v) -> {
                    if (v instanceof String s) {
                        a.put(k, new PdfName(s));
                    } else {
                        a.put(k, (Integer) v);
                    }
                });
                d.put("A", a);
            }
            set.accept(refs.get(element), d);
        }
        byMcid.forEach((key, mcids) -> {
            nums.add(new PdfInteger(key));
            PdfArray owners = new PdfArray();
            mcids.values().forEach(owners::add);
            nums.add(owners);
        });
        byKey.forEach((key, owner) -> { // after the pages' keys
            nums.add(new PdfInteger(key));
            nums.add(owner);
        });
    }

    /**
     * Writes the structure tree root, the elements (in pre-order) and the parent tree;
     * {@code noteIds} gives each Note an ID, as PDF/UA asks; {@code roles} is the role map (14.7.3).
     */
    static PdfReference write(Element root, PdfWriter writer, Map<Page, PdfReference> pageRefs,
            Map<Page, Integer> parentKeys, AnnotationKeys annotations, boolean noteIds, Map<String, String> roles) {
        PdfReference treeRef = writer.reserve();
        List<Element> elements = preorder(root);
        Map<Element, PdfReference> refs = new IdentityHashMap<>();
        for (Element e : elements) {
            refs.put(e, writer.reserve());
        }
        refs.put(null, treeRef);
        PdfArray nums = new PdfArray();
        PdfArray notes = new PdfArray(); // the names in the IDTree: each Note's ID and element
        writeElements(elements, refs, writer::set, pageRefs, parentKeys, annotations, noteIds, Map.of(), nums, notes);
        PdfReference parentTree = writer.add(new PdfDictionary().put("Nums", nums));
        PdfDictionary tree = new PdfDictionary()
                .put("Type", new PdfName("StructTreeRoot"))
                .put("K", refs.get(root))
                .put("ParentTree", parentTree)
                .put("ParentTreeNextKey", annotations.next);
        if (notes.size() > 0) {
            tree.put("IDTree", new PdfDictionary().put("Names", notes));
        }
        if (!roles.isEmpty()) {
            PdfDictionary map = new PdfDictionary();
            roles.forEach((name, role) -> map.put(name, new PdfName(role)));
            tree.put("RoleMap", map);
        }
        writer.set(treeRef, tree);
        return treeRef;
    }

    /** Attributes of a table cell (14.8.5.7): the owner, the scope of a header, the columns and rows spanned. */
    static Map<String, Object> cellAttributes(boolean header, int colspan, int rowspan) {
        Map<String, Object> a = new LinkedHashMap<>();
        a.put("O", "Table");
        if (header) {
            a.put("Scope", "Column");
        }
        if (colspan > 1) {
            a.put("ColSpan", colspan);
        }
        if (rowspan > 1) {
            a.put("RowSpan", rowspan);
        }
        return a;
    }
}
