using System.Globalization;
using System.Text;

namespace PdfLib;

/// <summary>A small XML parser (XML 1.0), for the formats that are read: SVG and XFDF.</summary>
/// <remarks>
/// Written for untrusted input: no DTD is read, so none can define entities, and nothing outside the
/// document is; only the predefined entities and character references are replaced; elements nest at
/// most <see cref="MaxDepth"/> deep; and it takes time in step with the length of the text. Names are
/// read without their namespace prefix, and attributes with one are left out, except <c>href</c>.
/// </remarks>
internal static class Xml
{
    /// <summary>The deepest that elements may nest.</summary>
    internal const int MaxDepth = 128;

    internal const string Ws = " \t\n\r";
    internal const string Hex = "0123456789abcdefABCDEF";

    internal static string Lower(string text)
    {
        StringBuilder? sb = null;
        for (int i = 0; i < text.Length; i++)
        {
            char c = text[i];
            if (c is >= 'A' and <= 'Z')
            {
                sb ??= new StringBuilder(text);
                sb[i] = (char)(c + 32);
            }
        }
        return sb?.ToString() ?? text;
    }

    internal static string Strip(string text, string chars = Ws)
    {
        int start = 0;
        int end = text.Length;
        while (start < end && chars.Contains(text[start]))
        {
            start++;
        }
        while (end > start && chars.Contains(text[end - 1]))
        {
            end--;
        }
        return text[start..end];
    }

    internal static List<string> Words(string text) => text.Split(' ').Where(p => p.Length > 0).ToList();

    internal static bool IsWs(char c) => c is ' ' or '\t' or '\n' or '\r';

    internal static int Find(string text, string value, int from = 0) => text.IndexOf(value, from, StringComparison.Ordinal);

    private static ArgumentException Error(string what, string message) => new($"{what} is not well-formed: {message}");

    internal sealed class Node
    {
        internal readonly string Name;
        internal readonly Dictionary<string, string> Attrs = new(StringComparer.Ordinal);
        internal readonly List<KeyValuePair<string, string>> AttrList = new(); // in document order
        internal readonly List<object> Children = new(); // elements and text, in order
        internal readonly List<Node> Kids = new(); // the elements alone
        internal Node? Parent;
        internal int Index; // in document order, from 0

        internal Node(string name) => Name = name;

        /// <summary>The names in its class attribute, each once, in order.</summary>
        internal List<string> Classes => _classes ??= Words(Attr("class", "")).Distinct(StringComparer.Ordinal).ToList();

        internal bool HasClasses(List<string> names) =>
            names.TrueForAll((_classSet ??= new HashSet<string>(Classes, StringComparer.Ordinal)).Contains);

        private List<string>? _classes;
        private HashSet<string>? _classSet;

        internal void Add(string key, string value)
        {
            Attrs[key] = value;
            AttrList.Add(new(key, value));
        }

        internal string Text() => string.Concat(Children.OfType<string>());

        internal string Attr(string key, string fallback) => Attrs.TryGetValue(key, out string? v) ? v : fallback;

        internal string? Get(string key) => Attrs.TryGetValue(key, out string? v) ? v : null;
    }

    private static string Decode(byte[] data, Encoding encoding, int offset, string what)
    {
        try
        {
            return encoding.GetString(data, offset, data.Length - offset);
        }
        catch (DecoderFallbackException)
        {
            throw new ArgumentException($"{what} is not valid UTF-8 or UTF-16");
        }
    }

    private static bool StartsWith(byte[] data, params int[] prefix) =>
        data.Length >= prefix.Length && prefix.Select((b, i) => data[i] == b).All(x => x);

