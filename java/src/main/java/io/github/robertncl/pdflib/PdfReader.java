package io.github.robertncl.pdflib;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Opens a PDF file and gives access to its objects (ISO 32000-1:2008, section 7.5):
 * cross-reference tables and streams, object streams and incremental updates.
 * Objects are parsed when first asked for and then cached.
 *
 * <p>When the cross-reference information is missing or damaged, the reader
 * rebuilds it by scanning the file for objects, as other readers do.
 *
 * <pre>{@code
 * PdfReader reader = new PdfReader(Path.of("input.pdf"));
 * System.out.println(reader.getVersion() + " " + reader.getPages().size());
 * }</pre>
 */
public final class PdfReader {

    private static final Pattern OBJECT_HEADER = Pattern.compile(
            "(?<![0-9])([0-9]{1,10})[\\x00\\t\\n\\x0c\\r ]+([0-9]{1,5})[\\x00\\t\\n\\x0c\\r ]+obj(?![A-Za-z0-9])");
    private static final Pattern TRAILER = Pattern.compile("trailer[\\x00\\t\\n\\x0c\\r ]*<<");
    private static final int TAIL_SEARCH = 4096;
    private static final PdfName XREF = new PdfName("XRef");
    private static final PdfName OBJSTM = new PdfName("ObjStm");

    /** A cross-reference entry: free, in use at an offset, or compressed in an object stream. */
    private record Entry(char kind, long offset, int stream, int index) {
        static final Entry FREE = new Entry('f', 0, 0, 0);

        static Entry inUse(long offset) {
            return new Entry('n', offset, 0, 0);
        }

        static Entry compressed(int stream, int index) {
            return new Entry('c', 0, stream, index);
        }
    }

    /**
     * A decoded object stream: the number and offset of each object in it; {@code bounds}, where its objects start,
     * then its length; and the offsets by number, filled in when they are needed.
     */
    private record ObjectStream(byte[] data, List<long[]> offsets, long[] bounds, Map<Long, Long> positions) {
    }

    /** What an exception said, without its stack trace, which takes much more memory. */
    private record Failure(String message, long offset, boolean unsupported, boolean password) {
        Failure(PdfException e) {
            this(e.getMessage(), e instanceof PdfSyntaxException syntax ? syntax.getOffset() : -1,
                    e instanceof PdfUnsupportedException, e instanceof PdfPasswordException);
        }

        PdfException exception() {
            return password ? new PdfPasswordException(message) : unsupported ? new PdfUnsupportedException(message) : PdfSyntaxException.again(message, offset);
        }
    }

    private final byte[] data;
    private final String headerVersion;
    private final Map<Integer, Entry> entries = new HashMap<>();
    private final Map<Integer, PdfObject> cache = new HashMap<>();
    private final Map<Integer, ObjectStream> objectStreams = new HashMap<>();
    private final Set<Integer> resolving = new HashSet<>();
    // Objects being read at once; a few suffice for any real file.
    private static final int MAX_NESTED_LOADS = 32;
    // Cross-reference streams and object streams are compressed, so a few hundred bytes can claim
    // millions of objects. A file cannot hold more objects than it has bytes, so no more are listed
    // than that (and never fewer than this many, for small files with sparse numbering).
    private static final int MIN_OBJECT_LIMIT = 1 << 18;
    // Decoded object streams are kept to read more objects from them, up to this many bytes in all.
    private static final long OBJECT_STREAM_CACHE = 64L * 1024 * 1024;
    private long objectStreamBytes;
    // A small file can hold object streams with a hundred million objects, or thousands of objects that are
    // all the same long string. So there is a limit to what is read from object streams: this many objects,
    // and so many more for each byte of the file. An escape or a parenthesis in a string counts as an object,
    // and so do 16 bytes. (Of a thousand files from many programs, none has 25,000 objects by this count, or
    // one for each byte.)
    private static final long COMPRESSED_OBJECTS = 1 << 20;
    private static final int COMPRESSED_PER_BYTE = 4;
    private static final int BYTES_PER_OBJECT = 16;
    // And to the bytes that are decoded for that, where an entry in the header of an object stream counts as 64.
    private static final long DECODED_BYTES = 1 << 28;
    private static final int DECODED_PER_BYTE = 64;
    private static final int BYTES_PER_ENTRY = 64;
    private static final String TOO_MUCH = "the object streams hold too much for the size of the file";
    private long objectsLeft;
    private long decodingLeft;
    // The object streams that were decoded.
    private final Set<Integer> streamsRead = new HashSet<>();
    // Why an object, or an object stream, cannot be read. A damaged object can be long, and many can name it.
    private final Map<Integer, Failure> failed = new HashMap<>();
    private final Map<Integer, Failure> failedStreams = new HashMap<>();
    // How often one could not be read for a reason that may be gone the next time.
    private long notFinal;
    // What JBIG2Globals streams define is kept for other images, up to this many pixels in all.
    private static final long GLOBALS_CACHE = 1 << 26;

    private record Globals(byte[] data, Jbig2.Shared shared) {
    }

    private final Map<PdfStream, Globals> globals = new IdentityHashMap<>();
    private long globalsSize;
    final CMap.Kept cmaps = new CMap.Kept(this);
    final FontProgram.Kept programs = new FontProgram.Kept(this);
    private long xrefRows;
    private PdfDictionary trailer = new PdfDictionary();
    // The newest cross-reference section, for incremental updates (7.5.6): its offset (null after
    // a rebuild) and whether it is a stream.
    Long startxref;
    boolean xrefIsStream;
    // Sorted offsets where objects (or cross-reference sections) start. An object is parsed only
    // up to the next one, so a damaged object cannot make every object scan the rest of the file.
    private long[] bounds;
    private List<PageEntry> pages;
    private boolean lostPages; // whether the file has to be written with new objects for some
    private List<PdfDictionary> pageList;
    private OutlineReader destinations; // for the named destinations, read once
    private FormCopier.Tree form; // for copying fields, read once
    private TagCopier.Tree tags; // for copying the structure tree, read once
    private LayerCopier.Tree layers; // for copying the layers' settings, read once
    private long xrefStreamBytes;
    private SecurityHandler security;
    private int encryptNumber;
    private boolean repaired;

