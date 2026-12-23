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
    private final List<SecurityHandler.Group> recipients = new ArrayList<>();
    private boolean compress;
    private boolean objectStreams;
    private boolean identify;
    private static final int OBJECTS_PER_STREAM = 100;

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

    /** Whether objects go into object streams, with a cross-reference stream; see {@link #setObjectStreams}. */
    public boolean isObjectStreams() {
        return objectStreams;
    }

    /**
     * Puts objects other than streams into object streams (7.5.7), of up to 100 objects each, and
     * writes a cross-reference stream (7.5.8) in place of the table. Files get much smaller, above
     * all with {@link #setCompress}; readers older than PDF 1.5 cannot open them.
     *
     * @throws IllegalArgumentException if the version is older than 1.5
     */
    /**
     * Writes a file identifier (the trailer's ID, 14.4) even when not encrypting: the MD5 digest of
     * the file up to the trailer, so the same content always gets the same identifier. PDF/A
     * requires one.
     */
    public void setIdentify(boolean identify) {
        this.identify = identify;
    }

    private static PdfString digestId(ByteArrayOutputStream out) {
        try {
            return new PdfString(java.security.MessageDigest.getInstance("MD5").digest(out.toByteArray()), true);
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    public void setObjectStreams(boolean objectStreams) {
        if (objectStreams) {
            checkObjectStreams(version);
        }
        this.objectStreams = objectStreams;
    }

    static void checkObjectStreams(String version) {
        String[] parts = version.split("\\.");
        if (Integer.parseInt(parts[0]) < 2 && Integer.parseInt(parts[1]) < 5) {
            throw new IllegalArgumentException("object streams need PDF 1.5 or later");
        }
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
        recipients.clear();
    }

    /**
     * Encrypts the file for certificates, with AES-256 (the public-key security handler,
     * adbe.pkcs7.s5): it opens with the private key of any of them, with {@code permissions}.
     * Call it again to add certificates with other permissions. Certificates are
     * {@link CertificateInfo} or DER, with RSA keys or with EC keys on P-256, P-384 or P-521. Needs PDF 1.7 or later. It replaces
     * password encryption ({@link #encrypt}).
     */
    public void encryptFor(List<?> certificates, int permissions) {
        encryptFor(certificates, permissions, false);
    }

    /**
     * The same; RSA keys get RSAES-OAEP with SHA-256 if {@code oaep}, or else RSAES-PKCS1-v1_5, which
     * every reader knows.
     */
    public void encryptFor(List<?> certificates, int permissions, boolean oaep) {
        String[] parts = version.split("\\.");
        if (Integer.parseInt(parts[0]) < 2 && Integer.parseInt(parts[1]) < 7) {
            throw new IllegalStateException("AES-256 encryption needs PDF 1.7 or later");
        }
        recipients.add(new SecurityHandler.Group(Recipients.recipientCertificates(certificates), permissions, oaep));
        security = SecurityHandler.createFor(recipients);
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
        }
        if (objectStreams) {
            writeCompact(out, objects, root, info);
            return out.toByteArray();
        }
        if (security != null) {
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
        } else if (identify) {
            PdfString fileId = digestId(out);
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

    /**
     * The body as object streams, then a cross-reference stream. Numbering: the objects (1 to N),
     * the encryption dictionary, the object streams, the cross-reference stream. Streams and the
     * encryption dictionary stay outside object streams (7.5.7); objects inside one are encrypted
     * with it, not one by one (7.6.2), and the cross-reference stream is never encrypted (7.6.1).
     */
    private void writeCompact(ByteArrayOutputStream out, List<PdfObject> objects, PdfReference root,
            PdfReference info) {
        int count = objects.size();
        List<Integer> loose = new ArrayList<>();
        List<Integer> packed = new ArrayList<>();
        for (int n = 1; n <= count; n++) {
            // Encrypted, the catalog stays outside too: some readers (PdfPig) load it before
            // they set up decryption.
            boolean outside = objects.get(n - 1) instanceof PdfStream || (security != null && n == root.getNumber());
            (outside ? loose : packed).add(n);
        }
        int nextNumber = count + 1;
        int encryptNumber = -1;
        if (security != null) {
            encryptNumber = nextNumber++;
        }
        long[][] entries = new long[count + 2 + packed.size() / OBJECTS_PER_STREAM + 2][];
        List<Integer> streamNumbers = new ArrayList<>();
        List<PdfStream> streams = new ArrayList<>();
        for (int start = 0; start < packed.size(); start += OBJECTS_PER_STREAM) {
            List<Integer> group = packed.subList(start, Math.min(start + OBJECTS_PER_STREAM, packed.size()));
            int number = nextNumber++;
            StringBuilder header = new StringBuilder();
            ByteArrayOutputStream body = new ByteArrayOutputStream();
            for (int index = 0; index < group.size(); index++) {
                int member = group.get(index);
                entries[member] = new long[] {2, number, index};
                if (index > 0) {
                    header.append(' ');
                    body.write('\n');
                }
                header.append(member).append(' ').append(body.size());
                objects.get(member - 1).writeTo(body);
            }
            header.append('\n');
            byte[] head = header.toString().getBytes(java.nio.charset.StandardCharsets.US_ASCII);
            byte[] data = new byte[head.length + body.size()];
            System.arraycopy(head, 0, data, 0, head.length);
            System.arraycopy(body.toByteArray(), 0, data, head.length, body.size());
            PdfStream stream = new PdfStream(data, new PdfDictionary()
                    .put("Type", new PdfName("ObjStm")).put("N", group.size()).put("First", head.length));
            streamNumbers.add(number);
            streams.add(compress ? (PdfStream) compressed(stream) : stream);
        }
        int xrefNumber = nextNumber;
        int size = xrefNumber + 1;
        for (int number : loose) {
            entries[number] = new long[] {1, out.size(), 0};
            writeIndirect(out, number, objects.get(number - 1), true);
        }
        if (security != null) {
            entries[encryptNumber] = new long[] {1, out.size(), 0};
            writeIndirect(out, encryptNumber, security.dictionary, false);
        }
        for (int i = 0; i < streams.size(); i++) {
            entries[streamNumbers.get(i)] = new long[] {1, out.size(), 0};
            writeIndirect(out, streamNumbers.get(i), streams.get(i), true);
        }
        long xrefOffset = out.size();
        entries[xrefNumber] = new long[] {1, xrefOffset, 0};
        long largest = 0;
        for (int n = 1; n < size; n++) {
            largest = Math.max(largest, entries[n][1]);
        }
        int width = Math.max(1, (64 - Long.numberOfLeadingZeros(largest) + 7) / 8);
        ByteArrayOutputStream rows = new ByteArrayOutputStream();
        rows.write(0);
        for (int i = 0; i < width; i++) {
            rows.write(0);
        }
        rows.write(0xFF);
        rows.write(0xFF); // object 0: free, generation 65535
        for (int n = 1; n < size; n++) {
            long[] entry = entries[n];
            rows.write((int) entry[0]);
            for (int i = width - 1; i >= 0; i--) {
                rows.write((int) (entry[1] >> (8 * i)));
            }
            rows.write((int) (entry[2] >> 8));
            rows.write((int) entry[2]);
        }
        PdfDictionary dictionary = new PdfDictionary().put("Type", new PdfName("XRef")).put("Size", size)
                .put("Root", root);
        if (info != null) {
            dictionary.put("Info", info);
        }
        if (security != null) {
            dictionary.put("Encrypt", new PdfReference(encryptNumber));
            PdfString fileId = new PdfString(security.fileId, true);
            dictionary.put("ID", PdfArray.of(fileId, fileId));
        } else if (identify) {
            PdfString fileId = digestId(out);
            dictionary.put("ID", PdfArray.of(fileId, fileId));
        }
        dictionary.put("W", PdfArray.of(1, width, 2));
        PdfObject xref = new PdfStream(rows.toByteArray(), dictionary);
        if (compress) {
            xref = compressed(xref);
        }
        PdfObject.writeAscii(out, xrefNumber + " 0 obj\n");
        ((PdfStream) xref).writeIndirect(out);
        PdfObject.writeAscii(out, "\nendobj\nstartxref\n" + xrefOffset + "\n%%EOF\n");
    }

    private void writeIndirect(ByteArrayOutputStream out, int number, PdfObject obj, boolean encrypt) {
        if (security != null && encrypt) {
            obj = security.encryptObject(obj, number);
        }
        PdfObject.writeAscii(out, number + " 0 obj\n");
        if (obj instanceof PdfStream stream) {
            stream.writeIndirect(out);
        } else {
            obj.writeTo(out);
        }
        PdfObject.writeAscii(out, "\nendobj\n");
    }
}
