package io.github.robertncl.pdflib;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.IntSupplier;

/**
 * Copies pages of other documents that an {@link Editor} puts into its own, as {@link Assembler} copies them.
 * What comes with them joins what the document has: form fields its form (ISO 32000-1:2008, 12.7), structure
 * elements its structure tree (14.7), bookmarks its outline (12.3.3) and the settings of layers its configuration
 * for them (8.11.4.3). Names that the document uses for something else are changed in the copies.
 */
final class Inserter {

    /** What one call of {@link Editor#insertPages} asks for. */
    static final class Insertion {
        final PdfReader reader;
        final boolean bookmarks;
        final boolean forms;
        final boolean tags;
        private boolean flattened; // the widgets are drawn into the pages afterwards

        Insertion(PdfReader reader, boolean bookmarks, boolean forms, boolean tags) {
            this.reader = reader;
            this.bookmarks = bookmarks;
            this.forms = forms;
            this.tags = tags;
        }

        /** The same, for fields that are only shown and then drawn into the pages. */
        Insertion flattened() {
            Insertion insertion = new Insertion(reader, bookmarks, false, tags);
            insertion.flattened = true;
            return insertion;
        }
    }

    /** A page to copy: its place in the document, its reference there, and its index in its own document. */
    record Copied(int place, PdfReference target, Insertion insertion, int index) {
    }

    private record Group(int place, List<OutlineItem> items) {
    }

    private final PdfReader reader;
    private final List<Copied> pages;
    private final Map<Integer, Integer> kept;
    private final StructureEdit.Output out;
    private final Map<PdfReader, PageCopier> copiers = new LinkedHashMap<>();
    private PdfDictionary form;
    private TagCopier.Merged tags;

    /**
     * {@code pages} are in the order of the document that {@code reader} reads, and {@code kept} are the pages it
     * keeps: the index of each in the file, with its place.
     */
    Inserter(PdfReader reader, List<Copied> pages, Map<Integer, Integer> kept, StructureEdit.Output out) {
        this.reader = reader;
        this.pages = pages;
        this.kept = kept;
        this.out = out;
    }

    /** What the inserted fields add to the form dictionary, or null if there are none. */
    PdfDictionary form() {
        return form;
    }

    /** The inserted structure elements, or null if there are none. */
    TagCopier.Merged tags() {
        return tags == null || tags.isEmpty() ? null : tags;
    }

    /**
     * Copies the pages and their fields, and says which elements go with them. {@code names} are those of the
     * fields that the edit adds, and {@code firstKey} gives the first key its parent tree does not use.
     */
    void copyPages(Set<String> names, IntSupplier firstKey) {
        Map<PdfReader, List<FormCopier.FormPage>> sources = new LinkedHashMap<>();
        Map<Insertion, List<TagCopier.TagPage>> calls = new LinkedHashMap<>();
        for (Copied page : pages) {
            PdfReader source = page.insertion().reader;
            PdfReader.PageEntry entry = source.walkPages().get(page.index());
            PageCopier copier = copiers.computeIfAbsent(source, r -> new PageCopier(r, out));
            if (page.insertion().flattened && copier.looks == null) {
                copier.looks = new FieldLooks(source, out::add);
            }
            copier.registerPage(entry.reference(), page.target());
            sources.computeIfAbsent(source, r -> new ArrayList<>())
                    .add(new FormCopier.FormPage(entry.page(), page.insertion().forms));
            if (page.insertion().tags && entry.reference() != null) {
                calls.computeIfAbsent(page.insertion(), i -> new ArrayList<>())
                        .add(new TagCopier.TagPage(page.index(), entry.reference().getNumber(), page.target()));
            }
        }
        PageCopier own = copiers.get(reader);
        if (own != null) {
            own.within = true;
            for (int index : kept.keySet()) { // links on the copies go to the pages that are there
                PdfReference ref = reader.walkPages().get(index).reference();
                own.registerPage(ref, ref);
            }
        }
        FormCopier.Merged fields = new FormCopier.Merged(out);
        sources.forEach((source, listed) -> {
            if (listed.stream().anyMatch(FormCopier.FormPage::forms)) {
                if (fields.isEmpty()) {
                    fields.join(reader.formTree(), names);
                }
                fields.add(source, copiers.get(source), listed);
            }
        });
        if (!calls.isEmpty() && reader.resolve(reader.getCatalog().get("StructTreeRoot")) instanceof PdfDictionary) {
            if (reader.tagTree().isUnreadable()) {
                throw new PdfSyntaxException("the structure tree cannot be read, so nothing can be added to it: "
                        + "insert the pages without their tags");
            }
            tags = new TagCopier.Merged(out);
            tags.join(reader.tagTree(), firstKey.getAsInt());
            calls.forEach((insertion, added) -> tags.add(insertion.reader, copiers.get(insertion.reader), added));
        }
        for (Copied page : pages) {
            PdfReader source = page.insertion().reader;
            copiers.get(source).copyPage(source.walkPages().get(page.index()).page(), page.target(), null,
                    tags == null ? null : tags.pageKey(page.target()));
            PdfDictionary copy = (PdfDictionary) out.current(page.target());
            if (!copy.containsKey("Resources")) {
                copy.put("Resources", new PdfDictionary()); // none, whatever the pages of this document inherit
            }
        }
        form = fields.writeFields();
    }