    /// <summary>The text of a document; <paramref name="what"/> is what error messages call it.</summary>
    internal static string Decode(byte[] data, string what)
    {
        var utf8 = new UTF8Encoding(false, true);
        if (StartsWith(data, 0xEF, 0xBB, 0xBF))
        {
            return Decode(data, utf8, 3, what);
        }
        if (StartsWith(data, 0xFE, 0xFF))
        {
            return Decode(data, new UnicodeEncoding(true, false, true), 2, what);
        }
        if (StartsWith(data, 0xFF, 0xFE))
        {
            return Decode(data, new UnicodeEncoding(false, false, true), 2, what);
        }
        if (StartsWith(data, '<', '?', 'x', 'm', 'l'))
        {
            int end = Parser.IndexOf(data, new[] { (byte)'?', (byte)'>' }, 0);
            string declaration = Lower(Encoding.Latin1.GetString(data, 0, Math.Max(end, 0)));
            foreach (string quote in new[] { "\"", "'" })
            {
                int at = Find(declaration, "encoding=" + quote);
                if (at >= 0)
                {
                    int close = Find(declaration, quote, at + 10);
                    string name = declaration[(at + 10)..(close >= 0 ? close : declaration.Length)];
                    if (name is "iso-8859-1" or "latin1" or "latin-1" or "us-ascii" or "ascii")
                    {
                        return Encoding.Latin1.GetString(data);
                    }
                    if (name is not ("utf-8" or "utf8"))
                    {
                        throw new ArgumentException($"{what}'s encoding '{name}' is not supported: use UTF-8");
                    }
                }
            }
        }
        return Decode(data, utf8, 0, what);
    }

    private static string? Predefined(string name) => name switch
    {
        "lt" => "<",
        "gt" => ">",
        "amp" => "&",
        "quot" => "\"",
        "apos" => "'",
        _ => null,
    };

    /// <summary>Replaces the predefined entities and character references; anything else is left as it is.</summary>
    internal static string Entities(string text)
    {
        if (!text.Contains('&'))
        {
            return text;
        }
        var sb = new StringBuilder();
        int pos = 0;
        while (true)
        {
            int at = text.IndexOf('&', pos);
            if (at < 0)
            {
                sb.Append(text, pos, text.Length - pos);
                return sb.ToString();
            }
            sb.Append(text, pos, at - pos);
            int end = text.IndexOf(';', at, Math.Min(13, text.Length - at));
            string name = end > 0 ? text[(at + 1)..end] : "";
            string? value = Predefined(name);
            if (value is null && name.Length > 1 && name[0] == '#')
            {
                bool hexadecimal = name[1] is 'x' or 'X';
                string digits = hexadecimal ? name[2..] : name[1..];
                if (digits.Length > 0 && digits.All(c => (hexadecimal ? Hex : "0123456789").Contains(c)))
                {
                    long code = hexadecimal ? Convert.ToInt64(digits, 16) : long.Parse(digits, CultureInfo.InvariantCulture);
                    if (code > 0 && code <= 0x10FFFF && !(code >= 0xD800 && code <= 0xDFFF))
                    {
                        value = char.ConvertFromUtf32((int)code);
                    }
                }
            }
            if (value is null)
            {
                sb.Append('&');
                pos = at + 1;
            }
            else
            {
                sb.Append(value);
                pos = end + 1;
            }
        }
    }

    private static string LocalName(string name) => name[(name.LastIndexOf(':') + 1)..];

