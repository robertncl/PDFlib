using System.Text;
using System.Globalization;

namespace PdfLib;

/// <summary>
/// Collects indirect objects and writes them out as a complete PDF file
/// (ISO 32000-1:2008, section 7.5): header, body, cross-reference table and trailer.
/// </summary>
/// <example>
/// <code>
/// var writer = new PdfWriter();
/// var pages = writer.Reserve();
/// var page = writer.Add(new PdfDictionary()
///     .Set("Type", new PdfName("Page"))
///     .Set("Parent", pages)
///     .Set("MediaBox", PdfArray.Of(0, 0, 612, 792)));
/// writer.Set(pages, new PdfDictionary()
///     .Set("Type", new PdfName("Pages"))
///     .Set("Kids", PdfArray.Of(page))
///     .Set("Count", 1));
/// var root = writer.Add(new PdfDictionary().Set("Type", new PdfName("Catalog")).Set("Pages", pages));
/// byte[] pdf = writer.ToBytes(root);
/// </code>
/// </example>
public sealed class PdfWriter
{
    /// <summary>The PDF versions this writer can declare in the file header.</summary>
    public static readonly IReadOnlyList<string> SupportedVersions =
        new[] { "1.0", "1.1", "1.2", "1.3", "1.4", "1.5", "1.6", "1.7", "2.0" };

    // A comment line of bytes above 127 after the header tells file transfer
    // tools that the file is binary (7.5.2).
    private static readonly byte[] BinaryMarker = { (byte)'%', 0xE2, 0xE3, 0xCF, 0xD3, (byte)'\n' };

    private readonly List<PdfObject?> _objects = new();
    private SecurityHandler? _security;
    private readonly List<(List<CertificateInfo> Certificates, Permission Permissions, bool Oaep)> _recipients = new();

    /// <summary>Makes a writer for the given PDF version.</summary>
    public PdfWriter(string version = "1.7", bool compress = false, bool objectStreams = false)
    {
        if (!SupportedVersions.Contains(version))
        {
            throw new ArgumentException($"unsupported PDF version {version}", nameof(version));
        }
        Version = version;
        Compress = compress;
        ObjectStreams = objectStreams;
    }

    /// <summary>
    /// Compresses streams that have no filter with FlateDecode when writing (7.4.4), keeping any
    /// that would not get smaller, and XMP metadata (14.3.2). Off by default: the uncompressed
    /// file is the same, byte for byte, in Python, Java and .NET, while each platform's zlib may
    /// compress differently.
    /// </summary>
    public bool Compress { get; set; }

    /// <summary>
    /// Writes a file identifier (the trailer's ID, 14.4) even when not encrypting: the MD5 digest
    /// of the file up to the trailer, so the same content always gets the same identifier. PDF/A
    /// requires one.
    /// </summary>
    public bool Identify { get; set; }

    private static PdfString DigestId(MemoryStream output) =>
        new(System.Security.Cryptography.MD5.HashData(output.ToArray()), hex: true);

    private bool _objectStreams;
    private const int ObjectsPerStream = 100;

    /// <summary>
    /// Puts objects other than streams into object streams (7.5.7), of up to 100 objects each, and
    /// writes a cross-reference stream (7.5.8) in place of the table. Files get much smaller, above
    /// all with <see cref="Compress"/>; readers older than PDF 1.5 cannot open them.
    /// </summary>
    /// <exception cref="ArgumentException">Set for a version older than 1.5.</exception>
    public bool ObjectStreams
    {
        get => _objectStreams;
        set
        {
            if (value)
            {
                CheckObjectStreams(Version);
            }
            _objectStreams = value;
        }
    }

    internal static void CheckObjectStreams(string version)
    {
        if (string.CompareOrdinal(version, "1.5") < 0)
        {
            throw new ArgumentException("object streams need PDF 1.5 or later");
        }
    }

    /// <summary>A FlateDecode copy of a stream that has no filter yet, if that is smaller.</summary>
    private static PdfObject Compressed(PdfObject obj)
    {
        if (obj is not PdfStream stream)
        {
            return obj;
        }
        PdfDictionary d = stream.Dictionary;
        if (d.ContainsKey("Filter") || new PdfName("Metadata").Equals(d.Get("Type")) || stream.Data.Length == 0)
        {
            return stream;
        }
        byte[] data = Filters.FlateEncode(stream.Data);
        if (data.Length >= stream.Data.Length)
        {
            return stream;
        }
        var dictionary = new PdfDictionary();
        foreach (var (key, value) in d)
        {
            dictionary.Set(key, value);
        }
        dictionary.Set("Filter", new PdfName("FlateDecode"));
        return new PdfStream(data, dictionary);
    }

