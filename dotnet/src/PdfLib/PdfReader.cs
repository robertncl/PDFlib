using System.Text;
using System.Text.RegularExpressions;

namespace PdfLib;

/// <summary>
/// Opens a PDF file and gives access to its objects (ISO 32000-1:2008, section 7.5):
/// cross-reference tables and streams, object streams and incremental updates.
/// Objects are parsed when first asked for and then cached. When the cross-reference
/// information is missing or damaged, the reader rebuilds it by scanning the file for
/// objects, as other readers do.
/// </summary>
/// <example>
/// <code>
/// var reader = PdfReader.Open("input.pdf");
/// Console.WriteLine($"{reader.Version} {reader.Pages.Count}");
/// </code>
/// </example>
public sealed class PdfReader
{
    private static readonly Regex ObjectHeader = new(
        @"(?<![0-9])([0-9]{1,10})[\x00\t\n\x0c\r ]+([0-9]{1,5})[\x00\t\n\x0c\r ]+obj(?![A-Za-z0-9])",
        RegexOptions.CultureInvariant);
    private static readonly Regex TrailerKeyword = new(@"trailer[\x00\t\n\x0c\r ]*<<", RegexOptions.CultureInvariant);
    private const int TailSearch = 4096;
    private static readonly PdfName XRef = new("XRef");
    private static readonly PdfName ObjStm = new("ObjStm");

    /// <summary>A cross-reference entry: free, in use at an offset, or compressed in an object stream.</summary>
    private readonly record struct Entry(char Kind, long Offset, int Stream, int Index)
    {
        public static readonly Entry Free = new('f', 0, 0, 0);

        public static Entry InUse(long offset) => new('n', offset, 0, 0);

        public static Entry Compressed(int stream, int index) => new('c', 0, stream, index);
    }

    /// <summary>A decoded object stream; <c>Bounds</c> are where its objects start, then its length.</summary>
    private sealed record ObjectStream(byte[] Data, List<(long Number, long Position)> Offsets, long[] Bounds)
    {
        /// <summary>The offsets by number, filled in when they are needed.</summary>
        public Dictionary<long, long> Positions { get; } = new();
    }

    /// <summary>What an exception said, without its stack trace, which takes much more memory.</summary>
    private readonly record struct Failure(string Message, long Offset, bool Unsupported, bool Password)
    {
        public Failure(PdfException e)
            : this(e.Message, (e as PdfSyntaxException)?.Offset ?? -1, e is PdfUnsupportedException, e is PdfPasswordException)
        {
        }

        public PdfException Exception() =>
            Password ? new PdfPasswordException(Message)
            : Unsupported ? new PdfUnsupportedException(Message)
            : PdfSyntaxException.Again(Message, Offset);
    }

    private readonly byte[] _data;
    private readonly Dictionary<int, Entry> _entries = new();
    private readonly Dictionary<int, PdfObject> _cache = new();
    private readonly Dictionary<int, ObjectStream> _objectStreams = new();
    private readonly HashSet<int> _resolving = new();
    // Objects being read at once; a few suffice for any real file.
    private const int MaxNestedLoads = 32;
    // Cross-reference streams and object streams are compressed, so a few hundred bytes can claim
    // millions of objects. A file cannot hold more objects than it has bytes, so no more are listed
    // than that (and never fewer than this many, for small files with sparse numbering).
    private const int MinObjectLimit = 1 << 18;
    // Decoded object streams are kept to read more objects from them, up to this many bytes in all.
    private const long ObjectStreamCache = 64L * 1024 * 1024;
    private long _objectStreamBytes;
    // A small file can hold object streams with a hundred million objects, or thousands of objects that are
    // all the same long string. So there is a limit to what is read from object streams: this many objects,
    // and so many more for each byte of the file. An escape or a parenthesis in a string counts as an object,
    // and so do 16 bytes. (Of a thousand files from many programs, none has 25,000 objects by this count, or
    // one for each byte.)
    private const long CompressedObjects = 1 << 20;
    private const int CompressedPerByte = 4;
    private const int BytesPerObject = 16;
    // And to the bytes that are decoded for that, where an entry in the header of an object stream counts as 64.
    private const long DecodedBytes = 1 << 28;
    private const int DecodedPerByte = 64;
    private const int BytesPerEntry = 64;
    private const string TooMuch = "the object streams hold too much for the size of the file";
    private long _objectsLeft;
    private long _decodingLeft;
    // The object streams that were decoded.
    private readonly HashSet<int> _streamsRead = new();
    // Why an object, or an object stream, cannot be read. A damaged object can be long, and many can name it.
    private readonly Dictionary<int, Failure> _failed = new();
    private readonly Dictionary<int, Failure> _failedStreams = new();
    // How often one could not be read for a reason that may be gone the next time.
    private long _notFinal;
    // What JBIG2Globals streams define is kept for other images, up to this many pixels in all.
    private const long GlobalsCache = 1 << 26;
    private readonly Dictionary<PdfStream, (byte[] Data, Jbig2.Shared Shared)> _globals = new(ReferenceEqualityComparer.Instance);
    private long _globalsSize;
    internal readonly CMap.Kept CMaps;
    internal readonly FontProgram.Kept Programs;
    private long _xrefRows;
    private SecurityHandler? _security;
    private int _encryptNumber;
    // Sorted offsets where objects (or cross-reference sections) start. An object is parsed only
    // up to the next one, so a damaged object cannot make every object scan the rest of the file.
    private long[] _bounds;
    private IReadOnlyList<PageEntry>? _pages;
    private IReadOnlyList<PdfDictionary>? _pageList;
    private OutlineReader? _destinations; // for the named destinations, read once
    private FormTree? _form; // for copying fields, read once
    private TagTree? _tags; // for copying the structure tree, read once
    private LayerTree? _layers; // for copying the layers' settings, read once
    private IReadOnlyList<PdfReference?>? _pageReferences;
    private long _xrefStreamBytes;

    /// <summary>
    /// Reads a PDF file from its bytes. An encrypted document is opened with
    /// <paramref name="password"/>, which may be its user or its owner password; a
    /// <see cref="PdfPasswordException"/> is thrown if it is neither.
    /// </summary>
    public PdfReader(byte[] data, string password = "")
        : this(data, (object)(password ?? ""), 0)
    {
    }

