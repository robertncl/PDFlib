namespace PdfLib;

/// <summary>Base class of every error PdfLib raises about a PDF file.</summary>
public class PdfException : Exception
{
    /// <summary>Makes an exception.</summary>
    public PdfException(string message)
        : base(message)
    {
    }
}

/// <summary>The file does not follow PDF syntax and could not be repaired.</summary>
public class PdfSyntaxException : PdfException
{
    /// <summary>Makes an exception with no known position.</summary>
    public PdfSyntaxException(string message)
        : base(message)
    {
        Offset = -1;
    }

    /// <summary>Makes an exception for a problem at <paramref name="offset"/>.</summary>
    public PdfSyntaxException(string message, long offset)
        : base($"{message} (at byte {offset})")
    {
        Offset = offset;
    }

    private PdfSyntaxException(long offset, string wholeMessage)
        : base(wholeMessage)
    {
        Offset = offset;
    }

    /// <summary>An exception like one that had this message and this offset, or -1 for none.</summary>
    internal static PdfSyntaxException Again(string message, long offset) => new(offset, message);

    /// <summary>The byte position where the problem was found, or -1 if unknown.</summary>
    public long Offset { get; }
}

/// <summary>The file uses a feature this version of PdfLib does not support yet.</summary>
public class PdfUnsupportedException : PdfException
{
    /// <summary>Makes an exception.</summary>
    public PdfUnsupportedException(string message)
        : base(message)
    {
    }
}

/// <summary>The document is encrypted and the password given does not open it.</summary>
public class PdfPasswordException : PdfException
{
    /// <summary>Makes an exception.</summary>
    public PdfPasswordException(string message)
        : base(message)
    {
    }
}

/// <summary>
/// The document was opened with its user password, and its permissions (ISO 32000-1, 7.6.3.2,
/// Table 22) do not allow the change. The owner password allows any.
/// </summary>
public class PdfPermissionException : PdfException
{
    /// <summary>Makes an exception.</summary>
    public PdfPermissionException(string message)
        : base(message)
    {
    }
}
