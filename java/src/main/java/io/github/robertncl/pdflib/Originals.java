package io.github.robertncl.pdflib;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Deque;
import java.util.EnumMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.BiConsumer;
import java.util.function.Function;

/**
 * Lets the originals of what a redaction removed leave the file.
 *
 * <p>What a page draws under a redacted area is removed, or drawn from a copy ({@link Redactor}).
 * Its original stays in the file as long as the resources (ISO 32000-1, 7.8.3) of something else
 * name it, and those often name more than their content draws: many files have one dictionary of
 * resources for all pages. Here such names are taken off the resources of the pages, forms,
 * patterns and Type 3 fonts whose content does not use them, and off the page tree if no page
 * inherits them any more. A name that content might use stays.
 */
final class Originals {

    /** The resources that a redaction removes or copies. */
    private enum Kind { XObject, Pattern, ExtGState, Shading }

    /** The resources that content without resources of its own can be among. */
    private static final List<String> LOOSE_KINDS = List.of("XObject", "Pattern", "Font");

    /** How often a content stream may be compared with a list of resources, with the names that both have. */
    private static final int MAX_LOOKUPS = 5_000_000;

    private static final int MAX_INHERIT_DEPTH = 64;

    /** The resources of one kind, such as XObjects, that name something that is gone. */
    private static final class Entries {
        final PdfDictionary dictionary;
        final Set<String> held; // the names in question
        final Set<String> used = new HashSet<>(); // by the content that has these resources
        final Set<PdfObject> read = identitySet(); // the content streams looked at, and arrays of them
        PdfReference ref; // without the names that are not used

        Entries(PdfDictionary dictionary, Set<String> held) {
            this.dictionary = dictionary;
            this.held = held;
        }
    }

    private static final class Resources {
        final PdfDictionary dictionary;
        final Map<Kind, Entries> lists = new EnumMap<>(Kind.class);
        final List<Integer> users = new ArrayList<>(); // object numbers
        boolean onPage; // whether a page has them

        Resources(PdfDictionary dictionary) {
            this.dictionary = dictionary;
        }
    }

    private final PdfReader reader;
    private final Set<Integer> gone;
    private final Function<PdfObject, PdfObject> current;
    private final BiConsumer<Integer, PdfObject> put;
    private final Function<PdfObject, PdfReference> add;
    private final Set<Integer> pages = new HashSet<>();
    private final Set<String> names = new HashSet<>(); // all names in question
    private final Map<PdfStream, Optional<Set<String>>> read = new IdentityHashMap<>(); // those in each content stream
    private long lookups;

    /**
     * {@code gone} has the object numbers of what was removed or copied. {@code current} gives an
     * object as the edit leaves it, {@code put} replaces one, and {@code add} adds one.
     */
    Originals(PdfReader reader, Set<Integer> gone, Function<PdfObject, PdfObject> current,
            BiConsumer<Integer, PdfObject> put, Function<PdfObject, PdfReference> add) {
        this.reader = reader;
        this.gone = gone;
        this.current = current;
        this.put = put;
        this.add = add;
        reader.getPageReferences().stream().filter(Objects::nonNull).forEach(ref -> pages.add(ref.getNumber()));
    }

    private static Set<PdfObject> identitySet() {
        return Collections.newSetFromMap(new IdentityHashMap<>());
    }

    private static PdfReference reference(int number) {
        return new PdfReference(number, 0);
    }

    /** The numbers of the objects that a resource draws from: its own, a soft mask's form and a pattern's shading. */
    static Set<Integer> heldBy(PdfObject value, Function<PdfObject, PdfObject> current) {
        Set<Integer> numbers = new HashSet<>();
        List<PdfObject> parts = new ArrayList<>();
        parts.add(value);
        if (current.apply(value) instanceof PdfDictionary d) {
            parts.add(d.get("SMask"));
            parts.add(current.apply(d.get("SMask")) instanceof PdfDictionary mask ? mask.get("G") : null);
            parts.add(d.get("Shading"));
        }
        for (PdfObject part : parts) {
            if (part instanceof PdfReference ref) {
                numbers.add(ref.getNumber());
            }
        }
        return numbers;
    }