    /// <summary>
    /// Reads a document encrypted for certificates (the public-key security handler), with the
    /// private key of one of them. <see cref="PdfPasswordException"/> is thrown if the document is
    /// not encrypted for the key's certificate.
    /// </summary>
    public PdfReader(byte[] data, CertificateKey key)
        : this(data, (object)key, 0)
    {
    }

    private PdfReader(byte[] data, object credential, int unused)
    {
        _ = unused;
        _data = (byte[])data.Clone();
        int header = Parser.IndexOf(_data, Encoding.ASCII.GetBytes("%PDF-"), 0);
        bool found = header is >= 0 and <= 1024;
        if (!found && !ObjectHeader.IsMatch(Encoding.Latin1.GetString(_data)))
        {
            throw new PdfSyntaxException("not a PDF file: no %PDF- header");
        }
        int end = Math.Min(_data.Length, header + 8);
        HeaderVersion = found ? Encoding.Latin1.GetString(_data, header + 5, end - header - 5) : "1.7";
        _objectsLeft = CompressedObjects + CompressedPerByte * (long)_data.Length;
        _decodingLeft = DecodedBytes + DecodedPerByte * (long)_data.Length;
        _bounds = new long[] { _data.Length };
        CMaps = new CMap.Kept(this);
        Programs = new FontProgram.Kept(this);

        try
        {
            long start = FindStartxref();
            List<long> sections = ReadXrefChain(start);
            if (Trailer.Get("Root") is not PdfReference)
            {
                throw new PdfSyntaxException("trailer has no Root");
            }
            sections.AddRange(_entries.Values.Where(e => e.Kind == 'n').Select(e => e.Offset));
            SetBounds(sections);
            StartXref = start;
            XrefIsStream = new Parser(_data, (int)start).ReadToken() != "xref";
        }
        catch (PdfException)
        {
            Rebuild();
        }
        if (Trailer.ContainsKey("Encrypt"))
        {
            OpenSecurity(credential);
        }
    }

    /// <summary>Reads a PDF file from a stream; see <see cref="PdfReader(byte[], string)"/> for the password.</summary>
    public PdfReader(Stream input, string password = "")
        : this(ReadAll(input), password)
    {
    }

    /// <summary>Reads the PDF file at <paramref name="path"/>; see <see cref="PdfReader(byte[], string)"/> for the password.</summary>
    public static PdfReader Open(string path, string password = "") => new(File.ReadAllBytes(path), password);

    private void OpenSecurity(object credential)
    {
        PdfObject? encryptRef = Trailer.Get("Encrypt");
        if (encryptRef is PdfReference reference)
        {
            _encryptNumber = reference.Number;
        }
        if (Direct(encryptRef, 5, new Dictionary<(int, int), PdfObject>()) is not PdfDictionary encrypt)
        {
            throw new PdfSyntaxException("the encryption dictionary is missing");
        }
        byte[] fileId = Array.Empty<byte>();
        if (Resolve(Trailer.Get("ID")) is PdfArray ids && ids.Count > 0 && ids[0] is PdfString first)
        {
            fileId = first.Value.ToArray();
        }
        _security = credential as SecurityHandler // that of a later version
            ?? SecurityHandler.Open(encrypt, fileId, credential);
        // Objects read so far (to find the catalog or the encryption dictionary) were not decrypted.
        ForgetObjects();
        if (IsRepaired) // nor were the object streams, so what is in them was not found
        {
            Rebuild();
        }
        _pages = null;
        _pageList = null;
        _pageReferences = null;
    }

    /// <summary>
    /// <paramref name="obj"/> with what it refers to in place of the references, down to
    /// <paramref name="depth"/> levels. <paramref name="done"/> keeps each object that was looked up,
    /// as many can refer to one.
    /// </summary>
    private PdfObject Direct(PdfObject? obj, int depth, Dictionary<(int, int), PdfObject> done)
    {
        var reference = obj as PdfReference;
        if (reference is not null && done.TryGetValue((reference.Number, depth), out PdfObject? known))
        {
            return known;
        }
        PdfObject value = Resolve(obj);
        if (depth > 0 && value is PdfDictionary dictionary)
        {
            var copy = new PdfDictionary();
            foreach (var (name, item) in dictionary)
            {
                copy.Set(name, Direct(item, depth - 1, done));
            }
            value = copy;
        }
        else if (depth > 0 && value is PdfArray array)
        {
            var copy = new PdfArray();
            foreach (PdfObject item in array)
            {
                copy.Add(Direct(item, depth - 1, done));
            }
            value = copy;
        }
        if (reference is not null)
        {
            done[(reference.Number, depth)] = value;
        }
        return value;
    }

    private void ForgetObjects()
    {
        _cache.Clear();
        _failed.Clear();
        _failedStreams.Clear();
        _streamsRead.Clear();
        ClearObjectStreams();
    }

    private void ClearObjectStreams()
    {
        _objectStreams.Clear();
        _objectStreamBytes = 0;
    }

    private long MaxObjects => Math.Max(_data.Length, MinObjectLimit);

    private static byte[] ReadAll(Stream input)
    {
        using var buffer = new MemoryStream();
        input.CopyTo(buffer);
        return buffer.ToArray();
    }

    // -- public API --------------------------------------------------------

    /// <summary>The version in the file header.</summary>
    public string HeaderVersion { get; }

    /// <summary>The trailer dictionary (for a cross-reference stream, the stream's dictionary).</summary>
    public PdfDictionary Trailer { get; private set; } = new();

    // The newest cross-reference section, for incremental updates (7.5.6): its offset (null after
    // a rebuild) and whether it is a stream.
    internal long? StartXref { get; private set; }

    internal bool XrefIsStream { get; private set; }

    /// <summary>The file's bytes, as read.</summary>
    internal byte[] RawData => _data;

    /// <summary>True when the cross-reference information had to be rebuilt.</summary>
    public bool IsRepaired { get; private set; }

    /// <summary>Whether the document is encrypted.</summary>
    public bool IsEncrypted => Trailer.ContainsKey("Encrypt");

