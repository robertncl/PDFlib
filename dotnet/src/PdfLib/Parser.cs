using System.Globalization;
using System.Text;

namespace PdfLib;

/// <summary>An indirect object as parsed: <c>n g obj ... endobj</c>.</summary>
public sealed record IndirectObject(int Number, int Generation, PdfObject Object);

/// <summary>
/// Parses PDF objects from bytes (ISO 32000-1:2008, sections 7.2 and 7.3).
/// The parser accepts a few common deviations from the spec, as other readers do:
/// a stream keyword followed by a lone CR, a stream whose Length is wrong, and a
/// missing <c>endobj</c>. An object that is damaged otherwise is an error; the reader then
/// reads it once more and leaves out what makes no sense.
/// </summary>
public sealed class Parser
{
    /// <summary>Arrays and dictionaries nested deeper than this are rejected, so hostile input cannot exhaust the stack.</summary>
    public const int MaxDepth = 256;

    private static readonly UTF8Encoding StrictUtf8 = new(false, true);
    private static readonly byte[] EndStream = Encoding.ASCII.GetBytes("endstream");

    private readonly byte[] _data;
    private readonly Func<PdfReference, PdfObject>? _resolve;
    private readonly int _end;
    private int _depth;

    /// <summary>
    /// How many more objects there may be in arrays and dictionaries, and escapes and parentheses in
    /// strings and names: what has to be read piece by piece.
    /// </summary>
    internal long Left = long.MaxValue;

    /// <summary>
    /// Whether this is a content stream, or a CMap: words in an array that are not objects are left out.
    /// </summary>
    internal bool Content;

    /// <summary>Whether to leave out what is not an object, for an object that cannot be read otherwise.</summary>
    internal bool Lenient { get; private set; }

    /// <summary>Whether <see cref="ParseIndirect"/> came past the object's header.</summary>
    internal bool InObject { get; private set; }

    /// <summary>Reads again from <paramref name="position"/>, in lenient mode. What may still be read stays what is left.</summary>
    internal void Reset(int position)
    {
        Position = position;
        _depth = 0;
        Lenient = true;
    }

    /// <summary>Makes a parser over <paramref name="data"/>.</summary>
    /// <param name="data">The bytes to parse.</param>
    /// <param name="position">Where to start.</param>
    /// <param name="resolve">Looks up a stream's Length when it is an indirect reference;
    /// without it, such streams are delimited by searching for <c>endstream</c>.</param>
    /// <param name="limit">Where the data ends for this parser (all of it by default). The reader
    /// sets it to the start of the next object, so that a damaged object, such as an unterminated
    /// string, cannot make each of many objects scan the rest of the file.</param>
    public Parser(byte[] data, int position = 0, Func<PdfReference, PdfObject>? resolve = null, int limit = int.MaxValue)
    {
        _data = data;
        Position = position;
        _resolve = resolve;
        _end = Math.Max(0, Math.Min(limit, data.Length));
    }

    /// <summary>The current position in the data.</summary>
    public int Position { get; set; }

    internal static bool IsWhitespace(int c) => c is 0 or '\t' or '\n' or '\f' or '\r' or ' ';

    internal static bool IsDelimiter(int c) => c is '(' or ')' or '<' or '>' or '[' or ']' or '{' or '}' or '/' or '%';

    internal static bool IsRegular(int c) => !IsWhitespace(c) && !IsDelimiter(c);

    internal static int HexValue(int c) => c switch
    {
        >= '0' and <= '9' => c - '0',
        >= 'a' and <= 'f' => c - 'a' + 10,
        >= 'A' and <= 'F' => c - 'A' + 10,
        _ => -1,
    };

    private static bool IsDigits(string text) => text.Length > 0 && text.All(c => c is >= '0' and <= '9');

    private static string Clip(string token) => token.Length > 20 ? token[..20] : token;

    internal PdfSyntaxException Error(string message) => new(message, Position);

    // -- lexical level ---------------------------------------------------

