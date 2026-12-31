package io.github.robertncl.pdflib;

import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

/**
 * Page labels (ISO 32000-1, 12.4.2), page layout and mode (7.7.2), and embedded files (7.11.4,
 * 7.9.6; ISO 19005-3 for PDF/A-3): writing them for {@link Document}, reading them for
 * {@link PdfReader}.
 *
 * <p>Untrusted files: the number and name trees are read at most {@link #MAX_TREE_DEPTH} levels
 * deep, each node once, and at most {@link #MAX_ENTRIES} entries in all; a label's number is
 * written in decimal when letters or Roman numerals would be too long, and a label's prefix is cut
 * to {@link #MAX_PREFIX} characters (code points), since it is repeated on every page of its range.
 * An attachment's data is decoded once, however many file specifications share it.
 */
final class Navigation {

    static final int MAX_TREE_DEPTH = 32;
    static final int MAX_ENTRIES = 100_000;
    /** The longest page label prefix read, in characters (code points). */
    static final int MAX_PREFIX = 256;
    private static final int MAX_LETTERED = 26 * 100;
    private static final int MAX_ROMAN = 4999;

    static final List<String> PAGE_LAYOUTS = List.of(
            "SinglePage", "OneColumn", "TwoColumnLeft", "TwoColumnRight", "TwoPageLeft", "TwoPageRight");
    static final List<String> PAGE_MODES = List.of(
            "UseNone", "UseOutlines", "UseThumbs", "FullScreen", "UseOC", "UseAttachments");
    static final List<String> RELATIONSHIPS = List.of("Source", "Data", "Alternative", "Supplement", "Unspecified");

    private Navigation() {
    }

    record Label(int page, PageLabelStyle style, String prefix, int start) {
        Label {
            if (page < 0) {
                throw new IllegalArgumentException("a page label starts at a zero-based page index");
            }
            if (start < 1) {
                throw new IllegalArgumentException("a page label's first number must be at least 1");
            }
            if (prefix == null) {
                prefix = "";
            }
        }

        PdfDictionary toDictionary() {
            PdfDictionary d = new PdfDictionary();
            if (style != null) {
                d.put("S", new PdfName(style.code));
            }
            if (!prefix.isEmpty()) {
                d.put("P", PdfString.text(prefix));
            }
            if (start != 1) {
                d.put("St", start);
            }
            return d;
        }
    }

    record NewFile(String name, byte[] data, String mimeType, String description, String relationship,
            OffsetDateTime modified) {
        NewFile {
            if (name == null || name.isEmpty()) {
                throw new IllegalArgumentException("an attachment needs a name");
            }
            if (data == null) {
                throw new IllegalArgumentException("an attachment needs data");
            }
            if (mimeType != null && (!mimeType.chars().allMatch(c -> c < 0x80) || !mimeType.contains("/")
                    || mimeType.contains(" "))) {
                throw new IllegalArgumentException("not a MIME type: '" + mimeType + "'");
            }
            if (relationship != null && !RELATIONSHIPS.contains(relationship)) {
                throw new IllegalArgumentException("relationship must be one of "
                        + String.join(", ", RELATIONSHIPS) + ", not '" + relationship + "'");
            }
            data = data.clone();
        }
    }

    /** The PageLabels number tree (7.9.7): one node with every range, by page. */
    static PdfDictionary pageLabelsTree(Collection<Label> labels) {
        PdfArray nums = new PdfArray();
        labels.stream().sorted(Comparator.comparingInt(Label::page)).forEach(label -> {
            nums.add(label.page());
            nums.add(label.toDictionary());
        });
        return new PdfDictionary().put("Nums", nums);
    }

    record Files(PdfDictionary tree, List<PdfReference> specs) {
    }

