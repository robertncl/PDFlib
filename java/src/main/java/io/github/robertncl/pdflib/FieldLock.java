package io.github.robertncl.pdflib;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * The form fields that a signature locks: those whose values must stay as they were signed (the
 * FieldMDP transform, ISO 32000-1, 12.8.2.4, and signature field locks, 12.7.4.5). A name stands for
 * the fields below it too: {@code address} for {@code address.city}.
 */
public final class FieldLock {

    private static final int MAX_LOCKED = 100_000; // names read of a lock

    private final String action;
    private final List<String> fields;
    private final Set<String> names;

    private FieldLock(String action, List<String> fields) {
        this.action = action;
        this.fields = List.copyOf(fields);
        this.names = new HashSet<>(fields);
    }

    /** Locks every field. */
    public static FieldLock all() {
        return new FieldLock("All", List.of());
    }

    /** Locks the fields with these full names. */
    public static FieldLock only(Collection<String> fields) {
        return new FieldLock("Include", checked(fields));
    }

    /** Locks every field but those with these full names. */
    public static FieldLock allBut(Collection<String> fields) {
        return new FieldLock("Exclude", checked(fields));
    }

    private static List<String> checked(Collection<String> fields) {
        if (fields.isEmpty() || fields.stream().anyMatch(name -> name == null || name.isEmpty())) {
            throw new IllegalArgumentException("a lock needs the names of fields");
        }
        return new ArrayList<>(fields);
    }

    /** {@code "All"}, {@code "Include"} (only those of {@link #fields()}) or {@code "Exclude"} (all but those). */
    public String action() {
        return action;
    }

    public List<String> fields() {
        return fields;
    }

    /** Whether the field with the full name {@code name} is locked. */
    public boolean covers(String name) {
        if (action.equals("All")) {
            return true;
        }
        boolean named = names.contains(name);
        for (int at = name.indexOf('.'); !named && at >= 0; at = name.indexOf('.', at + 1)) {
            named = names.contains(name.substring(0, at));
        }
        return named == action.equals("Include");
    }

    /**
     * The lock that a dictionary with an Action and Fields describes, or null if it is none. An action
     * that means nothing is taken as the strictest.
     */
    static FieldLock read(PdfReader reader, PdfObject obj) {
        if (!(obj instanceof PdfDictionary d)) {
            return null;
        }
        if (!(reader.resolve(d.get("Action")) instanceof PdfName action)
                || !action.getValue().equals("Include") && !action.getValue().equals("Exclude")) {
            return all();
        }
        List<String> names = new ArrayList<>();
        if (reader.resolve(d.get("Fields")) instanceof PdfArray fields) {
            for (int i = 0; i < Math.min(fields.size(), MAX_LOCKED); i++) {
                if (reader.resolve(fields.get(i)) instanceof PdfString name) {
                    names.add(name.toText());
                }
            }
            if (fields.size() > MAX_LOCKED && action.getValue().equals("Include")) {
                return all(); // more than are read
            }
        }
        return new FieldLock(action.getValue(), names);
    }

    PdfDictionary dictionary(String type) {
        PdfDictionary d = new PdfDictionary().put("Type", new PdfName(type)).put("Action", new PdfName(action));
        if (!action.equals("All")) {
            d.put("Fields", new PdfArray(fields.stream().map(PdfString::text).toList()));
        }
        return d;
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof FieldLock lock && lock.action.equals(action) && lock.fields.equals(fields);
    }

    @Override
    public int hashCode() {
        return Objects.hash(action, fields);
    }

    @Override
    public String toString() {
        return "FieldLock[" + action + ", " + fields + "]";
    }
}
