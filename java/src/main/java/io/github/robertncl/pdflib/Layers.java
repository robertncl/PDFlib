package io.github.robertncl.pdflib;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.function.UnaryOperator;

/**
 * Layers: optional content (ISO 32000-1, 8.11) that a viewer can show or hide, and print or not;
 * writing them for {@link Document} and {@link Editor}, reading them for {@link PdfReader}.
 *
 * <p>Each layer is an optional content group (8.11.2). The catalog's OCProperties (8.11.4.3)
 * lists them with one configuration: its Order array nests a layer under its parent in the
 * viewer's list, OFF lists the hidden layers, Locked those the user cannot show or hide, and
 * RBGroups the radio groups, of which at most one layer shows at a time. A layer with a printable
 * setting has a Print usage (8.11.4.4) and the configuration an AS entry that applies it when
 * printing. PDF/A forbids AS (ISO 19005-2, 6.9), so that setting cannot be used there.
 *
 * <p>Untrusted files: at most {@link #MAX_LAYERS} groups are read, and of the Order array at most
 * {@link #MAX_ORDER_ITEMS} items, {@link #MAX_ORDER_DEPTH} levels deep.
 */
final class Layers {

    static final int MAX_LAYERS = 10_000;
    static final int MAX_ORDER_DEPTH = 32;
    static final int MAX_ORDER_ITEMS = 4 * MAX_LAYERS; // items of the Order arrays looked at, in all

    private Layers() {
    }

    static List<Layer> checkRadioGroup(List<Layer> layers, Object owner) {
        List<Layer> group = new ArrayList<>(layers);
        if (group.size() < 2) {
            throw new IllegalArgumentException("a radio group needs at least two layers");
        }
        Set<Layer> seen = java.util.Collections.newSetFromMap(new IdentityHashMap<>());
        int visible = 0;
        for (Layer layer : group) {
            if (layer == null || layer.owner != owner) {
                throw new IllegalArgumentException("a radio group's layers must be layers of this document");
            }
            if (!seen.add(layer)) {
                throw new IllegalArgumentException("a layer is in the radio group twice");
            }
            visible += layer.isVisible() ? 1 : 0;
        }
        if (visible > 1) {
            throw new IllegalArgumentException("at most one layer of a radio group can be visible");
        }
        return group;
    }

    /** Writes each layer's group, in the order they were made; their references by layer. */
    static Map<Layer, PdfReference> writeGroups(Function<PdfObject, PdfReference> add, List<Layer> layers) {
        Map<Layer, PdfReference> refs = new IdentityHashMap<>();
        for (Layer layer : layers) {
            PdfDictionary group = new PdfDictionary().put("Type", new PdfName("OCG")).put("Name", PdfString.text(layer.getName()));
            if (layer.getPrintable() != null) {
                group.put("Usage", new PdfDictionary().put("Print", new PdfDictionary()
                        .put("PrintState", new PdfName(layer.getPrintable() ? "ON" : "OFF"))));
            }
            refs.put(layer, add.apply(group));
        }
        return refs;
    }

    /** The Order array (Table 101): each layer, followed by an array of the layers under it. */
    private static List<PdfObject> order(List<Layer> layers, Map<Layer, PdfReference> refs) {
        Map<Layer, List<Layer>> children = new IdentityHashMap<>();
        List<Layer> top = new ArrayList<>();
        for (Layer layer : layers) {
            if (layer.getParent() == null) {
                top.add(layer);
            } else {
                children.computeIfAbsent(layer.getParent(), k -> new ArrayList<>()).add(layer);
            }
        }
        return items(top, children, refs);
    }

    private static List<PdfObject> items(List<Layer> layers, Map<Layer, List<Layer>> children,
            Map<Layer, PdfReference> refs) {
        List<PdfObject> out = new ArrayList<>();
        for (Layer layer : layers) {
            out.add(refs.get(layer));
            if (children.containsKey(layer)) {
                out.add(new PdfArray(items(children.get(layer), children, refs)));
            }
        }
        return out;
    }

