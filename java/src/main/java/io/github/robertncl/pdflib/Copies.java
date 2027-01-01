package io.github.robertncl.pdflib;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Map;

/** Counts the entries that an edit copies of the file's arrays and dictionaries. */
final class Copies {

    /**
     * The most entries of the file's arrays and dictionaries that an edit may copy: each changed page gets its own
     * annotations, resources and contents, though the file can have one list of them for all.
     */
    static final int MAX = 10_000_000;

    private final String what;
    private long total;

    Copies() {
        this("the edit copies");
    }

    Copies(String what) {
        this.what = what;
    }

    void count(PdfObject obj) {
        count(obj, 0);
    }

    /**
     * Counts a copy of {@code obj}, with the arrays and dictionaries in it, and 100 bytes of a string or name as an
     * entry; and {@code more}.
     */
    void count(PdfObject obj, long more) {
        total += more;
        Deque<PdfObject> stack = new ArrayDeque<>();
        stack.push(obj);
        while (!stack.isEmpty()) {
            PdfObject item = stack.pop();
            if (item instanceof PdfArray array) {
                total += array.size();
                array.forEach(value -> push(stack, value));
            } else if (item instanceof PdfDictionary d) {
                total += d.size();
                for (Map.Entry<String, PdfObject> entry : d.entries().entrySet()) {
                    total += hundreds(entry.getKey());
                    push(stack, entry.getValue());
                }
            } else if (item instanceof PdfString string) {
                total += string.getValue().length / 100;
            } else if (item instanceof PdfName name) {
                total += hundreds(name.getValue());
            }
            if (total > MAX) {
                throw new PdfSyntaxException(what + " more than " + MAX
                        + " entries of the file's arrays and dictionaries");
            }
        }
    }

    private static void push(Deque<PdfObject> stack, PdfObject value) {
        if (value instanceof PdfArray || value instanceof PdfDictionary || value instanceof PdfString
                || value instanceof PdfName) {
            stack.push(value);
        }
    }

    private static int hundreds(String name) {
        return name.length() >= 25 ? PdfName.encode(name).length / 100 : 0;
    }
}
