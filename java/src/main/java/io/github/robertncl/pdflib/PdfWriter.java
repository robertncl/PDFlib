package io.github.robertncl.pdflib;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Collects indirect objects and writes them out as a complete PDF file
 * (ISO 32000-1:2008, section 7.5): header, body, cross-reference table and trailer.
 *
 * <pre>{@code
 * PdfWriter writer = new PdfWriter();
 * PdfReference pages = writer.reserve();
 * PdfReference page = writer.add(new PdfDictionary()
 *         .put("Type", new PdfName("Page"))
 *         .put("Parent", pages)
 *         .put("MediaBox", PdfArray.of(0, 0, 612, 792)));
 * writer.set(pages, new PdfDictionary()
 *         .put("Type", new PdfName("Pages"))
 *         .put("Kids", PdfArray.of(page))
 *         .put("Count", 1));
 * PdfReference root = writer.add(new PdfDictionary()
 *         .put("Type", new PdfName("Catalog"))
 *         .put("Pages", pages));
 * byte[] pdf = writer.toBytes(root, null);
 * }</pre>
 */
public final class PdfWriter {

    public static final List<String> SUPPORTED_VERSIONS =
            List.of("1.0", "1.1", "1.2", "1.3", "1.4", "1.5", "1.6", "1.7", "2.0");

    /**
     * A comment line of bytes above 127 after the header tells file transfer
     * tools that the file is binary (7.5.2).
     */
    private static final byte[] BINARY_MARKER = {'%', (byte) 0xE2, (byte) 0xE3, (byte) 0xCF, (byte) 0xD3, '\n'};

    private final String version;
    private final List<PdfObject> objects = new ArrayList<>();
    private SecurityHandler security;
    private boolean compress;

    public PdfWriter() {
        this("1.7");
    }

    public PdfWriter(String version) {
        if (!SUPPORTED_VERSIONS.contains(version)) {
            throw new IllegalArgumentException("unsupported PDF version " + version);
        }
        this.version = version;
    }

    public PdfWriter(String version, boolean compress) {
        this(version);
        this.compress = compress;
    }

    /** Whether streams without a filter are compressed when written; see {@link #setCompress}. */
    public boolean isCompress() {
        return compress;
    }

    /**
     * Compresses streams that have no filter with FlateDecode when writing (7.4.4), keeping any
     * that would not get smaller, and XMP metadata (14.3.2). Off by default: the uncompressed
     * file is the same, byte for byte, in Python, Java and .NET, while each platform's zlib may
     * compress differently.
     */
    public void setCompress(boolean compress) {
        this.compress = compress;
    }

    /** A FlateDecode copy of a stream that has no filter yet, if that is smaller. */
    private static PdfObject compressed(PdfObject obj) {
        if (!(obj instanceof PdfStream stream)) {
            return obj;
        }
        PdfDictionary d = stream.getDictionary();
        if (d.containsKey("Filter") || new PdfName("Metadata").equals(d.get("Type")) || stream.getData().length == 0) {
            return stream;
        }
        byte[] data = Filters.flateEncode(stream.getData());
        if (data.length >= stream.getData().length) {
            return stream;
        }
        PdfDictionary dictionary = new PdfDictionary(d.entries());
        dictionary.put("Filter", new PdfName("FlateDecode"));
        return new PdfStream(data, dictionary);
    }

    public String getVersion() {
        return version;
    }

    /**
     * Allocates an object number now; supply its object later with
     * {@link #set(PdfReference, Object)}. Use this for objects that must be
     * referenced before they can be built, such as a page tree node that its
     * pages point back to.
     */
    public PdfReference reserve() {
        objects.add(null);
        return new PdfReference(objects.size());
    }

    /** Supplies (or replaces) the object behind a reference from this writer. */
    public void set(PdfReference ref, Object obj) {
        check(ref);
        objects.set(ref.getNumber() - 1, PdfObject.from(obj));
    }

    /** Adds an indirect object and returns a reference to it. */
    public PdfReference add(Object obj) {
        PdfReference ref = reserve();
        set(ref, obj);
        return ref;
    }

    /** Returns the object behind a reference, or null if it has not been set. */
    public PdfObject get(PdfReference ref) {
        check(ref);
        return objects.get(ref.getNumber() - 1);
    }

    public int size() {
        return objects.size();
    }

    private void check(PdfReference ref) {
        if (ref.getGeneration() != 0 || ref.getNumber() > objects.size()) {
            throw new IllegalArgumentException(ref + " was not allocated by this writer");
        }
    }