    void drop() {
        Map<PdfDictionary, Entries> byEntries = new IdentityHashMap<>();
        Map<PdfDictionary, Resources> byDictionary = new IdentityHashMap<>();
        List<Entries> lists = new ArrayList<>();
        List<Resources> found = new ArrayList<>();
        List<PdfObject> loose = new ArrayList<>(); // forms, patterns and fonts without resources
        reachable().forEach((number, obj) -> {
            if (!pages.contains(number) && !draws(obj)) {
                return;
            }
            if (!(resources(number, obj) instanceof PdfDictionary dictionary)) {
                if (!pages.contains(number)) {
                    loose.add(obj);
                }
                return;
            }
            Resources resources = byDictionary.get(dictionary);
            if (resources == null) {
                resources = new Resources(dictionary);
                for (Kind kind : Kind.values()) {
                    if (!(current.apply(dictionary.get(kind.name())) instanceof PdfDictionary entries)) {
                        continue;
                    }
                    Entries list = byEntries.get(entries);
                    if (list == null) {
                        Set<String> held = new HashSet<>();
                        entries.entries().forEach((name, value) -> {
                            if (!Collections.disjoint(gone, heldBy(value, current))) {
                                held.add(name);
                            }
                        });
                        list = new Entries(entries, held);
                        byEntries.put(entries, list);
                        lists.add(list);
                    }
                    if (!list.held.isEmpty()) {
                        resources.lists.put(kind, list);
                    }
                }
                byDictionary.put(dictionary, resources);
                found.add(resources);
            }
            resources.users.add(number);
            resources.onPage |= pages.contains(number);
        });
        lists.forEach(list -> names.addAll(list.held));
        if (!names.isEmpty()) {
            dropNames(lists, found, loose);
        }
        dropInherited();
    }

    private void dropNames(List<Entries> lists, List<Resources> found, List<PdfObject> loose) {
        // Content without resources uses those of what draws it. If that is not a page, it may be
        // those of the page all the same (7.8.3), and then it could be any page.
        Map<PdfDictionary, List<PdfObject>> listed = new IdentityHashMap<>(); // the loose content in some resources
        Set<PdfObject> byPage = identitySet(); // loose content that pages list
        Set<PdfObject> byOther = identitySet();
        for (Resources resources : found) {
            if (!resources.lists.isEmpty()) {
                resources.users.forEach(number -> note(current.apply(reference(number)), resources.lists.values()));
            }
            for (String kind : LOOSE_KINDS) {
                if (!(current.apply(resources.dictionary.get(kind)) instanceof PdfDictionary entries)) {
                    continue;
                }
                for (PdfObject obj : listed.computeIfAbsent(entries, e -> e.entries().values().stream().map(current)
                        .filter(value -> draws(value) && resources(0, value) == null).toList())) {
                    count(1);
                    (resources.onPage ? byPage : byOther).add(obj);
                    note(obj, resources.lists.values());
                }
            }
        }
        Entries anywhere = new Entries(new PdfDictionary(), names);
        for (PdfObject obj : loose) {
            if (byOther.contains(obj) || !byPage.contains(obj)) {
                note(obj, List.of(anywhere));
            }
        }
        for (Entries list : lists) {
            Set<String> unused = new HashSet<>(list.held);
            unused.removeIf(name -> list.used.contains(name) || anywhere.used.contains(name));
            if (!unused.isEmpty()) {
                Map<String, PdfObject> left = new LinkedHashMap<>(list.dictionary.entries());
                unused.forEach(left::remove);
                list.ref = add.apply(new PdfDictionary(left));
            }
        }
        for (Resources resources : found) {
            if (resources.lists.values().stream().allMatch(list -> list.ref == null)) {
                continue;
            }
            PdfDictionary dictionary = new PdfDictionary(resources.dictionary.entries());
            resources.lists.forEach((kind, list) -> {
                if (list.ref != null) {
                    dictionary.put(kind.name(), list.ref);
                }
            });
            PdfReference shared = add.apply(dictionary);
            for (int number : resources.users) {
                PdfObject obj = current.apply(reference(number));
                PdfDictionary d = new PdfDictionary(dictionary(obj).entries());
                d.put("Resources", shared);
                put.accept(number, obj instanceof PdfStream stream ? new PdfStream(stream.getData(), d) : d);
            }
        }
    }

    private static PdfDictionary dictionary(PdfObject obj) {
        return obj instanceof PdfStream stream ? stream.getDictionary() : obj instanceof PdfDictionary d ? d : null;
    }

    /**
     * The objects that the document uses, by number, but those that are gone, and what only they
     * use: if something draws them after all, they keep what they have.
     */
    private Map<Integer, PdfObject> reachable() {
        Map<Integer, PdfObject> found = new TreeMap<>();
        Deque<PdfObject> stack = new ArrayDeque<>();
        stack.push(reader.getTrailer().get("Root"));
        while (!stack.isEmpty()) {
            PdfObject obj = stack.pop();
            if (obj instanceof PdfReference ref) {
                if (!gone.contains(ref.getNumber()) && !found.containsKey(ref.getNumber())) {
                    PdfObject target = current.apply(ref);
                    found.put(ref.getNumber(), target);
                    stack.push(target);
                }
            } else if (obj instanceof PdfArray array) {
                array.forEach(stack::push);
            } else if (dictionary(obj) != null) {
                dictionary(obj).entries().values().forEach(stack::push);
            }
        }
        return found;
    }

    /** Whether an object is a form, a tiling pattern or a Type 3 font. */
    private boolean draws(PdfObject obj) {
        PdfDictionary d = dictionary(obj);
        if (d == null) {
            return false;
        }
        PdfObject subtype = current.apply(d.get("Subtype"));
        return obj instanceof PdfStream
                ? d.containsKey("Resources") || new PdfName("Form").equals(subtype)
                        || new PdfInteger(1).equals(current.apply(d.get("PatternType")))
                : new PdfName("Type3").equals(subtype);
    }