    /**
     * The default configuration dictionary (Table 101) for {@code layers}, added to {@code base}
     * (an existing file's, which is kept, its values read with {@code resolve}) if not null.
     */
    static PdfDictionary configuration(List<Layer> layers, List<List<Layer>> radioGroups, Map<Layer, PdfReference> refs,
            boolean pdfa, PdfDictionary base, UnaryOperator<PdfObject> resolve) {
        if (pdfa && layers.stream().anyMatch(layer -> layer.getPrintable() != null)) {
            throw new IllegalStateException(
                    "PDF/A does not allow a layer's printing to differ from its showing (no AS entry)");
        }
        PdfDictionary d = base != null ? new PdfDictionary(base.entries())
                : new PdfDictionary().put("Name", PdfString.text("Layers"));
        Settings settings = new Settings();
        settings.order.addAll(order(layers, refs));
        List<PdfObject> printed = new ArrayList<>();
        for (Layer layer : layers) {
            PdfReference ref = refs.get(layer);
            (layer.isVisible() ? settings.shown : settings.hidden).add(ref);
            if (layer.isLocked()) {
                settings.locked.add(ref);
            }
            if (layer.getPrintable() != null) {
                printed.add(ref);
            }
        }
        for (List<Layer> group : radioGroups) {
            settings.radioGroups.add(new PdfArray(group.stream().map(refs::get).toList()));
        }
        if (!printed.isEmpty()) {
            settings.uses.add(new PdfDictionary().put("Event", new PdfName("Print"))
                    .put("OCGs", new PdfArray(printed)).put("Category", PdfArray.of(new PdfName("Print"))));
        }
        settings.addTo(d, resolve);
        return d;
    }

    /** What a configuration dictionary (Table 101) says about {@code groups}. */
    static final class Settings {
        final List<PdfObject> groups = new ArrayList<>();
        final List<PdfObject> order = new ArrayList<>();
        final List<PdfObject> shown = new ArrayList<>();
        final List<PdfObject> hidden = new ArrayList<>();
        final List<PdfObject> locked = new ArrayList<>();
        final List<PdfObject> radioGroups = new ArrayList<>();
        final List<PdfObject> uses = new ArrayList<>(); // usage application dictionaries

        /** Adds them to those of {@code d}, whose values are read with {@code resolve}. */
        void addTo(PdfDictionary d, UnaryOperator<PdfObject> resolve) {
            if (new PdfName("OFF").equals(resolve.apply(d.get("BaseState")))) { // an existing file's layers start hidden
                extend(d, "ON", shown, resolve);
            }
            extend(d, "Order", order, resolve);
            extend(d, "OFF", hidden, resolve);
            extend(d, "Locked", locked, resolve);
            extend(d, "RBGroups", radioGroups, resolve);
            extend(d, "AS", uses, resolve);
        }

        /** The catalog's OCProperties for a document that has no other groups. */
        PdfDictionary properties() {
            PdfDictionary d = new PdfDictionary().put("Name", PdfString.text("Layers"));
            addTo(d, o -> o);
            return new PdfDictionary().put("OCGs", new PdfArray(groups)).put("D", d);
        }
    }

    /** A change to an existing layer: its group, whether locking (or else showing), and the value. */
    record StateChange(PdfReference group, boolean locked, boolean value) {
    }

    /**
     * An existing file's configuration dictionary with {@code changes} made in order. Showing a
     * layer of a radio group hides the others in it.
     */
    static PdfDictionary changeStates(PdfDictionary config, List<StateChange> changes, UnaryOperator<PdfObject> resolve) {
        PdfDictionary d = new PdfDictionary(config.entries());
        for (StateChange change : changes) {
            if (change.locked()) {
                put(d, "Locked", change.group(), change.value(), resolve);
                continue;
            }
            show(d, change.group(), change.value(), resolve);
            if (change.value()) {
                for (PdfObject item : members(d, "RBGroups", resolve)) {
                    if (resolve.apply(item) instanceof PdfArray group
                            && group.items().stream().anyMatch(member -> same(member, change.group()))) {
                        int count = 0;
                        for (PdfObject member : group) {
                            if (count++ >= MAX_LAYERS) {
                                break;
                            }
                            if (member instanceof PdfReference ref && !same(member, change.group())) {
                                show(d, ref, false, resolve);
                            }
                        }
                    }
                }
            }
        }
        return d;
    }

    private static void show(PdfDictionary d, PdfReference group, boolean visible, UnaryOperator<PdfObject> resolve) {
        boolean baseOff = new PdfName("OFF").equals(resolve.apply(d.get("BaseState")));
        if (visible) {
            put(d, "OFF", group, false, resolve);
            if (baseOff) {
                put(d, "ON", group, true, resolve);
            }
        } else {
            put(d, "ON", group, false, resolve);
            if (!baseOff) {
                put(d, "OFF", group, true, resolve);
            }
        }
    }