    /// <summary>Skips white-space characters and comments.</summary>
    public void SkipWhitespace()
    {
        int n = _end;
        while (Position < n)
        {
            int c = _data[Position];
            if (IsWhitespace(c))
            {
                Position++;
            }
            else if (c == '%')
            {
                while (Position < n && _data[Position] != '\n' && _data[Position] != '\r')
                {
                    Position++;
                }
            }
            else
            {
                break;
            }
        }
    }

    /// <summary>Whether only white space and comments remain.</summary>
    public bool AtEnd()
    {
        SkipWhitespace();
        return Position >= _end;
    }

    /// <summary>Reads a run of regular characters (a number or keyword); empty if none.</summary>
    public string ReadToken()
    {
        SkipWhitespace();
        int start = Position;
        while (Position < _end && IsRegular(_data[Position]))
        {
            Position++;
        }
        return Encoding.Latin1.GetString(_data, start, Position - start);
    }

    /// <summary>Reads a token and fails unless it is <paramref name="keyword"/>.</summary>
    public void ExpectKeyword(string keyword)
    {
        int start = Position;
        string token = ReadToken();
        if (token != keyword)
        {
            throw new PdfSyntaxException($"expected '{keyword}', found '{Clip(token)}'", start);
        }
    }

    /// <summary>Reads an integer token.</summary>
    public long ReadInt()
    {
        int start = Position;
        string token = ReadToken();
        string digits = token.StartsWith('+') || token.StartsWith('-') ? token[1..] : token;
        if (!IsDigits(digits))
        {
            throw new PdfSyntaxException($"expected an integer, found '{Clip(token)}'", start);
        }
        if (!long.TryParse(token, NumberStyles.AllowLeadingSign, CultureInfo.InvariantCulture, out long value))
        {
            throw new PdfSyntaxException($"integer out of range: {Clip(token)}", start);
        }
        return value;
    }

    // -- objects -----------------------------------------------------------

    /// <summary>Parses one direct object (which may be an <c>n g R</c> reference).</summary>
    public PdfObject ParseObject()
    {
        SkipWhitespace();
        if (Position >= _end)
        {
            throw Error("unexpected end of data");
        }
        int c = _data[Position];
        switch (c)
        {
            case '/':
                return ParseName();
            case '(':
                return ParseLiteralString();
            case '<':
                return Position + 1 < _end && _data[Position + 1] == '<' ? ParseDictionary() : ParseHexString();
            case '[':
                return ParseArray();
            default:
                if (IsDelimiter(c))
                {
                    throw Error($"unexpected '{(char)c}'");
                }
                return ParseTokenObject();
        }
    }

    private PdfObject ParseTokenObject()
    {
        int start = Position;
        string token = ReadToken();
        switch (token)
        {
            case "true":
                return PdfBoolean.True;
            case "false":
                return PdfBoolean.False;
            case "null":
                return PdfNull.Instance;
        }
        PdfObject? number = ParseNumber(token);
        if (number is null)
        {
            throw new PdfSyntaxException($"unexpected '{Clip(token)}'", start);
        }
        if (ReferenceEquals(number, OutOfRange))
        {
            throw new PdfSyntaxException($"number out of range: {Clip(token)}", start);
        }
        if (number is PdfInteger { Value: > 0 } integer && TryReference(integer.Value) is { } reference)
        {
            return reference;
        }
        return number;
    }

    /// <summary>
    /// An object in an array of a content stream, or null for a word that is not one: an operator,
    /// or a sign alone. There are no references.
    /// </summary>
    private PdfObject? ParseWord()
    {
        string token = ReadToken();
        switch (token)
        {
            case "true":
                return PdfBoolean.True;
            case "false":
                return PdfBoolean.False;
            case "null":
                return PdfNull.Instance;
        }
        PdfObject? number = ParseNumber(token);
        return ReferenceEquals(number, OutOfRange) ? new PdfReal(0) : number;
    }