    /**
     * Encrypts the file with AES-256 (the standard security handler, revision 6). Readers ask for
     * a password unless {@code userPassword} is empty. The owner password gives full access;
     * with null, a random password is used, so nobody has owner access. {@code permissions} says
     * what users may do ({@link Permission} flags). Needs PDF 1.7 or later; 1.7 files get Adobe's
     * extension level 8 entry in the catalog, which marks AES-256.
     */
    public void encrypt(String userPassword, String ownerPassword, int permissions) {
        String[] parts = version.split("\\.");
        if (Integer.parseInt(parts[0]) < 2 && Integer.parseInt(parts[1]) < 7) {
            throw new IllegalStateException("AES-256 encryption needs PDF 1.7 or later");
        }
        security = SecurityHandler.create(userPassword, ownerPassword, permissions);
    }

    /**
     * Returns the complete file.
     *
     * @param root the document catalog
     * @param info the document information dictionary, or null
     */
    public byte[] toBytes(PdfReference root, PdfReference info) {
        check(root);
        if (info != null) {
            check(info);
        }
        List<Integer> missing = new ArrayList<>();
        for (int i = 0; i < objects.size(); i++) {
            if (objects.get(i) == null) {
                missing.add(i + 1);
            }
        }
        if (!missing.isEmpty()) {
            throw new IllegalStateException("objects reserved but never set: " + missing);
        }

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        PdfObject.writeAscii(out, "%PDF-" + version + "\n");
        out.writeBytes(BINARY_MARKER);

        List<PdfObject> objects = new ArrayList<>(this.objects);
        if (compress) {
            objects.replaceAll(PdfWriter::compressed);
        }
        if (security != null) {
            if (version.equals("1.7") && objects.get(root.getNumber() - 1) instanceof PdfDictionary original) {
                PdfDictionary catalog = new PdfDictionary(original.entries());
                PdfDictionary extensions = catalog.get("Extensions") instanceof PdfDictionary e
                        ? new PdfDictionary(e.entries()) : new PdfDictionary();
                extensions.put("ADBE", new PdfDictionary()
                        .put("BaseVersion", new PdfName("1.7"))
                        .put("ExtensionLevel", 8));
                catalog.put("Extensions", extensions);
                objects.set(root.getNumber() - 1, catalog);
            }
            for (int i = 0; i < objects.size(); i++) {
                objects.set(i, security.encryptObject(objects.get(i), i + 1));
            }
            objects.add(security.dictionary);
        }

        long[] offsets = new long[objects.size()];
        for (int i = 0; i < objects.size(); i++) {
            offsets[i] = out.size();
            PdfObject.writeAscii(out, (i + 1) + " 0 obj\n");
            PdfObject obj = objects.get(i);
            if (obj instanceof PdfStream) {
                ((PdfStream) obj).writeIndirect(out);
            } else {
                obj.writeTo(out);
            }
            PdfObject.writeAscii(out, "\nendobj\n");
        }

        int xrefOffset = out.size();
        int size = objects.size() + 1;
        PdfObject.writeAscii(out, "xref\n0 " + size + "\n");
        // Each entry is exactly 20 bytes, ending in a two-byte EOL (7.5.4).
        PdfObject.writeAscii(out, "0000000000 65535 f\r\n");
        for (long offset : offsets) {
            PdfObject.writeAscii(out, String.format(Locale.ROOT, "%010d 00000 n\r\n", offset));
        }

        PdfDictionary trailer = new PdfDictionary().put("Size", size).put("Root", root);
        if (info != null) {
            trailer.put("Info", info);
        }
        if (security != null) {
            trailer.put("Encrypt", new PdfReference(objects.size()));
            PdfString fileId = new PdfString(security.fileId, true);
            trailer.put("ID", PdfArray.of(fileId, fileId));
        }
        PdfObject.writeAscii(out, "trailer\n");
        trailer.writeTo(out);
        PdfObject.writeAscii(out, "\nstartxref\n" + xrefOffset + "\n%%EOF\n");
        return out.toByteArray();
    }

    /** Writes the complete file to a stream. */
    public void write(OutputStream stream, PdfReference root, PdfReference info) throws IOException {
        stream.write(toBytes(root, info));
    }

    /** Writes the complete file to {@code path}. */
    public void save(Path path, PdfReference root, PdfReference info) throws IOException {
        Files.write(path, toBytes(root, info));
    }

    @Override
    public String toString() {
        return "PdfWriter(version " + version + ", " + objects.size() + " objects)";
    }
}
