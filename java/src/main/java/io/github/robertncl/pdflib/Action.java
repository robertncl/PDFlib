package io.github.robertncl.pdflib;

import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.function.BiConsumer;
import java.util.function.Function;

/**
 * What a click on a link, opening a page or opening the document does (ISO 32000-1:2008, 12.6). Make one with a
 * function here, and give it to a link, a bookmark, a page or the document:
 *
 * <pre>{@code
 * page.addActionLink(72, 700, 90, 16, Action.goToFile("annex.pdf", 2), "The annex");
 * page.addActionLink(72, 670, 90, 16, Action.named("Print"), "Print this");
 * doc.addBookmark("Our web site", Action.uri("https://example.com"));
 * page.setOnOpen(Action.setLayers(List.of(plan), List.of(), List.of()));
 * doc.setOpenAction(Action.goTo(page, 500.0).then(Action.javaScript("app.alert('Welcome');")));
 * doc.addScript("helpers", "function twice(x) { return 2 * x; }");
 * }</pre>
 *
 * <p>An action can be used in several places of one document. {@link PdfReader#getActions()} lists those of a file.
 */
public final class Action {

    /** Gives the references of the pages and layers that an action names, when it is written. */
    record Context(Function<Page, PdfReference> page, Function<Layer, PdfReference> layer) {
    }

    private static final List<String> NAMES = List.of("NextPage", "PrevPage", "FirstPage", "LastPage", "Print");
    // The bits of the flags for each way to send a form (Table 237).
    private static final Map<String, Integer> FORMATS = Map.of("fdf", 0, "html", 1 << 2, "xfdf", 1 << 5, "pdf", 1 << 8);

    private final String kind;
    private final BiConsumer<PdfDictionary, Context> entries;
    private final String address;
    private final String command;
    private final List<Page> pages;
    private final List<Layer> layers;
    private final List<Action> following;

    private Action(String kind, String address, String command, List<Page> pages, List<Layer> layers, List<Action> following,
            BiConsumer<PdfDictionary, Context> entries) {
        this.kind = kind;
        this.address = address;
        this.command = command;
        this.pages = pages;
        this.layers = layers;
        this.following = following;
        this.entries = entries;
    }

    private static Action of(String kind, String address, BiConsumer<PdfDictionary, Context> entries) {
        return new Action(kind, address, null, List.of(), List.of(), List.of(), entries);
    }

    /** The type of the action, as the file has it: {@code "URI"}, {@code "JavaScript"}... */
    public String getKind() {
        return kind;
    }

    /** The command of a named action, such as {@code "NextPage"}; else null. */
    public String getCommand() {
        return command;
    }

    /** What describes a link that has no other description, or null. */
    String address() {
        return address;
    }

    /** This action, and {@code actions} after it (12.6.2, Next). */
    public Action then(Action... actions) {
        List<Action> all = new ArrayList<>(following);
        for (Action action : actions) {
            if (action == null) {
                throw new IllegalArgumentException("an action can be followed by actions only");
            }
            all.add(action);
        }
        return new Action(kind, address, command, pages, layers, List.copyOf(all), entries);
    }

    // -- the types of actions -------------------------------------------------------------------

    /** Opens an address, such as that of a web page (12.6.4.7): printable ASCII, other characters percent-encoded. */
    public static Action uri(String address) {
        PdfString uri = new PdfString(checkAddress(address).getBytes(StandardCharsets.US_ASCII));
        return of("URI", address, (d, context) -> d.put("URI", uri));
    }

    private static String checkAddress(String address) {
        if (address == null || address.isEmpty() || !address.chars().allMatch(c -> c >= 0x20 && c <= 0x7E)) {
            throw new IllegalArgumentException("a link's URI is printable ASCII; percent-encode other characters");
        }
        return address;
    }

    /** Goes to a page of the document (12.6.4.2). */
    public static Action goTo(Page page) {
        return goTo(page, null);
    }

    /** Goes to a page of the document: with {@code top}, to that height of it; with null, to the whole page. */
    public static Action goTo(Page page, Double top) {
        if (page == null) {
            throw new IllegalArgumentException("the action needs a page");
        }
        Document.checkTop(top);
        return new Action("GoTo", null, null, List.of(page), List.of(), List.of(),
                (d, context) -> d.put("D", Document.destination(context.page().apply(page), top)));
    }

    /** Goes to a page of another PDF file, as {@link #goToFile(String, int, Double, Boolean)} does. */
    public static Action goToFile(String file, int page) {
        return goToFile(file, page, null, null);
    }