    /** Reads a document that is not encrypted, or opens with an empty user password. */
    public PdfReader(byte[] data) {
        this(data, "");
    }

    /**
     * Reads a document. An encrypted document is opened with {@code password}, which may be its
     * user or its owner password.
     *
     * @throws PdfPasswordException if the document is encrypted and the password opens neither
     */
    public PdfReader(byte[] data, String password) {
        this(data, (Object) (password == null ? "" : password));
    }

    /**
     * Reads a document encrypted for certificates (the public-key security handler), with the
     * private key of one of them.
     *
     * @throws PdfPasswordException if the document is not encrypted for the key's certificate
     */
    public PdfReader(byte[] data, CertificateKey key) {
        this(data, (Object) key);
    }

    public PdfReader(Path path, CertificateKey key) throws IOException {
        this(Files.readAllBytes(path), key);
    }

    private PdfReader(byte[] data, Object credential) {
        this.data = data.clone();
        int header = Parser.indexOf(this.data, "%PDF-".getBytes(StandardCharsets.US_ASCII), 0);
        boolean found = header >= 0 && header <= 1024;
        if (!found && !OBJECT_HEADER.matcher(new String(this.data, StandardCharsets.ISO_8859_1)).find()) {
            throw new PdfSyntaxException("not a PDF file: no %PDF- header");
        }
        int end = Math.min(this.data.length, header + 8);
        headerVersion = found ? new String(this.data, header + 5, end - header - 5, StandardCharsets.ISO_8859_1) : "1.7";
        bounds = new long[] {this.data.length};
        objectsLeft = COMPRESSED_OBJECTS + COMPRESSED_PER_BYTE * (long) this.data.length;
        decodingLeft = DECODED_BYTES + DECODED_PER_BYTE * (long) this.data.length;

        try {
            long start = findStartxref();
            List<Long> sections = readXrefChain(start);
            if (!(trailer.get("Root") instanceof PdfReference)) {
                throw new PdfSyntaxException("trailer has no Root");
            }
            for (Entry entry : entries.values()) {
                if (entry.kind() == 'n') {
                    sections.add(entry.offset());
                }
            }
            setBounds(sections);
            startxref = start;
            xrefIsStream = !"xref".equals(new Parser(data, (int) start).readToken());
        } catch (PdfException e) {
            rebuild();
        }
        if (trailer.containsKey("Encrypt")) {
            openSecurity(credential);
        }
    }

    public PdfReader(Path path) throws IOException {
        this(Files.readAllBytes(path));
    }

    public PdfReader(Path path, String password) throws IOException {
        this(Files.readAllBytes(path), password);
    }

    public PdfReader(InputStream input) throws IOException {
        this(input.readAllBytes());
    }

    public PdfReader(InputStream input, String password) throws IOException {
        this(input.readAllBytes(), password);
    }

    private void openSecurity(Object credential) {
        PdfObject encryptRef = trailer.get("Encrypt");
        if (encryptRef instanceof PdfReference ref) {
            encryptNumber = ref.getNumber();
        }
        if (!(direct(encryptRef, 5, new HashMap<>()) instanceof PdfDictionary encrypt)) {
            throw new PdfSyntaxException("the encryption dictionary is missing");
        }
        byte[] fileId = new byte[0];
        if (resolve(trailer.get("ID")) instanceof PdfArray ids && !ids.items().isEmpty()
                && ids.items().get(0) instanceof PdfString first) {
            fileId = first.getValue();
        }
        security = credential instanceof SecurityHandler later ? later // that of a later version
                : SecurityHandler.open(encrypt, fileId, credential);
        // Objects read so far (to find the catalog or the encryption dictionary) were not decrypted.
        forgetObjects();
        if (repaired) { // nor were the object streams, so what is in them was not found
            rebuild();
        }
        pages = null;
        pageList = null;
    }

    private record AtDepth(int number, int depth) {
    }

    /**
     * {@code obj} with what it refers to in place of the references, down to {@code depth} levels.
     * {@code done} keeps each object that was looked up, as many can refer to one.
     */
    private PdfObject direct(PdfObject obj, int depth, Map<AtDepth, PdfObject> done) {
        AtDepth key = obj instanceof PdfReference ref ? new AtDepth(ref.getNumber(), depth) : null;
        if (key != null && done.containsKey(key)) {
            return done.get(key);
        }
        PdfObject value = resolve(obj);
        if (depth > 0 && value instanceof PdfDictionary dictionary) {
            PdfDictionary copy = new PdfDictionary();
            for (Map.Entry<String, PdfObject> entry : dictionary.entries().entrySet()) {
                copy.put(entry.getKey(), direct(entry.getValue(), depth - 1, done));
            }
            value = copy;
        } else if (depth > 0 && value instanceof PdfArray array) {
            PdfArray copy = new PdfArray();
            for (PdfObject item : array.items()) {
                copy.add(direct(item, depth - 1, done));
            }
            value = copy;
        }
        if (key != null) {
            done.put(key, value);
        }
        return value;
    }

    private void forgetObjects() {
        cache.clear();
        failed.clear();
        failedStreams.clear();
        streamsRead.clear();
        clearObjectStreams();
    }

    private void clearObjectStreams() {
        objectStreams.clear();
        objectStreamBytes = 0;
    }

    private long maxObjects() {
        return Math.max(data.length, MIN_OBJECT_LIMIT);
    }

    // -- public API --------------------------------------------------------

    /** The version in the file header. */
    /** The file's bytes, as read. */
    byte[] rawData() {
        return data;
    }

    public String getHeaderVersion() {
        return headerVersion;
    }

    /** The PDF version: the header's, unless the catalog declares a later one. */
    public String getVersion() {
        PdfObject declared = getCatalog().get("Version");
        if (declared instanceof PdfName
                && compareVersions(((PdfName) declared).getValue(), headerVersion) > 0) {
            return ((PdfName) declared).getValue();
        }
        return headerVersion;
    }

    /** The trailer dictionary (for a cross-reference stream, the stream's dictionary). */
    public PdfDictionary getTrailer() {
        return trailer;
    }

    /** True when the cross-reference information had to be rebuilt. */
    public boolean isRepaired() {
        return repaired;
    }

