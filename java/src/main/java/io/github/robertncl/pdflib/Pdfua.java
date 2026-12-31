package io.github.robertncl.pdflib;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * PDF/UA-1 (ISO 14289-1): documents that people who use screen readers and other assistive
 * technology can read. {@link Document} writes what it asks when {@link Document#setPdfUa} is set,
 * and refuses what it can see does not conform. Whether the tags fit the content, and the alternate
 * text is any good, only a person can tell.
 */
final class Pdfua {

    /** What some structure types must be in (ISO 32000-1, 14.8.4.3). */
    private static final Map<String, List<String>> PARENTS = Map.of(
            "TR", List.of("Table", "THead", "TBody", "TFoot"), "TH", List.of("TR"), "TD", List.of("TR"),
            "THead", List.of("Table"), "TBody", List.of("Table"), "TFoot", List.of("Table"),
            "LI", List.of("L"), "LBody", List.of("LI"), "TOCI", List.of("TOC"));

    private Pdfua() {
    }

    private static boolean blank(String text) {
        return text == null || text.isBlank();
    }

    /** Throws IllegalStateException if the document is not, as far as can be seen, PDF/UA-1. */
    static void check(Document doc, String version, Iterable<Font> fonts, List<Integer> granted, List<Layer> layers,
            Structure.Element structure) {
        if (version.equals("2.0")) {
            throw new IllegalStateException("PDF/UA-1 is based on PDF 1.7; the document is version " + version);
        }
        if (!doc.isTagged()) {
            throw new IllegalStateException("PDF/UA needs a tagged document");
        }
        if (blank(doc.getInfo().getTitle())) {
            throw new IllegalStateException("PDF/UA needs a title in the document information");
        }
        if (doc.getLanguage() == null || doc.getLanguage().isEmpty()) {
            throw new IllegalStateException("PDF/UA needs the document's language, such as \"en-US\"");
        }
        List<String> standard = new ArrayList<>();
        for (Font font : fonts) {
            if (font instanceof StandardFont s) {
                standard.add(s.getName());
            }
        }
        if (!standard.isEmpty()) {
            java.util.Collections.sort(standard);
            throw new IllegalStateException("PDF/UA needs every font embedded; use a TrueTypeFont instead of "
                    + String.join(", ", standard));
        }
        if (granted.stream().anyMatch(p -> (p & Permission.EXTRACT_FOR_ACCESSIBILITY) == 0)) {
            throw new IllegalStateException("PDF/UA needs the permission to extract for accessibility");
        }
        if (layers.stream().anyMatch(layer -> layer.getPrintable() != null)) {
            throw new IllegalStateException(
                    "PDF/UA does not allow a layer's printing to differ from its showing (no AS entry)");
        }
        int number = 0;
        for (Page page : doc.getPages()) {
            number++;
            if (page.getAnnotations().stream().anyMatch(a -> a instanceof Annotation.Text t && t.font instanceof StandardFont)) {
                throw new IllegalStateException(
                        "free text and stamp annotations need an embedded font for PDF/UA: a TrueTypeFont");
            }
            if (page.getFields().stream().anyMatch(f -> f.font instanceof StandardFont)) {
                throw new IllegalStateException("form fields need an embedded font for PDF/UA: a TrueTypeFont");
            }
            for (Forms.NewField f : page.getFields()) {
                if (blank(f.tooltip)) {
                    throw new IllegalStateException(
                            "PDF/UA needs a tooltip, a description, for each form field; '" + f.name + "' has none");
                }
            }
            if (page.getAnnotations().stream().anyMatch(a -> blank(a.contents))) {
                throw new IllegalStateException(
                        "PDF/UA needs contents, a description, for each annotation; one on page " + number + " has none");
            }
            if (page.getLinks().stream().anyMatch(link -> (link.action() == null || link.action().address() == null)
                    && blank(link.contents()))) {
                throw new IllegalStateException(
                        "PDF/UA needs contents, a description, for each link; one on page " + number + " has none");
            }
        }
        int level = 0; // of the last heading
        boolean plain = false; // whether there is an H
        for (Structure.Element element : Structure.preorder(structure)) {
            String tag = element.role;
            if ((tag.equals("Figure") || tag.equals("Formula")) && blank(element.alt)) {
                throw new IllegalStateException("PDF/UA needs alternate text for each " + tag
                        + ": draw it in page.mark with alt, or as an Artifact if it is decoration");
            }
            List<String> parents = PARENTS.get(tag);
            if (parents != null && (element.parent == null || !parents.contains(element.parent.role))) {
                throw new IllegalStateException("a " + tag + " element must be in a " + String.join(" or ", parents));
            }
            if (tag.equals("H")) {
                plain = true;
            } else if (tag.length() == 2 && tag.charAt(0) == 'H' && tag.charAt(1) >= '1' && tag.charAt(1) <= '6') {
                int next = tag.charAt(1) - '0';
                if (next > level + 1) {
                    throw new IllegalStateException("headings must not skip a level: " + tag + " comes "
                            + (level > 0 ? "after H" + level : "first"));
                }
                level = next;
            }
            if (plain && level > 0) {
                throw new IllegalStateException("headings are either all H or all H1 to H6");
            }
        }
    }
}