    /// <summary>
    /// What the document allows: everything if it is not encrypted or was opened with the owner
    /// password.
    /// </summary>
    public Permission Permissions => _security?.Permissions ?? Permission.All;

    /// <summary>The keys of the document, if it is encrypted; null if not.</summary>
    internal SecurityHandler? Security => _security;

    /// <summary>The object number of the encryption dictionary, or 0.</summary>
    internal int EncryptNumber => _encryptNumber;

    /// <summary>The PDF version: the header's, unless the catalog declares a later one.</summary>
    public string Version =>
        Catalog.Get("Version") is PdfName declared && CompareVersions(declared.Value, HeaderVersion) > 0
            ? declared.Value
            : HeaderVersion;

    /// <summary>The document catalog.</summary>
    public PdfDictionary Catalog
    {
        get
        {
            PdfObject root = Resolve(Trailer.Get("Root"));
            if (!(root is PdfDictionary dictionary && dictionary.ContainsKey("Pages")))
            {
                if (!IsRepaired)
                {
                    Rebuild();
                }
                root = Resolve(Trailer.Get("Root")); // another, if the file was repaired just now
            }
            return root as PdfDictionary ?? throw new PdfSyntaxException("the document catalog is missing");
        }
    }

    /// <summary>The document information dictionary, or null.</summary>
    public PdfDictionary? Info => Resolve(Trailer.Get("Info")) as PdfDictionary;

    /// <summary>Numbers of all objects in use, in ascending order.</summary>
    public IReadOnlyList<int> ObjectNumbers =>
        _entries.Where(e => e.Value.Kind != 'f').Select(e => e.Key).OrderBy(n => n).ToList();

    /// <summary>Returns an indirect object by reference; the null object if it does not exist.</summary>
    public PdfObject Get(PdfReference reference) => Get(reference.Number);

    /// <summary>Returns an indirect object by number; the null object if it does not exist.</summary>
    public PdfObject Get(int number)
    {
        if (number < 1)
        {
            return PdfNull.Instance;
        }
        if (_cache.TryGetValue(number, out PdfObject? cached))
        {
            return cached;
        }
        if (_failed.TryGetValue(number, out Failure failure))
        {
            throw failure.Exception();
        }
        if (!_resolving.Add(number))
        {
            _notFinal++;
            throw new PdfSyntaxException($"object {number} refers to itself while being read");
        }
        if (_resolving.Count > MaxNestedLoads)
        {
            // Each indirect /Length or object stream read while another object loads
            // adds a level; a hostile chain would overflow the stack.
            _resolving.Remove(number);
            _notFinal++;
            throw new PdfSyntaxException("objects refer to each other too deeply while being read");
        }
        long before = _notFinal;
        PdfObject obj;
        try
        {
            obj = Load(number);
        }
        catch (PdfException e)
        {
            if (_notFinal == before)
            {
                _failed[number] = new Failure(e);
            }
            throw;
        }
        finally
        {
            _resolving.Remove(number);
        }
        _cache[number] = obj;
        return obj;
    }

    /// <summary>Follows <paramref name="obj"/> if it is a reference; returns it unchanged otherwise.</summary>
    public PdfObject Resolve(PdfObject? obj)
    {
        if (obj is null)
        {
            return PdfNull.Instance;
        }
        int seen = 0;
        while (obj is PdfReference reference)
        {
            obj = Get(reference);
            if (++seen > 32)
            {
                throw new PdfSyntaxException("reference chain too long");
            }
        }
        return obj;
    }

    /// <summary>Returns a stream's data with its filters undone.</summary>
    public byte[] DecodeStream(PdfStream stream)
    {
        return Decode(stream);
    }

    /// <summary>
    /// Each page's label (12.4.2), as a viewer shows it: "iv", "A-3"... Pages the document does not
    /// label are numbered 1, 2, 3.
    /// </summary>
    public List<string> GetPageLabels() => Navigation.ReadPageLabels(this);

    /// <summary>The files embedded in the document (7.11.4), in name order.</summary>
    /// <remarks>Attachments whose file specifications share one stream share one array of data.</remarks>
    public List<Attachment> GetAttachments() => Navigation.ReadAttachments(this);

    /// <summary>
    /// What the document security store (DSS) holds for long-term validation: see
    /// <see cref="ValidationData"/>.
    /// </summary>
    public ValidationData GetValidationData() => Validation.Read(this);

    /// <summary>
    /// The document's layers (optional content groups, 8.11), in the order the catalog lists them,
    /// as the default configuration sets them up.
    /// </summary>
    public List<LayerInfo> GetLayers() => OptionalContent.Read(this);

    /// <summary>
    /// The top elements of a tagged document's structure tree (14.7), each with its kids. Usually
    /// one, a <c>Document</c>. Empty if the document is not tagged.
    /// </summary>
    public List<StructureElement> GetStructure() => StructureReader.Read(this);

    /// <summary>
    /// The text of an element of <see cref="GetStructure"/>, in the tree's reading order: a line for
    /// each paragraph, heading or other block, however many lines it takes on the page, and one for
    /// each table row, its cells separated by tabs. Actual text stands in for what it replaces;
    /// alternate text (<see cref="StructureElement.Alt"/>) is left to the caller.
    /// </summary>
    public string StructureText(StructureElement element) =>
        (_structureTexts ??= new StructureReader.PageTexts(this)).Text(element);

    private StructureReader.PageTexts? _structureTexts;

    /// <summary>
    /// The text on a page (zero-based index), in reading order, a line of text per line. See
    /// <see cref="TextExtractor"/> for how the text is found and ordered.
    /// </summary>
    public string ExtractText(int page) => TextExtractor.ExtractText(this, PageAt(page));

    /// <summary>
    /// The images of a page (zero-based index), from its resources and those of the forms it uses:
    /// see <see cref="PageImage"/>. With <paramref name="decode"/>, JPEG and JPEG 2000 images are decoded and come back as PNG.
    /// </summary>
    public IReadOnlyList<PageImage> GetImages(int page, bool decode = false) =>
        PageImage.Read(this, TextExtractor.Inherited(this, PageAt(page), "Resources"), decode);

    /// <summary>
    /// The fields of the document's interactive form, in the order of its field tree; empty if it
    /// has no form.
    /// </summary>
    public List<FormField> GetFields() => Forms.Read(this);