    public boolean isEncrypted() {
        return trailer.containsKey("Encrypt");
    }

    /**
     * What the document allows, as {@link Permission} flags: everything if it is not encrypted or
     * was opened with the owner password.
     */
    /** The keys of the document, if it is encrypted; null if not. */
    SecurityHandler security() {
        return security;
    }

    /** The object number of the encryption dictionary, or 0. */
    int encryptNumber() {
        return encryptNumber;
    }

    public int getPermissions() {
        return security == null ? Permission.ALL : security.permissions;
    }

    public PdfDictionary getCatalog() {
        PdfObject root = resolve(trailer.get("Root"));
        if (!(root instanceof PdfDictionary dictionary && dictionary.containsKey("Pages"))) {
            if (!repaired) {
                rebuild();
            }
            root = resolve(trailer.get("Root")); // another, if the file was repaired just now
        }
        if (!(root instanceof PdfDictionary)) {
            throw new PdfSyntaxException("the document catalog is missing");
        }
        return (PdfDictionary) root;
    }

    /** The document information dictionary, or null. */
    public PdfDictionary getInfo() {
        PdfObject info = resolve(trailer.get("Info"));
        return info instanceof PdfDictionary ? (PdfDictionary) info : null;
    }

    /** Numbers of all objects in use, in ascending order. */
    public List<Integer> getObjectNumbers() {
        List<Integer> numbers = new ArrayList<>();
        for (Map.Entry<Integer, Entry> e : entries.entrySet()) {
            if (e.getValue().kind() != 'f') {
                numbers.add(e.getKey());
            }
        }
        Collections.sort(numbers);
        return numbers;
    }

    public PdfObject get(PdfReference ref) {
        return get(ref.getNumber());
    }

    /** Returns an indirect object by number; null object if it does not exist. */
    public PdfObject get(int number) {
        if (number < 1) {
            return PdfNull.INSTANCE;
        }
        PdfObject cached = cache.get(number);
        if (cached != null) {
            return cached;
        }
        Failure failure = failed.get(number);
        if (failure != null) {
            throw failure.exception();
        }
        if (!resolving.add(number)) {
            notFinal++;
            throw new PdfSyntaxException("object " + number + " refers to itself while being read");
        }
        if (resolving.size() > MAX_NESTED_LOADS) {
            // Each indirect /Length or object stream read while another object loads
            // adds a level; a hostile chain would overflow the stack.
            resolving.remove(number);
            notFinal++;
            throw new PdfSyntaxException("objects refer to each other too deeply while being read");
        }
        long before = notFinal;
        PdfObject obj;
        try {
            obj = load(number);
        } catch (PdfException e) {
            if (notFinal == before) {
                failed.put(number, new Failure(e));
            }
            throw e;
        } finally {
            resolving.remove(number);
        }
        cache.put(number, obj);
        return obj;
    }

    /** Follows {@code obj} if it is a reference; returns it unchanged otherwise. */
    public PdfObject resolve(PdfObject obj) {
        if (obj == null) {
            return PdfNull.INSTANCE;
        }
        int seen = 0;
        while (obj instanceof PdfReference) {
            obj = get((PdfReference) obj);
            if (++seen > 32) {
                throw new PdfSyntaxException("reference chain too long");
            }
        }
        return obj;
    }

    /** Returns a stream's data with its filters undone. */
    public byte[] decodeStream(PdfStream stream) {
        return decode(stream);
    }

    /**
     * The images of a page (zero-based index), from its resources and those of the forms it
     * uses: see {@link PageImage}.
     */
    public List<PageImage> getImages(int page) {
        return getImages(page, false);
    }

    /** The same; if {@code decode}, JPEG and JPEG 2000 images are decoded and come back as PNG. */
    public List<PageImage> getImages(int page, boolean decode) {
        return PageImage.read(this, TextExtractor.inherited(this, pageList().get(page), "Resources"), decode);
    }

    /**
     * Each page's label (12.4.2), as a viewer shows it: "iv", "A-3"... Pages the document does not
     * label are numbered 1, 2, 3.
     */
    public List<String> getPageLabels() {
        return Navigation.readPageLabels(this);
    }

    /**
     * The document's layers (optional content groups, 8.11), in the order the catalog lists them,
     * as the default configuration sets them up.
     */
    public List<LayerInfo> getLayers() {
        return Layers.read(this);
    }

    /**
     * The top elements of a tagged document's structure tree (14.7), each with its kids. Usually one,
     * a {@code Document}. Empty if the document is not tagged.
     */
    public List<StructureElement> getStructure() {
        return StructureReader.read(this);
    }

    /**
     * The text of an element of {@link #getStructure()}, in the tree's reading order: a line for each
     * paragraph, heading or other block, however many lines it takes on the page, and one for each
     * table row, its cells separated by tabs. Actual text stands in for what it replaces; alternate
     * text ({@link StructureElement#alt()}) is left to the caller.
     */
    public String structureText(StructureElement element) {
        return structureTexts.text(element);
    }

    private final StructureReader.PageTexts structureTexts = new StructureReader.PageTexts(this);

    /**
     * What the document security store (DSS) holds for long-term validation: see
     * {@link ValidationData}.
     */
    public ValidationData getValidationData() {
        return Validation.read(this);
    }

    /**
     * The files embedded in the document (7.11.4), in name order. Attachments whose file
     * specifications share one stream share one array of data.
     */
    public List<Attachment> getAttachments() {
        return Navigation.readAttachments(this);
    }

    /**
     * The text on a page (zero-based index), in reading order, a line of text per line. See
     * {@link TextExtractor} for how the text is found and ordered.
     */
    public String extractText(int page) {
        return TextExtractor.extractText(this, page(page));
    }

    /**
     * The fields of the document's interactive form, in the order of its field tree; empty if it
     * has no form.
     */
    public List<FormField> getFields() {
        return Forms.read(this);
    }

    /**
     * The values of the document's form, to write as an FDF or XFDF file. Left out are push buttons,
     * signatures and the fields that say they are not to be exported.
     */
    public FormData getFormData() {
        FormData data = new FormData();
        for (FormField f : getFields()) {
            boolean state = f.kind().equals("checkbox") || f.kind().equals("radio");
            boolean text = f.kind().equals("text") || f.kind().equals("combo") || f.kind().equals("list");
            if ((state || text) && (f.flags() & Forms.NO_EXPORT) == 0 && !data.getValues().containsKey(f.name())) {
                data.add(f.name(), f.values(), state);
            }
        }
        return data;
    }

