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