    /// <summary>
    /// The values of the document's form, to write as an FDF or XFDF file. Left out are push buttons,
    /// signatures and the fields that say they are not to be exported.
    /// </summary>
    public FormData GetFormData()
    {
        var data = new FormData();
        foreach (FormField f in GetFields())
        {
            if (f.Kind is "checkbox" or "radio" or "text" or "combo" or "list" && (f.Flags & Forms.NoExport) == 0
                && !data.Values.ContainsKey(f.Name))
            {
                data.Add(f.Name, f.Values, f.Kind is "checkbox" or "radio");
            }
        }
        return data;
    }

    /// <summary>
    /// The document's signatures, each checked: see <see cref="SignatureInfo"/>. Empty signature
    /// fields are left out.
    /// </summary>
    public List<SignatureInfo> GetSignatures() => Signatures.Read(this);

    /// <summary>
    /// What changed in the document after <paramref name="signature"/>, one of <see cref="GetSignatures"/>,
    /// and whether the signatures allow it. Empty if nothing did that a reader of the document can notice.
    /// </summary>
    /// <exception cref="ArgumentException">The signature is not intact: then it is not known what was signed.</exception>
    /// <exception cref="PdfException">
    /// The versions cannot be compared, for which the document should not be trusted.
    /// </exception>
    public List<DocumentChange> ChangesSince(SignatureInfo signature)
    {
        ArgumentNullException.ThrowIfNull(signature);
        return Versions.ChangesSince(this, signature);
    }

    /// <summary>
    /// Whether the certificate of <paramref name="signature"/>, one of <see cref="GetSignatures"/>, leads to one that
    /// the application trusts, and whether one on the way was revoked: see <see cref="TrustInfo"/>.
    /// </summary>
    /// <remarks>
    /// Used are the certificates, OCSP responses and revocation lists in the signature and in the document's security
    /// store, and those of <paramref name="options"/>. The time is the present, or that of the options; a time stamp
    /// whose authority leads to a trusted certificate too shows that the signature is older.
    /// </remarks>
    public TrustInfo CheckTrust(SignatureInfo signature, TrustOptions options)
    {
        ArgumentNullException.ThrowIfNull(signature);
        ArgumentNullException.ThrowIfNull(options);
        return Trust.Check(this, signature, options);
    }

    /// <summary>The version of the document that the first bytes of the file are, opened as this one is.</summary>
    internal PdfReader VersionOf(long length) => new(_data[..(int)length], (object?)_security ?? "", 0);

    /// <summary>Whether an object is at the same place of the file as one in <paramref name="other"/>.</summary>
    internal bool SameEntry(PdfReader other, int mine, int theirs) =>
        (_entries.TryGetValue(mine, out Entry a) ? a : (Entry?)null)
            == (other._entries.TryGetValue(theirs, out Entry b) ? b : (Entry?)null);

    /// <summary>
    /// What the document does when it is opened, clicked and used: its actions, those of the document first, then
    /// those of its scripts, pages, fields and bookmarks. Use it to see what an untrusted file would do before it is
    /// opened in a viewer; this library runs none of them.
    /// </summary>
    /// <remarks>
    /// Destinations that links and bookmarks have without an action are not listed, nor are the scripts inside an XFA
    /// form, which are not PDF actions. A document with more than 500,000 actions is refused, so that none can hide
    /// behind others.
    /// </remarks>
    public List<PdfActionInfo> GetActions() => new ActionReader(this).Read();

    /// <summary>The annotations on a page (zero-based index), in the order the page lists them.</summary>
    public List<Annotation> GetAnnotations(int page) => Annotation.Read(this, page);

    internal LayerTree LayerTree => _layers ??= new LayerTree(this);

    internal TagTree TagTree => _tags ??= new TagTree(this);

    internal FormTree FormTree => _form ??= new FormTree(this);

    /// <summary><paramref name="dest"/>, or if it is a name, the array that the name stands for: a page and how to show it.</summary>
    internal PdfObject ExplicitDestination(PdfObject dest) => Resolve(dest) is var name && name is PdfName or PdfString
        ? (_destinations ??= new OutlineReader(this)).Explicit(dest, name) : dest;

    /// <summary>The document's bookmarks (12.3.3), top-level items first, each with its children.</summary>
    public List<OutlineItem> GetOutline() => new OutlineReader(this).Read();

    /// <summary>The text on a page as chunks with their positions, in the order the page draws them.</summary>
    public List<TextChunk> ExtractChunks(int page) => TextExtractor.ExtractChunks(this, PageAt(page));

    internal PdfDictionary PageAt(int index)
    {
        IReadOnlyList<PageEntry> pages = WalkPages();
        if (index < 0 || index >= pages.Count)
        {
            throw new ArgumentOutOfRangeException(nameof(index), $"page index {index} is out of range for a document of {pages.Count} pages");
        }
        return pages[index].Page;
    }

    /// <summary>The page dictionaries, in document order.</summary>
    /// <remarks>Found once and then remembered: asking again costs nothing.</remarks>
    public IReadOnlyList<PdfDictionary> Pages => _pageList ??= WalkPages().Select(p => p.Page).ToList().AsReadOnly();

    /// <summary>
    /// References to the page objects, in document order (null for a page that is no object
    /// of its own, which the spec does not allow: one stored directly in its parent's Kids array, one
    /// that the page tree lists again, or one whose object turned out to be another one when the file
    /// had to be repaired).
    /// </summary>
    public IReadOnlyList<PdfReference?> PageReferences =>
        _pageReferences ??= WalkPages().Select(p => p.Reference).ToList().AsReadOnly();

    /// <summary>A page and the reference it was reached by (null if stored directly).</summary>
    internal readonly record struct PageEntry(PdfReference? Reference, PdfDictionary Page);

    /// <summary>
    /// The pages, found once and then remembered: the file does not change. The list cannot be
    /// changed, so that asking for one page costs no copy of them all.
    /// </summary>
    internal IReadOnlyList<PageEntry> WalkPages() => _pages ??= FindPages().AsReadOnly();