    /// <summary>Whether <paramref name="token"/> is a word that an array or a dictionary cannot go on after.</summary>
    private static bool IsEndWord(string token) => token is "endobj" or "stream" or "endstream";

    private static int Digits(string token, int from)
    {
        while (from < token.Length && token[from] is >= '0' and <= '9')
        {
            from++;
        }
        return from;
    }

    /// <summary>
    /// In lenient mode: the object here, or null for something that is not one, which is passed over
    /// unless it is a word that ends the object.
    /// </summary>
    internal PdfObject? ParseDamaged()
    {
        SkipWhitespace();
        if (Position >= _end)
        {
            throw Error("unexpected end of data");
        }
        int c = _data[Position];
        if (c is '/' or '(' or '<' or '[')
        {
            return ParseObject();
        }
        if (IsDelimiter(c))
        {
            Position++;
            return null;
        }
        int start = Position;
        string token = ReadToken();
        switch (token)
        {
            case "true":
                return PdfBoolean.True;
            case "false":
                return PdfBoolean.False;
            case "null":
                return PdfNull.Instance;
        }
        if (IsEndWord(token))
        {
            Position = start;
            return null;
        }
        PdfObject? number = ParseNumber(token);
        if (number is null) // one with something else around it, such as --5, 1.2.3 or 20endobj
        {
            int from = 0;
            while (from < token.Length && token[from] is '+' or '-')
            {
                from++;
            }
            int to = Digits(token, from);
            if (to < token.Length && token[to] == '.')
            {
                to = Digits(token, to + 1);
            }
            string digits = token[from..to];
            if (digits is "" or ".")
            {
                return null;
            }
            if (to < token.Length && token[to] is (>= 'a' and <= 'z') or (>= 'A' and <= 'Z')) // a word without white space before it
            {
                Position = start + to;
            }
            number = ParseNumber((token[..from].Contains('-') ? "-" : "") + digits);
        }
        else if (number is PdfInteger { Value: > 0 } integer)
        {
            return TryReference(integer.Value) ?? number;
        }
        return ReferenceEquals(number, OutOfRange) ? new PdfReal(0) : number;
    }

    /// <summary>In lenient mode, whether an array or a dictionary ends here for want of its own end.</summary>
    private bool CutOff()
    {
        if (Position >= _end)
        {
            return true;
        }
        int saved = Position;
        string token = _data[saved] is (byte)'e' or (byte)'s' ? ReadToken() : "";
        Position = saved;
        return IsEndWord(token);
    }

    private bool AtDictionaryEnd() => _data[Position] == '>' && Position + 1 < _end && _data[Position + 1] == '>';

    /// <summary>After an integer, looks ahead for <c>g R</c>; rewinds if it is not there.</summary>
    private PdfReference? TryReference(long number)
    {
        int saved = Position;
        string generation = ReadToken();
        if (Lenient) // the R may stick to the generation, or to what follows it
        {
            int to = Math.Min(5, Digits(generation, 0));
            bool attached = to < generation.Length && generation[to] == 'R';
            if (to > 0 && (attached || to == generation.Length) && number <= int.MaxValue
                && int.Parse(generation[..to], CultureInfo.InvariantCulture) is var value and <= 65535)
            {
                if (attached)
                {
                    Position += to + 1 - generation.Length;
                    return new PdfReference((int)number, value);
                }
                SkipWhitespace();
                if (Position < _end && _data[Position] == 'R')
                {
                    Position++;
                    return new PdfReference((int)number, value);
                }
            }
            Position = saved;
            return null;
        }
        if (IsDigits(generation) && generation.Length <= 5 && int.Parse(generation, CultureInfo.InvariantCulture) <= 65535
            && ReadToken() == "R" && number <= int.MaxValue)
        {
            return new PdfReference((int)number, int.Parse(generation, CultureInfo.InvariantCulture));
        }
        Position = saved;
        return null;
    }

    /// <summary>What <see cref="ParseNumber"/> returns for a number too large for a double.</summary>
    internal static readonly PdfObject OutOfRange = PdfNull.Instance;