    /// <summary>The document element, read by a small XML parser; <paramref name="what"/> is what error messages call the document.</summary>
    internal static Node Parse(string text, string what)
    {
        int count = 0;
        var stack = new List<Node>();
        Node? root = null;
        int pos = 0;
        int n = text.Length;
        while (pos < n)
        {
            int lt = text.IndexOf('<', pos);
            if (lt < 0)
            {
                lt = n;
            }
            if (lt > pos)
            {
                if (stack.Count > 0)
                {
                    stack[^1].Children.Add(Entities(text[pos..lt]));
                }
                pos = lt;
                continue;
            }
            if (string.CompareOrdinal(text, pos, "<?", 0, 2) == 0)
            {
                int end = Find(text, "?>", pos);
                if (end < 0)
                {
                    throw Error(what, "an unclosed processing instruction");
                }
                pos = end + 2;
            }
            else if (string.CompareOrdinal(text, pos, "<!--", 0, 4) == 0)
            {
                int end = Find(text, "-->", pos + 4);
                if (end < 0)
                {
                    throw Error(what, "an unclosed comment");
                }
                pos = end + 3;
            }
            else if (string.CompareOrdinal(text, pos, "<![CDATA[", 0, 9) == 0)
            {
                int end = Find(text, "]]>", pos);
                if (end < 0)
                {
                    throw Error(what, "an unclosed CDATA section");
                }
                if (stack.Count > 0)
                {
                    stack[^1].Children.Add(text[(pos + 9)..end]);
                }
                pos = end + 3;
            }
            else if (string.CompareOrdinal(text, pos, "<!", 0, 2) == 0)
            {
                // A DOCTYPE: its internal subset is skipped, not read.
                int end = text.IndexOf('>', pos);
                int bracket = end < 0 ? -1 : text.IndexOf('[', pos, end - pos);
                if (bracket >= 0)
                {
                    int close = text.IndexOf(']', bracket);
                    end = close >= 0 ? text.IndexOf('>', close) : -1;
                }
                if (end < 0)
                {
                    throw Error(what, "an unclosed declaration");
                }
                pos = end + 1;
            }
            else if (string.CompareOrdinal(text, pos, "</", 0, 2) == 0)
            {
                int end = text.IndexOf('>', pos);
                if (end < 0)
                {
                    throw Error(what, "an unclosed end tag");
                }
                string name = Strip(text[(pos + 2)..end]);
                if (stack.Count == 0 || stack[^1].Name != LocalName(name))
                {
                    throw Error(what, $"</{name}> does not close the open element");
                }
                stack.RemoveAt(stack.Count - 1);
                pos = end + 1;
            }
            else
            {
                if (root is not null && stack.Count == 0)
                {
                    throw Error(what, "more than one document element");
                }
                Node node = StartTag(text, pos + 1, what, out bool empty, out pos);
                node.Index = count++;
                if (stack.Count > 0)
                {
                    stack[^1].Children.Add(node);
                    stack[^1].Kids.Add(node);
                    node.Parent = stack[^1];
                }
                else
                {
                    root = node;
                }
                if (!empty)
                {
                    if (stack.Count >= MaxDepth)
                    {
                        throw new ArgumentException($"{what} nests elements more than {MaxDepth} deep");
                    }
                    stack.Add(node);
                }
            }
        }
        if (root is null)
        {
            throw Error(what, "no document element");
        }
        if (stack.Count > 0)
        {
            throw Error(what, "the document ends inside an element");
        }
        return root;
    }

    private static Node StartTag(string text, int pos, string what, out bool empty, out int endPos)
    {
        int n = text.Length;
        int start = pos;
        while (pos < n && !IsWs(text[pos]) && text[pos] != '/' && text[pos] != '>')
        {
            pos++;
        }
        string name = text[start..pos];
        if (name.Length == 0)
        {
            throw Error(what, "a tag without a name");
        }
        var node = new Node(LocalName(name));
        while (true)
        {
            while (pos < n && IsWs(text[pos]))
            {
                pos++;
            }
            if (pos >= n)
            {
                throw Error(what, $"an unclosed <{name}> tag");
            }
            if (text[pos] == '>')
            {
                empty = false;
                endPos = pos + 1;
                return node;
            }
            if (pos + 1 < n && text[pos] == '/' && text[pos + 1] == '>')
            {
                empty = true;
                endPos = pos + 2;
                return node;
            }
            start = pos;
            while (pos < n && !IsWs(text[pos]) && text[pos] is not ('=' or '/' or '>'))
            {
                pos++;
            }
            string key = text[start..pos];
            while (pos < n && IsWs(text[pos]))
            {
                pos++;
            }
            if (key.Length == 0 || pos >= n || text[pos] != '=')
            {
                throw Error(what, $"an attribute without a value in <{name}>");
            }
            pos++;
            while (pos < n && IsWs(text[pos]))
            {
                pos++;
            }
            if (pos >= n || text[pos] is not ('"' or '\''))
            {
                throw Error(what, $"an unquoted attribute in <{name}>");
            }
            int end = text.IndexOf(text[pos], pos + 1);
            if (end < 0)
            {
                throw Error(what, $"an unclosed attribute in <{name}>");
            }
            string value = Entities(text[(pos + 1)..end].Replace('\t', ' ').Replace('\n', ' ').Replace('\r', ' '));
            pos = end + 1;
            int colon = key.IndexOf(':');
            if (colon < 0)
            {
                if (!node.Attrs.ContainsKey(key))
                {
                    node.Add(key, value);
                }
            }
            else if (key[(colon + 1)..] == "href" && !node.Attrs.ContainsKey("href"))
            {
                node.Add("href", value); // xlink:href
            }
        }
    }
}