    private List<PageEntry> FindPages()
    {
        bool before = IsRepaired;
        List<PageEntry> pages = ReadPageTree();
        if (pages.Count > 0)
        {
            return pages;
        }
        PdfObject? count = Resolve(Catalog.Get("Pages")) is PdfDictionary tree ? Resolve(tree.Get("Count")) : null;
        if (count is PdfInteger { Value: <= 0 })
        {
            return pages; // none, as the file says
        }
        if (!before)
        {
            if (!IsRepaired)
            {
                Rebuild();
            }
            pages = ReadPageTree();
        }
        return pages.Count > 0 ? pages : PagesWithoutTree();
    }

    /// <summary>
    /// The pages of a file whose page tree is lost, by their object numbers. They get a tree again, for
    /// what goes by that, such as saving the file.
    /// </summary>
    private List<PageEntry> PagesWithoutTree()
    {
        var pages = new List<PageEntry>();
        var kids = new PdfArray();
        var type = new PdfName("Page");
        foreach (int number in ObjectNumbers)
        {
            PdfObject obj;
            try
            {
                obj = Get(number);
            }
            catch (PdfException)
            {
                continue;
            }
            if (obj is PdfDictionary page && type.Equals(page.Get("Type")))
            {
                if (Trailer.Get("Root") is PdfReference root && root.Number == number) // the file says it is the catalog
                {
                    pages.Add(new PageEntry(null, Forms.Copy(page)));
                    page.Set("Type", new PdfName("Catalog"));
                    HasLostPages = true;
                    continue;
                }
                pages.Add(new PageEntry(new PdfReference(number), page));
                kids.Add(new PdfReference(number));
            }
        }
        long next = _entries.Keys.Select(number => (long)number).DefaultIfEmpty(0).Max() + 1;
        if (pages.Count > 0 && next <= int.MaxValue)
        {
            _entries[(int)next] = Entry.InUse(0);
            _cache[(int)next] = new PdfDictionary().Set("Type", new PdfName("Pages")).Set("Kids", kids)
                .Set("Count", pages.Count);
            Catalog.Set("Pages", new PdfReference((int)next));
        }
        return pages;
    }

    private List<PageEntry> ReadPageTree()
    {
        var pages = new List<PageEntry>();
        var visited = new HashSet<int>();
        if (Trailer.Get("Root") is PdfReference root)
        {
            visited.Add(root.Number); // the catalog is no page
        }
        var lists = new HashSet<PdfArray>(ReferenceEqualityComparer.Instance); // the Kids arrays read: nodes can share one
        var found = new Dictionary<int, PdfDictionary>(); // the pages, by object number
        var repeated = new Copies("the pages that the page tree lists again have");
        var stack = new Stack<PdfObject>();
        stack.Push(Catalog.Get("Pages") ?? PdfNull.Instance);
        var pagesType = new PdfName("Pages");
        while (stack.Count > 0)
        {
            PdfObject item = stack.Pop();
            if (item is PdfReference reference && !visited.Add(reference.Number))
            {
                if (found.TryGetValue(reference.Number, out PdfDictionary? page)) // listed again: one more page, that looks the same
                {
                    repeated.Count(page, 1);
                    pages.Add(new PageEntry(null, page));
                }
                continue; // otherwise a cycle in the page tree
            }
            if (Resolve(item) is not PdfDictionary node)
            {
                continue;
            }
            PdfObject? type = node.Get("Type");
            PdfObject kids = Resolve(node.Get("Kids"));
            if (pagesType.Equals(type) || (type is null && kids is PdfArray))
            {
                if (kids is PdfArray array && lists.Add(array))
                {
                    for (int i = array.Count - 1; i >= 0; i--)
                    {
                        stack.Push(array[i]);
                    }
                }
            }
            else
            {
                pages.Add(new PageEntry(item as PdfReference, node));
                if (item is PdfReference own)
                {
                    found[own.Number] = node;
                }
            }
        }
        return pages;
    }

    // -- loading objects ---------------------------------------------------

    private PdfObject Load(int number)
    {
        if (!_entries.TryGetValue(number, out Entry entry) || entry.Kind == 'f')
        {
            return PdfNull.Instance;
        }
        if (entry.Kind == 'c')
        {
            return LoadCompressed(number, entry.Stream, entry.Index);
        }
        try
        {
            return ParseAt(entry.Offset, number);
        }
        catch (PdfException e) when (!IsRepaired && e is not PdfPasswordException)
        {
            // The offset was wrong: rebuild the table and try once more.
        }
        _notFinal++;
        Rebuild();
        return Load(number);
    }

    private PdfObject ParseAt(long offset, int number)
    {
        if (offset < 0 || offset >= _data.Length)
        {
            throw new PdfSyntaxException($"object {number} offset is outside the file", offset);
        }
        var parser = new Parser(_data, (int)offset, ResolveLength, (int)NextBound(_bounds, offset));
        IndirectObject found;
        try
        {
            found = parser.ParseIndirect(number);
        }
        catch (PdfSyntaxException) when (parser.InObject && IsRepaired) // until then, its end may be a wrong one
        {
            parser.Reset((int)offset);
            found = parser.ParseIndirect(number);
        }
        if (_security is not null && number != _encryptNumber)
        {
            return _security.DecryptObject(found.Object, number, found.Generation);
        }
        return found.Object;
    }

    private PdfObject ResolveLength(PdfReference reference)
    {
        try
        {
            return Get(reference);
        }
        catch (PdfException)
        {
            return PdfNull.Instance;
        }
    }

    private PdfObject LoadCompressed(int number, int streamNumber, int index)
    {
        bool again = _streamsRead.Contains(streamNumber) && !_objectStreams.ContainsKey(streamNumber);
        ObjectStream stream = GetObjectStream(streamNumber);
        if (again) // there was no room to keep it: all of it is read now, so that this is the last time
        {
            foreach (var (found, _) in stream.Offsets)
            {
                int other = (int)Math.Clamp(found, 0, int.MaxValue);
                if (_entries.TryGetValue(other, out Entry entry) && entry.Kind == 'c' && entry.Stream == streamNumber
                    && other != number && !_cache.ContainsKey(other) && !_failed.ContainsKey(other))
                {
                    try
                    {
                        _cache[other] = ParseCompressed(other, stream, entry.Index);
                    }
                    catch (PdfException e)
                    {
                        _failed[other] = new Failure(e);
                    }
                }
            }
        }
        return ParseCompressed(number, stream, index);
    }

