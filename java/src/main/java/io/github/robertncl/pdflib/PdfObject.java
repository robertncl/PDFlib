package io.github.robertncl.pdflib;

import java.io.ByteArrayOutputStream;
import java.util.List;
import java.util.Map;

/**
 * Base class of every PDF object (ISO 32000-1:2008, section 7.3).
 *
 * <p>Every object knows how to write itself in PDF syntax. Streams are the one
 * exception: the spec requires them to be indirect objects, so only
 * {@link PdfWriter} can write them.
 */
public abstract class PdfObject {

    PdfObject() {
    }

    /** Appends this object's PDF syntax to {@code out}. */
    public abstract void writeTo(ByteArrayOutputStream out);

    /** Returns this object's PDF syntax. */
    public byte[] toBytes() {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        writeTo(out);
        return out.toByteArray();
    }

    /**
     * Converts a Java value to a PDF object.
     *
     * <p>{@code null}, {@link Boolean}, {@link Integer}, {@link Long}, {@link Float},
     * {@link Double}, {@code byte[]}, {@link List} and {@link Map} (with {@link String}
     * or {@link PdfName} keys) are converted. A {@link String} is refused, because it
     * could mean either a name or a text string: use {@link PdfName} or
     * {@link PdfString#text(String)}.
     */
    public static PdfObject from(Object value) {
        if (value instanceof PdfObject) {
            return (PdfObject) value;
        }
        if (value == null) {
            return PdfNull.INSTANCE;
        }
        if (value instanceof Boolean) {
            return PdfBoolean.of((Boolean) value);
        }
        if (value instanceof Integer || value instanceof Long || value instanceof Short || value instanceof Byte) {
            return new PdfInteger(((Number) value).longValue());
        }
        if (value instanceof Double || value instanceof Float) {
            return new PdfReal(((Number) value).doubleValue());
        }
        if (value instanceof byte[]) {
            return new PdfString((byte[]) value);
        }
        if (value instanceof List) {
            return new PdfArray((List<?>) value);
        }
        if (value instanceof Map) {
            return new PdfDictionary((Map<?, ?>) value);
        }
        if (value instanceof String) {
            throw new IllegalArgumentException(
                    "a String is ambiguous: use new PdfName(...) or PdfString.text(...)");
        }
        throw new IllegalArgumentException("cannot convert " + value.getClass().getName() + " to a PDF object");
    }

    static void writeAscii(ByteArrayOutputStream out, String text) {
        for (int i = 0; i < text.length(); i++) {
            out.write(text.charAt(i));
        }
    }

    static void writeDirect(PdfObject value, ByteArrayOutputStream out) {
        if (value instanceof PdfStream) {
            throw new IllegalStateException(PdfStream.MUST_BE_INDIRECT);
        }
        value.writeTo(out);
    }
}