    /** What the layers that were copied need in the document's configuration, when all else is copied; or null. */
    Layers.Settings layers() {
        return LayerCopier.copied(copiers.values(), reader.layerTree().configIntents());
    }

    /** Adds what the inserted fields need to a form dictionary, beside the fields themselves. */
    void joinForm(PdfDictionary d) {
        if (form.get("DR") instanceof PdfDictionary added) {
            PdfDictionary resources = out.current(d.get("DR")) instanceof PdfDictionary old
                    ? new PdfDictionary(old.entries()) : new PdfDictionary();
            PdfDictionary fonts = out.current(resources.get("Font")) instanceof PdfDictionary old
                    ? new PdfDictionary(old.entries()) : new PdfDictionary();
            ((PdfDictionary) added.get("Font")).entries().forEach(fonts::put);
            d.put("DR", resources.put("Font", fonts));
        }
        if (form.get("CO") instanceof PdfArray added) {
            PdfArray order = new PdfArray();
            if (out.current(d.get("CO")) instanceof PdfArray old) {
                old.forEach(order::add);
            }
            added.forEach(order::add);
            d.put("CO", order);
        }
        if (form.containsKey("NeedAppearances")) {
            d.put("NeedAppearances", form.get("NeedAppearances"));
        }
        if (form.containsKey("SigFlags")) {
            d.put("SigFlags", new PdfInteger((out.current(d.get("SigFlags")) instanceof PdfInteger f ? f.getValue() : 0) | 1));
        }
    }

    /** As {@link TagCopier.Merged#writeInto}, for the inserted elements. */
    List<TreeEdit.Placed> writeTags(TreeEdit edit, PdfArray nums) {
        Map<Integer, Integer> places = new HashMap<>();
        pages.forEach(page -> places.put(page.target().getNumber(), page.place()));
        return tags.writeInto(edit, out, reader.tagTree().language(), places, nums);
    }