    private PdfObject ParseCompressed(int number, ObjectStream stream, int index)
    {
        long? position = null;
        if (index < stream.Offsets.Count && stream.Offsets[index].Number == number)
        {
            position = stream.Offsets[index].Position;
        }
        else // the index was wrong; look the object up by number
        {
            if (stream.Positions.Count == 0)
            {
                foreach (var (found, pos) in stream.Offsets)
                {
                    stream.Positions.TryAdd(found, pos);
                }
            }
            position = stream.Positions.TryGetValue(number, out long at) ? at : null;
        }
        if (position is null)
        {
            return PdfNull.Instance;
        }
        if (position < 0 || position >= stream.Data.Length)
        {
            throw new PdfSyntaxException($"object {number} lies outside its object stream");
        }
        long left = _objectsLeft;
        long end = NextBound(stream.Bounds, position.Value);
        long limit = Math.Min(end, position.Value + BytesPerObject * left);
        var parser = new Parser(stream.Data, (int)position.Value, null, (int)limit) { Left = left };
        while (true)
        {
            try
            {
                return parser.Lenient ? parser.ParseDamaged() ?? PdfNull.Instance : parser.ParseObject();
            }
            catch (PdfSyntaxException) when (parser.Left < 0 || (parser.Position >= limit && limit < end))
            {
                throw new PdfSyntaxException(TooMuch);
            }
            catch (PdfSyntaxException) when (!parser.Lenient)
            {
                // damaged: once more, below
            }
            finally
            {
                parser.Left -= (parser.Position - position.Value) / BytesPerObject;
                _objectsLeft = Math.Max(0, parser.Left - 1);
            }
            parser.Reset((int)position.Value);
        }
    }

    private ObjectStream GetObjectStream(int number)
    {
        if (_objectStreams.TryGetValue(number, out ObjectStream? cached))
        {
            return cached;
        }
        if (_failedStreams.TryGetValue(number, out Failure failure))
        {
            throw failure.Exception();
        }
        long before = _notFinal;
        try
        {
            return OpenObjectStream(number);
        }
        catch (PdfException e)
        {
            if (_notFinal == before)
            {
                _failedStreams[number] = new Failure(e);
            }
            throw;
        }
    }

    private ObjectStream OpenObjectStream(int number)
    {
        if (Get(number) is not PdfStream stream)
        {
            throw new PdfSyntaxException($"object {number} is not an object stream");
        }
        if (Resolve(stream.Dictionary.Get("N")) is not PdfInteger count
            || Resolve(stream.Dictionary.Get("First")) is not PdfInteger first)
        {
            throw new PdfSyntaxException($"object stream {number} lacks N or First");
        }
        if (count.Value > MaxObjects)
        {
            throw new PdfSyntaxException($"object stream {number} holds more objects than the file can");
        }
        if (_decodingLeft < 0)
        {
            throw new PdfSyntaxException(TooMuch);
        }
        byte[] decoded = Decode(stream);
        long size = decoded.Length + BytesPerEntry * Math.Max(0, count.Value);
        _decodingLeft -= size;
        var parser = new Parser(decoded);
        var offsets = new List<(long, long)>();
        for (long i = 0; i < count.Value; i++)
        {
            long objectNumber = parser.ReadInt();
            long offset = parser.ReadInt();
            offsets.Add((objectNumber, first.Value + offset));
        }
        // Each object ends where the next one starts.
        var result = new ObjectStream(decoded, offsets, SortedBounds(offsets.Select(o => o.Item2), decoded.Length));
        // Keep decoded streams for the objects still to be read from them, but not without limit:
        // each can be hundreds of megabytes, and a hostile file can have many.
        if (_objectStreamBytes + size > ObjectStreamCache)
        {
            ClearObjectStreams();
        }
        _objectStreams[number] = result;
        _objectStreamBytes += size;
        _streamsRead.Add(number);
        return result;
    }

    private byte[] Decode(PdfStream stream)
    {
        PdfDictionary d = stream.Dictionary;
        PdfObject? parms = Resolve(d.Get("DecodeParms"));
        if (parms is PdfArray array)
        {
            parms = new PdfArray(array.Take(Filters.MaxFilters).Select(p => (object?)Resolve(p)));
        }
        return Filters.DecodeWith(stream.Data, Resolve(d.Get("Filter")), parms, Filters.MaxDecodedSize, SharedSegments);
    }

    /// <summary>What a JBIG2Globals stream defines; often all images of a document share one.</summary>
    internal Jbig2.Shared? SharedSegments(PdfObject? entry)
    {
        if (Resolve(entry) is not PdfStream stream)
        {
            return null;
        }
        if (_globals.TryGetValue(stream, out (byte[] Data, Jbig2.Shared Shared) kept) && kept.Data == stream.Raw)
        {
            return kept.Shared;
        }
        PdfDictionary d = stream.Dictionary;
        byte[] decoded = Filters.Decode(stream.Data, Resolve(d.Get("Filter")), Resolve(d.Get("DecodeParms")));
        var shared = new Jbig2.Shared(decoded, Filters.MaxDecodedSize);
        long size = shared.Work + decoded.Length;
        if (_globalsSize + size > GlobalsCache)
        {
            _globals.Clear();
            _globalsSize = 0;
        }
        _globals[stream] = (stream.Raw, shared);
        _globalsSize += size;
        return shared;
    }

    // -- cross-reference information ---------------------------------------

    private long FindStartxref()
    {
        int tailStart = Math.Max(0, _data.Length - TailSearch);
        int found = Parser.LastIndexOf(_data, Encoding.ASCII.GetBytes("startxref"), tailStart);
        if (found < 0)
        {
            throw new PdfSyntaxException("no startxref");
        }
        return new Parser(_data, found + "startxref".Length).ReadInt();
    }