    /**
     * Goes to a page of another PDF file (12.6.4.3), by its index from zero.
     *
     * @param file a path from where this file is, with {@code /} between folders
     * @param top the height of the page to go to, or null for the whole page
     * @param newWindow whether to open it in a window of its own; null leaves that to the viewer
     */
    public static Action goToFile(String file, int page, Double top, Boolean newWindow) {
        if (page < 0) {
            throw new IllegalArgumentException("a page of another file is its index, from zero");
        }
        Document.checkTop(top);
        return of("GoToR", checkPath(file), (d, context) -> {
            d.put("F", file(file)).put("D", top == null ? PdfArray.of(page, new PdfName("Fit"))
                    : PdfArray.of(page, new PdfName("XYZ"), PdfNull.INSTANCE, top, PdfNull.INSTANCE));
            window(d, newWindow);
        });
    }

    /** Opens a file with the application that it is for, as {@link #launch(String, Boolean)} does. */
    public static Action launch(String file) {
        return launch(file, null);
    }

    /**
     * Opens a file with the application that it is for (12.6.4.5); viewers ask the user first, or refuse. The
     * arguments are as for {@link #goToFile(String, int, Double, Boolean)}.
     */
    public static Action launch(String file, Boolean newWindow) {
        return of("Launch", checkPath(file), (d, context) -> window(d.put("F", file(file)), newWindow));
    }

    /**
     * Does what a command of the viewer does (12.6.4.11): {@code "NextPage"}, {@code "PrevPage"}, {@code "FirstPage"},
     * {@code "LastPage"}, or {@code "Print"}, which the standard does not name but viewers know.
     */
    public static Action named(String name) {
        if (name == null || !NAMES.contains(name)) {
            throw new IllegalArgumentException(
                    "a named action is one of " + String.join(", ", NAMES) + ", got '" + name + "'");
        }
        return new Action("Named", null, name, List.of(), List.of(), List.of(),
                (d, context) -> d.put("N", new PdfName(name)));
    }

    /** Runs a script (12.6.4.16), if the viewer runs scripts; many do not. */
    public static Action javaScript(String code) {
        if (code == null || code.isEmpty()) {
            throw new IllegalArgumentException("a script needs code");
        }
        return of("JavaScript", null, (d, context) -> d.put("JS", PdfString.text(code)));
    }

    /** Sends the values of the whole form to an address as FDF. */
    public static Action submitForm(String address) {
        return submitForm(address, "fdf", null, false, false);
    }

    /**
     * Sends the values of the form to an address (12.7.5.2).
     *
     * @param format {@code "fdf"}, {@code "xfdf"}, {@code "html"} (as a web page's form does) or {@code "pdf"} (the
     *     whole file)
     * @param fields the full names of the fields to send, or null for all
     * @param exclude whether {@code fields} are those not to send instead
     * @param includeEmpty whether to send those without a value too
     */
    public static Action submitForm(String address, String format, List<String> fields, boolean exclude,
            boolean includeEmpty) {
        PdfString url = new PdfString(checkAddress(address).getBytes(StandardCharsets.US_ASCII));
        if (format == null || !FORMATS.containsKey(format)) {
            throw new IllegalArgumentException("a form is sent as one of fdf, html, xfdf, pdf, got '" + format + "'");
        }
        int flags = FORMATS.get(format) | (includeEmpty ? 1 << 1 : 0) | (exclude ? 1 : 0);
        List<String> names = checkFields(fields, exclude);
        return of("SubmitForm", address, (d, context) -> {
            d.put("F", new PdfDictionary().put("Type", new PdfName("Filespec")).put("FS", new PdfName("URL")).put("F", url));
            fields(d, names, flags);
        });
    }

    /** Gives all fields of the form their default values again. */
    public static Action resetForm() {
        return resetForm(null, false);
    }

    /**
     * Gives fields their default values again (12.7.5.3): those with the full names {@code fields}, or with
     * {@code exclude} all but those; with null, all.
     */
    public static Action resetForm(List<String> fields, boolean exclude) {
        List<String> names = checkFields(fields, exclude);
        return of("ResetForm", null, (d, context) -> fields(d, names, exclude ? 1 : 0));
    }

    /** Hides form fields, by their full names, or shows them (12.6.4.10). */
    public static Action hide(List<String> fields, boolean hidden) {
        List<String> names = List.copyOf(fields);
        if (names.isEmpty()) {
            throw new IllegalArgumentException("name the fields to hide or show");
        }
        return of("Hide", null, (d, context) -> d.put("T", texts(names)).put("H", PdfBoolean.of(hidden)));
    }

    /**
     * Shows and hides layers of the document, and changes those in {@code toggle} from the one to the other
     * (12.6.4.12).
     */
    public static Action setLayers(List<Layer> show, List<Layer> hide, List<Layer> toggle) {
        List<List<Layer>> listed = List.of(List.copyOf(show), List.copyOf(hide), List.copyOf(toggle));
        List<Layer> all = listed.stream().flatMap(Collection::stream).toList();
        if (all.isEmpty()) {
            throw new IllegalArgumentException("name the layers to show or hide");
        }
        return new Action("SetOCGState", null, null, List.of(), all, List.of(), (d, context) -> {
            PdfArray state = new PdfArray();
            for (int i = 0; i < 3; i++) {
                if (!listed.get(i).isEmpty()) {
                    state.add(new PdfName(List.of("ON", "OFF", "Toggle").get(i)));
                    listed.get(i).forEach(layer -> state.add(context.layer().apply(layer)));
                }
            }
            d.put("State", state);
        });
    }