    /**
     * Adds the bookmarks of the inserted pages, those of each call together: after the last bookmark at the top
     * of the outline that opens a page before them, or before all.
     */
    void writeOutline(PdfReference catalogRef) {
        Map<Insertion, Map<Integer, Integer>> calls = new LinkedHashMap<>(); // the place of the first copy of each page
        for (Copied page : pages) {
            if (page.insertion().bookmarks) {
                calls.computeIfAbsent(page.insertion(), i -> new LinkedHashMap<>()).putIfAbsent(page.index(), page.place());
            }
        }
        Map<PdfReader, List<OutlineItem>> read = new IdentityHashMap<>();
        List<Group> groups = new ArrayList<>();
        calls.forEach((insertion, places) -> {
            List<OutlineItem> items = Assembler.renumber(
                    read.computeIfAbsent(insertion.reader, PdfReader::getOutline), places);
            if (!items.isEmpty()) {
                groups.add(new Group(Collections.min(places.values()), items));
            }
        });
        if (groups.isEmpty()) {
            return;
        }
        groups.sort(Comparator.comparing(Group::place));
        PdfDictionary catalog = (PdfDictionary) out.current(catalogRef);
        PdfObject entry = catalog.get("Outlines");
        PdfDictionary old = out.current(entry) instanceof PdfDictionary d ? d : null;
        PdfDictionary root = old != null ? new PdfDictionary(old.entries())
                : new PdfDictionary().put("Type", new PdfName("Outlines"));
        PdfReference rootRef;
        if (entry instanceof PdfReference ref && old != null) {
            rootRef = ref;
        } else {
            rootRef = out.reserve();
            out.put(catalogRef, new PdfDictionary(catalog.entries()).put("Outlines", rootRef));
        }
        List<PdfReference> existing = new ArrayList<>();
        List<Integer> starts = new ArrayList<>();
        readTop(root, existing, starts);
        Map<Integer, List<OutlineItem>> gaps = new LinkedHashMap<>();
        for (Group group : groups) {
            int before = 0; // how many come before it
            int end = starts.size();
            while (before < end) {
                int middle = (before + end) >>> 1;
                if (starts.get(middle) <= group.place()) {
                    before = middle + 1;
                } else {
                    end = middle;
                }
            }
            gaps.computeIfAbsent(before, i -> new ArrayList<>()).addAll(group.items());
        }
        Map<Integer, PdfReference> targets = new HashMap<>();
        pages.forEach(page -> targets.put(page.place(), page.target()));
        long shown = 0;
        for (Map.Entry<Integer, List<OutlineItem>> gap : gaps.entrySet()) {
            int at = gap.getKey();
            PdfReference before = at > 0 ? existing.get(at - 1) : null;
            PdfReference after = at < existing.size() ? existing.get(at) : null;
            Document.Written written = Document.writeOutlineItems(out, gap.getValue(), OutlineItem::title, OutlineItem::open,
                    OutlineItem::children, item -> Document.destination(targets.get(item.page()), item.top()), rootRef, before, after);
            PdfReference first = written.refs().get(0);
            PdfReference last = written.refs().get(written.refs().size() - 1);
            shown += written.shown();
            if (before != null) {
                out.put(before, new PdfDictionary(((PdfDictionary) out.current(before)).entries()).put("Next", first));
            } else {
                root.put("First", first);
            }
            if (after != null) {
                out.put(after, new PdfDictionary(((PdfDictionary) out.current(after)).entries()).put("Prev", last));
            } else {
                root.put("Last", last);
            }
        }
        long count = out.current(root.get("Count")) instanceof PdfInteger number && number.getValue() > 0
                && number.getValue() <= Integer.MAX_VALUE ? number.getValue() : existing.size();
        root.put("Count", new PdfInteger(shown + count));
        out.put(rootRef, root);
    }

    /**
     * Reads the bookmarks at the top of the outline, and for each the last place of a page that it or one before
     * it opens (-1 if there is none).
     */
    private void readTop(PdfDictionary root, List<PdfReference> found, List<Integer> last) {
        OutlineReader destinations = new OutlineReader(reader);
        Set<Integer> seen = new HashSet<>();
        PdfObject item = root.get("First");
        while (item instanceof PdfReference ref && !seen.contains(ref.getNumber()) && found.size() < OutlineReader.MAX_ITEMS
                && out.current(ref) instanceof PdfDictionary d) {
            seen.add(ref.getNumber());
            Integer page = (Integer) destinations.destination(d)[0];
            int place = page == null ? -1 : kept.getOrDefault(page, -1);
            found.add(ref);
            last.add(last.isEmpty() ? place : Math.max(place, last.get(last.size() - 1)));
            item = d.get("Next");
        }
    }
}