    /// <summary>Reads every section, newest first; returns the offsets of the sections read.</summary>
    private List<long> ReadXrefChain(long offset)
    {
        var seen = new HashSet<long>();
        _xrefStreamBytes = 0;
        _xrefRows = 0;
        bool first = true;
        long? next = offset;
        while (next is long current)
        {
            if (!seen.Add(current) || current < 0 || current >= _data.Length)
            {
                throw new PdfSyntaxException("bad cross-reference offset", current);
            }
            PdfDictionary sectionTrailer = ReadXrefSection((int)current, seen);
            if (first)
            {
                Trailer = sectionTrailer;
                first = false;
            }
            next = sectionTrailer.Get("Prev") is PdfInteger prev ? prev.Value : null;
        }
        return seen.ToList();
    }

    /// <summary>Reads one table or stream; entries already known (from newer sections) win.</summary>
    private PdfDictionary ReadXrefSection(int offset, HashSet<long> seen)
    {
        var parser = new Parser(_data, offset);
        if (parser.ReadToken() == "xref")
        {
            PdfDictionary sectionTrailer = ReadXrefTable(parser);
            // 7.5.8.4: hybrid-reference file
            if (sectionTrailer.Get("XRefStm") is PdfInteger hybrid && !seen.Contains(hybrid.Value))
            {
                if (hybrid.Value < 0 || hybrid.Value >= _data.Length)
                {
                    throw new PdfSyntaxException("bad XRefStm offset", hybrid.Value);
                }
                seen.Add(hybrid.Value);
                ReadXrefStream(new Parser(_data, (int)hybrid.Value));
            }
            return sectionTrailer;
        }
        return ReadXrefStream(new Parser(_data, offset));
    }

    private PdfDictionary ReadXrefTable(Parser parser)
    {
        while (true)
        {
            int saved = parser.Position;
            if (parser.ReadToken() == "trailer")
            {
                break;
            }
            parser.Position = saved;
            long start = parser.ReadInt();
            long count = parser.ReadInt();
            for (long i = 0; i < count; i++)
            {
                long offset = parser.ReadInt();
                parser.ReadInt(); // generation
                string kind = parser.ReadToken();
                if (kind is not ("n" or "f"))
                {
                    throw parser.Error("bad cross-reference entry");
                }
                long number = start + i;
                if (number is < 1 or > int.MaxValue)
                {
                    continue;
                }
                _entries.TryAdd((int)number, kind == "n" ? Entry.InUse(offset) : Entry.Free);
            }
        }
        return parser.ParseObject() as PdfDictionary ?? throw parser.Error("trailer is not a dictionary");
    }

    private PdfDictionary ReadXrefStream(Parser parser)
    {
        if (parser.ParseIndirect().Object is not PdfStream stream || !XRef.Equals(stream.Dictionary.Get("Type")))
        {
            throw parser.Error("expected a cross-reference stream");
        }
        PdfDictionary d = stream.Dictionary;
        if (d.Get("W") is not PdfArray widths || widths.Count < 3 || d.Get("Size") is not PdfInteger size)
        {
            throw new PdfSyntaxException("cross-reference stream lacks W or Size");
        }
        var w = new int[3];
        int row = 0;
        for (int i = 0; i < 3; i++)
        {
            long width = widths[i] is PdfInteger v ? v.Value : -1;
            if (width is < 0 or > 8)
            {
                throw new PdfSyntaxException("cross-reference stream has bad W");
            }
            w[i] = (int)width;
            row += w[i];
        }
        if (row == 0)
        {
            throw new PdfSyntaxException("cross-reference stream has bad W");
        }
        var ranges = new List<long> { 0, size.Value };
        if (d.Get("Index") is PdfArray index)
        {
            ranges = index.Select(v => v is PdfInteger x ? x.Value : 0L).ToList();
        }

        // Sections never overlap in a sound file, so together they hold no more than the file
        // does; overlapping ones would make each read the same data.
        _xrefStreamBytes += stream.Data.Length;
        if (_xrefStreamBytes > _data.Length)
        {
            throw new PdfSyntaxException("cross-reference streams overlap");
        }
        // No more rows than the file can have objects, so nothing more needs decoding.
        long room = Math.Max(0, MaxObjects - _xrefRows) * row;
        byte[] decoded = Filters.Decode(stream.Data, d.Get("Filter"), d.Get("DecodeParms"),
            (int)Math.Min(Filters.MaxDecodedSize, room));
        int pos = 0;
        for (int r = 0; r + 1 < ranges.Count; r += 2)
        {
            long start = ranges[r];
            long count = ranges[r + 1];
            for (long number = start; number < start + count; number++)
            {
                if (pos + row > decoded.Length)
                {
                    return d;
                }
                _xrefRows++;
                var fields = new ulong[3];
                for (int f = 0; f < 3; f++)
                {
                    ulong value = 0;
                    for (int k = 0; k < w[f]; k++)
                    {
                        value = (value << 8) | decoded[pos++];
                    }
                    fields[f] = value;
                }
                ulong kind = w[0] == 0 ? 1 : fields[0]; // type defaults to 1 when W[0] is 0
                if (number is < 1 or > int.MaxValue || kind > 2)
                {
                    continue; // unknown types are ignored (7.5.8.3)
                }
                if (kind == 0)
                {
                    _entries.TryAdd((int)number, Entry.Free);
                }
                else if (kind == 1)
                {
                    long offset = fields[1] > long.MaxValue ? -1 : (long)fields[1];
                    _entries.TryAdd((int)number, Entry.InUse(offset));
                }
                else if (fields[1] <= int.MaxValue)
                {
                    int idx = fields[2] > int.MaxValue ? int.MaxValue : (int)fields[2];
                    _entries.TryAdd((int)number, Entry.Compressed((int)fields[1], idx));
                }
            }
        }
        return d;
    }

    /// <summary>Rebuilds the cross-reference information by scanning the whole file.</summary>
    /// <summary>Whether the file has to be written with new objects for some pages.</summary>
    internal bool HasLostPages { get; private set; }

    /// <summary>Takes its reference from each page already found whose object is another one since the file was repaired.</summary>
    private void CheckPages()
    {
        if (_pages is null)
        {
            return;
        }
        var pages = new List<PageEntry>();
        foreach (PageEntry entry in _pages)
        {
            PdfObject obj = PdfNull.Instance;
            try
            {
                obj = entry.Reference is not null ? Get(entry.Reference.Number) : entry.Page;
            }
            catch (PdfException)
            {
                // it cannot be read now
            }
            bool same = obj is PdfDictionary d && Equals(d.Get("Type"), entry.Page.Get("Type"));
            pages.Add(same ? entry : new PageEntry(null, entry.Page));
            HasLostPages |= !same;
        }
        _pages = pages.AsReadOnly();
        _pageReferences = null;
    }

