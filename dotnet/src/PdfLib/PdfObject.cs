using System.Collections;
using System.Text;

namespace PdfLib;

/// <summary>
/// Base class of every PDF object (ISO 32000-1:2008, section 7.3).
/// Every object knows how to write itself in PDF syntax. Streams are the one
/// exception: the spec requires them to be indirect objects, so only
/// <see cref="PdfWriter"/> can write them.
/// </summary>
public abstract class PdfObject
{
    private protected PdfObject()
    {
    }

    /// <summary>Writes this object's PDF syntax to <paramref name="output"/>.</summary>
    public abstract void WriteTo(Stream output);

    /// <summary>Returns this object's PDF syntax.</summary>
    public byte[] ToBytes()
    {
        using var output = new MemoryStream();
        WriteTo(output);
        return output.ToArray();
    }

    /// <summary>
    /// Converts a .NET value to a PDF object. <c>null</c>, <see cref="bool"/>, integer types,
    /// <see cref="double"/>, <see cref="float"/>, <c>byte[]</c>, <see cref="IList"/> and
    /// <see cref="IDictionary"/> (with string or <see cref="PdfName"/> keys) are converted.
    /// A <see cref="string"/> is refused, because it could mean either a name or a text string:
    /// use <see cref="PdfName"/> or <see cref="PdfString.Text(string)"/>.
    /// </summary>
    public static PdfObject From(object? value) => value switch
    {
        PdfObject obj => obj,
        null => PdfNull.Instance,
        bool b => PdfBoolean.Of(b),
        int i => new PdfInteger(i),
        long l => new PdfInteger(l),
        short s => new PdfInteger(s),
        byte b => new PdfInteger(b),
        uint u => new PdfInteger(u),
        double d => new PdfReal(d),
        float f => new PdfReal(f),
        byte[] bytes => new PdfString(bytes),
        string => throw new ArgumentException(
            "a string is ambiguous: use new PdfName(...) or PdfString.Text(...)"),
        IDictionary dict => new PdfDictionary(dict),
        IList list => new PdfArray(list.Cast<object?>()),
        _ => throw new ArgumentException($"cannot convert {value.GetType().Name} to a PDF object"),
    };

    internal static void WriteAscii(Stream output, string text)
    {
        output.Write(Encoding.ASCII.GetBytes(text));
    }

    internal static void WriteDirect(PdfObject value, Stream output)
    {
        if (value is PdfStream)
        {
            throw new InvalidOperationException(PdfStream.MustBeIndirect);
        }
        value.WriteTo(output);
    }
}