    /**
     * Writes each file's stream and file specification, in the order they were attached; returns
     * the EmbeddedFiles name tree and the file specifications.
     */
    static Files writeFiles(Function<PdfObject, PdfReference> add, List<NewFile> files, boolean pdfa3) {
        record Spec(byte[] key, PdfReference ref) {
        }
        List<Spec> specs = new ArrayList<>();
        for (NewFile f : files) {
            PdfDictionary params = new PdfDictionary().put("Size", f.data().length);
            if (f.modified() != null) {
                params.put("ModDate", new PdfString(Signatures.pdfDate(f.modified()).getBytes(StandardCharsets.US_ASCII)));
            }
            PdfReference streamRef = add.apply(new PdfStream(f.data(), new PdfDictionary()
                    .put("Type", new PdfName("EmbeddedFile"))
                    .put("Subtype", new PdfName(f.mimeType() != null ? f.mimeType() : "application/octet-stream"))
                    .put("Params", params)));
            PdfString name = PdfString.text(f.name());
            PdfDictionary spec = new PdfDictionary().put("Type", new PdfName("Filespec")).put("F", name).put("UF", name)
                    .put("EF", new PdfDictionary().put("F", streamRef).put("UF", streamRef));
            if (f.description() != null && !f.description().isEmpty()) {
                spec.put("Desc", PdfString.text(f.description()));
            }
            if (f.relationship() != null || pdfa3) {
                spec.put("AFRelationship", new PdfName(f.relationship() != null ? f.relationship() : "Unspecified"));
            }
            specs.add(new Spec(name.getValue(), add.apply(spec)));
        }
        PdfArray names = new PdfArray();
        // Name trees are sorted by key (7.9.6).
        specs.stream().sorted((a, b) -> Arrays.compareUnsigned(a.key(), b.key())).forEach(spec -> {
            names.add(new PdfString(spec.key()));
            names.add(spec.ref());
        });
        return new Files(new PdfDictionary().put("Names", names), specs.stream().map(Spec::ref).toList());
    }

    // -- reading ------------------------------------------------------------------

    record Entry(PdfObject key, PdfObject value) {
    }

    /**
     * The (key, value) pairs of a name tree ({@code key} "Names") or number tree ("Nums"), in tree
     * order, each node read once.
     */
    static List<Entry> treeEntries(PdfReader reader, PdfObject root, String key) {
        List<Entry> out = new ArrayList<>();
        record Node(PdfObject ref, int depth) {
        }
        Deque<Node> stack = new ArrayDeque<>();
        stack.push(new Node(root, 0));
        Set<Integer> visited = new HashSet<>();
        Set<PdfArray> lists = Collections.newSetFromMap(new IdentityHashMap<>()); // those read: nodes can share one
        while (!stack.isEmpty() && out.size() < MAX_ENTRIES) {
            Node next = stack.pop();
            if (next.ref() instanceof PdfReference ref && !visited.add(ref.getNumber())) {
                continue;
            }
            if (!(reader.resolve(next.ref()) instanceof PdfDictionary node)) {
                continue;
            }
            if (reader.resolve(node.get(key)) instanceof PdfArray pairs && lists.add(pairs)) {
                for (int i = 0; i + 1 < pairs.size() && i < 2 * MAX_ENTRIES; i += 2) {
                    out.add(new Entry(reader.resolve(pairs.get(i)), pairs.get(i + 1)));
                }
            }
            if (reader.resolve(node.get("Kids")) instanceof PdfArray kids && next.depth() < MAX_TREE_DEPTH
                    && lists.add(kids)) {
                for (int i = kids.size() - 1; i >= 0; i--) {
                    stack.push(new Node(kids.get(i), next.depth() + 1));
                }
            }
        }
        return out.size() > MAX_ENTRIES ? new ArrayList<>(out.subList(0, MAX_ENTRIES)) : out;
    }