    private void Rebuild()
    {
        IsRepaired = true;
        StartXref = null; // the file's own sections are wrong: nothing to update
        _entries.Clear();
        ForgetObjects();
        // Pages already found stay as they are (see CheckPages): page numbers given out must not change.
        string text = Encoding.Latin1.GetString(_data);
        // Keep first-seen order, so later scans see objects in file order.
        var order = new List<int>();
        var starts = new List<long>();
        foreach (Match m in ObjectHeader.Matches(text))
        {
            starts.Add(m.Index);
            long number = long.Parse(m.Groups[1].Value, System.Globalization.CultureInfo.InvariantCulture);
            if (number is >= 1 and <= int.MaxValue)
            {
                if (!_entries.ContainsKey((int)number))
                {
                    order.Add((int)number);
                }
                // Later definitions win: they come from incremental updates.
                _entries[(int)number] = Entry.InUse(m.Index);
            }
        }

        var trailers = TrailerKeyword.Matches(text).Select(m => (long)m.Index).ToList();
        starts.AddRange(trailers);
        SetBounds(starts);

        PdfDictionary? newTrailer = null;
        foreach (long trailerStart in trailers)
        {
            int at = (int)trailerStart + "trailer".Length;
            var parser = new Parser(_data, at, null, (int)NextBound(_bounds, trailerStart));
            PdfObject found;
            try
            {
                found = parser.ParseObject();
            }
            catch (PdfException)
            {
                parser.Reset(at);
                try
                {
                    found = parser.ParseObject();
                }
                catch (PdfException)
                {
                    continue;
                }
            }
            if (found is PdfDictionary candidate && candidate.ContainsKey("Root"))
            {
                newTrailer = candidate;
            }
        }

        var streams = new List<int>();
        foreach (int number in order)
        {
            PdfObject obj;
            try
            {
                obj = Get(number);
            }
            catch (PdfException)
            {
                continue;
            }
            if (obj is PdfStream stream)
            {
                PdfObject? kind = stream.Dictionary.Get("Type");
                if (XRef.Equals(kind) && stream.Dictionary.ContainsKey("Root"))
                {
                    if (newTrailer is null || !newTrailer.ContainsKey("Root"))
                    {
                        newTrailer = stream.Dictionary;
                    }
                }
                else if (ObjStm.Equals(kind))
                {
                    streams.Add(number);
                }
            }
        }

        foreach (int streamNumber in streams)
        {
            ObjectStream objectStream;
            try
            {
                objectStream = GetObjectStream(streamNumber);
            }
            catch (PdfException)
            {
                continue;
            }
            for (int index = 0; index < objectStream.Offsets.Count && _entries.Count < MaxObjects; index++)
            {
                long number = objectStream.Offsets[index].Number;
                if (number is >= 1 and <= int.MaxValue)
                {
                    _entries.TryAdd((int)number, Entry.Compressed(streamNumber, index));
                }
            }
        }

        CheckPages();
        Trailer = new PdfDictionary();
        foreach (var (key, value) in newTrailer ?? new PdfDictionary())
        {
            Trailer.Set(key, value);
        }
        PdfObject? root = Trailer.Get("Root");
        if (root is not PdfReference reference || !IsCatalog(reference))
        {
            if (FindCatalog() is { } catalog)
            {
                Trailer.Set("Root", catalog);
            }
            else if (root is not PdfReference)
            {
                throw new PdfSyntaxException("cannot find the document catalog");
            }
        }
    }

    private bool IsCatalog(PdfReference reference)
    {
        try
        {
            return Get(reference) is PdfDictionary root && root.ContainsKey("Pages");
        }
        catch (PdfException)
        {
            return false;
        }
    }

    private PdfReference? FindCatalog()
    {
        var catalog = new PdfName("Catalog");
        PdfReference? found = null;
        foreach (int number in _entries.Keys.OrderBy(n => n).ToList())
        {
            PdfObject obj;
            try
            {
                obj = Get(number);
            }
            catch (PdfException)
            {
                continue;
            }
            if (obj is PdfDictionary dict && catalog.Equals(dict.Get("Type")))
            {
                if (dict.ContainsKey("Pages"))
                {
                    return new PdfReference(number);
                }
                found ??= new PdfReference(number);
            }
        }
        return found;
    }

    private static int CompareVersions(string a, string b)
    {
        int[] x = VersionKey(a);
        int[] y = VersionKey(b);
        for (int i = 0; i < Math.Max(x.Length, y.Length); i++)
        {
            int p = i < x.Length ? x[i] : -1;
            int q = i < y.Length ? y[i] : -1;
            if (p != q)
            {
                return p.CompareTo(q);
            }
        }
        return 0;
    }

    private static int[] VersionKey(string version)
    {
        string[] parts = version.Split('.');
        var key = new int[parts.Length];
        for (int i = 0; i < parts.Length; i++)
        {
            if (!int.TryParse(parts[i], System.Globalization.NumberStyles.None,
                    System.Globalization.CultureInfo.InvariantCulture, out key[i]))
            {
                return new[] { 0 };
            }
        }
        return key;
    }

    private void SetBounds(IEnumerable<long> offsets) => _bounds = SortedBounds(offsets, _data.Length);

    /// <summary>The offsets from 0 up to <paramref name="length"/>, sorted, then <paramref name="length"/> itself.</summary>
    private static long[] SortedBounds(IEnumerable<long> offsets, long length) =>
        offsets.Where(o => o >= 0 && o < length).Distinct().Order().Append(length).ToArray();

    /// <summary>The first bound after <paramref name="offset"/> (bounds always end with the data's length).</summary>
    private static long NextBound(long[] bounds, long offset)
    {
        int i = Array.BinarySearch(bounds, offset);
        i = i >= 0 ? i + 1 : ~i;
        return i < bounds.Length ? bounds[i] : bounds[^1];
    }
}
