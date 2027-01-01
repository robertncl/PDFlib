package io.github.robertncl.pdflib;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Function;

/**
 * Draws the widgets of a document that have no appearance in it. A viewer draws those itself from the field's value,
 * so they are seen as well (12.7.3.3): text and choices, the marks of buttons and the captions of push buttons. If the
 * form has NeedAppearances, viewers do so for all text and choices: what the file has may show an old value.
 * An appearance with the text of the value is kept, as it may have a font that can show more.
 */
final class FieldLooks {

    private final PdfReader reader;
    private final Forms.Filling filling;
    private final Forms.Values values;
    private final Function<PdfObject, PdfReference> add;
    private final Map<String, PdfReference> fonts = new HashMap<>();
    private final boolean needed; // NeedAppearances
    private final Map<PdfStream, String> pictures = new IdentityHashMap<>(); // the text of appearances, or null
    private final TextExtractor.Extractor extractor;
    private long total;

    /** The options of a choice, and which are chosen. */
    private record Choice(Forms.Options options, List<Integer> chosen) {
    }

    /** What a widget is seen as, otherwise than as its appearance in the file; null if it shows nothing. */
    record Drawn(PdfReference look) {
    }

    FieldLooks(PdfReader reader, Function<PdfObject, PdfReference> add) {
        this.reader = reader;
        this.filling = new Forms.Filling(reader);
        this.values = new Forms.Values(reader, null);
        this.add = add;
        this.extractor = new TextExtractor.Extractor(reader);
        this.needed = reader.resolve(reader.getCatalog().get("AcroForm")) instanceof PdfDictionary form
                && reader.resolve(form.get("NeedAppearances")) instanceof PdfBoolean b && b.getValue();
    }

    /** The appearance for a widget that is seen otherwise than as the one that the file has for it, or null. */
    Drawn draw(PdfDictionary widget) {
        PdfObject ref = reader.resolve(widget.get("AP")) instanceof PdfDictionary ap ? ap.get("N") : null;
        PdfObject picture = reader.resolve(ref);
        boolean pictured = picture instanceof PdfDictionary || picture instanceof PdfStream;
        if (pictured && !needed) {
            return null;
        }
        Map<String, PdfObject> inherited = new HashMap<>();
        PdfObject at = widget;
        for (int i = 0; i < Forms.MAX_DEPTH && at instanceof PdfDictionary d; i++) {
            for (List<String> keys : List.of(Forms.INHERITED, List.of("I", "TI"))) {
                for (String key : keys) {
                    if (d.containsKey(key) && !inherited.containsKey(key)) {
                        inherited.put(key, reader.resolve(d.get(key)));
                    }
                }
            }
            at = reader.resolve(d.get("Parent"));
        }
        String kind = new Forms.Node("", null, widget, inherited, List.of()).kind();
        if (pictured && (!List.of("text", "combo", "list").contains(kind) || isRight(widget, kind, inherited, ref, picture))) {
            return null;
        }
        return new Drawn(kind.isEmpty() || kind.equals("signature") ? null : draw(widget, kind, inherited, pictured));
    }

    /**
     * Whether an appearance has the text of the field's value. Which options of a list are chosen is not told by its
     * text.
     */
    private boolean isRight(PdfDictionary widget, String kind, Map<String, PdfObject> inherited, PdfObject ref, PdfObject picture) {
        if (kind.equals("list") || !(picture instanceof PdfStream stream)) {
            return false;
        }
        String text = text(widget, kind, inherited);
        count(Forms.codePoints(text) + 1L);
        if (!pictures.containsKey(stream)) {
            String found;
            try {
                found = withoutSpace(extractor.formText(ref));
            } catch (PdfException e) {
                found = null;
            }
            pictures.put(stream, found);
        }
        return withoutSpace(text).equals(pictures.get(stream));
    }

    private static String withoutSpace(String text) {
        StringBuilder out = new StringBuilder(text.length());
        text.chars().filter(c -> c != 0xA0 && (c < 0x09 || c > 0x20)).forEach(c -> out.append((char) c));
        return out.toString();
    }

    /** The text that a field shows, if it is not a list. */
    private String text(PdfDictionary widget, String kind, Map<String, PdfObject> inherited) {
        String text = kind.equals("button") ? caption(widget) : values.text(inherited.get("V"));
        text = text == null ? "" : text;
        if (kind.equals("combo")) {
            Choice choice = choice(inherited);
            return choice.chosen().isEmpty() ? text : choice.options().shown.get(choice.chosen().get(0));
        }
        return kind.equals("text") && (Forms.flags(inherited.get("Ff")) & Forms.PASSWORD) != 0
                ? "*".repeat(Forms.codePoints(text)) : text;
    }