    /**
     * The document's signatures, each checked: see {@link SignatureInfo}. Empty signature fields
     * are left out.
     */
    public List<SignatureInfo> getSignatures() {
        return Signatures.read(this);
    }

    /**
     * What changed in the document after {@code signature}, one of {@link #getSignatures()}, and whether
     * the signatures allow it. Empty if nothing did that a reader of the document can notice.
     *
     * @throws IllegalArgumentException if the signature is not intact: then it is not known what was signed
     * @throws PdfException if the versions cannot be compared, for which the document should not be trusted
     */
    public List<DocumentChange> changesSince(SignatureInfo signature) {
        return Versions.changesSince(this, signature);
    }

    /**
     * Whether the certificate of {@code signature}, one of {@link #getSignatures()}, leads to one that the application
     * trusts, and whether one on the way was revoked: see {@link TrustInfo}.
     *
     * <p>Used are the certificates, OCSP responses and revocation lists in the signature and in the document's security
     * store, and those of {@code options}. The time is the present, or that of {@code options}; a time stamp whose
     * authority leads to a trusted certificate too shows that the signature is older.
     */
    public TrustInfo checkTrust(SignatureInfo signature, TrustOptions options) {
        return Trust.check(this, signature, options);
    }

    /** The version of the document that the first {@code length} bytes of the file are, opened as this one is. */
    PdfReader version(long length) {
        return new PdfReader(Arrays.copyOf(data, (int) length), security != null ? (Object) security : "");
    }

    /** Whether the object is at the same place of the file as in {@code other}. */
    boolean sameEntry(PdfReader other, int mine, int theirs) {
        return java.util.Objects.equals(entries.get(mine), other.entries.get(theirs));
    }

    /**
     * What the document does when it is opened, clicked and used: its actions, those of the document first, then
     * those of its scripts, pages, fields and bookmarks. Use it to see what an untrusted file would do before it is
     * opened in a viewer; this library runs none of them. Destinations that links and bookmarks have without an
     * action are not listed, nor are the scripts inside an XFA form, which are not PDF actions. A document with more
     * than 500,000 actions is refused, so that none can hide behind others.
     */
    public List<ActionInfo> getActions() {
        return new ActionReader(this).read();
    }

    /** The annotations on a page (zero-based index), in the order the page lists them. */
    public List<Annotation> getAnnotations(int page) {
        return Annotation.read(this, page);
    }

    LayerCopier.Tree layerTree() {
        if (layers == null) {
            layers = new LayerCopier.Tree(this);
        }
        return layers;
    }

    TagCopier.Tree tagTree() {
        if (tags == null) {
            tags = new TagCopier.Tree(this);
        }
        return tags;
    }

    FormCopier.Tree formTree() {
        if (form == null) {
            form = new FormCopier.Tree(this);
        }
        return form;
    }

    /** {@code dest}, or if it is a name, the array that the name stands for: a page and how to show it. */
    PdfObject explicitDestination(PdfObject dest) {
        PdfObject name = resolve(dest);
        if (!(name instanceof PdfName || name instanceof PdfString)) {
            return dest;
        }
        if (destinations == null) {
            destinations = new OutlineReader(this);
        }
        return destinations.explicit(dest, name);
    }

    /** The document's bookmarks (12.3.3), top-level items first, each with its children. */
    public List<OutlineItem> getOutline() {
        return new OutlineReader(this).read();
    }

    /** The text on a page as chunks with their positions, in the order the page draws them. */
    public List<TextChunk> extractChunks(int page) {
        return TextExtractor.extractChunks(this, page(page));
    }

    PdfDictionary page(int index) {
        List<PageEntry> pages = walkPages();
        if (index < 0 || index >= pages.size()) {
            throw new IndexOutOfBoundsException(
                    "page index " + index + " is out of range for a document of " + pages.size() + " pages");
        }
        return pages.get(index).page();
    }

    /** The page dictionaries, in document order (a new list each time). */
    public List<PdfDictionary> getPages() {
        return new ArrayList<>(pageList());
    }

    /** The page dictionaries, found once and then remembered; the list cannot be changed. */
    List<PdfDictionary> pageList() {
        if (pageList == null) {
            List<PdfDictionary> list = new ArrayList<>();
            for (PageEntry entry : walkPages()) {
                list.add(entry.page());
            }
            pageList = java.util.Collections.unmodifiableList(list);
        }
        return pageList;
    }

    /**
     * References to the page objects, in document order (null for a page that is no object
     * of its own, which the spec does not allow: one stored directly in its parent's Kids array, one
     * that the page tree lists again, or one whose object turned out to be another one when the file
     * had to be repaired).
     */
    public List<PdfReference> getPageReferences() {
        List<PdfReference> refs = new ArrayList<>();
        for (PageEntry entry : walkPages()) {
            refs.add(entry.reference());
        }
        return refs;
    }

    /** A page and the reference it was reached by (null if stored directly). */
    record PageEntry(PdfReference reference, PdfDictionary page) {
    }

    /**
     * The pages, found once and then remembered: the file does not change. The list cannot be
     * changed, so that asking for one page costs no copy of them all.
     */
    List<PageEntry> walkPages() {
        if (pages == null) {
            pages = java.util.Collections.unmodifiableList(findPages());
        }
        return pages;
    }

    private List<PageEntry> findPages() {
        boolean before = repaired;
        List<PageEntry> pages = readPageTree();
        if (!pages.isEmpty()) {
            return pages;
        }
        PdfObject tree = resolve(getCatalog().get("Pages"));
        PdfObject count = tree instanceof PdfDictionary dictionary ? resolve(dictionary.get("Count")) : null;
        if (count instanceof PdfInteger number && number.getValue() <= 0) {
            return pages; // none, as the file says
        }
        if (!before) {
            if (!repaired) {
                rebuild();
            }
            pages = readPageTree();
        }
        return pages.isEmpty() ? pagesWithoutTree() : pages;
    }