    /// <summary>The PDF version written in the file header.</summary>
    public string Version { get; }

    /// <summary>The number of object numbers allocated so far.</summary>
    public int Count => _objects.Count;

    /// <summary>
    /// Allocates an object number now; supply its object later with <see cref="Set"/>.
    /// Use this for objects that must be referenced before they can be built, such as a
    /// page tree node that its pages point back to.
    /// </summary>
    public PdfReference Reserve()
    {
        _objects.Add(null);
        return new PdfReference(_objects.Count);
    }

    /// <summary>Supplies (or replaces) the object behind a reference from this writer.</summary>
    public void Set(PdfReference reference, object? obj)
    {
        Check(reference);
        _objects[reference.Number - 1] = PdfObject.From(obj);
    }

    /// <summary>Adds an indirect object and returns a reference to it.</summary>
    public PdfReference Add(object? obj)
    {
        PdfReference reference = Reserve();
        Set(reference, obj);
        return reference;
    }

    /// <summary>Returns the object behind a reference, or null if it has not been set.</summary>
    public PdfObject? Get(PdfReference reference)
    {
        Check(reference);
        return _objects[reference.Number - 1];
    }

    private void Check(PdfReference reference)
    {
        if (reference.Generation != 0 || reference.Number > _objects.Count)
        {
            throw new ArgumentException($"{reference} was not allocated by this writer");
        }
    }

    /// <summary>
    /// Encrypts the file with AES-256 (the standard security handler, revision 6). Readers ask for
    /// a password unless <paramref name="userPassword"/> is empty. The owner password gives full
    /// access; with null, a random password is used, so nobody has owner access.
    /// <paramref name="permissions"/> says what users may do. Needs PDF 1.7 or later; 1.7 files get
    /// Adobe's extension level 8 entry in the catalog, which marks AES-256.
    /// </summary>
    public void Encrypt(string userPassword = "", string? ownerPassword = null, Permission permissions = Permission.All)
    {
        string[] parts = Version.Split('.');
        if (int.Parse(parts[0], CultureInfo.InvariantCulture) < 2 && int.Parse(parts[1], CultureInfo.InvariantCulture) < 7)
        {
            throw new InvalidOperationException("AES-256 encryption needs PDF 1.7 or later");
        }
        _security = SecurityHandler.Create(userPassword ?? "", ownerPassword, permissions);
        _recipients.Clear();
    }

    /// <summary>
    /// Encrypts the file for certificates, with AES-256 (the public-key security handler,
    /// adbe.pkcs7.s5): it opens with the private key of any of them, with
    /// <paramref name="permissions"/>. Call it again to add certificates with other permissions.
    /// Certificates are <see cref="CertificateInfo"/> or DER, with RSA keys or with EC keys on P-256,
    /// P-384 or P-521. RSA keys get RSAES-PKCS1-v1_5, which every reader knows, or with
    /// <paramref name="oaep"/> RSAES-OAEP with SHA-256. Needs PDF 1.7
    /// or later. It replaces password encryption (<see cref="Encrypt"/>).
    /// </summary>
    public void EncryptFor(IEnumerable<object> certificates, Permission permissions = Permission.All,
        bool oaep = false)
    {
        string[] parts = Version.Split('.');
        if (int.Parse(parts[0], CultureInfo.InvariantCulture) < 2 && int.Parse(parts[1], CultureInfo.InvariantCulture) < 7)
        {
            throw new InvalidOperationException("AES-256 encryption needs PDF 1.7 or later");
        }
        _recipients.Add((Recipients.RecipientCertificates(certificates), permissions, oaep));
        _security = SecurityHandler.CreateFor(_recipients);
    }