    private static List<PdfObject> members(PdfDictionary d, String key, UnaryOperator<PdfObject> resolve) {
        List<PdfObject> out = new ArrayList<>();
        if (resolve.apply(d.get(key)) instanceof PdfArray found) {
            for (PdfObject item : found) {
                if (out.size() >= MAX_ORDER_ITEMS) {
                    break;
                }
                out.add(item);
            }
        }
        return out;
    }

    private static boolean same(PdfObject item, PdfReference group) {
        return item instanceof PdfReference ref && ref.getNumber() == group.getNumber();
    }

    /** Puts {@code group} in the array {@code key} of {@code d}, or takes it out; an emptied array goes. */
    private static void put(PdfDictionary d, String key, PdfReference group, boolean present,
            UnaryOperator<PdfObject> resolve) {
        List<PdfObject> items = members(d, key, resolve);
        List<PdfObject> kept = new ArrayList<>();
        for (PdfObject item : items) {
            if (!same(item, group)) {
                kept.add(item);
            }
        }
        if (present) {
            kept.add(group);
        }
        if (kept.equals(items)) {
            return;
        }
        if (!kept.isEmpty()) {
            d.put(key, new PdfArray(kept));
        } else {
            d.remove(key);
        }
    }

    private static void extend(PdfDictionary d, String key, List<PdfObject> items, UnaryOperator<PdfObject> resolve) {
        if (!items.isEmpty()) {
            List<PdfObject> all = new ArrayList<>();
            if (resolve.apply(d.get(key)) instanceof PdfArray old) {
                all.addAll(old.items());
            }
            all.addAll(items);
            d.put(key, new PdfArray(all));
        }
    }

    /** The groups, and the catalog's OCProperties for a new document. */
    record Written(Map<Layer, PdfReference> refs, PdfDictionary properties) {
    }

    static Written writeProperties(Function<PdfObject, PdfReference> add, List<Layer> layers,
            List<List<Layer>> radioGroups, boolean pdfa) {
        Map<Layer, PdfReference> refs = writeGroups(add, layers);
        PdfArray groups = new PdfArray(layers.stream().map(refs::get).toList());
        return new Written(refs, new PdfDictionary().put("OCGs", groups)
                .put("D", configuration(layers, radioGroups, refs, pdfa, null, o -> o)));
    }

    /** A page's Properties resources: resource name -> group. */
    static PdfDictionary propertiesResources(Map<String, Layer> properties, Map<Layer, PdfReference> refs) {
        PdfDictionary d = new PdfDictionary();
        properties.forEach((name, layer) -> d.put(name, refs.get(layer)));
        return d;
    }

    // -- reading ------------------------------------------------------------------

    private static final class Info {
        final String name;
        boolean visible = true;
        boolean locked;
        final Boolean printable;
        Integer parent;

        Info(String name, Boolean printable) {
            this.name = name;
            this.printable = printable;
        }
    }

    /**
     * The groups of OCProperties' OCGs without repeats, in the order {@link #read} lists them, each
     * as the array has it: a reference, or a direct dictionary.
     */
    static List<PdfObject> groups(PdfReader reader) {
        List<PdfObject> out = new ArrayList<>();
        if (!(reader.resolve(reader.getCatalog().get("OCProperties")) instanceof PdfDictionary properties)
                || !(reader.resolve(properties.get("OCGs")) instanceof PdfArray groups)) {
            return out;
        }
        Set<Integer> numbers = new HashSet<>();
        Map<PdfObject, Boolean> direct = new IdentityHashMap<>();
        int count = 0;
        for (PdfObject item : groups) {
            if (count++ >= MAX_LAYERS) {
                break;
            }
            PdfObject group = reader.resolve(item);
            if (!(group instanceof PdfDictionary)) {
                continue;
            }
            if (item instanceof PdfReference ref ? !numbers.add(ref.getNumber()) : direct.put(group, Boolean.TRUE) != null) {
                continue;
            }
            out.add(item);
        }
        return out;
    }