    /// <summary>Parses <c>[+-]digits[.digits]</c>: either side of the point may be empty, not both.
    /// Returns null if the token is not a number, and <see cref="OutOfRange"/> if it is too large
    /// for a double.</summary>
    internal static PdfObject? ParseNumber(string token)
    {
        string body = token.StartsWith('+') || token.StartsWith('-') ? token[1..] : token;
        int dot = body.IndexOf('.');
        string whole = dot < 0 ? body : body[..dot];
        string fraction = dot < 0 ? "" : body[(dot + 1)..];
        if ((whole.Length == 0 && fraction.Length == 0)
            || (whole.Length > 0 && !IsDigits(whole))
            || (fraction.Length > 0 && !IsDigits(fraction)))
        {
            return null;
        }
        if (dot < 0 && long.TryParse(token, NumberStyles.AllowLeadingSign, CultureInfo.InvariantCulture, out long value))
        {
            return new PdfInteger(value);
        }
        // A real, or an integer too large for 64 bits.
        double real = double.Parse(token, NumberStyles.AllowLeadingSign | NumberStyles.AllowDecimalPoint,
            CultureInfo.InvariantCulture);
        return double.IsFinite(real) ? new PdfReal(real) : OutOfRange;
    }

    private PdfName ParseName()
    {
        int start = Position;
        Position++; // skip '/'
        var raw = new List<byte>();
        while (Position < _end && IsRegular(_data[Position]))
        {
            int c = _data[Position];
            if (c == '#')
            {
                Count();
            }
            if (c == '#' && Position + 2 < _end && HexValue(_data[Position + 1]) >= 0 && HexValue(_data[Position + 2]) >= 0)
            {
                raw.Add((byte)(HexValue(_data[Position + 1]) * 16 + HexValue(_data[Position + 2])));
                Position += 3;
            }
            else
            {
                raw.Add((byte)c);
                Position++;
            }
        }
        if (Lenient)
        {
            raw.RemoveAll(b => b == 0);
        }
        if (raw.Contains(0))
        {
            throw new PdfSyntaxException("a name cannot contain a null byte (#00)", start);
        }
        return new PdfName(DecodeName(raw.ToArray()));
    }

    /// <summary>Names are byte sequences, normally UTF-8. Other bytes are kept as Latin-1.</summary>
    internal static string DecodeName(byte[] raw)
    {
        try
        {
            return StrictUtf8.GetString(raw);
        }
        catch (DecoderFallbackException)
        {
            return Encoding.Latin1.GetString(raw);
        }
    }

    private PdfString ParseLiteralString()
    {
        int n = _end;
        int start = Position;
        Position++; // skip '('
        var output = new List<byte>();
        int parens = 1;
        while (true)
        {
            if (Position >= n)
            {
                throw new PdfSyntaxException("unterminated string", start);
            }
            int c = _data[Position++];
            if (c == ')' && parens == 1)
            {
                return new PdfString(output.ToArray());
            }
            if (c is '\\' or '(' or ')' or '\r')
            {
                Count();
            }
            if (c == '\\')
            {
                if (Position >= n)
                {
                    throw new PdfSyntaxException("unterminated string", start);
                }
                int e = _data[Position++];
                switch (e)
                {
                    case 'n': output.Add((byte)'\n'); break;
                    case 'r': output.Add((byte)'\r'); break;
                    case 't': output.Add((byte)'\t'); break;
                    case 'b': output.Add((byte)'\b'); break;
                    case 'f': output.Add((byte)'\f'); break;
                    case '(' or ')' or '\\': output.Add((byte)e); break;
                    case '\r':
                        if (Position < n && _data[Position] == '\n')
                        {
                            Position++;
                        }
                        break;
                    case '\n':
                        break;
                    case >= '0' and <= '7': // \ddd, one to three octal digits
                        int value = e - '0';
                        for (int i = 0; i < 2 && Position < n && _data[Position] is >= (byte)'0' and <= (byte)'7'; i++)
                        {
                            value = value * 8 + _data[Position++] - '0';
                        }
                        output.Add((byte)(value & 0xFF)); // high-order overflow is ignored
                        break;
                    default:
                        output.Add((byte)e); // an unknown escape: the backslash is ignored
                        break;
                }
            }
            else if (c == '(')
            {
                parens++;
                output.Add((byte)c);
            }
            else if (c == ')')
            {
                parens--;
                output.Add((byte)c);
            }
            else if (c == '\r') // any end-of-line marker reads as a single LF
            {
                if (Position < n && _data[Position] == '\n')
                {
                    Position++;
                }
                output.Add((byte)'\n');
            }
            else
            {
                output.Add((byte)c);
            }
        }
    }

