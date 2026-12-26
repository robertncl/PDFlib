namespace PdfLib;

/// <summary>
/// Reads the operations of a content stream one at a time (ISO 32000-1:2008, 7.8.2): an operator
/// and the operands before it. CMaps (9.7.5) are written the same way.
/// </summary>
internal sealed class ContentReader
{
    /// <summary>
    /// The most objects before one operator, with those in arrays and dictionaries, and with what
    /// else is read piece by piece: escapes and parentheses in strings and names, and stray
    /// delimiters. Operators take six operands at most, and strings of text come in arrays of
    /// hundreds; a small file can hold a hundred million.
    /// </summary>
    internal const int MaxOperands = 1 << 20;

    private static readonly byte[] EndImage = { (byte)'E', (byte)'I' };

    private readonly byte[] _data;
    private readonly Parser _parser;
    private List<PdfObject> _operands = new();
    private bool _done;

    /// <summary>The operator.</summary>
    internal string Operator { get; private set; } = "";

    /// <summary>Its operands; for an inline image (<c>BI ... ID ... EI</c>), the image dictionary.</summary>
    internal IReadOnlyList<PdfObject> Operands => _operands;

    /// <summary>Where the operation starts in the data: at its first operand, or its operator.</summary>
    internal int Start { get; private set; }

    /// <summary>Where its operator ends, or the image data for <c>BI</c>.</summary>
    internal int End { get; private set; }

    /// <summary>
    /// How many objects the operands are, with those inside them, and what else counts for
    /// <see cref="MaxOperands"/>.
    /// </summary>
    internal int Size { get; private set; }

    internal ContentReader(byte[] data)
    {
        _data = data;
        _parser = new Parser(data) { Content = true };
    }

    /// <summary>Reads the next operation. False at the end, and quietly at malformed data, as viewers do.</summary>
    internal bool Next()
    {
        if (_done)
        {
            return false;
        }
        try
        {
            if (Read())
            {
                return true;
            }
        }
        catch (PdfException)
        {
            // what came before counts
        }
        _done = true;
        return false;
    }

    private bool Read()
    {
        _parser.Left = MaxOperands;
        _operands = new List<PdfObject>();
        Start = -1;
        while (true)
        {
            _parser.SkipWhitespace();
            int pos = _parser.Position;
            if (pos >= _data.Length)
            {
                return false;
            }
            if (Start < 0)
            {
                Start = pos;
            }
            int c = _data[pos];
            if (c is '/' or '(' or '<' or '[')
            {
                Add(_parser.ParseObject());
                continue;
            }
            if (c is ')' or '>' or ']' or '{' or '}')
            {
                _parser.Count();
                _parser.Position = pos + 1; // a stray delimiter
                continue;
            }
            string token = _parser.ReadToken();
            PdfObject? number = Parser.ParseNumber(token);
            if (number is not null)
            {
                Add(ReferenceEquals(number, Parser.OutOfRange) ? new PdfReal(0) : number);
                continue;
            }
            switch (token)
            {
                case "true":
                    Add(PdfBoolean.True);
                    break;
                case "false":
                    Add(PdfBoolean.False);
                    break;
                case "null":
                    Add(PdfNull.Instance);
                    break;
                default:
                    if (token == "BI")
                    {
                        _operands = new List<PdfObject> { InlineImage() };
                    }
                    Operator = token;
                    End = _parser.Position;
                    Size = (int)(MaxOperands - _parser.Left);
                    return true;
            }
        }
    }

    private void Add(PdfObject operand)
    {
        _parser.Count();
        _operands.Add(operand);
    }

    /// <summary>Reads an inline image's dictionary and skips its data, up to and including EI (8.9.7).</summary>
    private PdfDictionary InlineImage()
    {
        var image = new PdfDictionary();
        while (true)
        {
            _parser.SkipWhitespace();
            if (_parser.Position >= _data.Length)
            {
                throw new PdfSyntaxException("inline image without ID");
            }
            if (_data[_parser.Position] == '/')
            {
                _parser.Count();
                var key = (PdfName)_parser.ParseObject();
                image.Set(key.Value, _parser.ParseObject());
                continue;
            }
            if (_parser.ReadToken() != "ID")
            {
                throw new PdfSyntaxException("inline image without ID");
            }
            break;
        }
        int pos = _parser.Position + 1; // one white-space byte follows ID
        // The data ends at EI with white space before it and white space or the end after it.
        while (true)
        {
            int found = Parser.IndexOf(_data, EndImage, pos);
            if (found < 0)
            {
                _parser.Position = _data.Length;
                return image;
            }
            int before = found > 0 ? _data[found - 1] : ' ';
            int after = found + 2 < _data.Length ? _data[found + 2] : ' ';
            if (Parser.IsWhitespace(before) && Parser.IsWhitespace(after))
            {
                _parser.Position = found + 2;
                return image;
            }
            pos = found + 1;
        }
    }
}