    /// <summary>Returns the complete file.</summary>
    /// <param name="root">The document catalog.</param>
    /// <param name="info">The document information dictionary, if any.</param>
    public byte[] ToBytes(PdfReference root, PdfReference? info = null)
    {
        Check(root);
        if (info is not null)
        {
            Check(info);
        }
        var missing = Enumerable.Range(1, _objects.Count).Where(n => _objects[n - 1] is null).ToList();
        if (missing.Count > 0)
        {
            throw new InvalidOperationException($"objects reserved but never set: [{string.Join(", ", missing)}]");
        }

        using var output = new MemoryStream();
        PdfObject.WriteAscii(output, "%PDF-" + Version + "\n");
        output.Write(BinaryMarker);

        var objects = _objects.Select(o => Compress ? Compressed(o!) : o!).ToList();
        if (_security is not null)
        {
            if (Version == "1.7" && objects[root.Number - 1] is PdfDictionary original)
            {
                var catalog = new PdfDictionary();
                foreach (var (key, value) in original)
                {
                    catalog.Set(key, value);
                }
                var extensions = new PdfDictionary();
                if (catalog.Get("Extensions") is PdfDictionary existing)
                {
                    foreach (var (key, value) in existing)
                    {
                        extensions.Set(key, value);
                    }
                }
                extensions.Set("ADBE", new PdfDictionary().Set("BaseVersion", new PdfName("1.7")).Set("ExtensionLevel", 8));
                catalog.Set("Extensions", extensions);
                objects[root.Number - 1] = catalog;
            }
        }
        if (ObjectStreams)
        {
            WriteCompact(output, objects, root, info);
            return output.ToArray();
        }
        if (_security is not null)
        {
            for (int i = 0; i < objects.Count; i++)
            {
                objects[i] = _security.EncryptObject(objects[i], i + 1);
            }
            objects.Add(_security.Dictionary!);
        }

        var offsets = new long[objects.Count];
        for (int i = 0; i < objects.Count; i++)
        {
            offsets[i] = output.Position;
            PdfObject.WriteAscii(output, string.Create(CultureInfo.InvariantCulture, $"{i + 1} 0 obj\n"));
            if (objects[i] is PdfStream stream)
            {
                stream.WriteIndirect(output);
            }
            else
            {
                objects[i].WriteTo(output);
            }
            PdfObject.WriteAscii(output, "\nendobj\n");
        }

        long xrefOffset = output.Position;
        int size = objects.Count + 1;
        PdfObject.WriteAscii(output, string.Create(CultureInfo.InvariantCulture, $"xref\n0 {size}\n"));
        // Each entry is exactly 20 bytes, ending in a two-byte EOL (7.5.4).
        PdfObject.WriteAscii(output, "0000000000 65535 f\r\n");
        foreach (long offset in offsets)
        {
            PdfObject.WriteAscii(output, offset.ToString("D10", CultureInfo.InvariantCulture) + " 00000 n\r\n");
        }

        var trailer = new PdfDictionary().Set("Size", size).Set("Root", root);
        if (info is not null)
        {
            trailer.Set("Info", info);
        }
        if (_security is not null)
        {
            trailer.Set("Encrypt", new PdfReference(objects.Count));
            var fileId = new PdfString(_security.FileId, hex: true);
            trailer.Set("ID", PdfArray.Of(fileId, fileId));
        }
        else if (Identify)
        {
            PdfString fileId = DigestId(output);
            trailer.Set("ID", PdfArray.Of(fileId, fileId));
        }
        PdfObject.WriteAscii(output, "trailer\n");
        trailer.WriteTo(output);
        PdfObject.WriteAscii(output, string.Create(CultureInfo.InvariantCulture, $"\nstartxref\n{xrefOffset}\n%%EOF\n"));
        return output.ToArray();
    }

    /// <summary>Writes the complete file to a stream.</summary>
    public void Write(Stream output, PdfReference root, PdfReference? info = null) =>
        output.Write(ToBytes(root, info));

    /// <summary>Writes the complete file to <paramref name="path"/>.</summary>
    public void Save(string path, PdfReference root, PdfReference? info = null) =>
        File.WriteAllBytes(path, ToBytes(root, info));