    private PdfString ParseHexString()
    {
        int start = Position;
        Position++; // skip '<'
        var output = new List<byte>();
        int high = -1;
        while (true)
        {
            if (Position >= _end)
            {
                throw new PdfSyntaxException("unterminated hex string", start);
            }
            int c = _data[Position++];
            if (c == '>')
            {
                break;
            }
            int value = HexValue(c);
            if (value >= 0)
            {
                if (high < 0)
                {
                    high = value;
                }
                else
                {
                    output.Add((byte)(high * 16 + value));
                    high = -1;
                }
            }
            else if (!IsWhitespace(c) && !Lenient)
            {
                throw new PdfSyntaxException($"invalid character '{(char)c}' in hex string", Position - 1);
            }
        }
        if (high >= 0)
        {
            output.Add((byte)(high * 16)); // a missing final digit is taken as 0
        }
        return new PdfString(output.ToArray(), hex: true);
    }

    internal void Count()
    {
        if (--Left < 0)
        {
            throw Error("too much to read piece by piece");
        }
    }

    private void Enter()
    {
        if (++_depth > MaxDepth)
        {
            throw Error("arrays and dictionaries nested too deeply");
        }
    }

    private PdfArray ParseArray()
    {
        Enter();
        int start = Position;
        Position++; // skip '['
        var array = new PdfArray();
        while (true)
        {
            SkipWhitespace();
            if (Lenient && (CutOff() || AtDictionaryEnd()))
            {
                _depth--;
                return array;
            }
            if (Position >= _end)
            {
                throw new PdfSyntaxException("unterminated array", start);
            }
            int c = _data[Position];
            if (c == ']')
            {
                Position++;
                _depth--;
                return array;
            }
            Count();
            if (Lenient)
            {
                if (ParseDamaged() is { } item)
                {
                    array.Add(item);
                }
            }
            else if (!Content || c is '/' or '(' or '<' or '[')
            {
                array.Add(ParseObject());
            }
            else if (IsDelimiter(c))
            {
                Position++;
            }
            else if (ParseWord() is { } word)
            {
                array.Add(word);
            }
        }
    }

    private PdfDictionary ParseDictionary()
    {
        Enter();
        int start = Position;
        Position += 2; // skip '<<'
        var dictionary = new PdfDictionary();
        while (true)
        {
            SkipWhitespace();
            if (Lenient && CutOff())
            {
                _depth--;
                return dictionary;
            }
            if (Position >= _end)
            {
                throw new PdfSyntaxException("unterminated dictionary", start);
            }
            if (AtDictionaryEnd())
            {
                Position += 2;
                _depth--;
                return dictionary;
            }
            if (_data[Position] != '/' && Lenient)
            {
                Count();
                ParseDamaged();
                continue;
            }
            if (_data[Position] != '/')
            {
                throw Error("dictionary key is not a name");
            }
            Count();
            PdfName key = ParseName();
            if (Lenient)
            {
                if (!AtEnd() && !AtDictionaryEnd() && ParseDamaged() is { } value)
                {
                    dictionary.Set(key.Value, value);
                }
                continue;
            }
            dictionary.Set(key.Value, ParseObject());
        }
    }

