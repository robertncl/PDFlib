package io.github.robertncl.pdflib;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;

/** An array object (7.3.6). */
public final class PdfArray extends PdfObject implements Iterable<PdfObject> {

    private final List<PdfObject> items = new ArrayList<>();

    public PdfArray() {
    }

    /** Makes an array, converting each item with {@link PdfObject#from(Object)}. */
    public PdfArray(List<?> items) {
        for (Object item : items) {
            add(item);
        }
    }

    /** Makes an array, converting each item with {@link PdfObject#from(Object)}. */
    public static PdfArray of(Object... items) {
        PdfArray array = new PdfArray();
        for (Object item : items) {
            array.add(item);
        }
        return array;
    }

    public PdfArray add(Object item) {
        items.add(PdfObject.from(item));
        return this;
    }

    public PdfObject get(int index) {
        return items.get(index);
    }

    public void set(int index, Object item) {
        items.set(index, PdfObject.from(item));
    }

    public PdfObject remove(int index) {
        return items.remove(index);
    }

    public int size() {
        return items.size();
    }

    public List<PdfObject> items() {
        return Collections.unmodifiableList(items);
    }

    @Override
    public Iterator<PdfObject> iterator() {
        return items().iterator();
    }

    @Override
    public void writeTo(ByteArrayOutputStream out) {
        out.write('[');
        for (int i = 0; i < items.size(); i++) {
            if (i > 0) {
                out.write(' ');
            }
            writeDirect(items.get(i), out);
        }
        out.write(']');
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof PdfArray && ((PdfArray) other).items.equals(items);
    }

    @Override
    public int hashCode() {
        return items.hashCode();
    }

    @Override
    public String toString() {
        return items.toString();
    }
}
