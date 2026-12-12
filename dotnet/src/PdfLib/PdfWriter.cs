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

    /// <summary>Makes a writer for the given PDF version.</summary>
    public PdfWriter(string version = "1.7")
    {
        if (!SupportedVersions.Contains(version))
        {
            throw new ArgumentException($"unsupported PDF version {version}", nameof(version));
        }
        Version = version;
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

        var offsets = new long[_objects.Count];
        for (int i = 0; i < _objects.Count; i++)
        {
            offsets[i] = output.Position;
            PdfObject.WriteAscii(output, string.Create(CultureInfo.InvariantCulture, $"{i + 1} 0 obj\n"));
            if (_objects[i] is PdfStream stream)
            {
                stream.WriteIndirect(output);
            }
            else
            {
                _objects[i]!.WriteTo(output);
            }
            PdfObject.WriteAscii(output, "\nendobj\n");
        }

        long xrefOffset = output.Position;
        int size = _objects.Count + 1;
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
}
