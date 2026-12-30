package io.github.robertncl.pdflib;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.Collection;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * Keeps the settings of the layers (optional content, ISO 32000-1:2008, 8.11) that copied pages use.
 * Internal: the public API is {@link Assembler} and {@link Editor#insertPages}.
 *
 * <p>The groups themselves are copied with the content, images and annotations that name them. Whether a group
 * shows is not said there but in the source's catalog: in the default configuration (8.11.4.3) of its OCProperties,
 * without which every group shows. So what it says about the groups that were copied goes into the configuration of
 * the result: which are hidden or locked, their places in the viewer's list with the groups and labels above them,
 * the radio groups they are in, and which of their usages apply when the document is shown, printed or exported.
 */
final class LayerCopier {

    /** The intent that a group or configuration has if it names none (Tables 98 and 101). */
    static final List<String> VIEW = List.of("View");

    private static final int MAX_NAMES = 32; // read of an array of names

    // What a usage application dictionary (Table 103) can say: its event, and one of its categories.
    private static final List<String> EVENTS = List.of("View", "Print", "Export");
    private static final List<String> CATEGORIES = List.of("CreatorInfo", "Language", "Export", "Zoom", "Print", "View",
            "User", "PageElement");

    private LayerCopier() {
    }

    /** What the default configuration says about a group. */
    private static final class Group {
        final int place; // in the list of all groups
        final List<String> intents;
        final boolean counts; // whether the configuration is for one of its intents: otherwise it always shows
        boolean visible;
        boolean locked;
        final BitSet uses = new BitSet(); // an event and a category: the index of the one, times 8, and of the other
        final List<Integer> radio = new ArrayList<>(); // the radio groups it is in
        final List<Integer> items = new ArrayList<>(); // its places in the viewer's list

        Group(int place, boolean visible, List<String> intents, boolean counts) {
            this.place = place;
            this.visible = visible;
            this.intents = intents;
            this.counts = counts;
        }
    }

    /**
     * An item of the viewer's list: the index of the array it is in (-1 for the outermost), the reference to its
     * group (null for an array), and for an array the index of the group that it is under (or -1).
     */
    private record Item(int parent, PdfReference group, int above) {
    }

    private record Pending(PdfObject array, int index, int depth) {
    }

    /**
     * The groups of a document and its default configuration, read once however many documents its pages go to. What
     * cannot be read is taken as missing, as viewers do: the pages can still be copied.
     */
    static final class Tree {
        private final PdfReader reader;
        private final Map<Integer, Group> groups = new HashMap<>(); // by object number
        private final List<Item> order = new ArrayList<>();
        private final Map<Integer, PdfObject> labels = new HashMap<>(); // of the arrays that have one
        private final Set<Integer> unreadable = new HashSet<>(); // objects: tried only once
        private List<String> configIntents = VIEW;

        Tree(PdfReader reader) {
            this.reader = reader;
            if (!(read(reader.getCatalog().get("OCProperties")) instanceof PdfDictionary properties)
                    || !(read(properties.get("OCGs")) instanceof PdfArray listed)) {
                return;
            }
            PdfDictionary config = read(properties.get("D")) instanceof PdfDictionary d ? d : new PdfDictionary();
            boolean shown = !new PdfName("OFF").equals(read(config.get("BaseState")));
            configIntents = intents(config);
            for (PdfObject item : listed) {
                if (item instanceof PdfReference ref && !groups.containsKey(ref.getNumber())
                        && read(ref) instanceof PdfDictionary group) {
                    List<String> own = intents(group);
                    groups.put(ref.getNumber(), new Group(groups.size(), shown, own, counts(configIntents, own)));
                }
            }
            members(config.get("ON")).forEach(group -> group.visible = true);
            members(config.get("OFF")).forEach(group -> group.visible = false);
            members(config.get("Locked")).forEach(group -> group.locked = true);
            readRadioGroups(read(config.get("RBGroups")));
            readUses(read(config.get("AS")));
            readOrder(config.get("Order"));
        }

        /** Whether the object is a group that the document lists. */
        boolean isGroup(int number) {
            return groups.containsKey(number);
        }

        /** The intents that the configuration is for. */
        List<String> configIntents() {
            return configIntents;
        }

        private PdfObject read(PdfObject value) {
            if (!(value instanceof PdfReference ref)) {
                return reader.resolve(value);
            }
            if (unreadable.contains(ref.getNumber())) {
                return PdfNull.INSTANCE;
            }
            try {
                return reader.resolve(ref);
            } catch (PdfException e) {
                unreadable.add(ref.getNumber());
                return PdfNull.INSTANCE;
            }
        }

        /** The names in the Intent of a group or configuration (Tables 98 and 101). */
        private List<String> intents(PdfDictionary d) {
            return d.containsKey("Intent") ? names(d.get("Intent")) : VIEW;
        }

        private List<String> names(PdfObject value) {
            List<String> names = new ArrayList<>();
            PdfObject resolved = read(value);
            if (resolved instanceof PdfArray items) {
                for (int i = 0; i < Math.min(items.size(), MAX_NAMES); i++) {
                    if (read(items.get(i)) instanceof PdfName name) {
                        names.add(name.getValue());
                    }
                }
            } else if (resolved instanceof PdfName name) {
                names.add(name.getValue());
            }
            return names;
        }

        private List<Group> members(PdfObject value) {
            List<Group> members = new ArrayList<>();
            if (read(value) instanceof PdfArray items) {
                for (PdfObject item : items) {
                    if (item instanceof PdfReference ref && groups.containsKey(ref.getNumber())) {
                        members.add(groups.get(ref.getNumber()));
                    }
                }
            }
            return members;
        }

        private void readRadioGroups(PdfObject listed) {
            Set<Integer> seen = new HashSet<>();
            if (listed instanceof PdfArray items) {
                for (int i = 0; i < items.size(); i++) {
                    if (items.get(i) instanceof PdfReference ref && !seen.add(ref.getNumber())) {
                        continue;
                    }
                    for (Group group : members(items.get(i))) {
                        if (group.radio.isEmpty() || group.radio.get(group.radio.size() - 1) != i) {
                            group.radio.add(i);
                        }
                    }
                }
            }
        }

        private void readUses(PdfObject listed) {
            if (!(listed instanceof PdfArray items)) {
                return;
            }
            Map<Integer, BitSet> done = new HashMap<>(); // the uses read of each array of groups
            Set<Integer> seen = new HashSet<>();
            for (PdfObject item : items) {
                if (item instanceof PdfReference ref && !seen.add(ref.getNumber())
                        || !(read(item) instanceof PdfDictionary d)
                        || !(read(d.get("Event")) instanceof PdfName event) || !EVENTS.contains(event.getValue())) {
                    continue;
                }
                BitSet uses = new BitSet();
                for (String category : names(d.get("Category"))) {
                    if (CATEGORIES.contains(category)) {
                        uses.set(EVENTS.indexOf(event.getValue()) * CATEGORIES.size() + CATEGORIES.indexOf(category));
                    }
                }
                if (d.get("OCGs") instanceof PdfReference ref) {
                    BitSet before = done.computeIfAbsent(ref.getNumber(), k -> new BitSet());
                    uses.andNot(before);
                    before.or(uses);
                }
                if (!uses.isEmpty()) {
                    members(d.get("OCGs")).forEach(group -> group.uses.or(uses));
                }
            }
        }

        private void readOrder(PdfObject outermost) {
            Deque<Pending> stack = new ArrayDeque<>();
            stack.push(new Pending(outermost, -1, 0));
            Set<Integer> seen = new HashSet<>();
            int budget = Layers.MAX_ORDER_ITEMS; // items looked at, in all the arrays together
            while (!stack.isEmpty() && budget > 0) {
                Pending next = stack.pop();
                if (next.array() instanceof PdfReference ref && !seen.add(ref.getNumber())
                        || !(read(next.array()) instanceof PdfArray array)) {
                    continue;
                }
                int above = -1;
                int count = Math.min(array.size(), budget);
                for (int i = 0; i < count; i++) {
                    PdfObject item = array.get(i);
                    if (item instanceof PdfReference ref && groups.containsKey(ref.getNumber())) {
                        above = order.size();
                        groups.get(ref.getNumber()).items.add(above);
                        order.add(new Item(next.index(), ref, -1));
                        continue;
                    }
                    PdfObject value = read(item);
                    if (value instanceof PdfArray && next.depth() < Layers.MAX_ORDER_DEPTH) {
                        stack.push(new Pending(item, order.size(), next.depth() + 1));
                        order.add(new Item(next.index(), null, above));
                    } else if (value instanceof PdfString && i == 0 && next.index() >= 0) {
                        labels.put(next.index(), item);
                    }
                    above = -1;
                }
                budget -= count;
            }
        }

        /**
         * The items of the viewer's list that these groups have, and what they are in: the arrays, and the group
         * before an array without a label, as the groups in the array are under it.
         */
        private Set<Integer> listed(Set<Integer> numbers) {
            Set<Integer> kept = new TreeSet<>();
            for (int number : numbers) {
                for (int i : groups.get(number).items) {
                    while (i >= 0 && kept.add(i)) {
                        Item item = order.get(i);
                        if (item.above() >= 0 && !labels.containsKey(i)) {
                            kept.add(item.above());
                        }
                        i = item.parent();
                    }
                }
            }
            return kept;
        }
    }

    /** Whether a configuration for {@code intents} says something about a group with its {@code own} (8.11.2.3). */
    private static boolean counts(List<String> intents, List<String> own) {
        return intents.contains("All") || own.stream().anyMatch(intents::contains);
    }

    /**
     * What a configuration for {@code intents} has to say about the groups that were copied, or null if there are
     * none. The groups above them in the viewer's list are copied too.
     */
    static Layers.Settings copied(Collection<PageCopier> copiers, List<String> intents) {
        Layers.Settings out = new Layers.Settings();
        TreeMap<Integer, List<PdfObject>> uses = new TreeMap<>();
        for (PageCopier copier : copiers) {
            Tree tree = copier.reader().layerTree();
            Set<Integer> used = copier.copied(tree.groups.keySet());
            Map<Integer, PdfArray> arrays = new HashMap<>();
            for (int i : tree.listed(used)) {
                Item item = tree.order.get(i);
                PdfObject copy;
                if (item.group() == null) {
                    PdfArray array = new PdfArray();
                    if (tree.labels.containsKey(i)) {
                        array.add(copier.copyObject(tree.labels.get(i)));
                    }
                    arrays.put(i, array);
                    copy = array;
                } else {
                    copy = copier.copyObject(item.group());
                    if (!(copy instanceof PdfReference)) {
                        continue;
                    }
                    used.add(item.group().getNumber());
                }
                if (item.parent() < 0) {
                    out.order.add(copy);
                } else {
                    arrays.get(item.parent()).add(copy);
                }
            }
            TreeMap<Integer, List<PdfObject>> radio = new TreeMap<>();
            List<Integer> numbers = new ArrayList<>(used);
            numbers.sort(Comparator.comparingInt(number -> tree.groups.get(number).place));
            for (int number : numbers) {
                Group group = tree.groups.get(number);
                PdfReference copied = copier.copyOf(number);
                out.groups.add(copied);
                if (group.locked) {
                    out.locked.add(copied);
                }
                group.radio.forEach(i -> radio.computeIfAbsent(i, k -> new ArrayList<>()).add(copied));
                (group.visible || !group.counts ? out.shown : out.hidden).add(copied);
                if (!group.counts) {
                    continue;
                }
                group.uses.stream().forEach(use -> uses.computeIfAbsent(use, k -> new ArrayList<>()).add(copied));
                if (!intents.isEmpty() && !counts(intents, group.intents)) { // it would always show in the result
                    PdfArray names = new PdfArray();
                    group.intents.forEach(name -> names.add(new PdfName(name)));
                    copier.write(copied, ((PdfDictionary) copier.copyObject(tree.reader.get(new PdfReference(number, 0))))
                            .put("Intent", names.add(new PdfName(intents.get(0)))));
                }
            }
            radio.values().stream().filter(group -> group.size() > 1).forEach(group -> out.radioGroups.add(new PdfArray(group)));
        }
        uses.forEach((use, groups) -> out.uses.add(new PdfDictionary()
                .put("Event", new PdfName(EVENTS.get(use / CATEGORIES.size()))).put("OCGs", new PdfArray(groups))
                .put("Category", PdfArray.of(new PdfName(CATEGORIES.get(use % CATEGORIES.size()))))));
        return out.groups.isEmpty() ? null : out;
    }
}
