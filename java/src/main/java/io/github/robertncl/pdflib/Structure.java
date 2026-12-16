package io.github.robertncl.pdflib;

import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * Tagged PDF (ISO 32000-1 14.7 and 14.8): the structure tree, which gives a document's content its
 * reading order and its roles. In a tagged {@link Document}, each drawing call becomes one structure
 * element, in the order of the calls: text a paragraph ({@code P}), an image a {@code Figure}, a
 * table a {@code Table} of {@code TR} rows of {@code TH} and {@code TD} cells. Lines and rectangles
 * are artifacts, and so are table borders and the header rows repeated on later pages.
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

    static void checkTag(String tag, boolean artifact) {
        if (tag == null || !(STANDARD_TYPES.contains(tag) || (artifact && tag.equals("Artifact")))) {
            throw new IllegalArgumentException("'" + tag + "' is not a standard structure type (14.8.4)"
                    + (artifact ? " or Artifact" : ""));
        }
    }

    /** Marked content on a page: its MCID. */
    record Content(Page page, int mcid) {
    }

    /** A structure element: its type, parent, and kids, which are elements or marked content. */
    static final class Element {
        final String tag;
        final Element parent;
        final List<Object> kids = new ArrayList<>();
        final String alt;
        final Map<String, Object> attributes;

        Element(String tag, Element parent, String alt, Map<String, Object> attributes) {
            this.tag = tag;
            this.parent = parent;
            this.alt = alt;
            this.attributes = attributes;
            if (parent != null) {
                parent.kids.add(this);
            }
        }
    }

    /** Whether drawing on {@code page} now makes structure elements. */
    static boolean tagging(Page page) {
        Document doc = page.getDocument();
        return doc != null && doc.isTagged() && !page.marking;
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
        Element element = new Element(tag, parent != null ? parent : page.getDocument().currentGroup(), alt,
                attributes);
        int mcid = page.nextMcid++;
        element.kids.add(new Content(page, mcid));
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
        page.getContent().beginMarkedContent(element.tag, mcid);
        return true;
    }

    static void end(Page page, boolean opened) {
        if (opened) {
            page.marking = false;
            page.getContent().endMarkedContent();
        }
    }

    private static void preorder(Element element, List<Element> out) {
        out.add(element);
        for (Object kid : element.kids) {
            if (kid instanceof Element e) {
                preorder(e, out);
            }
        }
    }

    /** Writes the structure tree root, the elements (in pre-order) and the parent tree. */
    static PdfReference write(Element root, PdfWriter writer, Map<Page, PdfReference> pageRefs,
            Map<Page, Integer> parentKeys) {
        PdfReference treeRef = writer.reserve();
        List<Element> elements = new ArrayList<>();
        preorder(root, elements);
        Map<Element, PdfReference> refs = new IdentityHashMap<>();
        for (Element e : elements) {
            refs.put(e, writer.reserve());
        }
        Map<Integer, Map<Integer, PdfReference>> byMcid = new TreeMap<>(); // parent tree key -> MCID -> element
        for (Element element : elements) {
            PdfDictionary d = new PdfDictionary()
                    .put("Type", new PdfName("StructElem"))
                    .put("S", new PdfName(element.tag))
                    .put("P", element.parent != null ? refs.get(element.parent) : treeRef);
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
                Content c = (Content) kid;
                byMcid.computeIfAbsent(parentKeys.get(c.page()), k -> new TreeMap<>()).put(c.mcid(), refs.get(element));
                if (c.page() == pg) {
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
            writer.set(refs.get(element), d);
        }
        PdfArray nums = new PdfArray();
        byMcid.forEach((key, mcids) -> {
            nums.add(new PdfInteger(key));
            PdfArray owners = new PdfArray();
            mcids.values().forEach(owners::add);
            nums.add(owners);
        });
        PdfReference parentTree = writer.add(new PdfDictionary().put("Nums", nums));
        writer.set(treeRef, new PdfDictionary()
                .put("Type", new PdfName("StructTreeRoot"))
                .put("K", refs.get(root))
                .put("ParentTree", parentTree)
                .put("ParentTreeNextKey", parentKeys.size()));
        return treeRef;
    }

    /** Attributes of a table cell (14.8.5.7): the owner, the scope of a header, the columns spanned. */
    static Map<String, Object> cellAttributes(boolean header, int colspan) {
        Map<String, Object> a = new LinkedHashMap<>();
        a.put("O", "Table");
        if (header) {
            a.put("Scope", "Column");
        }
        if (colspan > 1) {
            a.put("ColSpan", colspan);
        }
        return a;
    }
}