    // -- indirect objects --------------------------------------------------

    /// <summary>Parses <c>n g obj ... endobj</c>. With <paramref name="expected"/> zero or more,
    /// a header for another object number is an error, raised before the object itself is read.</summary>
    public IndirectObject ParseIndirect(long expected = -1)
    {
        int start = Position;
        long number = ReadInt();
        long generation = ReadInt();
        if (number is < 0 or > int.MaxValue || generation is < 0 or > 65535)
        {
            throw new PdfSyntaxException("bad object number", start);
        }
        if (expected >= 0 && number != expected)
        {
            throw new PdfSyntaxException($"expected object {expected}, found {number}", start);
        }
        ExpectKeyword("obj");
        InObject = true;
        PdfObject obj = !Lenient ? ParseObject() : (AtEnd() ? null : ParseDamaged()) ?? PdfNull.Instance;
        int saved = Position;
        string token = ReadToken();
        if (token == "stream")
        {
            if (obj is not PdfDictionary dictionary)
            {
                throw new PdfSyntaxException("stream keyword after a non-dictionary", saved);
            }
            obj = ParseStreamBody(dictionary);
            saved = Position;
            token = ReadToken();
        }
        if (token != "endobj")
        {
            Position = saved; // tolerate a missing endobj
        }
        return new IndirectObject((int)number, (int)generation, obj);
    }

    private PdfStream ParseStreamBody(PdfDictionary dictionary)
    {
        int n = _end;
        // The keyword is followed by CRLF or LF; a lone CR is tolerated.
        if (Position + 1 < n && _data[Position] == '\r' && _data[Position + 1] == '\n')
        {
            Position += 2;
        }
        else if (Position < n && _data[Position] is (byte)'\n' or (byte)'\r')
        {
            Position++;
        }
        int start = Position;

        long length = DeclaredLength(dictionary);
        if (length >= 0 && length <= n - start)
        {
            int end = start + (int)length;
            var check = new Parser(_data, end, null, n);
            if (check.ReadToken() == "endstream")
            {
                Position = check.Position;
                return new PdfStream(_data[start..end], dictionary);
            }
        }

        // Length is missing or wrong: the data runs up to the endstream keyword.
        int found = IndexOf(_data, EndStream, start, n);
        if (found < 0)
        {
            throw new PdfSyntaxException("stream has no endstream", start);
        }
        int stop = found;
        if (stop > start && _data[stop - 1] == '\n')
        {
            stop--;
            if (stop > start && _data[stop - 1] == '\r')
            {
                stop--;
            }
        }
        else if (stop > start && _data[stop - 1] == '\r')
        {
            stop--;
        }
        Position = found + EndStream.Length;
        return new PdfStream(_data[start..stop], dictionary);
    }

    private long DeclaredLength(PdfDictionary dictionary)
    {
        PdfObject? length = dictionary.Get("Length");
        if (length is PdfReference reference && _resolve is not null)
        {
            length = _resolve(reference);
        }
        return length is PdfInteger integer ? integer.Value : -1;
    }

    internal static int IndexOf(byte[] haystack, byte[] needle, int from) => IndexOf(haystack, needle, from, haystack.Length);

    /// <summary>The first occurrence of <paramref name="needle"/> that lies wholly before <paramref name="to"/>.</summary>
    internal static int IndexOf(byte[] haystack, byte[] needle, int from, int to)
    {
        to = Math.Min(to, haystack.Length);
        if (from < 0)
        {
            from = 0;
        }
        if (from > to)
        {
            return -1;
        }
        int found = haystack.AsSpan(from, to - from).IndexOf(needle);
        return found < 0 ? -1 : from + found;
    }

    internal static int LastIndexOf(byte[] haystack, byte[] needle, int from)
    {
        if (from < 0)
        {
            from = 0;
        }
        int found = haystack.AsSpan(from).LastIndexOf(needle);
        return found < 0 ? -1 : from + found;
    }
}
