package io.github.robertncl.pdflib;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Lists the actions of a file (ISO 32000-1:2008, 12.6).
 *
 * <p>Untrusted files: each script and list is read once however much refers to it, and a document with more than
 * {@link #MAX_ACTIONS} actions is refused, so that none can hide behind others.
 */
final class ActionReader {

    static final int MAX_ACTIONS = 500_000;
    private static final int MAX_LOOKED = 2_000_000; // actions, annotations, bookmarks and names looked at, in all
    private static final int MAX_SCRIPT = 50_000_000; // characters in all scripts together

    // The events of an additional-actions dictionary (Tables 194 to 197), in the order they are listed.
    private static final String[][] ANNOTATION = {{"E", "enter"}, {"X", "exit"}, {"D", "press"}, {"U", "release"},
        {"Fo", "focus"}, {"Bl", "blur"}, {"PO", "page_open"}, {"PC", "page_close"}, {"PV", "page_shown"}, {"PI", "page_hidden"}};
    private static final String[][] FIELD = {{"K", "keystroke"}, {"F", "format"}, {"V", "validate"}, {"C", "calculate"}};
    private static final String[][] PAGE = {{"O", "open"}, {"C", "close"}};
    private static final String[][] DOCUMENT = {{"WC", "will_close"}, {"WS", "will_save"}, {"DS", "did_save"},
        {"WP", "will_print"}, {"DP", "did_print"}};

    private final PdfReader reader;
    private final OutlineReader destinations;
    private final List<ActionInfo> out = new ArrayList<>();
    private long looked;
    private long script; // characters in the scripts read
    private final Map<PdfObject, String> texts = new IdentityHashMap<>(); // of strings and streams; null if unreadable

    ActionReader(PdfReader reader) {
        this.reader = reader;
        this.destinations = new OutlineReader(reader);
    }

    List<ActionInfo> read() {
        PdfDictionary catalog = reader.getCatalog();
        PdfObject opening = reader.resolve(catalog.get("OpenAction"));
        if (opening instanceof PdfDictionary) {
            actions(opening, "document", "open", null, null);
        } else if (opening instanceof PdfArray || opening instanceof PdfName || opening instanceof PdfString) {
            out.add(new ActionInfo("document", "open", "GoTo", null, null, null, target(opening), new PdfDictionary()));
        }
        events(catalog, "document", null, null, DOCUMENT);
        scripts();
        pagesAndFields();
        bookmarks();
        return out;
    }

    /** Counts things that are looked at. */
    private void look(int count) {
        looked += count;
        if (looked > MAX_LOOKED || out.size() > MAX_ACTIONS) {
            throw new PdfSyntaxException("the document has more than " + MAX_ACTIONS + " actions or " + MAX_LOOKED
                    + " places to look for them");
        }
    }

    private static Set<PdfObject> seen() {
        return Collections.newSetFromMap(new IdentityHashMap<>());
    }

    private void events(PdfDictionary holder, String place, Integer page, String name, String[]... events) {
        if (reader.resolve(holder.get("AA")) instanceof PdfDictionary additional) {
            for (String[] event : events) {
                if (additional.containsKey(event[0])) {
                    actions(additional.get(event[0]), place, event[1], page, name);
                }
            }
        }
    }

    /** An action and those after it, in the order they happen. */
    private void actions(PdfObject first, String place, String trigger, Integer page, String name) {
        Deque<PdfObject> stack = new ArrayDeque<>(List.of(first));
        Set<PdfObject> seen = seen();
        while (!stack.isEmpty()) {
            look(1);
            if (!(reader.resolve(stack.pop()) instanceof PdfDictionary d) || !seen.add(d)) {
                continue;
            }
            if (reader.resolve(d.get("S")) instanceof PdfName kind) {
                String type = kind.getValue();
                out.add(new ActionInfo(place, trigger, type, page, name, value(type, d), targetOf(type, d), d));
            }
            PdfObject following = reader.resolve(d.get("Next"));
            if (following instanceof PdfArray items) {
                look(items.size());
                for (int i = items.size() - 1; i >= 0; i--) {
                    stack.push(items.get(i));
                }
            } else if (following != null) {
                stack.push(following);
            }
        }
    }

    /** The text that an action is about. */
    private String value(String kind, PdfDictionary d) {
        switch (kind) {
            case "URI":
                return text(d.get("URI"));
            case "JavaScript":
            case "Rendition":
                return text(d.get("JS"));
            case "Named":
                return reader.resolve(d.get("N")) instanceof PdfName name ? name.getValue() : null;
            case "Launch":
                String file = path(d.get("F"));
                return file == null && reader.resolve(d.get("Win")) instanceof PdfDictionary windows ? text(windows.get("F")) : file;
            case "GoToR":
            case "GoToE":
            case "SubmitForm":
            case "ImportData":
            case "Thread":
                return path(d.get("F"));
            default:
                return null;
        }
    }

    /** The page that an action goes to. */
    private Integer targetOf(String kind, PdfDictionary d) {
        if (kind.equals("GoTo")) {
            return target(d.get("D"));
        }
        if (kind.equals("GoToR") && reader.resolve(d.get("D")) instanceof PdfArray view && view.size() > 0
                && reader.resolve(view.get(0)) instanceof PdfInteger page && page.getValue() >= 0
                && page.getValue() <= Integer.MAX_VALUE) {
            return (int) page.getValue();
        }
        return null;
    }

    private Integer target(PdfObject dest) {
        return (Integer) destinations.destination(new PdfDictionary().put("Dest", dest))[0];
    }

    /** The path or address of a file specification: a string or a dictionary (7.11). */
    private String path(PdfObject value) {
        if (!(reader.resolve(value) instanceof PdfDictionary spec)) {
            return text(value);
        }
        for (String key : List.of("UF", "F", "Unix", "Mac", "DOS")) {
            String text = text(spec.get(key));
            if (text != null) {
                return text;
            }
        }
        return null;
    }

    /** A string, or the text of a stream, read once however much shares it. */
    private String text(PdfObject value) {
        PdfObject obj = reader.resolve(value);
        if (!(obj instanceof PdfString || obj instanceof PdfStream)) {
            return null;
        }
        if (!texts.containsKey(obj)) {
            String text;
            try {
                text = (obj instanceof PdfString s ? s : new PdfString(reader.decodeStream((PdfStream) obj))).toText();
            } catch (PdfException e) {
                text = null; // damaged, or in a filter that is not known: the action is listed without it
            }
            script += text == null ? 0 : text.length();
            if (script > MAX_SCRIPT) {
                throw new PdfSyntaxException("the document's scripts have more than " + MAX_SCRIPT + " characters");
            }
            texts.put(obj, text);
        }
        return texts.get(obj);
    }

    // -- where they are -------------------------------------------------------------------------

    /** The scripts of the document (12.6.4.16): the JavaScript name tree. */
    private void scripts() {
        if (!(reader.resolve(reader.getCatalog().get("Names")) instanceof PdfDictionary names) || !names.containsKey("JavaScript")) {
            return;
        }
        Deque<PdfObject> stack = new ArrayDeque<>(List.of(names.get("JavaScript")));
        Set<PdfObject> seen = seen();
        while (!stack.isEmpty()) {
            look(1);
            if (!(reader.resolve(stack.pop()) instanceof PdfDictionary node) || !seen.add(node)) {
                continue;
            }
            if (reader.resolve(node.get("Names")) instanceof PdfArray pairs && seen.add(pairs)) {
                for (int i = 0; i + 1 < pairs.size(); i += 2) {
                    actions(pairs.get(i + 1), "script", "open", null, text(pairs.get(i)));
                }
            }
            if (reader.resolve(node.get("Kids")) instanceof PdfArray kids && seen.add(kids)) {
                for (int i = kids.size() - 1; i >= 0; i--) {
                    stack.push(kids.get(i));
                }
            }
        }
    }

    /** What pages and their annotations do, then what those fields do that are not annotations of a page. */
    private void pagesAndFields() {
        Set<PdfObject> seen = seen();
        List<Forms.Node> nodes = Forms.fieldNodes(reader);
        Map<Integer, String> names = new HashMap<>(); // the fields' by the object numbers of their widgets
        for (Forms.Node node : nodes) {
            for (Forms.Widget widget : node.widgets) {
                if (widget.ref() != null) {
                    names.putIfAbsent(widget.ref().getNumber(), node.name);
                }
            }
        }
        int index = -1;
        for (PdfDictionary page : reader.pageList()) {
            index++;
            look(1);
            events(page, "page", index, null, PAGE);
            if (!(reader.resolve(page.get("Annots")) instanceof PdfArray annotations) || !seen.add(annotations)) {
                continue;
            }
            for (PdfObject item : annotations) {
                look(1);
                if (!(reader.resolve(item) instanceof PdfDictionary d) || !seen.add(d)) {
                    continue;
                }
                String name = item instanceof PdfReference ref ? names.get(ref.getNumber()) : null;
                boolean field = new PdfName("Widget").equals(reader.resolve(d.get("Subtype")));
                String place = field ? "field" : "annotation";
                if (d.containsKey("A")) {
                    actions(d.get("A"), place, "click", index, name);
                }
                events(d, place, index, name, ANNOTATION);
                if (field) {
                    events(d, place, index, name, FIELD);
                }
            }
        }
        for (Forms.Node node : nodes) {
            if (seen.add(node.dictionary)) {
                events(node.dictionary, "field", null, node.name, FIELD);
            }
        }
    }

    private void bookmarks() {
        if (!(reader.resolve(reader.getCatalog().get("Outlines")) instanceof PdfDictionary outlines)) {
            return;
        }
        Deque<PdfObject> stack = new ArrayDeque<>();
        push(stack, outlines.get("First"));
        Set<PdfObject> seen = seen();
        while (!stack.isEmpty()) {
            look(1);
            if (!(reader.resolve(stack.pop()) instanceof PdfDictionary item) || !seen.add(item)) {
                continue;
            }
            if (item.containsKey("A")) {
                actions(item.get("A"), "bookmark", "click", null, text(item.get("Title")));
            }
            push(stack, item.get("Next"));
            push(stack, item.get("First"));
        }
    }

    private static void push(Deque<PdfObject> stack, PdfObject obj) {
        if (obj != null) {
            stack.push(obj);
        }
    }
}