    /// <summary>
    /// The body as object streams, then a cross-reference stream. Numbering: the objects (1 to N),
    /// the encryption dictionary, the object streams, the cross-reference stream. Streams and the
    /// encryption dictionary stay outside object streams (7.5.7); objects inside one are encrypted
    /// with it, not one by one (7.6.2), and the cross-reference stream is never encrypted (7.6.1).
    /// </summary>
    private void WriteCompact(MemoryStream output, List<PdfObject> objects, PdfReference root, PdfReference? info)
    {
        int count = objects.Count;
        var loose = new List<int>();
        var packed = new List<int>();
        for (int n = 1; n <= count; n++)
        {
            // Encrypted, the catalog stays outside too: some readers (PdfPig) load it before
            // they set up decryption.
            bool outside = objects[n - 1] is PdfStream || (_security is not null && n == root.Number);
            (outside ? loose : packed).Add(n);
        }
        int nextNumber = count + 1;
        int encryptNumber = -1;
        if (_security is not null)
        {
            encryptNumber = nextNumber++;
        }
        var entries = new Dictionary<int, (int Kind, long Field2, int Field3)>();
        var streams = new List<(int Number, PdfStream Stream)>();
        for (int start = 0; start < packed.Count; start += ObjectsPerStream)
        {
            var group = packed.GetRange(start, Math.Min(ObjectsPerStream, packed.Count - start));
            int number = nextNumber++;
            var header = new StringBuilder();
            using var body = new MemoryStream();
            for (int index = 0; index < group.Count; index++)
            {
                int member = group[index];
                entries[member] = (2, number, index);
                if (index > 0)
                {
                    header.Append(' ');
                    body.WriteByte((byte)'\n');
                }
                header.Append(string.Create(CultureInfo.InvariantCulture, $"{member} {body.Length}"));
                objects[member - 1].WriteTo(body);
            }
            header.Append('\n');
            byte[] head = Encoding.ASCII.GetBytes(header.ToString());
            var stream = new PdfStream([.. head, .. body.ToArray()], new PdfDictionary()
                .Set("Type", new PdfName("ObjStm")).Set("N", group.Count).Set("First", head.Length));
            streams.Add((number, Compress ? (PdfStream)Compressed(stream) : stream));
        }
        int xrefNumber = nextNumber;
        int size = xrefNumber + 1;
        foreach (int number in loose)
        {
            entries[number] = (1, output.Position, 0);
            WriteIndirect(output, number, objects[number - 1], encrypt: true);
        }
        if (_security is not null)
        {
            entries[encryptNumber] = (1, output.Position, 0);
            WriteIndirect(output, encryptNumber, _security.Dictionary!, encrypt: false);
        }
        foreach (var (number, stream) in streams)
        {
            entries[number] = (1, output.Position, 0);
            WriteIndirect(output, number, stream, encrypt: true);
        }
        long xrefOffset = output.Position;
        entries[xrefNumber] = (1, xrefOffset, 0);
        long largest = entries.Values.Max(e => e.Field2);
        int width = Math.Max(1, (64 - System.Numerics.BitOperations.LeadingZeroCount((ulong)largest) + 7) / 8);
        var rows = new List<byte> { 0 };
        rows.AddRange(new byte[width]);
        rows.Add(0xFF);
        rows.Add(0xFF); // object 0: free, generation 65535
        for (int n = 1; n < size; n++)
        {
            var (kind, field2, field3) = entries[n];
            rows.Add((byte)kind);
            for (int i = width - 1; i >= 0; i--)
            {
                rows.Add((byte)(field2 >> (8 * i)));
            }
            rows.Add((byte)(field3 >> 8));
            rows.Add((byte)field3);
        }
        var dictionary = new PdfDictionary().Set("Type", new PdfName("XRef")).Set("Size", size).Set("Root", root);
        if (info is not null)
        {
            dictionary.Set("Info", info);
        }
        if (_security is not null)
        {
            dictionary.Set("Encrypt", new PdfReference(encryptNumber));
            var fileId = new PdfString(_security.FileId, hex: true);
            dictionary.Set("ID", PdfArray.Of(fileId, fileId));
        }
        else if (Identify)
        {
            PdfString fileId = DigestId(output);
            dictionary.Set("ID", PdfArray.Of(fileId, fileId));
        }
        dictionary.Set("W", PdfArray.Of(1, width, 2));
        PdfObject xref = new PdfStream(rows.ToArray(), dictionary);
        if (Compress)
        {
            xref = Compressed(xref);
        }
        PdfObject.WriteAscii(output, string.Create(CultureInfo.InvariantCulture, $"{xrefNumber} 0 obj\n"));
        ((PdfStream)xref).WriteIndirect(output);
        PdfObject.WriteAscii(output, string.Create(CultureInfo.InvariantCulture, $"\nendobj\nstartxref\n{xrefOffset}\n%%EOF\n"));
    }

    private void WriteIndirect(MemoryStream output, int number, PdfObject obj, bool encrypt)
    {
        if (_security is not null && encrypt)
        {
            obj = _security.EncryptObject(obj, number);
        }
        PdfObject.WriteAscii(output, string.Create(CultureInfo.InvariantCulture, $"{number} 0 obj\n"));
        if (obj is PdfStream stream)
        {
            stream.WriteIndirect(output);
        }
        else
        {
            obj.WriteTo(output);
        }
        PdfObject.WriteAscii(output, "\nendobj\n");
    }
}