    private static String roman(int number) {
        int[] values = {1000, 900, 500, 400, 100, 90, 50, 40, 10, 9, 5, 4, 1};
        String[] letters = {"m", "cm", "d", "cd", "c", "xc", "l", "xl", "x", "ix", "v", "iv", "i"};
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < values.length; i++) {
            for (; number >= values[i]; number -= values[i]) {
                out.append(letters[i]);
            }
        }
        return out.toString();
    }

    /** A page's label: its range's prefix, then its number in the range's style. */
    static String formatLabel(PageLabelStyle style, String prefix, long number) {
        if (style == null) {
            return prefix;
        }
        String text;
        boolean roman = style == PageLabelStyle.LOWER_ROMAN || style == PageLabelStyle.UPPER_ROMAN;
        boolean letters = style == PageLabelStyle.LOWER_LETTERS || style == PageLabelStyle.UPPER_LETTERS;
        if (roman && number <= MAX_ROMAN) {
            text = roman((int) number);
        } else if (letters && number <= MAX_LETTERED) {
            // a to z, then aa to zz, and so on (Table 159).
            text = String.valueOf((char) ('a' + (number - 1) % 26)).repeat((int) ((number - 1) / 26 + 1));
        } else {
            text = Long.toString(number);
        }
        boolean upper = style == PageLabelStyle.UPPER_ROMAN || style == PageLabelStyle.UPPER_LETTERS;
        return prefix + (upper ? text.toUpperCase(java.util.Locale.ROOT) : text);
    }

    /** Page labels from page {@code first} up to the next range: their style, prefix and first number. */
    record LabelRange(int first, PageLabelStyle style, String prefix, long start) {
    }

    /** The document's page label ranges, which cover its {@code count} pages in order. */
    static List<LabelRange> labelRanges(PdfReader reader, int count) {
        List<LabelRange> ranges = new ArrayList<>();
        for (Entry entry : treeEntries(reader, reader.getCatalog().get("PageLabels"), "Nums")) {
            if (!(entry.key() instanceof PdfInteger key) || key.getValue() < 0 || key.getValue() >= count
                    || !(reader.resolve(entry.value()) instanceof PdfDictionary label)) {
                continue;
            }
            PageLabelStyle style = reader.resolve(label.get("S")) instanceof PdfName s ? PageLabelStyle.of(s.getValue()) : null;
            String prefix = reader.resolve(label.get("P")) instanceof PdfString p ? p.toText() : "";
            if (prefix.codePointCount(0, prefix.length()) > MAX_PREFIX) {
                prefix = prefix.substring(0, prefix.offsetByCodePoints(0, MAX_PREFIX));
            }
            long start = reader.resolve(label.get("St")) instanceof PdfInteger st && st.getValue() >= 1
                    && st.getValue() <= Integer.MAX_VALUE ? st.getValue() : 1;
            ranges.add(new LabelRange((int) key.getValue(), style, prefix, start));
        }
        ranges.sort(Comparator.comparingInt(LabelRange::first)); // stable, as Python's sort
        if (ranges.isEmpty() || ranges.get(0).first() != 0) {
            ranges.add(0, new LabelRange(0, PageLabelStyle.DECIMAL, "", 1)); // pages before any range: numbered from 1
        }
        return ranges;
    }

    static List<String> readPageLabels(PdfReader reader) {
        int count = reader.walkPages().size();
        List<LabelRange> ranges = labelRanges(reader, count);
        List<String> labels = new ArrayList<>();
        for (int i = 0; i < ranges.size(); i++) {
            LabelRange range = ranges.get(i);
            int end = i + 1 < ranges.size() ? ranges.get(i + 1).first() : count;
            for (int page = range.first(); page < end; page++) {
                labels.add(formatLabel(range.style(), range.prefix(), range.start() + page - range.first()));
            }
        }
        return labels.size() > count ? new ArrayList<>(labels.subList(0, count)) : labels;
    }

    static List<Attachment> readAttachments(PdfReader reader) {
        List<Attachment> out = new ArrayList<>();
        if (!(reader.resolve(reader.getCatalog().get("Names")) instanceof PdfDictionary names)) {
            return out;
        }
        Map<PdfStream, byte[]> decoded = new IdentityHashMap<>(); // file specifications may share a stream
        for (Entry entry : treeEntries(reader, names.get("EmbeddedFiles"), "Names")) {
            if (!(reader.resolve(entry.value()) instanceof PdfDictionary spec)
                    || !(reader.resolve(spec.get("EF")) instanceof PdfDictionary files)) {
                continue;
            }
            PdfObject file = files.containsKey("UF") ? reader.resolve(files.get("UF")) : reader.resolve(files.get("F"));
            if (!(file instanceof PdfStream stream)) {
                continue;
            }
            String name = null;
            for (String key : new String[] {"UF", "F"}) {
                if (reader.resolve(spec.get(key)) instanceof PdfString text) {
                    name = text.toText();
                    break;
                }
            }
            if (name == null) {
                name = entry.key() instanceof PdfString key ? key.toText() : "";
            }
            String mimeType = reader.resolve(stream.getDictionary().get("Subtype")) instanceof PdfName s
                    ? PdfName.text(s.getValue()) : null;
            String description = reader.resolve(spec.get("Desc")) instanceof PdfString d ? d.toText() : null;
            String relationship = reader.resolve(spec.get("AFRelationship")) instanceof PdfName r
                    ? PdfName.text(r.getValue()) : null;
            byte[] data = decoded.get(stream);
            if (data == null) {
                data = reader.decodeStream(stream);
                decoded.put(stream, data);
            }
            out.add(new Attachment(name, data, mimeType, description, relationship));
        }
        return out;
    }
}
