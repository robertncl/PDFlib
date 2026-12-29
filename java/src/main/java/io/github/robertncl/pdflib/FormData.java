package io.github.robertncl.pdflib;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The values of a form's fields apart from the form, as FDF and XFDF files hold them.
 *
 * <p>Implemented from ISO 32000-1:2008, 12.7.7 "Forms Data Format": an FDF file is written as a PDF
 * file is, and its catalog has an FDF dictionary with the fields, a tree like that of the form, and
 * the file they are for; and from ISO 19444-1, XFDF 3.0, which says the same in XML.
 *
 * <p>Get the data of a form with {@link PdfReader#getFormData()}, or read a file with
 * {@link #read(byte[])}; write it with {@link #toFdf()} or {@link #toXfdf()}; fill in a form with
 * {@link Editor#setFields(FormData)}. Only the fields and their values are read and written, not
 * annotations, rich text, scripts or pages.
 */
public final class FormData {

    /** The most characters of names and values that are written: fields can share a long value. */
    static final long MAX_CHARACTERS = 64 * 1024 * 1024;
    private static final int MAX_LEVELS = 64; // of the tree of fields, as forms are read

    private final Map<String, List<String>> values = new LinkedHashMap<>();
    private final Set<String> states = new HashSet<>();
    private String file;

    /**
     * The values of each field by its full name, which can be changed: one, or several or none for a
     * list box, and none for a field without a value. The value of a check box or radio button is the
     * name of a state, as in {@link FormField}.
     */
    public Map<String, List<String>> getValues() {
        return values;
    }

    /**
     * The names of the fields whose values are states of check boxes and radio buttons, which can be
     * changed: FDF writes such values in a way of its own.
     */
    public Set<String> getStates() {
        return states;
    }

    /** The name of the file with the form, or null. */
    public String getFile() {
        return file;
    }

    public void setFile(String file) {
        this.file = file;
    }

    /** Sets the values of a field, by its full name. */
    public FormData set(String name, String... values) {
        this.values.put(name, List.of(values));
        return this;
    }

    /**
     * Reads an FDF or an XFDF file, whichever it is.
     *
     * @throws PdfSyntaxException if it is neither
     * @throws PdfUnsupportedException if its values are in an encoding other than those of PDF or Unicode
     */
    public static FormData read(byte[] data) {
        String start = new String(data, 0, Math.min(1024, data.length), StandardCharsets.ISO_8859_1);
        if (start.contains("%FDF-")) {
            return readFdf(data);
        }
        String text = Xml.strip(start);
        if (!text.startsWith("<") && !text.startsWith("\u00ef\u00bb\u00bf") && !text.startsWith("\u00fe\u00ff")
                && !text.startsWith("\u00ff\u00fe")) {
            throw new PdfSyntaxException("the file is neither FDF nor XFDF");
        }
        try {
            return readXfdf(data);
        } catch (IllegalArgumentException e) {
            throw new PdfSyntaxException(e.getMessage());
        }
    }

    /** Reads an FDF or XFDF file from disk. */
    public static FormData open(Path path) throws IOException {
        return read(Files.readAllBytes(path));
    }

    /** A name in the tree of fields: the values of the field with that name, and the names below it. */
    private static final class Entry {
        String name; // the full name of the field, if there is one
        List<String> values;
        final Map<String, Entry> kids = new LinkedHashMap<>();
    }

    /** The data as an FDF file. Names are split at their periods. */
    public byte[] toFdf() {
        PdfDictionary fdf = new PdfDictionary();
        PdfArray fields = fdfFields(tree());
        if (file != null) {
            if (file.chars().allMatch(c -> c < 0x80)) {
                fdf.put("F", PdfString.text(file));
            } else { // an F string has no encoding that every reader knows (7.11.2)
                fdf.put("F", new PdfDictionary().put("Type", new PdfName("Filespec")).put("F", PdfString.text(file))
                        .put("UF", PdfString.text(file)));
            }
        }
        fdf.put("Fields", fields);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.writeBytes("%FDF-1.2\n%\u00e2\u00e3\u00cf\u00d3\n1 0 obj\n".getBytes(StandardCharsets.ISO_8859_1));
        new PdfDictionary().put("FDF", fdf).writeTo(out);
        out.writeBytes("\nendobj\ntrailer\n<< /Root 1 0 R >>\n%%EOF\n".getBytes(StandardCharsets.ISO_8859_1));
        return out.toByteArray();
    }

    private PdfArray fdfFields(Entry entry) {
        PdfArray out = new PdfArray();
        entry.kids.forEach((part, kid) -> {
            if (kid.values != null) {
                PdfDictionary d = new PdfDictionary().put("T", PdfString.text(part));
                PdfArray texts = new PdfArray();
                for (String value : kid.values) {
                    texts.add(states.contains(kid.name) ? new PdfName(value) : PdfString.text(value));
                }
                if (texts.size() > 0) {
                    d.put("V", texts.size() == 1 ? texts.get(0) : texts);
                }
                out.add(d);
            }
            if (!kid.kids.isEmpty()) {
                out.add(new PdfDictionary().put("T", PdfString.text(part)).put("Kids", fdfFields(kid)));
            }
        });
        return out;
    }

    /**
     * The data as an XFDF file. Names are split at their periods.
     *
     * @throws IllegalArgumentException for the few characters that XML has no way to write, such as
     *     most control characters; FDF can hold them
     */
    public byte[] toXfdf() {
        StringBuilder out = new StringBuilder("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
                + "<xfdf xmlns=\"http://ns.adobe.com/xfdf/\" xml:space=\"preserve\">\n");
        if (file != null) {
            out.append("<f href=\"").append(escaped(file, true)).append("\"/>\n");
        }
        out.append("<fields>\n");
        xfdfFields(tree(), out);
        return out.append("</fields>\n</xfdf>\n").toString().getBytes(StandardCharsets.UTF_8);
    }

    private static void xfdfFields(Entry entry, StringBuilder out) {
        entry.kids.forEach((part, kid) -> {
            String start = "<field name=\"" + escaped(part, true) + "\"";
            if (kid.values != null) {
                out.append(start).append(kid.values.isEmpty() ? "/>\n" : ">");
                for (String value : kid.values) {
                    out.append("<value>").append(escaped(value, false)).append("</value>");
                }
                out.append(kid.values.isEmpty() ? "" : "</field>\n");
            }
            if (!kid.kids.isEmpty()) {
                out.append(start).append(">\n");
                xfdfFields(kid, out);
                out.append("</field>\n");
            }
        });
    }

    private Entry tree() {
        Entry root = new Entry();
        long left = MAX_CHARACTERS;
        for (Map.Entry<String, List<String>> field : values.entrySet()) {
            String name = field.getKey();
            if (name.isEmpty()) {
                throw new IllegalArgumentException("a field needs a name");
            }
            left -= name.length();
            for (String value : field.getValue()) {
                left -= value.length() + 1;
                if (left < 0) {
                    break;
                }
            }
            if (left < 0) {
                throw new IllegalArgumentException(
                        "the names and values are longer than " + MAX_CHARACTERS + " characters together");
            }
            List<String> parts = Arrays.asList(name.split("\\.", -1));
            if (parts.contains("")) { // read back, it would not be there
                parts = List.of(name);
            } else if (parts.size() > MAX_LEVELS) {
                List<String> first = new ArrayList<>(parts.subList(0, MAX_LEVELS - 1));
                first.add(String.join(".", parts.subList(MAX_LEVELS - 1, parts.size())));
                parts = first;
            }
            Entry entry = root;
            for (String part : parts) {
                entry = entry.kids.computeIfAbsent(part, p -> new Entry());
            }
            entry.name = name;
            entry.values = field.getValue();
        }
        return root;
    }

    /** Adds what a file says of a field; the last value counts, if it does so twice. */
    void add(String name, List<String> texts, boolean state) {
        if (!name.isEmpty() && (!texts.isEmpty() || !values.containsKey(name))) {
            values.put(name, texts);
            if (state) {
                states.add(name);
            } else {
                states.remove(name);
            }
        }
    }

    // -- FDF ------------------------------------------------------------------------------------

    private static FormData readFdf(byte[] data) {
        PdfReader reader = new PdfReader(data);
        if (!(reader.resolve(reader.getCatalog().get("FDF")) instanceof PdfDictionary fdf)) {
            throw new PdfSyntaxException("the file has no FDF dictionary");
        }
        FormData out = new FormData();
        PdfObject file = reader.resolve(fdf.get("F"));
        if (file instanceof PdfDictionary spec) {
            file = reader.resolve(spec.get("UF"));
            if (!(file instanceof PdfString)) {
                file = reader.resolve(spec.get("F"));
            }
        }
        if (file instanceof PdfString s) {
            out.file = s.toText();
        }
        Forms.Values texts = new Forms.Values(reader,
                reader.resolve(fdf.get("Encoding")) instanceof PdfName encoding ? encoding.getValue() : null);
        if (reader.resolve(fdf.get("Fields")) instanceof PdfArray fields) {
            for (Forms.Node node : Forms.treeNodes(reader, fields)) {
                PdfObject value = reader.resolve(node.dictionary.get("V"));
                out.add(node.name, texts.all(value), value instanceof PdfName);
            }
        }
        return out;
    }

    // -- XFDF -----------------------------------------------------------------------------------

    private static String escaped(String text, boolean attribute) {
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            boolean pair = Character.isHighSurrogate(c) && i + 1 < text.length()
                    && Character.isLowSurrogate(text.charAt(i + 1));
            if (pair) {
                out.append(c).append(text.charAt(++i));
                continue;
            }
            if (c < ' ' && c != '\t' && c != '\n' && c != '\r' || c >= '\ufffe' || Character.isSurrogate(c)) {
                throw new IllegalArgumentException(
                        String.format("XML has no way to write the character U+%04X: use FDF", (int) c));
            }
            switch (c) {
                case '&' -> out.append("&amp;");
                case '<' -> out.append("&lt;");
                case '>' -> out.append("&gt;");
                case '\r' -> out.append("&#13;");
                case '"' -> out.append(attribute ? "&quot;" : "\"");
                case '\t' -> out.append(attribute ? "&#9;" : "\t");
                case '\n' -> out.append(attribute ? "&#10;" : "\n");
                default -> out.append(c);
            }
        }
        return out.toString();
    }

    private record Pending(Xml.Node node, String parent) {
    }

    private static FormData readXfdf(byte[] data) {
        int start = 0;
        while (start < data.length && Xml.WS.indexOf(data[start]) >= 0) {
            start++;
        }
        // Line breaks are single newlines, unless written as character references (XML 1.0, 2.11).
        String text = Xml.decode(Arrays.copyOfRange(data, start, data.length), "the XFDF")
                .replace("\r\n", "\n").replace('\r', '\n');
        Xml.Node root = Xml.parse(text, "the XFDF");
        if (!root.name.equals("xfdf")) {
            throw new IllegalArgumentException("the document element is <" + root.name + ">, not <xfdf>");
        }
        FormData out = new FormData();
        Deque<Pending> stack = new ArrayDeque<>();
        for (int i = root.kids.size() - 1; i >= 0; i--) {
            Xml.Node kid = root.kids.get(i);
            if (kid.name.equals("f")) {
                out.file = kid.attr("href", out.file);
            } else if (kid.name.equals("fields")) {
                push(stack, kid, "");
            }
        }
        long count = 0;
        long characters = 0;
        while (!stack.isEmpty()) {
            Pending next = stack.pop();
            String part = next.node().attr("name", "");
            String parent = next.parent();
            String name = parent.isEmpty() ? part : part.isEmpty() ? parent : parent + "." + part;
            count++;
            characters += name.length();
            if (count > Forms.MAX_NODES || characters > Forms.MAX_NAME_BYTES) {
                throw new IllegalArgumentException("the XFDF has too many fields, or too long names");
            }
            List<String> values = new ArrayList<>();
            boolean leaf = true;
            for (Xml.Node kid : next.node().kids) {
                if (kid.name.equals("value")) {
                    values.add(kid.text());
                }
                leaf &= !kid.name.equals("field");
            }
            if (!values.isEmpty() || leaf) {
                out.add(name, List.copyOf(values), false);
            }
            push(stack, next.node(), name);
        }
        return out;
    }

    private static void push(Deque<Pending> stack, Xml.Node parent, String name) {
        for (int i = parent.kids.size() - 1; i >= 0; i--) {
            if (parent.kids.get(i).name.equals("field")) {
                stack.push(new Pending(parent.kids.get(i), name));
            }
        }
    }
}