    /** What a content stream, a page or a Type 3 font has as resources; null if it has none. */
    private PdfObject resources(int number, PdfObject obj) {
        PdfDictionary d = dictionary(obj);
        for (int i = 0; i < MAX_INHERIT_DEPTH && d != null; i++) {
            if (d.containsKey("Resources")) {
                return current.apply(d.get("Resources"));
            }
            if (!pages.contains(number) || !(d.get("Parent") instanceof PdfReference parent)) {
                break;
            }
            d = current.apply(parent) instanceof PdfDictionary node ? node : null;
        }
        return null;
    }

    /** Notes the names that the content of {@code obj} uses. */
    private void note(PdfObject obj, Collection<Entries> all) {
        if (all.isEmpty()) {
            return;
        }
        PdfObject content = obj instanceof PdfDictionary d
                ? current.apply(d.get(d.containsKey("CharProcs") ? "CharProcs" : "Contents")) : obj;
        List<Entries> lists = all.stream().filter(list -> !list.read.contains(content)).toList();
        Collection<PdfObject> items = content instanceof PdfDictionary d ? d.entries().values()
                : content instanceof PdfArray array ? array.items() : List.of(content);
        for (PdfObject item : items) {
            if (!(current.apply(item) instanceof PdfStream stream)) {
                continue;
            }
            for (Entries list : lists) {
                count(1);
                if (list.read.add(stream)) {
                    Set<String> found = names(stream).orElse(list.held);
                    count(Math.min(found.size(), list.held.size()));
                    boolean few = found.size() < list.held.size();
                    (few ? found : list.held).stream().filter((few ? list.held : found)::contains).forEach(list.used::add);
                }
            }
        }
        lists.forEach(list -> list.read.add(content));
    }

    private void count(int more) {
        lookups += more;
        if (lookups > MAX_LOOKUPS) {
            throw new PdfSyntaxException("it takes more than " + MAX_LOOKUPS
                    + " lookups to find what still uses the redacted resources");
        }
    }

    /** Which of the names in question a content stream has, if only in a string; empty if it cannot be read. */
    private Optional<Set<String>> names(PdfStream stream) {
        Optional<Set<String>> known = read.get(stream);
        if (known == null) {
            try {
                known = Optional.of(names(reader.decodeStream(stream)));
            } catch (PdfException e) {
                known = Optional.empty();
            }
            read.put(stream, known);
        }
        return known;
    }

    private Set<String> names(byte[] data) {
        Set<String> found = new HashSet<>();
        for (int i = 0; i < data.length; i++) {
            if (data[i] != '/') {
                continue;
            }
            Parser.ByteBuilder raw = new Parser.ByteBuilder();
            for (; i + 1 < data.length && "\0\t\n\f\r ()<>[]{}/%".indexOf(data[i + 1] & 0xFF) < 0; i++) {
                int high = data[i + 1] == '#' && i + 3 < data.length ? Character.digit(data[i + 2], 16) : -1;
                int low = high >= 0 ? Character.digit(data[i + 3], 16) : -1;
                int value = low >= 0 ? high * 16 + low : data[i + 1];
                i += low >= 0 ? 2 : 0;
                if (value != 0) {
                    raw.add((byte) value);
                }
            }
            String name = Parser.decodeName(raw.toArray());
            if (names.contains(name)) {
                found.add(name);
            }
        }
        return found;
    }

    /** Takes resources that no page inherits off the page tree. */
    private void dropInherited() {
        Set<Integer> above = new TreeSet<>(); // the nodes above the pages
        Set<Integer> walked = new HashSet<>(); // those up to the first with resources
        Set<Integer> used = new HashSet<>();
        List<PdfDictionary> all = reader.getPages();
        List<PdfReference> refs = reader.getPageReferences();
        for (int i = 0; i < all.size(); i++) {
            PdfObject page = refs.get(i) == null ? all.get(i) : current.apply(refs.get(i));
            for (boolean inherits : new boolean[] {false, true}) {
                PdfObject node = page;
                while (node instanceof PdfDictionary d && !(inherits && d.containsKey("Resources"))) {
                    if (!(d.get("Parent") instanceof PdfReference parent)
                            || !(inherits ? walked : above).add(parent.getNumber())) {
                        break;
                    }
                    node = current.apply(parent);
                    if (inherits && node instanceof PdfDictionary p && p.containsKey("Resources")) {
                        used.add(parent.getNumber());
                    }
                }
            }
        }
        above.removeAll(used);
        above.removeAll(pages);
        for (int number : above) {
            if (current.apply(reference(number)) instanceof PdfDictionary node && node.containsKey("Resources")) {
                PdfDictionary copy = new PdfDictionary(node.entries());
                copy.remove("Resources");
                put.accept(number, copy);
            }
        }
    }
}