    /**
     * The pages of a file whose page tree is lost, by their object numbers. They get a tree again, for what
     * goes by that, such as saving the file.
     */
    private List<PageEntry> pagesWithoutTree() {
        List<PageEntry> pages = new ArrayList<>();
        PdfArray kids = new PdfArray();
        PdfName type = new PdfName("Page");
        for (int number : getObjectNumbers()) {
            PdfObject obj;
            try {
                obj = get(number);
            } catch (PdfException e) {
                continue;
            }
            if (obj instanceof PdfDictionary page && type.equals(page.get("Type"))) {
                if (trailer.get("Root") instanceof PdfReference root && root.getNumber() == number) { // the file says it is the catalog
                    pages.add(new PageEntry(null, new PdfDictionary(page.entries())));
                    page.put("Type", new PdfName("Catalog"));
                    lostPages = true;
                    continue;
                }
                pages.add(new PageEntry(new PdfReference(number), page));
                kids.add(new PdfReference(number));
            }
        }
        long number = entries.keySet().stream().mapToLong(Integer::longValue).max().orElse(0) + 1;
        if (!pages.isEmpty() && number <= Integer.MAX_VALUE) {
            entries.put((int) number, Entry.inUse(0));
            cache.put((int) number, new PdfDictionary().put("Type", new PdfName("Pages")).put("Kids", kids)
                    .put("Count", pages.size()));
            getCatalog().put("Pages", new PdfReference((int) number));
        }
        return pages;
    }

