package io.github.robertncl.pdflib;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Reads a tagged document's structure tree (ISO 32000-1, 14.7), and the text of its elements.
 *
 * <p>Untrusted files: at most {@link #MAX_NODES} nodes are read, {@link #MAX_DEPTH} levels deep, and
 * each element once, so loops end and a small file cannot make a huge tree.
 */
final class StructureReader {

    static final int MAX_NODES = 1_000_000;
    static final int MAX_DEPTH = 200;
    private static final int PAGES_KEPT = 64; // pages whose text is remembered for the next element

    /** Types whose text runs on in the line around it (14.8.4.4); an item's label and body are read together too. */
    private static final Set<String> INLINE = Set.of("Span", "Quote", "Note", "Reference", "BibEntry", "Code", "Link",
            "Annot", "Ruby", "RB", "RT", "RP", "Warichu", "WT", "WP", "Lbl", "LBody");

    private final PdfReader reader;
    private int nodes;
    private final Set<Integer> seen = new HashSet<>();
    private final Map<Integer, Integer> pages = new HashMap<>();
    private final Map<String, String> roles = new HashMap<>();
    private PdfDictionary roleMap = new PdfDictionary();

    private StructureReader(PdfReader reader) {
        this.reader = reader;
        List<PdfReference> references = reader.getPageReferences();
        for (int i = 0; i < references.size(); i++) {
            if (references.get(i) != null) {
                pages.putIfAbsent(references.get(i).getNumber(), i);
            }
        }
    }

    static List<StructureElement> read(PdfReader reader) {
        if (!(reader.resolve(reader.getCatalog().get("StructTreeRoot")) instanceof PdfDictionary root)) {
            return List.of();
        }
        StructureReader tree = new StructureReader(reader);
        if (reader.resolve(root.get("RoleMap")) instanceof PdfDictionary map) {
            tree.roleMap = map;
        }
        List<StructureElement> out = new ArrayList<>();
        for (StructureKid kid : tree.kids(root.get("K"), null, tree.text(reader.getCatalog().get("Lang")), 0)) {
            if (kid instanceof StructureElement element) {
                out.add(element);
            }
        }
        return Collections.unmodifiableList(out);
    }

    private String text(PdfObject obj) {
        return reader.resolve(obj) instanceof PdfString value ? value.toText() : null;
    }

    /** The standard type {@code name} stands for (14.7.3), or the last name its chain leads to. */
    private String role(String name) {
        String found = roles.get(name);
        if (found == null) {
            found = resolveRole(reader, roleMap, name);
            roles.put(name, found);
        }
        return found;
    }

    /**
     * The standard type {@code name} stands for (14.7.3), or the last name its chain leads to; itself if that is a
     * loop. A file can use the name of a standard type for something else, so that is looked up as well.
     */
    static String resolveRole(PdfReader reader, PdfDictionary roleMap, String name) {
        String found = name;
        Set<String> seen = new HashSet<>(Set.of(name));
        while (seen.size() <= 32 && reader.resolve(roleMap.get(found)) instanceof PdfName mapped
                && !mapped.getValue().equals(found)) {
            found = mapped.getValue();
            if (!seen.add(found)) {
                return name;
            }
        }
        return found;
    }

    private Integer page(PdfObject obj, Integer otherwise) {
        return obj instanceof PdfReference ref ? pages.get(ref.getNumber()) : otherwise;
    }

    private static List<PdfObject> items(PdfObject resolved, PdfObject single) {
        if (!(resolved instanceof PdfArray array)) {
            return Collections.singletonList(single);
        }
        List<PdfObject> items = new ArrayList<>();
        array.forEach(items::add);
        return items;
    }

    private List<StructureKid> kids(PdfObject k, Integer page, String language, int depth) {
        List<StructureKid> out = new ArrayList<>();
        for (PdfObject item : items(reader.resolve(k), k)) {
            if (++nodes > MAX_NODES) {
                break;
            }
            PdfObject obj = reader.resolve(item);
            if (obj instanceof PdfInteger mcid) {
                out.add(new StructureContent(page, mcid.getValue(), 0));
                continue;
            }
            if (!(obj instanceof PdfDictionary d)) {
                continue;
            }
            String kind = reader.resolve(d.get("Type")) instanceof PdfName type ? type.getValue() : "";
            if (kind.equals("MCR")) {
                if (reader.resolve(d.get("MCID")) instanceof PdfInteger mcid) {
                    out.add(new StructureContent(page(d.get("Pg"), page), mcid.getValue(),
                            d.get("Stm") instanceof PdfReference form ? form.getNumber() : 0));
                }
                continue;
            }
            if (kind.equals("OBJR")) {
                PdfObject target = reader.resolve(d.get("Obj"));
                if (target instanceof PdfStream stream) {
                    target = stream.getDictionary();
                }
                if (target instanceof PdfDictionary dictionary) {
                    out.add(new StructureObject(page(d.get("Pg"), page), dictionary));
                }
                continue;
            }
            if (!(reader.resolve(d.get("S")) instanceof PdfName name) || depth >= MAX_DEPTH) {
                continue;
            }
            if (item instanceof PdfReference ref && !seen.add(ref.getNumber())) {
                continue;
            }
            out.add(element(d, name.getValue(), page, language, depth));
        }
        return Collections.unmodifiableList(out);
    }

    private StructureElement element(PdfDictionary d, String name, Integer page, String language, int depth) {
        String own = text(d.get("Lang"));
        String lang = own != null ? own : language;
        List<PdfDictionary> attributes = new ArrayList<>();
        PdfObject a = reader.resolve(d.get("A"));
        for (PdfObject item : items(a, a)) {
            if (++nodes > MAX_NODES) {
                break;
            }
            if (reader.resolve(item) instanceof PdfDictionary value) {
                attributes.add(value);
            }
        }
        return new StructureElement(PdfName.text(name), PdfName.text(role(name)), text(d.get("T")), text(d.get("Alt")), text(d.get("ActualText")),
                lang, text(d.get("ID")), Collections.unmodifiableList(attributes),
                kids(d.get("K"), page(d.get("Pg"), page), lang, depth + 1));
    }

    /**
     * The text of pages by the marked content it is in, remembered for a few pages: elements are
     * read one by one, and mostly in page order.
     */
    static final class PageTexts {
        private final PdfReader reader;
        private final Map<Integer, Map<TextExtractor.Mark, List<TextChunk>>> kept = new LinkedHashMap<>();
        private int read;
        private int pageCount = -1;

        PageTexts(PdfReader reader) {
            this.reader = reader;
        }

        /** The text of {@code element}, in the tree's order. */
        synchronized String text(StructureElement element) {
            read = 0;
            if (pageCount < 0) {
                pageCount = reader.getPageReferences().size();
            }
            Flow flow = new Flow();
            new TextReader(this, 2 * pageCount + 1000).element(element, flow);
            flow.endLine(null);
            return String.join("\n", flow.lines);
        }

        List<TextChunk> get(StructureContent content, int limit) {
            if (content.page() == null) {
                return List.of();
            }
            Map<TextExtractor.Mark, List<TextChunk>> page = kept.get(content.page());
            if (page == null) {
                if (++read > limit) {
                    throw new PdfSyntaxException("the structure tree goes back and forth between pages too often");
                }
                TextExtractor.Extractor extractor = TextExtractor.extract(reader, reader.page(content.page()));
                page = new HashMap<>();
                for (TextExtractor.Piece piece : extractor.pieces()) {
                    if (piece.mark() != null) {
                        page.computeIfAbsent(piece.mark(), m -> new ArrayList<>()).add(piece.chunk());
                    }
                }
                if (kept.size() >= PAGES_KEPT) {
                    kept.remove(kept.keySet().iterator().next());
                }
                kept.put(content.page(), page);
            }
            return page.getOrDefault(new TextExtractor.Mark(content.form(), content.mcid()), List.of());
        }
    }

    private record Piece(int page, TextChunk chunk) {
    }

    /**
     * Text put together in the order of the structure: pieces on a line are joined as they stand,
     * with a space where they are apart or the line ends.
     */
    private static final class Flow {
        final List<String> lines = new ArrayList<>();
        final StringBuilder text = new StringBuilder();
        Piece previous;

        void add(Piece piece, String added) {
            if (previous != null && apart(previous, piece) && !(text.length() > 0 && text.charAt(text.length() - 1) == ' ')
                    && !added.startsWith(" ")) {
                text.append(' ');
            }
            text.append(added);
            previous = piece;
        }

        private static boolean apart(Piece previous, Piece piece) {
            if (previous.page() != piece.page()) {
                return true;
            }
            TextChunk before = previous.chunk();
            TextChunk chunk = piece.chunk();
            double dx = before.endX() - before.x();
            double dy = before.endY() - before.y();
            double length = Math.sqrt(dx * dx + dy * dy);
            double ox = length > 1e-9 ? dx / length : 1.0;
            double oy = length > 1e-9 ? dy / length : 0.0;
            double x = chunk.x() - before.endX();
            double y = chunk.y() - before.endY();
            double size = Math.max(before.size(), chunk.size());
            double along = ox * x + oy * y;
            return Math.abs(ox * y - oy * x) > size * 0.5 || along > before.gap() || along < -size;
        }

        void endLine(String line) {
            int from = 0;
            int to = text.length();
            while (from < to && text.charAt(from) == ' ') {
                from++;
            }
            while (to > from && text.charAt(to - 1) == ' ') {
                to--;
            }
            if (to > from) {
                lines.add(text.substring(from, to));
            }
            if (line != null && !line.isEmpty()) {
                lines.add(line);
            }
            text.setLength(0);
            previous = null;
        }
    }

    private static final class TextReader {
        private final PageTexts texts;
        private final int limit;
        private final Set<StructureContent> seen = new HashSet<>(); // content is in one place: its text counts once

        TextReader(PageTexts texts, int limit) {
            this.texts = texts;
            this.limit = limit;
        }

        private List<TextChunk> content(StructureContent content) {
            return seen.add(content) ? texts.get(content, limit) : List.of();
        }

        void element(StructureElement element, Flow flow) {
            boolean inline = INLINE.contains(element.role());
            if (!inline) {
                flow.endLine(null);
            }
            if (element.actualText() != null) {
                Piece[] found = new Piece[2];
                within(element, found);
                if (found[0] != null && inline) {
                    TextChunk first = found[0].chunk();
                    TextChunk last = found[1].chunk();
                    flow.add(new Piece(found[0].page(), new TextChunk(element.actualText(), first.x(), first.y(),
                            last.endX(), last.endY(), first.size(), first.spaceWidth())), element.actualText());
                    flow.previous = found[1];
                } else {
                    flow.endLine(element.actualText());
                }
            } else if (element.role().equals("TR")) {
                List<String> cells = new ArrayList<>();
                for (StructureKid kid : element.kids()) {
                    Flow cell = new Flow();
                    kid(kid, cell);
                    cell.endLine(null);
                    if (!(kid instanceof StructureObject)) {
                        cells.add(String.join(" ", cell.lines));
                    }
                }
                flow.endLine(String.join("\t", cells));
            } else {
                for (StructureKid kid : element.kids()) {
                    kid(kid, flow);
                }
            }
            if (!inline) {
                flow.endLine(null);
            }
        }

        private void kid(StructureKid kid, Flow flow) {
            if (kid instanceof StructureElement element) {
                element(element, flow);
            } else if (kid instanceof StructureContent content) {
                for (TextChunk chunk : content(content)) {
                    flow.add(new Piece(content.page(), chunk), chunk.text());
                }
            }
        }

        /** Puts the first and last pieces of text in {@code element}, whose content is then used up, in {@code ends}. */
        private void within(StructureElement element, Piece[] ends) {
            for (StructureKid kid : element.kids()) {
                if (kid instanceof StructureElement inner) {
                    within(inner, ends);
                } else if (kid instanceof StructureContent content) {
                    for (TextChunk chunk : content(content)) {
                        ends[1] = new Piece(content.page(), chunk);
                        if (ends[0] == null) {
                            ends[0] = ends[1];
                        }
                    }
                }
            }
        }
    }
}
