namespace PdfLib;

/// <summary>
/// Builds a document from pages of other documents: merging and splitting.
/// </summary>
/// <remarks>
/// Each page is copied with everything it uses: its content streams, fonts, images, annotations
/// and the attributes it inherits from the source page tree. An object shared by several copied
/// pages of one source (a font, an image) is copied once. Links from a copied page to another
/// copied page are kept; links to pages left out become null. Document-level features (outlines,
/// named destinations, forms, the structure tree) are not copied. Pages of an encrypted source are
/// copied decrypted; call <see cref="Encrypt"/> to encrypt the result.
/// <code>
/// var output = new Assembler();
/// output.AddPages(PdfReader.Open("a.pdf"));          // every page
/// output.AddPages(PdfReader.Open("b.pdf"), 2, 0);    // third page, then first
/// output.Save("combined.pdf");
/// </code>
/// </remarks>
public sealed class Assembler
{
    private readonly string _version;
    private readonly List<(PdfReader Reader, int Index)> _pages = new();
    private (string User, string? Owner, Permission Permissions)? _encryption;

    /// <summary>Makes an empty assembler that writes the given PDF version.</summary>
    public Assembler(string version = "1.7")
    {
        _ = new PdfWriter(version); // validates the version
        _version = version;
    }

    /// <summary>The number of pages added so far.</summary>
    public int PageCount => _pages.Count;

    /// <summary>Compresses streams that have no filter with FlateDecode; see <see cref="PdfWriter.Compress"/>.</summary>
    public bool Compress { get; set; }

    private bool _objectStreams;

    /// <summary>Uses object streams and a cross-reference stream; see <see cref="PdfWriter.ObjectStreams"/>.</summary>
    /// <exception cref="ArgumentException">Set for a version older than 1.5.</exception>
    public bool ObjectStreams
    {
        get => _objectStreams;
        set
        {
            if (value)
            {
                PdfWriter.CheckObjectStreams(_version);
            }
            _objectStreams = value;
        }
    }

    /// <summary>Appends every page of <paramref name="reader"/>, in order.</summary>
    public void AddPages(PdfReader reader)
    {
        int count = CheckedCount(reader);
        for (int i = 0; i < count; i++)
        {
            _pages.Add((reader, i));
        }
    }

    /// <summary>Appends pages of <paramref name="reader"/> by zero-based index. A page may be added more than once.</summary>
    public void AddPages(PdfReader reader, params int[] indexes)
    {
        int count = CheckedCount(reader);
        foreach (int index in indexes)
        {
            if (index < 0 || index >= count)
            {
                throw new ArgumentOutOfRangeException(nameof(indexes),
                    $"page index {index} is out of range for a document of {count} pages");
            }
        }
        foreach (int index in indexes)
        {
            _pages.Add((reader, index));
        }
    }

    private static int CheckedCount(PdfReader reader) => reader.Pages.Count;

    /// <summary>
    /// Encrypts the file when it is written, with AES-256; see <see cref="PdfWriter.Encrypt"/>.
    /// New keys are made each time it is written.
    /// </summary>
    public void Encrypt(string userPassword = "", string? ownerPassword = null, Permission permissions = Permission.All)
    {
        _encryption = (userPassword ?? "", ownerPassword, permissions);
    }

    /// <summary>
    /// Writes the document. Objects are numbered in a fixed order: the page tree root, the pages,
    /// then each page's objects in the order the copy reaches them, then the catalog and info.
    /// </summary>
    public byte[] ToBytes(DocumentInfo? info = null)
    {
        if (_pages.Count == 0)
        {
            throw new InvalidOperationException("a document needs at least one page");
        }
        var writer = new PdfWriter(_version, Compress, ObjectStreams);
        PdfReference rootPages = writer.Reserve();
        var targets = new List<PdfReference>();
        for (int i = 0; i < _pages.Count; i++)
        {
            targets.Add(writer.Reserve());
        }
        var sources = new Dictionary<PdfReader, (PageCopier Copier, List<PdfReader.PageEntry> Tree)>(ReferenceEqualityComparer.Instance);
        for (int i = 0; i < _pages.Count; i++)
        {
            var (reader, index) = _pages[i];
            if (!sources.TryGetValue(reader, out var source))
            {
                source = (new PageCopier(reader, writer), reader.WalkPages());
                sources[reader] = source;
            }
            source.Copier.RegisterPage(source.Tree[index].Reference, targets[i]);
        }
        for (int i = 0; i < _pages.Count; i++)
        {
            var (reader, index) = _pages[i];
            var source = sources[reader];
            source.Copier.CopyPage(source.Tree[index].Page, targets[i], rootPages);
        }
        writer.Set(rootPages, new PdfDictionary()
            .Set("Type", new PdfName("Pages"))
            .Set("Kids", new PdfArray(targets))
            .Set("Count", targets.Count));
        PdfReference catalog = writer.Add(new PdfDictionary()
            .Set("Type", new PdfName("Catalog"))
            .Set("Pages", rootPages));
        PdfDictionary? infoDict = info?.ToDictionary();
        PdfReference? infoRef = infoDict is null ? null : writer.Add(infoDict);
        if (_encryption is var (user, owner, permissions))
        {
            writer.Encrypt(user, owner, permissions);
        }
        return writer.ToBytes(catalog, infoRef);
    }

    /// <summary>Writes the document to a file.</summary>
    public void Save(string path, DocumentInfo? info = null) => File.WriteAllBytes(path, ToBytes(info));

    /// <summary>Returns one document holding every page of <paramref name="readers"/>, in order.</summary>
    public static byte[] Merge(IEnumerable<PdfReader> readers, DocumentInfo? info = null, bool compress = false,
        bool objectStreams = false)
    {
        var output = new Assembler { Compress = compress, ObjectStreams = objectStreams };
        foreach (PdfReader reader in readers)
        {
            output.AddPages(reader);
        }
        return output.ToBytes(info);
    }

    /// <summary>Returns <paramref name="reader"/>'s pages as documents of <paramref name="size"/> pages each (the last may have fewer).</summary>
    public static List<byte[]> Split(PdfReader reader, int size = 1, bool compress = false, bool objectStreams = false)
    {
        if (size < 1)
        {
            throw new ArgumentOutOfRangeException(nameof(size), "size must be at least 1");
        }
        int count = reader.Pages.Count;
        var parts = new List<byte[]>();
        for (int start = 0; start < count; start += size)
        {
            var output = new Assembler { Compress = compress, ObjectStreams = objectStreams };
            output.AddPages(reader, Enumerable.Range(start, Math.Min(size, count - start)).ToArray());
            parts.Add(output.ToBytes());
        }
        return parts;
    }
}
