package io.github.robertncl.pdflib;

import java.io.ByteArrayOutputStream;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/**
 * A dictionary object (7.3.7). Keys are names, given without the slash. Entries
 * keep the order they were added in. Putting a null value removes the entry,
 * because the spec treats a null value as an absent entry.
 */
public final class PdfDictionary extends PdfObject {

    private final Map<String, PdfObject> entries = new LinkedHashMap<>();

    public PdfDictionary() {
    }

    /**
     * Makes a dictionary from a map whose keys are {@link String} or {@link PdfName},
     * converting each value with {@link PdfObject#from(Object)}.
     */
    public PdfDictionary(Map<?, ?> entries) {
        for (Map.Entry<?, ?> entry : entries.entrySet()) {
            put(key(entry.getKey()), entry.getValue());
        }
    }

    private static String key(Object key) {
        if (key instanceof PdfName) {
            return ((PdfName) key).getValue();
        }
        if (key instanceof String) {
            return (String) key;
        }
        throw new IllegalArgumentException("dictionary keys are names, got " + key);
    }

    /** Sets an entry, converting the value with {@link PdfObject#from(Object)}. */
    public PdfDictionary put(String key, Object value) {
        PdfObject converted = PdfObject.from(value);
        if (converted == PdfNull.INSTANCE) {
            entries.remove(key);
        } else {
            entries.put(key, converted);
        }
        return this;
    }

    public PdfObject get(String key) {
        return entries.get(key);
    }

    public boolean containsKey(String key) {
        return entries.containsKey(key);
    }

    public PdfObject remove(String key) {
        return entries.remove(key);
    }

    public int size() {
        return entries.size();
    }

    public Set<String> keySet() {
        return Collections.unmodifiableSet(entries.keySet());
    }

    public Map<String, PdfObject> entries() {
        return Collections.unmodifiableMap(entries);
    }

    @Override
    public void writeTo(ByteArrayOutputStream out) {
        writeAscii(out, "<<");
        for (Map.Entry<String, PdfObject> entry : entries.entrySet()) {
            out.write(' ');
            new PdfName(entry.getKey()).writeTo(out);
            out.write(' ');
            writeDirect(entry.getValue(), out);
        }
        writeAscii(out, " >>");
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof PdfDictionary && ((PdfDictionary) other).entries.equals(entries);
    }

    @Override
    public int hashCode() {
        return entries.hashCode();
    }

    @Override
    public String toString() {
        return new String(toBytes(), java.nio.charset.StandardCharsets.ISO_8859_1);
    }
}