    private List<PageEntry> readPageTree() {
        List<PageEntry> pages = new ArrayList<>();
        Set<Integer> visited = new HashSet<>();
        if (trailer.get("Root") instanceof PdfReference root) {
            visited.add(root.getNumber()); // the catalog is no page
        }
        Set<PdfObject> lists = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>()); // nodes can share one
        Map<Integer, PdfDictionary> found = new HashMap<>(); // the pages, by object number
        Copies repeated = new Copies("the pages that the page tree lists again have");
        Deque<PdfObject> stack = new ArrayDeque<>();
        PdfObject top = getCatalog().get("Pages");
        stack.push(top == null ? PdfNull.INSTANCE : top);
        PdfName pagesType = new PdfName("Pages");
        while (!stack.isEmpty()) {
            PdfObject item = stack.pop();
            if (item instanceof PdfReference && !visited.add(((PdfReference) item).getNumber())) {
                PdfDictionary page = found.get(((PdfReference) item).getNumber());
                if (page != null) { // listed again: one more page, that looks the same
                    repeated.count(page, 1);
                    pages.add(new PageEntry(null, page));
                }
                continue; // otherwise a cycle in the page tree
            }
            PdfObject node = resolve(item);
            if (!(node instanceof PdfDictionary)) {
                continue;
            }
            PdfDictionary dict = (PdfDictionary) node;
            PdfObject type = dict.get("Type");
            PdfObject kids = resolve(dict.get("Kids"));
            if (pagesType.equals(type) || (type == null && kids instanceof PdfArray)) {
                if (kids instanceof PdfArray && lists.add(kids)) {
                    List<PdfObject> items = ((PdfArray) kids).items();
                    for (int i = items.size() - 1; i >= 0; i--) {
                        stack.push(items.get(i));
                    }
                }
            } else {
                pages.add(new PageEntry(item instanceof PdfReference ? (PdfReference) item : null, dict));
                if (item instanceof PdfReference ref) {
                    found.put(ref.getNumber(), dict);
                }
            }
        }
        return pages;
    }

    // -- loading objects ---------------------------------------------------

    private PdfObject load(int number) {
        Entry entry = entries.get(number);
        if (entry == null || entry.kind() == 'f') {
            return PdfNull.INSTANCE;
        }
        if (entry.kind() == 'c') {
            return loadCompressed(number, entry.stream(), entry.index());
        }
        try {
            return parseAt(entry.offset(), number);
        } catch (PdfException e) {
            if (repaired || e instanceof PdfPasswordException) {
                throw e;
            }
        }
        // The offset was wrong: rebuild the table and try once more.
        notFinal++;
        rebuild();
        return load(number);
    }

    private PdfObject parseAt(long offset, int number) {
        if (offset < 0 || offset >= data.length) {
            throw new PdfSyntaxException("object " + number + " offset is outside the file", offset);
        }
        Parser parser = new Parser(data, (int) offset, this::resolveLength, (int) nextBound(bounds, offset));
        Parser.IndirectObject found;
        try {
            found = parser.parseIndirect(number);
        } catch (PdfSyntaxException e) {
            if (!parser.inObject || !repaired) { // until then, its end may be a wrong one
                throw e;
            }
            parser.reset((int) offset);
            found = parser.parseIndirect(number);
        }
        if (security != null && number != encryptNumber) {
            return security.decryptObject(found.object(), number, found.generation());
        }
        return found.object();
    }

    private PdfObject resolveLength(PdfReference ref) {
        try {
            return get(ref);
        } catch (PdfException e) {
            return PdfNull.INSTANCE;
        }
    }

    private PdfObject loadCompressed(int number, int streamNumber, int index) {
        boolean again = streamsRead.contains(streamNumber) && !objectStreams.containsKey(streamNumber);
        ObjectStream stream = objectStream(streamNumber);
        if (again) { // there was no room to keep it: all of it is read now, so that this is the last time
            for (long[] pair : stream.offsets()) {
                int other = (int) Math.max(0, Math.min(pair[0], Integer.MAX_VALUE));
                Entry entry = entries.get(other);
                if (entry != null && entry.kind() == 'c' && entry.stream() == streamNumber && other != number
                        && !cache.containsKey(other) && !failed.containsKey(other)) {
                    try {
                        cache.put(other, parseCompressed(other, stream, entry.index()));
                    } catch (PdfException e) {
                        failed.put(other, new Failure(e));
                    }
                }
            }
        }
        return parseCompressed(number, stream, index);
    }

    private PdfObject parseCompressed(int number, ObjectStream stream, int index) {
        Long position = null;
        if (index < stream.offsets().size() && stream.offsets().get(index)[0] == number) {
            position = stream.offsets().get(index)[1];
        } else { // the index was wrong; look the object up by number
            if (stream.positions().isEmpty()) {
                for (long[] pair : stream.offsets()) {
                    stream.positions().putIfAbsent(pair[0], pair[1]);
                }
            }
            position = stream.positions().get((long) number);
        }
        if (position == null) {
            return PdfNull.INSTANCE;
        }
        if (position < 0 || position >= stream.data().length) {
            throw new PdfSyntaxException("object " + number + " lies outside its object stream");
        }
        long left = objectsLeft;
        long end = nextBound(stream.bounds(), position);
        long limit = Math.min(end, position + BYTES_PER_OBJECT * left);
        Parser parser = new Parser(stream.data(), (int) (long) position, null, (int) limit);
        parser.left = left;
        while (true) {
            try {
                PdfObject obj = parser.lenient ? parser.parseDamaged() : parser.parseObject();
                return obj == null ? PdfNull.INSTANCE : obj;
            } catch (PdfSyntaxException e) {
                if (parser.left < 0 || (parser.getPosition() >= limit && limit < end)) {
                    throw new PdfSyntaxException(TOO_MUCH);
                }
                if (parser.lenient) {
                    throw e;
                }
            } finally {
                parser.left -= (parser.getPosition() - position) / BYTES_PER_OBJECT;
                objectsLeft = Math.max(0, parser.left - 1);
            }
            parser.reset((int) (long) position);
        }
    }

    private ObjectStream objectStream(int number) {
        ObjectStream cached = objectStreams.get(number);
        if (cached != null) {
            return cached;
        }
        Failure failure = failedStreams.get(number);
        if (failure != null) {
            throw failure.exception();
        }
        long before = notFinal;
        try {
            return openObjectStream(number);
        } catch (PdfException e) {
            if (notFinal == before) {
                failedStreams.put(number, new Failure(e));
            }
            throw e;
        }
    }

    private ObjectStream openObjectStream(int number) {
        PdfObject obj = get(number);
        if (!(obj instanceof PdfStream)) {
            throw new PdfSyntaxException("object " + number + " is not an object stream");
        }
        PdfStream stream = (PdfStream) obj;
        PdfObject count = resolve(stream.getDictionary().get("N"));
        PdfObject first = resolve(stream.getDictionary().get("First"));
        if (!(count instanceof PdfInteger) || !(first instanceof PdfInteger)) {
            throw new PdfSyntaxException("object stream " + number + " lacks N or First");
        }
        if (((PdfInteger) count).getValue() > maxObjects()) {
            throw new PdfSyntaxException("object stream " + number + " holds more objects than the file can");
        }
        if (decodingLeft < 0) {
            throw new PdfSyntaxException(TOO_MUCH);
        }
        byte[] decoded = decode(stream);
        long size = decoded.length + BYTES_PER_ENTRY * Math.max(0, ((PdfInteger) count).getValue());
        decodingLeft -= size;
        Parser parser = new Parser(decoded);
        List<long[]> offsets = new ArrayList<>();
        for (long i = 0; i < ((PdfInteger) count).getValue(); i++) {
            long objectNumber = parser.readInt();
            long offset = parser.readInt();
            offsets.add(new long[] {objectNumber, ((PdfInteger) first).getValue() + offset});
        }
        // Each object ends where the next one starts.
        TreeSet<Long> starts = new TreeSet<>();
        for (long[] pair : offsets) {
            starts.add(pair[1]);
        }
        starts.add((long) decoded.length);
        ObjectStream result = new ObjectStream(decoded, offsets, sortedBounds(starts, decoded.length),
                new HashMap<>());
        // Keep decoded streams for the objects still to be read from them, but not without limit:
        // each can be hundreds of megabytes, and a hostile file can have many.
        if (objectStreamBytes + size > OBJECT_STREAM_CACHE) {
            clearObjectStreams();
        }
        objectStreams.put(number, result);
        objectStreamBytes += size;
        streamsRead.add(number);
        return result;
    }

    private byte[] decode(PdfStream stream) {
        PdfDictionary d = stream.getDictionary();
        PdfObject parms = resolve(d.get("DecodeParms"));
        if (parms instanceof PdfArray array) {
            PdfArray resolved = new PdfArray();
            for (int i = 0; i < array.size() && i < Filters.MAX_FILTERS; i++) {
                resolved.add(resolve(array.get(i)));
            }
            parms = resolved;
        }
        return Filters.decodeWith(stream.getData(), resolve(d.get("Filter")), parms, Filters.MAX_DECODED_SIZE,
                this::sharedSegments);
    }

    /** What a JBIG2Globals stream defines; often all images of a document share one. */
    Jbig2.Shared sharedSegments(PdfObject entry) {
        if (!(resolve(entry) instanceof PdfStream stream)) {
            return null;
        }
        Globals kept = globals.get(stream);
        if (kept != null && kept.data == stream.raw()) {
            return kept.shared;
        }
        PdfDictionary d = stream.getDictionary();
        byte[] decoded = Filters.decode(stream.getData(), resolve(d.get("Filter")), resolve(d.get("DecodeParms")));
        Jbig2.Shared shared = new Jbig2.Shared(decoded, Filters.MAX_DECODED_SIZE);
        long size = shared.work + decoded.length;
        if (globalsSize + size > GLOBALS_CACHE) {
            globals.clear();
            globalsSize = 0;
        }
        globals.put(stream, new Globals(stream.raw(), shared));
        globalsSize += size;
        return shared;
    }

    // -- cross-reference information ---------------------------------------

    private long findStartxref() {
        int tailStart = Math.max(0, data.length - TAIL_SEARCH);
        int found = Parser.lastIndexOf(data, "startxref".getBytes(StandardCharsets.US_ASCII), tailStart);
        if (found < 0) {
            throw new PdfSyntaxException("no startxref");
        }
        return new Parser(data, found + "startxref".length()).readInt();
    }

    /** Reads every section, newest first; returns the offsets of the sections read. */
    private List<Long> readXrefChain(long offset) {
        Set<Long> seen = new HashSet<>();
        xrefStreamBytes = 0;
        xrefRows = 0;
        boolean first = true;
        Long next = offset;
        while (next != null) {
            if (!seen.add(next) || next < 0 || next >= data.length) {
                throw new PdfSyntaxException("bad cross-reference offset", next);
            }
            PdfDictionary sectionTrailer = readXrefSection((int) (long) next, seen);
            if (first) {
                trailer = sectionTrailer;
                first = false;
            }
            PdfObject prev = sectionTrailer.get("Prev");
            next = prev instanceof PdfInteger ? ((PdfInteger) prev).getValue() : null;
        }
        return new ArrayList<>(seen);
    }

    /** Reads one table or stream; entries already known (from newer sections) win. */
    private PdfDictionary readXrefSection(int offset, Set<Long> seen) {
        Parser parser = new Parser(data, offset);
        if (parser.readToken().equals("xref")) {
            PdfDictionary sectionTrailer = readXrefTable(parser);
            PdfObject hybrid = sectionTrailer.get("XRefStm");
            // 7.5.8.4: hybrid-reference file
            if (hybrid instanceof PdfInteger && !seen.contains(((PdfInteger) hybrid).getValue())) {
                long at = ((PdfInteger) hybrid).getValue();
                if (at < 0 || at >= data.length) {
                    throw new PdfSyntaxException("bad XRefStm offset", at);
                }
                seen.add(at);
                readXrefStream(new Parser(data, (int) at));
            }
            return sectionTrailer;
        }
        return readXrefStream(new Parser(data, offset));
    }

    private PdfDictionary readXrefTable(Parser parser) {
        while (true) {
            int saved = parser.getPosition();
            if (parser.readToken().equals("trailer")) {
                break;
            }
            parser.setPosition(saved);
            long start = parser.readInt();
            long count = parser.readInt();
            for (long i = 0; i < count; i++) {
                long offset = parser.readInt();
                parser.readInt(); // generation
                String kind = parser.readToken();
                if (!kind.equals("n") && !kind.equals("f")) {
                    throw parser.error("bad cross-reference entry");
                }
                long number = start + i;
                if (number < 1 || number > Integer.MAX_VALUE) {
                    continue;
                }
                entries.putIfAbsent((int) number, kind.equals("n") ? Entry.inUse(offset) : Entry.FREE);
            }
        }
        PdfObject sectionTrailer = parser.parseObject();
        if (!(sectionTrailer instanceof PdfDictionary)) {
            throw parser.error("trailer is not a dictionary");
        }
        return (PdfDictionary) sectionTrailer;
    }

    private PdfDictionary readXrefStream(Parser parser) {
        PdfObject obj = parser.parseIndirect().object();
        if (!(obj instanceof PdfStream) || !XREF.equals(((PdfStream) obj).getDictionary().get("Type"))) {
            throw parser.error("expected a cross-reference stream");
        }
        PdfStream stream = (PdfStream) obj;
        PdfDictionary d = stream.getDictionary();
        PdfObject widths = d.get("W");
        PdfObject size = d.get("Size");
        if (!(widths instanceof PdfArray) || ((PdfArray) widths).size() < 3 || !(size instanceof PdfInteger)) {
            throw new PdfSyntaxException("cross-reference stream lacks W or Size");
        }
        int[] w = new int[3];
        int row = 0;
        for (int i = 0; i < 3; i++) {
            PdfObject v = ((PdfArray) widths).get(i);
            long width = v instanceof PdfInteger ? ((PdfInteger) v).getValue() : -1;
            if (width < 0 || width > 8) {
                throw new PdfSyntaxException("cross-reference stream has bad W");
            }
            w[i] = (int) width;
            row += w[i];
        }
        if (row == 0) {
            throw new PdfSyntaxException("cross-reference stream has bad W");
        }
        List<Long> ranges = new ArrayList<>(List.of(0L, ((PdfInteger) size).getValue()));
        PdfObject index = d.get("Index");
        if (index instanceof PdfArray) {
            ranges.clear();
            for (PdfObject v : (PdfArray) index) {
                ranges.add(v instanceof PdfInteger ? ((PdfInteger) v).getValue() : 0L);
            }
        }

        // Sections never overlap in a sound file, so together they hold no more than the file
        // does; overlapping ones would make each read the same data.
        xrefStreamBytes += stream.getData().length;
        if (xrefStreamBytes > data.length) {
            throw new PdfSyntaxException("cross-reference streams overlap");
        }
        // No more rows than the file can have objects, so nothing more needs decoding.
        long room = Math.max(0, maxObjects() - xrefRows) * row;
        byte[] decoded = Filters.decode(stream.getData(), d.get("Filter"), d.get("DecodeParms"),
                (int) Math.min(Filters.MAX_DECODED_SIZE, room));
        int pos = 0;
        for (int r = 0; r + 1 < ranges.size(); r += 2) {
            long start = ranges.get(r);
            long count = ranges.get(r + 1);
            for (long number = start; number < start + count; number++) {
                if (pos + row > decoded.length) {
                    return d;
                }
                xrefRows++;
                long[] fields = new long[3];
                for (int f = 0; f < 3; f++) {
                    long value = 0;
                    for (int k = 0; k < w[f]; k++) {
                        value = (value << 8) | (decoded[pos++] & 0xFF);
                    }
                    fields[f] = value;
                }
                long kind = w[0] == 0 ? 1 : fields[0]; // type defaults to 1 when W[0] is 0
                if (number < 1 || number > Integer.MAX_VALUE || kind < 0 || kind > 2) {
                    continue; // unknown types are ignored (7.5.8.3)
                }
                if (kind == 0) {
                    entries.putIfAbsent((int) number, Entry.FREE);
                } else if (kind == 1) {
                    entries.putIfAbsent((int) number, Entry.inUse(fields[1]));
                } else if (fields[1] >= 0 && fields[1] <= Integer.MAX_VALUE) {
                    int idx = fields[2] > Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) fields[2];
                    entries.putIfAbsent((int) number, Entry.compressed((int) fields[1], idx));
                }
            }
        }
        return d;
    }

    /** Rebuilds the cross-reference information by scanning the whole file. */
    boolean hasLostPages() {
        return lostPages;
    }

    /** Takes its reference from each page already found whose object is another one since the file was repaired. */
    private void checkPages() {
        if (pages == null) {
            return;
        }
        List<PageEntry> checked = new ArrayList<>();
        for (PageEntry entry : pages) {
            PdfObject obj = PdfNull.INSTANCE;
            try {
                obj = entry.reference() != null ? get(entry.reference().getNumber()) : entry.page();
            } catch (PdfException e) {
                // it cannot be read now
            }
            boolean same = obj instanceof PdfDictionary d
                    && java.util.Objects.equals(d.get("Type"), entry.page().get("Type"));
            checked.add(same ? entry : new PageEntry(null, entry.page()));
            lostPages |= !same;
        }
        pages = java.util.Collections.unmodifiableList(checked);
    }

    private void rebuild() {
        repaired = true;
        startxref = null; // the file's own sections are wrong: nothing to update
        entries.clear();
        forgetObjects();
        // Pages already found stay as they are (see checkPages): page numbers given out must not change.
        String text = new String(data, StandardCharsets.ISO_8859_1);
        // Keep file order (as Python's dict does), so later scans see objects in that order.
        Map<Integer, Entry> found = new LinkedHashMap<>();
        List<Long> starts = new ArrayList<>();
        Matcher m = OBJECT_HEADER.matcher(text);
        while (m.find()) {
            starts.add((long) m.start());
            long number = Long.parseLong(m.group(1));
            if (number >= 1 && number <= Integer.MAX_VALUE) {
                // Later definitions win: they come from incremental updates.
                found.put((int) number, Entry.inUse(m.start()));
            }
        }
        entries.putAll(found);
        List<Long> trailers = new ArrayList<>();
        Matcher t = TRAILER.matcher(text);
        while (t.find()) {
            trailers.add((long) t.start());
        }
        starts.addAll(trailers);
        setBounds(starts);

        PdfDictionary newTrailer = null;
        for (long trailerStart : trailers) {
            int limit = (int) nextBound(bounds, trailerStart);
            int at = (int) trailerStart + "trailer".length();
            Parser parser = new Parser(data, at, null, limit);
            PdfObject candidate;
            try {
                candidate = parser.parseObject();
            } catch (PdfException e) {
                parser.reset(at);
                try {
                    candidate = parser.parseObject();
                } catch (PdfException again) {
                    continue;
                }
            }
            if (candidate instanceof PdfDictionary dictionary && dictionary.containsKey("Root")) {
                newTrailer = dictionary;
            }
        }

        List<Integer> streams = new ArrayList<>();
        for (int number : found.keySet()) {
            PdfObject obj;
            try {
                obj = get(number);
            } catch (PdfException e) {
                continue;
            }
            if (obj instanceof PdfStream) {
                PdfDictionary d = ((PdfStream) obj).getDictionary();
                PdfObject kind = d.get("Type");
                if (XREF.equals(kind) && d.containsKey("Root")) {
                    if (newTrailer == null || !newTrailer.containsKey("Root")) {
                        newTrailer = d;
                    }
                } else if (OBJSTM.equals(kind)) {
                    streams.add(number);
                }
            }
        }

        for (int streamNumber : streams) {
            ObjectStream stream;
            try {
                stream = objectStream(streamNumber);
            } catch (PdfException e) {
                continue;
            }
            for (int index = 0; index < stream.offsets().size() && entries.size() < maxObjects(); index++) {
                long number = stream.offsets().get(index)[0];
                if (number >= 1 && number <= Integer.MAX_VALUE) {
                    entries.putIfAbsent((int) number, Entry.compressed(streamNumber, index));
                }
            }
        }

        checkPages();
        trailer = new PdfDictionary();
        if (newTrailer != null) {
            newTrailer.entries().forEach(trailer::put);
        }
        PdfObject root = trailer.get("Root");
        if (!(root instanceof PdfReference ref) || !isCatalog(ref)) {
            PdfReference catalog = findCatalog();
            if (catalog != null) {
                trailer.put("Root", catalog);
            } else if (!(root instanceof PdfReference)) {
                throw new PdfSyntaxException("cannot find the document catalog");
            }
        }
    }

    private boolean isCatalog(PdfReference ref) {
        try {
            return get(ref) instanceof PdfDictionary root && root.containsKey("Pages");
        } catch (PdfException e) {
            return false;
        }
    }

    private void setBounds(Collection<Long> offsets) {
        bounds = sortedBounds(new TreeSet<>(offsets), data.length);
    }

    /** The offsets from 0 up to {@code length}, sorted, then {@code length} itself. */
    private static long[] sortedBounds(TreeSet<Long> offsets, long length) {
        long[] result = offsets.stream().filter(o -> o >= 0 && o < length)
                .mapToLong(Long::longValue).toArray();
        result = Arrays.copyOf(result, result.length + 1);
        result[result.length - 1] = length;
        return result;
    }

    /** The first bound after {@code offset} (bounds always end with the data's length). */
    private static long nextBound(long[] bounds, long offset) {
        int i = Arrays.binarySearch(bounds, offset);
        i = i >= 0 ? i + 1 : -i - 1;
        return i < bounds.length ? bounds[i] : bounds[bounds.length - 1];
    }

    private PdfReference findCatalog() {
        PdfName catalog = new PdfName("Catalog");
        List<Integer> numbers = new ArrayList<>(entries.keySet());
        Collections.sort(numbers);
        PdfReference found = null;
        for (int number : numbers) {
            PdfObject obj;
            try {
                obj = get(number);
            } catch (PdfException e) {
                continue;
            }
            if (obj instanceof PdfDictionary root && catalog.equals(root.get("Type"))) {
                if (root.containsKey("Pages")) {
                    return new PdfReference(number);
                }
                found = found == null ? new PdfReference(number) : found;
            }
        }
        return found;
    }

    private static int compareVersions(String a, String b) {
        int[] x = versionKey(a);
        int[] y = versionKey(b);
        for (int i = 0; i < Math.max(x.length, y.length); i++) {
            int p = i < x.length ? x[i] : -1;
            int q = i < y.length ? y[i] : -1;
            if (p != q) {
                return Integer.compare(p, q);
            }
        }
        return 0;
    }

    private static int[] versionKey(String version) {
        String[] parts = version.split("\\.", -1);
        int[] key = new int[parts.length];
        try {
            for (int i = 0; i < parts.length; i++) {
                key[i] = Integer.parseInt(parts[i]);
            }
        } catch (NumberFormatException e) {
            return new int[] {0};
        }
        return key;
    }
}