    private PdfReference draw(PdfDictionary widget, String kind, Map<String, PdfObject> inherited, boolean pictured) {
        Forms.Style style = Forms.style(filling, inherited);
        Object[] lookAndMatrix = Forms.widgetLook(reader, widget, style.font(), style.fontName(), style.size(), style.color(),
                kind.equals("button") ? 1 : style.align());
        Forms.Look look = (Forms.Look) lookAndMatrix[0];
        double[] matrix = (double[]) lookAndMatrix[1];
        if (!(look.width > 0 && look.height > 0)) {
            return null;
        }
        boolean framed = look.border != null || look.background != null;
        if (kind.equals("checkbox") || kind.equals("radio")) {
            PdfObject state = widget.containsKey("AS") ? reader.resolve(widget.get("AS")) : inherited.get("V");
            boolean on = state instanceof PdfName name && !name.getValue().equals("Off");
            if (!on && !framed) {
                return null;
            }
            byte[] data = kind.equals("checkbox") ? Forms.checkAppearance(look, on) : Forms.radioAppearance(look, on);
            return add.apply(Forms.form(data, look.width, look.height, null, matrix));
        }
        byte[] data;
        try {
            data = kind.equals("list") ? list(look, inherited, framed) : text(look, widget, inherited, kind, framed);
        } catch (IllegalArgumentException e) {
            String why = pictured ? "has to be drawn anew (NeedAppearances)" : "has no appearance in the file";
            throw new IllegalArgumentException("field '" + fullName(widget) + "' " + why + " and cannot be drawn: "
                    + e.getMessage() + "; setField can draw text in an embedded font", e);
        }
        if (data == null) {
            return null;
        }
        PdfReference font = fonts.get(style.font().getName());
        if (font == null) {
            font = add.apply(style.font().toDictionary());
            fonts.put(style.font().getName(), font);
        }
        PdfDictionary resources = new PdfDictionary().put("Font", new PdfDictionary().put(style.fontName(), font));
        return add.apply(Forms.form(data, look.width, look.height, resources, matrix));
    }

    private byte[] list(Forms.Look look, Map<String, PdfObject> inherited, boolean framed) {
        Choice choice = choice(inherited);
        List<String> all = choice.options().shown;
        int top = inherited.get("TI") instanceof PdfInteger first // the option at the top
                ? (int) Math.min(Math.max(first.getValue(), 0), all.size()) : 0;
        double rows = Math.min(look.height / ((look.size != 0 ? look.size : 12.0) * 1.2), all.size() - top);
        List<String> shown = all.subList(top, Math.min(top + (int) rows + 1, all.size())); // no more than fit
        if (shown.isEmpty() && !framed) {
            return null;
        }
        count(shown.stream().mapToLong(option -> Forms.codePoints(option) + 1L).sum());
        return Forms.listAppearance(look, shown, choice.chosen().stream().filter(i -> i >= top && i < top + shown.size()).map(i -> i - top).toList());
    }

    private byte[] text(Forms.Look look, PdfDictionary widget, Map<String, PdfObject> inherited, String kind, boolean framed) {
        boolean multiline = kind.equals("text") && (Forms.flags(inherited.get("Ff")) & Forms.MULTILINE) != 0;
        String text = text(widget, kind, inherited);
        if (text.isEmpty() && !framed) {
            return null;
        }
        int comb = kind.equals("text") ? Forms.comb(Forms.flags(inherited.get("Ff")), inherited.get("MaxLen")) : 0;
        count((Forms.codePoints(text) + 1L + comb) * (multiline || comb > 0 ? 5 : 1));
        text = text.replace("\r\n", "\n").replace('\r', '\n').replace('\t', ' ');
        return Forms.textAppearance(look, multiline ? text : text.replace('\n', ' '), multiline, comb);
    }

    /**
     * The options of a choice, and which are chosen. Where some have the same export value, I says which of them; it
     * does not count if it disagrees with V (12.7.4.4).
     */
    private Choice choice(Map<String, PdfObject> inherited) {
        Forms.Options options = filling.options(inherited.get("Opt"));
        List<PdfObject> value = inherited.get("V") instanceof PdfArray several ? several.items()
                : inherited.containsKey("V") ? List.of(inherited.get("V")) : List.of();
        List<PdfObject> listed = inherited.get("I") instanceof PdfArray places ? places.items() : null;
        count((inherited.get("V") instanceof PdfArray ? value.size() : 0) + (listed != null ? listed.size() : 0));
        Set<String> values = new HashSet<>();
        for (PdfObject item : value) {
            String text = this.values.text(reader.resolve(item));
            if (text != null) {
                values.add(text);
            }
        }
        TreeSet<Integer> chosen = new TreeSet<>();
        if (listed != null && !values.isEmpty()) {
            Set<String> exports = new HashSet<>();
            boolean known = true;
            for (PdfObject item : listed) {
                known = known && reader.resolve(item) instanceof PdfInteger i && i.getValue() >= 0
                        && i.getValue() < options.export.size();
                if (known) {
                    int index = (int) ((PdfInteger) reader.resolve(item)).getValue();
                    chosen.add(index);
                    exports.add(options.export.get(index));
                }
            }
            if (known && exports.equals(values)) {
                return new Choice(options, new ArrayList<>(chosen));
            }
            chosen.clear();
        }
        for (String text : values) {
            Integer index = options.index.get(text);
            if (index != null) {
                chosen.add(index);
            }
        }
        return new Choice(options, new ArrayList<>(chosen));
    }

    private void count(long characters) {
        total += characters;
        if (total > Forms.MAX_FILLED_TEXT) {
            throw new IllegalArgumentException("the fields would draw too much text");
        }
    }

    /** The text on a push button (12.5.6.19), if it does not show its icon only. */
    private String caption(PdfDictionary widget) {
        return reader.resolve(widget.get("MK")) instanceof PdfDictionary mk
                && !(reader.resolve(mk.get("TP")) instanceof PdfInteger place && place.getValue() == 1)
                ? Forms.valueText(reader.resolve(mk.get("CA"))) : null;
    }

    private String fullName(PdfDictionary widget) {
        List<String> names = new ArrayList<>();
        PdfObject at = widget;
        for (int i = 0; i < Forms.MAX_DEPTH && at instanceof PdfDictionary d; i++) {
            String name = Forms.valueText(reader.resolve(d.get("T")));
            if (name != null && !name.isEmpty()) {
                names.add(0, name);
            }
            at = reader.resolve(d.get("Parent"));
        }
        return String.join(".", names);
    }
}