    static List<LayerInfo> read(PdfReader reader) {
        List<LayerInfo> out = new ArrayList<>();
        List<PdfObject> groups = groups(reader);
        if (groups.isEmpty()) {
            return out;
        }
        PdfDictionary properties = (PdfDictionary) reader.resolve(reader.getCatalog().get("OCProperties"));
        Map<Object, Integer> index = new HashMap<>(); // object number
        List<Info> infos = new ArrayList<>();
        for (PdfObject item : groups) {
            PdfDictionary dict = (PdfDictionary) reader.resolve(item);
            Object key = item instanceof PdfReference ref ? (Object) ref.getNumber() : null;
            Boolean printable = null;
            if (reader.resolve(dict.get("Usage")) instanceof PdfDictionary usage
                    && reader.resolve(usage.get("Print")) instanceof PdfDictionary printing
                    && reader.resolve(printing.get("PrintState")) instanceof PdfName state
                    && (state.getValue().equals("ON") || state.getValue().equals("OFF"))) {
                printable = state.getValue().equals("ON");
            }
            if (key != null) {
                index.put(key, infos.size());
            }
            String name = reader.resolve(dict.get("Name")) instanceof PdfString s ? s.toText() : "";
            infos.add(new Info(name, printable));
        }
        if (reader.resolve(properties.get("D")) instanceof PdfDictionary config) {
            if (new PdfName("OFF").equals(reader.resolve(config.get("BaseState")))) {
                infos.forEach(info -> info.visible = false);
            }
            for (int position : members(reader, config, "ON", index)) {
                infos.get(position).visible = true;
            }
            for (int position : members(reader, config, "OFF", index)) {
                infos.get(position).visible = false;
            }
            for (int position : members(reader, config, "Locked", index)) {
                infos.get(position).locked = true;
            }
            readOrder(reader, reader.resolve(config.get("Order")), index, infos);
        }
        for (Info info : infos) {
            out.add(new LayerInfo(info.name, info.visible, info.locked, info.printable, info.parent));
        }
        return out;
    }

    private static Integer position(PdfObject item, Map<Object, Integer> index) {
        return item instanceof PdfReference ref ? index.get(ref.getNumber()) : null;
    }

    private static List<Integer> members(PdfReader reader, PdfDictionary config, String key, Map<Object, Integer> index) {
        List<Integer> out = new ArrayList<>();
        if (reader.resolve(config.get(key)) instanceof PdfArray found) {
            int count = 0;
            for (PdfObject item : found) {
                if (count++ >= MAX_LAYERS) {
                    break;
                }
                Integer position = position(item, index);
                if (position != null) {
                    out.add(position);
                }
            }
        }
        return out;
    }

    /**
     * Whether {@code layer} is {@code start} or above it, so that nesting {@code layer} under
     * {@code start} would make a loop (a chain too long to follow counts as one).
     */
    private static boolean above(List<Info> infos, int layer, int start) {
        Integer position = start;
        for (int i = 0; i < MAX_ORDER_DEPTH * 2; i++) {
            if (position == null) {
                return false;
            }
            if (position == layer) {
                return true;
            }
            position = infos.get(position).parent;
        }
        return true;
    }

    private record Pending(PdfObject array, Integer parent, int depth) {
    }

    /**
     * Finds each layer's parent: in the Order array, a group followed by an array has the groups
     * in that array under it (a label string first makes the array a plain heading).
     */
    private static void readOrder(PdfReader reader, PdfObject order, Map<Object, Integer> index, List<Info> infos) {
        Deque<Pending> stack = new ArrayDeque<>();
        stack.push(new Pending(order, null, 0));
        Set<Integer> seen = new HashSet<>();
        int budget = MAX_ORDER_ITEMS; // items looked at, in all the arrays together
        while (!stack.isEmpty() && budget > 0) {
            Pending next = stack.pop();
            PdfObject array = next.array();
            if (array instanceof PdfReference ref) {
                if (!seen.add(ref.getNumber())) {
                    continue;
                }
                array = reader.resolve(ref);
            }
            if (!(array instanceof PdfArray items) || next.depth() > MAX_ORDER_DEPTH) {
                continue;
            }
            budget--;
            Integer previous = null;
            List<Pending> nested = new ArrayList<>();
            for (PdfObject item : items) {
                if (budget-- <= 0) {
                    break;
                }
                Integer position = position(item, index);
                if (position != null) {
                    Info info = infos.get(position);
                    if (next.parent() != null && info.parent == null && !above(infos, position, next.parent())) {
                        info.parent = next.parent();
                    }
                    previous = position;
                    continue;
                }
                PdfObject resolved = item instanceof PdfReference ? reader.resolve(item) : item;
                if (resolved instanceof PdfArray inner) {
                    boolean label = inner.size() > 0 && reader.resolve(inner.get(0)) instanceof PdfString;
                    nested.add(new Pending(item, label ? next.parent() : previous, next.depth() + 1));
                }
                previous = null;
            }
            for (int i = nested.size() - 1; i >= 0; i--) {
                stack.push(nested.get(i));
            }
        }
    }
}