    // -- writing --------------------------------------------------------------------------------

    /** This action and those after it. */
    List<Action> all() {
        List<Action> out = new ArrayList<>();
        Deque<Action> stack = new ArrayDeque<>(List.of(this));
        while (!stack.isEmpty()) {
            Action action = stack.pop();
            out.add(action);
            for (int i = action.following.size() - 1; i >= 0; i--) {
                stack.push(action.following.get(i));
            }
        }
        return out;
    }

    /** Returns {@code action}, which may be null, unless it names a page or layer that is not {@code owner}'s. */
    static Action check(Action action, PageOwner owner) {
        if (action != null) {
            for (Action next : action.all()) {
                next.pages.forEach(owner::checkPage);
                if (next.layers.stream().anyMatch(layer -> layer.owner != owner)) {
                    throw new IllegalArgumentException("the layer belongs to another document");
                }
            }
        }
        return action;
    }

    PdfDictionary dictionary(Context context) {
        PdfDictionary d = new PdfDictionary().put("S", new PdfName(kind));
        entries.accept(d, context);
        if (!following.isEmpty()) {
            List<PdfDictionary> next = following.stream().map(action -> action.dictionary(context)).toList();
            d.put("Next", next.size() == 1 ? next.get(0) : new PdfArray(next));
        }
        return d;
    }

    private static List<String> checkFields(List<String> fields, boolean exclude) {
        if (fields == null) {
            if (exclude) {
                throw new IllegalArgumentException("name the fields to exclude");
            }
            return List.of();
        }
        if (fields.isEmpty()) {
            throw new IllegalArgumentException("name at least one field, or leave the fields out for all of them");
        }
        return List.copyOf(fields);
    }

    /** The entries that say which fields an action on a form is for, none if for all, and how. */
    private static void fields(PdfDictionary d, List<String> names, int flags) {
        if (!names.isEmpty()) {
            d.put("Fields", texts(names));
        }
        if (flags != 0) {
            d.put("Flags", flags);
        }
    }

    private static PdfArray texts(List<String> names) {
        return new PdfArray(names.stream().map(PdfString::text).toList());
    }

    private static String checkPath(String file) {
        if (file == null || file.isEmpty()) {
            throw new IllegalArgumentException("the action needs the path of a file");
        }
        return file;
    }

    /** A file specification (7.11.3). */
    private static PdfDictionary file(String file) {
        return new PdfDictionary().put("Type", new PdfName("Filespec"))
                .put("F", PdfString.text(file)).put("UF", PdfString.text(file));
    }

    private static void window(PdfDictionary d, Boolean newWindow) {
        if (newWindow != null) {
            d.put("NewWindow", PdfBoolean.of(newWindow));
        }
    }

    @Override
    public String toString() {
        return "Action(" + kind + ")";
    }

    /** The actions of a document as a whole, new or edited. */
    static final class Acting {

        Action open;
        private final Map<PdfString, PdfDictionary> scripts = new java.util.HashMap<>();

        boolean isEmpty() {
            return open == null && scripts.isEmpty();
        }

        boolean hasScripts() {
            return !scripts.isEmpty();
        }

        void addScript(String name, String code) {
            if (name == null || name.isEmpty()) {
                throw new IllegalArgumentException("a script of the document needs a name");
            }
            PdfDictionary script = javaScript(code).dictionary(null);
            if (scripts.putIfAbsent(PdfString.text(name), script) != null) {
                throw new IllegalArgumentException("the document already has a script called '" + name + "'");
            }
        }

        /**
         * The names and actions of a JavaScript name tree (7.7.4), in the order that it needs. {@code others} are those
         * that the document has: one with the name of a new one is left out.
         */
        PdfDictionary tree(Map<PdfString, PdfObject> others) {
            Map<PdfString, PdfObject> all = new java.util.HashMap<>(others);
            all.putAll(scripts);
            List<PdfString> names = new ArrayList<>(all.keySet());
            names.sort((a, b) -> Arrays.compareUnsigned(a.getValue(), b.getValue()));
            PdfArray out = new PdfArray();
            for (PdfString name : names) {
                out.add(new PdfString(name.getValue()));
                out.add(all.get(name));
            }
            return new PdfDictionary().put("Names", out);
        }
    }

    /** The additional actions (12.6.3) of a page, or null if it has none. */
    static PdfDictionary events(Page page, Context context) {
        PdfDictionary events = new PdfDictionary();
        if (page.getOnOpen() != null) {
            events.put("O", page.getOnOpen().dictionary(context));
        }
        if (page.getOnClose() != null) {
            events.put("C", page.getOnClose().dictionary(context));
        }
        return events.entries().isEmpty() ? null : events;
    }
}
