package io.github.robertncl.pdflib;

import java.io.ByteArrayOutputStream;
import java.util.Arrays;

/**
 * A stream object (7.3.8): a dictionary followed by raw bytes. The
 * {@code Length} entry is filled in when the stream is written. The data is
 * written exactly as given; this class applies no filters.
 */
public final class PdfStream extends PdfObject {

    static final String MUST_BE_INDIRECT =
            "a stream must be an indirect object: add it to the writer and use its reference";

    private final PdfDictionary dictionary;
    private byte[] data;

    public PdfStream(byte[] data) {
        this(data, new PdfDictionary());
    }

    public PdfStream(byte[] data, PdfDictionary dictionary) {
        this.data = data.clone();
        this.dictionary = dictionary;
    }

    public PdfDictionary getDictionary() {
        return dictionary;
    }

    public byte[] getData() {
        return data.clone();
    }

    /** The data itself, not a copy. */
    byte[] raw() {
        return data;
    }

    public void setData(byte[] data) {
        this.data = data.clone();
    }

    /** Always throws: a stream can only be written as an indirect object. */
    @Override
    public void writeTo(ByteArrayOutputStream out) {
        throw new IllegalStateException(MUST_BE_INDIRECT);
    }

    /** Writes the stream as the body of an indirect object. */
    public void writeIndirect(ByteArrayOutputStream out) {
        dictionary.put("Length", data.length);
        dictionary.writeTo(out);
        writeAscii(out, "\nstream\n");
        out.writeBytes(data);
        writeAscii(out, "\nendstream");
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof PdfStream
                && Arrays.equals(((PdfStream) other).data, data)
                && ((PdfStream) other).dictionary.equals(dictionary);
    }

    @Override
    public int hashCode() {
        return Arrays.hashCode(data) * 31 + dictionary.hashCode();
    }

    @Override
    public String toString() {
        return "PdfStream(" + data.length + " bytes, " + dictionary + ")";
    }
}
