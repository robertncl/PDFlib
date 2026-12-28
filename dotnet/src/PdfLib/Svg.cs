using System.Globalization;
using System.Text;

namespace PdfLib;

/// <summary>
/// An SVG document (Scalable Vector Graphics 1.1, with some of SVG 2), read once and drawn with
/// <see cref="Page.DrawSvg"/> as often as needed, as vector graphics.
/// </summary>
/// <remarks>
/// <para>What is drawn: the shapes (<c>rect</c>, <c>circle</c>, <c>ellipse</c>, <c>line</c>,
/// <c>polyline</c>, <c>polygon</c> and <c>path</c>, arcs included); groups, nested <c>svg</c>
/// elements, <c>symbol</c> and <c>use</c>; <c>transform</c>; <c>viewBox</c> and
/// <c>preserveAspectRatio</c>; fill and stroke as colors (every CSS form, named colors included),
/// linear and radial gradients and <c>currentColor</c>; <c>fill-rule</c>, stroke width, caps, joins
/// and dashes; <c>opacity</c>, <c>fill-opacity</c> and <c>stroke-opacity</c>; <c>clip-path</c> made
/// of shapes; <c>display</c> and <c>visibility</c>; <c>text</c> and <c>tspan</c> in the standard
/// fonts with <c>text-anchor</c>; and <c>image</c> with a <c>data:</c> URI. Styles come from
/// presentation attributes, <c>style</c> attributes and <c>&lt;style&gt;</c> sheets with type, class
/// and id selectors.</para>
/// <para>Not drawn: filters, masks, patterns, markers, <c>textPath</c>, and images that are not
/// <c>data:</c> URIs (nothing is read from files or the network). Text runs use their first
/// <c>x</c> and <c>y</c> only; <c>opacity</c> on a group applies to each thing in it; gradients
/// spread as <c>pad</c> and ignore <c>stop-opacity</c>; text a standard font cannot show is drawn
/// with <c>?</c> in its place.</para>
/// <para>Untrusted input: the XML parser reads no DTD and expands no entities but the five
/// predefined ones and character references; nesting is limited to <see cref="MaxDepth"/>, chains
/// of <c>use</c> to <see cref="MaxUseDepth"/>, and the work of drawing to <see cref="MaxWork"/>,
/// checked when the SVG is read. A <c>use</c> of itself or of an element it is in draws nothing.
/// Python, Java and .NET draw the same bytes.</para>
/// </remarks>
public sealed class Svg
{
    /// <summary>The deepest element nesting read, and drawn (<c>use</c> included).</summary>
    public const int MaxDepth = 128;

    /// <summary>The longest chain of <c>use</c> elements followed.</summary>
    public const int MaxUseDepth = 32;

    /// <summary>The most work one drawing may take: elements, characters of attributes and text, and style rules tried.</summary>
    public const long MaxWork = 50_000_000L;

    private static readonly double[] Identity = { 1, 0, 0, 1, 0, 0 };
    private static readonly double Kappa = 4 * (Math.Sqrt(2) - 1) / 3;
    private const string Ws = " \t\n\r";
    private const string Hex = "0123456789abcdefABCDEF";

    private const string NamedText =
        "aliceblue:f0f8ff antiquewhite:faebd7 aqua:00ffff aquamarine:7fffd4 azure:f0ffff beige:f5f5dc "
        + "bisque:ffe4c4 black:000000 blanchedalmond:ffebcd blue:0000ff blueviolet:8a2be2 brown:a52a2a "
        + "burlywood:deb887 cadetblue:5f9ea0 chartreuse:7fff00 chocolate:d2691e coral:ff7f50 "
        + "cornflowerblue:6495ed cornsilk:fff8dc crimson:dc143c cyan:00ffff darkblue:00008b darkcyan:008b8b "
        + "darkgoldenrod:b8860b darkgray:a9a9a9 darkgreen:006400 darkgrey:a9a9a9 darkkhaki:bdb76b "
        + "darkmagenta:8b008b darkolivegreen:556b2f darkorange:ff8c00 darkorchid:9932cc darkred:8b0000 "
        + "darksalmon:e9967a darkseagreen:8fbc8f darkslateblue:483d8b darkslategray:2f4f4f "
        + "darkslategrey:2f4f4f darkturquoise:00ced1 darkviolet:9400d3 deeppink:ff1493 deepskyblue:00bfff "
        + "dimgray:696969 dimgrey:696969 dodgerblue:1e90ff firebrick:b22222 floralwhite:fffaf0 "
        + "forestgreen:228b22 fuchsia:ff00ff gainsboro:dcdcdc ghostwhite:f8f8ff gold:ffd700 goldenrod:daa520 "
        + "gray:808080 green:008000 greenyellow:adff2f grey:808080 honeydew:f0fff0 hotpink:ff69b4 "
        + "indianred:cd5c5c indigo:4b0082 ivory:fffff0 khaki:f0e68c lavender:e6e6fa lavenderblush:fff0f5 "
        + "lawngreen:7cfc00 lemonchiffon:fffacd lightblue:add8e6 lightcoral:f08080 lightcyan:e0ffff "
        + "lightgoldenrodyellow:fafad2 lightgray:d3d3d3 lightgreen:90ee90 lightgrey:d3d3d3 lightpink:ffb6c1 "
        + "lightsalmon:ffa07a lightseagreen:20b2aa lightskyblue:87cefa lightslategray:778899 "
        + "lightslategrey:778899 lightsteelblue:b0c4de lightyellow:ffffe0 lime:00ff00 limegreen:32cd32 "
        + "linen:faf0e6 magenta:ff00ff maroon:800000 mediumaquamarine:66cdaa mediumblue:0000cd "
        + "mediumorchid:ba55d3 mediumpurple:9370db mediumseagreen:3cb371 mediumslateblue:7b68ee "
        + "mediumspringgreen:00fa9a mediumturquoise:48d1cc mediumvioletred:c71585 midnightblue:191970 "
        + "mintcream:f5fffa mistyrose:ffe4e1 moccasin:ffe4b5 navajowhite:ffdead navy:000080 oldlace:fdf5e6 "
        + "olive:808000 olivedrab:6b8e23 orange:ffa500 orangered:ff4500 orchid:da70d6 palegoldenrod:eee8aa "
        + "palegreen:98fb98 paleturquoise:afeeee palevioletred:db7093 papayawhip:ffefd5 peachpuff:ffdab9 "
        + "peru:cd853f pink:ffc0cb plum:dda0dd powderblue:b0e0e6 purple:800080 rebeccapurple:663399 "
        + "red:ff0000 rosybrown:bc8f8f royalblue:4169e1 saddlebrown:8b4513 salmon:fa8072 sandybrown:f4a460 "
        + "seagreen:2e8b57 seashell:fff5ee sienna:a0522d silver:c0c0c0 skyblue:87ceeb slateblue:6a5acd "
        + "slategray:708090 slategrey:708090 snow:fffafa springgreen:00ff7f steelblue:4682b4 tan:d2b48c "
        + "teal:008080 thistle:d8bfd8 tomato:ff6347 turquoise:40e0d0 violet:ee82ee wheat:f5deb3 "
        + "white:ffffff whitesmoke:f5f5f5 yellow:ffff00 yellowgreen:9acd32";

    private static readonly Dictionary<string, string> Named = NamedText.Split(' ')
        .ToDictionary(e => e[..e.IndexOf(':')], e => e[(e.IndexOf(':') + 1)..], StringComparer.Ordinal);

    private static readonly HashSet<string> Properties = new(StringComparer.Ordinal)
    {
        "fill", "fill-opacity", "fill-rule", "stroke", "stroke-width", "stroke-opacity", "stroke-linecap",
        "stroke-linejoin", "stroke-dasharray", "stroke-dashoffset", "opacity", "display", "visibility", "color",
        "font-family", "font-size", "font-weight", "font-style", "text-anchor", "clip-path", "clip-rule",
        "stop-color", "stop-opacity",
    };

    private static readonly HashSet<string> Inherited = new(StringComparer.Ordinal)
    {
        "fill", "fill-opacity", "fill-rule", "stroke", "stroke-opacity", "stroke-linecap", "stroke-linejoin",
        "visibility", "color", "font-family", "font-weight", "font-style", "text-anchor", "clip-rule",
    };

    private static readonly Dictionary<string, double> FontSizes = new(StringComparer.Ordinal)
    {
        ["xx-small"] = 9.0, ["x-small"] = 10.0, ["small"] = 13.0, ["medium"] = 16.0, ["large"] = 18.0,
        ["x-large"] = 24.0, ["xx-large"] = 32.0,
    };

    private static readonly Dictionary<string, double> Units = new(StringComparer.Ordinal)
    {
        [""] = 1.0, ["px"] = 1.0, ["pt"] = 4.0 / 3, ["pc"] = 16.0, ["mm"] = 96 / 25.4, ["cm"] = 96 / 2.54, ["in"] = 96.0,
    };

    private static readonly Dictionary<char, int> PathArgs = new()
    {
        ['M'] = 2, ['L'] = 2, ['H'] = 1, ['V'] = 1, ['C'] = 6, ['S'] = 4, ['Q'] = 4, ['T'] = 2, ['A'] = 7,
    };

    private static readonly HashSet<string> Shapes = new(StringComparer.Ordinal)
    {
        "rect", "circle", "ellipse", "line", "polyline", "polygon", "path",
    };

    // What is drawn where it is; everything else (defs, symbol, gradients, clipPath, style...) only where it is used.
    private static readonly HashSet<string> Drawn = new(StringComparer.Ordinal)
    {
        "g", "a", "switch", "svg", "use", "text", "image", "rect", "circle", "ellipse", "line", "polyline", "polygon", "path",
    };

    private static readonly HashSet<string> Hidden = new(StringComparer.Ordinal) { "hidden", "collapse" };

    // -- small helpers -------------------------------------------------------------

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

    private static List<string> Words(string text) => text.Split(' ').Where(p => p.Length > 0).ToList();

    private static ArgumentException Error(string message) => new($"the SVG is not well-formed: {message}");

    private static bool Finite(params double[] values) => values.All(double.IsFinite);

    private static bool IsWs(char c) => c is ' ' or '\t' or '\n' or '\r';

    private static bool Starts(string text, string prefix) => text.StartsWith(prefix, StringComparison.Ordinal);

    private static bool Ends(string text, string suffix) => text.EndsWith(suffix, StringComparison.Ordinal);

    private static int Find(string text, string value, int from = 0) => text.IndexOf(value, from, StringComparison.Ordinal);

    /// <summary>The number of code points, a surrogate pair being one.</summary>
    private static long CodePoints(string text)
    {
        long count = text.Length;
        for (int i = 0; i + 1 < text.Length; i++)
        {
            if (char.IsSurrogatePair(text[i], text[i + 1]))
            {
                count--;
                i++;
            }
        }
        return count;
    }

    // -- XML -----------------------------------------------------------------------

    internal sealed class Node
    {
        internal readonly string Name;
        internal readonly Dictionary<string, string> Attrs = new(StringComparer.Ordinal);
        internal readonly List<KeyValuePair<string, string>> AttrList = new(); // in document order
        internal readonly List<object> Children = new(); // elements and text, in order
        internal readonly List<Node> Kids = new(); // the elements alone
        internal Node? Parent;
        internal int Index;
        internal bool BadUse;
        internal bool ImageRead;
        internal Image? Image;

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

    private static string Decode(byte[] data, Encoding encoding, int offset)
    {
        try
        {
            return encoding.GetString(data, offset, data.Length - offset);
        }
        catch (DecoderFallbackException)
        {
            throw new ArgumentException("the SVG is not valid UTF-8 or UTF-16");
        }
    }

    private static bool StartsWith(byte[] data, params int[] prefix) =>
        data.Length >= prefix.Length && prefix.Select((b, i) => data[i] == b).All(x => x);

    internal static string DecodeBytes(byte[] data)
    {
        var utf8 = new UTF8Encoding(false, true);
        if (StartsWith(data, 0xEF, 0xBB, 0xBF))
        {
            return Decode(data, utf8, 3);
        }
        if (StartsWith(data, 0xFE, 0xFF))
        {
            return Decode(data, new UnicodeEncoding(true, false, true), 2);
        }
        if (StartsWith(data, 0xFF, 0xFE))
        {
            return Decode(data, new UnicodeEncoding(false, false, true), 2);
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
                        throw new ArgumentException($"the SVG's encoding '{name}' is not supported: use UTF-8");
                    }
                }
            }
        }
        return Decode(data, utf8, 0);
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

    private static Node ParseXml(string text, List<Node> all)
    {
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
                    throw Error("an unclosed processing instruction");
                }
                pos = end + 2;
            }
            else if (string.CompareOrdinal(text, pos, "<!--", 0, 4) == 0)
            {
                int end = Find(text, "-->", pos + 4);
                if (end < 0)
                {
                    throw Error("an unclosed comment");
                }
                pos = end + 3;
            }
            else if (string.CompareOrdinal(text, pos, "<![CDATA[", 0, 9) == 0)
            {
                int end = Find(text, "]]>", pos);
                if (end < 0)
                {
                    throw Error("an unclosed CDATA section");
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
                    throw Error("an unclosed declaration");
                }
                pos = end + 1;
            }
            else if (string.CompareOrdinal(text, pos, "</", 0, 2) == 0)
            {
                int end = text.IndexOf('>', pos);
                if (end < 0)
                {
                    throw Error("an unclosed end tag");
                }
                string name = Strip(text[(pos + 2)..end]);
                if (stack.Count == 0 || stack[^1].Name != LocalName(name))
                {
                    throw Error($"</{name}> does not close the open element");
                }
                stack.RemoveAt(stack.Count - 1);
                pos = end + 1;
            }
            else
            {
                if (root is not null && stack.Count == 0)
                {
                    throw Error("more than one document element");
                }
                Node node = StartTag(text, pos + 1, out bool empty, out pos);
                node.Index = all.Count;
                all.Add(node);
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
                        throw new ArgumentException($"the SVG nests elements more than {MaxDepth} deep");
                    }
                    stack.Add(node);
                }
            }
        }
        if (root is null)
        {
            throw Error("no document element");
        }
        if (stack.Count > 0)
        {
            throw Error("the document ends inside an element");
        }
        if (root.Name != "svg")
        {
            throw new ArgumentException($"the document element is <{root.Name}>, not <svg>");
        }
        return root;
    }

    private static Node StartTag(string text, int pos, out bool empty, out int endPos)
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
            throw Error("a tag without a name");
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
                throw Error($"an unclosed <{name}> tag");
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
                throw Error($"an attribute without a value in <{name}>");
            }
            pos++;
            while (pos < n && IsWs(text[pos]))
            {
                pos++;
            }
            if (pos >= n || text[pos] is not ('"' or '\''))
            {
                throw Error($"an unquoted attribute in <{name}>");
            }
            int end = text.IndexOf(text[pos], pos + 1);
            if (end < 0)
            {
                throw Error($"an unclosed attribute in <{name}>");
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

    // -- numbers, lengths and colors -------------------------------------------------

    /// <summary>A number at <paramref name="pos"/> and where it ends; null if there is none.</summary>
    internal static (double Value, int End)? ScanNumber(string s, int pos)
    {
        int n = s.Length;
        int i = pos;
        if (i < n && s[i] is '+' or '-')
        {
            i++;
        }
        int start = i;
        while (i < n && s[i] is >= '0' and <= '9')
        {
            i++;
        }
        int digits = i - start;
        if (i < n && s[i] == '.')
        {
            int j = i + 1;
            while (j < n && s[j] is >= '0' and <= '9')
            {
                j++;
            }
            if (digits == 0 && j == i + 1)
            {
                return null;
            }
            i = j;
        }
        else if (digits == 0)
        {
            return null;
        }
        if (i < n && s[i] is 'e' or 'E')
        {
            int j = i + 1;
            if (j < n && s[j] is '+' or '-')
            {
                j++;
            }
            int k = j;
            while (k < n && s[k] is >= '0' and <= '9')
            {
                k++;
            }
            if (k > j)
            {
                i = k;
            }
        }
        double value = double.Parse(s.AsSpan(pos, i - pos), NumberStyles.Float, CultureInfo.InvariantCulture);
        if (!double.IsFinite(value))
        {
            return null;
        }
        return (value, i);
    }

    /// <summary>Skips white space and at most one comma.</summary>
    private static int Skip(string s, int pos)
    {
        int n = s.Length;
        while (pos < n && IsWs(s[pos]))
        {
            pos++;
        }
        if (pos < n && s[pos] == ',')
        {
            pos++;
            while (pos < n && IsWs(s[pos]))
            {
                pos++;
            }
        }
        return pos;
    }

    /// <summary>A list of numbers separated by white space or commas; null if malformed.</summary>
    internal static List<double>? Numbers(string s)
    {
        var result = new List<double>();
        int pos = Skip(s, 0);
        while (pos < s.Length)
        {
            if (ScanNumber(s, pos) is not { } scanned)
            {
                return null;
            }
            result.Add(scanned.Value);
            pos = Skip(s, scanned.End);
        }
        return result;
    }

    private static (double Number, string Unit)? LengthUnit(string value)
    {
        string v = Strip(value);
        if (ScanNumber(v, 0) is not { } scanned)
        {
            return null;
        }
        string unit = Lower(v[scanned.End..]);
        if (!Units.ContainsKey(unit) && unit is not ("em" or "ex" or "%"))
        {
            return null;
        }
        return (scanned.Value, unit);
    }

    private static double Opacity(string? value)
    {
        if (value is null)
        {
            return 1.0;
        }
        string v = Strip(value);
        var scanned = ScanNumber(v, 0);
        if (scanned is null || scanned.Value.End != v.Length && v[scanned.Value.End..] != "%")
        {
            return 1.0;
        }
        double number = Ends(v, "%") ? scanned.Value.Value / 100 : scanned.Value.Value;
        return Math.Min(1.0, Math.Max(0.0, number));
    }

    private static double Hue(double h, double m1, double m2)
    {
        h = h - Math.Floor(h);
        if (h * 6 < 1)
        {
            return m1 + (m2 - m1) * h * 6;
        }
        if (h * 2 < 1)
        {
            return m2;
        }
        if (h * 3 < 2)
        {
            return m1 + (m2 - m1) * (2.0 / 3 - h) * 6;
        }
        return m1;
    }

    /// <summary>A CSS color as red, green, blue and alpha, each from 0 to 1; null if it is not one.</summary>
    internal static double[]? ParseColor(string value)
    {
        string v = Lower(Strip(value));
        if (v == "transparent")
        {
            return new[] { 0.0, 0, 0, 0 };
        }
        if (Named.TryGetValue(v, out string? hex))
        {
            v = "#" + hex;
        }
        if (Starts(v, "#"))
        {
            string h = v[1..];
            if (h.Length == 0 || !h.All(c => Hex.Contains(c)))
            {
                return null;
            }
            int[] parts;
            if (h.Length is 3 or 4)
            {
                parts = h.Select(c => Convert.ToInt32(c.ToString(), 16) * 17).ToArray();
            }
            else if (h.Length is 6 or 8)
            {
                parts = Enumerable.Range(0, h.Length / 2).Select(i => Convert.ToInt32(h.Substring(2 * i, 2), 16)).ToArray();
            }
            else
            {
                return null;
            }
            double alpha = parts.Length == 4 ? parts[3] / 255.0 : 1.0;
            return new[] { parts[0] / 255.0, parts[1] / 255.0, parts[2] / 255.0, alpha };
        }
        foreach (string function in new[] { "rgba(", "rgb(", "hsla(", "hsl(" })
        {
            if (Starts(v, function) && Ends(v, ")"))
            {
                string inner = v[function.Length..^1].Replace(',', ' ').Replace('/', ' ');
                List<string> parts = Words(inner);
                if (parts.Count is not (3 or 4))
                {
                    return null;
                }
                var numbers = new double[parts.Count];
                var percents = new bool[parts.Count];
                for (int i = 0; i < parts.Count; i++)
                {
                    string part = parts[i];
                    bool percent = Ends(part, "%");
                    string text = percent ? part[..^1] : part;
                    if (Starts(function, "hsl") && i == 0 && Ends(text, "deg"))
                    {
                        text = text[..^3];
                    }
                    var scanned = ScanNumber(text, 0);
                    if (scanned is null || scanned.Value.End != text.Length)
                    {
                        return null;
                    }
                    numbers[i] = scanned.Value.Value;
                    percents[i] = percent;
                }
                double alpha = 1.0;
                if (numbers.Length == 4)
                {
                    alpha = Math.Min(1.0, Math.Max(0.0, percents[3] ? numbers[3] / 100 : numbers[3]));
                }
                if (Starts(function, "rgb"))
                {
                    var rgb = new double[4];
                    for (int i = 0; i < 3; i++)
                    {
                        rgb[i] = Math.Min(255.0, Math.Max(0.0, percents[i] ? numbers[i] * 255 / 100 : numbers[i])) / 255;
                    }
                    rgb[3] = alpha;
                    return rgb;
                }
                double hue = numbers[0] / 360;
                double s = Math.Min(1.0, Math.Max(0.0, numbers[1] / 100));
                double lightness = Math.Min(1.0, Math.Max(0.0, numbers[2] / 100));
                double m2 = lightness <= 0.5 ? lightness * (s + 1) : lightness + s - lightness * s;
                double m1 = lightness * 2 - m2;
                return new[] { Hue(hue + 1.0 / 3, m1, m2), Hue(hue, m1, m2), Hue(hue - 1.0 / 3, m1, m2), alpha };
            }
        }
        return null;
    }

    // Sine, cosine and arc tangent from + - * / and square roots alone, which every language
    // rounds the same way, so that arcs and rotations are the same bytes everywhere
    // (library trigonometry may differ in its last bit). Taylor series, after reduction.
    private const double PiO2Hi = 1.5707963267948966; // pi/2 as a double, and what it leaves out
    private const double PiO2Lo = 6.123233995736766e-17;

    private static readonly double[] SinTerms =
    {
        -0.16666666666666666, 0.008333333333333333, -0.0001984126984126984, 2.7557319223985893e-06,
        -2.505210838544172e-08, 1.6059043836821613e-10, -7.647163731819816e-13, 2.8114572543455206e-15,
        -8.22063524662433e-18,
    }; // (-1)^n / (2n+1)!

    private static readonly double[] CosTerms =
    {
        -0.5, 0.041666666666666664, -0.001388888888888889, 2.48015873015873e-05, -2.755731922398589e-07,
        2.08767569878681e-09, -1.1470745597729725e-11, 4.779477332387385e-14, -1.5619206968586225e-16,
    }; // (-1)^n / (2n)!

    private static readonly double[] AtanTerms = Enumerable.Range(1, 12).Select(n => (n % 2 == 0 ? 1.0 : -1.0) / (2 * n + 1)).ToArray();
    private const double TanPiO8 = 0.41421356237309503;

    /// <summary>The sine and cosine of a finite angle in radians.</summary>
    internal static (double Sin, double Cos) SinCos(double x)
    {
        double k = Math.Floor(x / PiO2Hi + 0.5);
        double r = (x - k * PiO2Hi) - k * PiO2Lo;
        double z = r * r;
        double ps = SinTerms[8];
        double pc = CosTerms[8];
        for (int i = 7; i >= 0; i--)
        {
            ps = ps * z + SinTerms[i];
            pc = pc * z + CosTerms[i];
        }
        double sin = r + r * z * ps;
        double cos = 1.0 + z * pc;
        long quadrant = (((long)k % 4) + 4) % 4;
        return quadrant switch
        {
            0 => (sin, cos),
            1 => (cos, -sin),
            2 => (-sin, -cos),
            _ => (-cos, sin),
        };
    }

    /// <summary>The arc tangent of t, from 0 to 1.</summary>
    private static double Atan(double t)
    {
        double baseAngle = 0.0;
        if (t > TanPiO8)
        {
            baseAngle = Math.PI / 4;
            t = (t - 1) / (t + 1);
        }
        double u = t / (1 + Math.Sqrt(1 + t * t)); // half the angle
        double z = u * u;
        double p = AtanTerms[11];
        for (int i = 10; i >= 0; i--)
        {
            p = p * z + AtanTerms[i];
        }
        return baseAngle + 2 * (u + u * z * p);
    }

    internal static double Atan2(double y, double x)
    {
        if (x == 0 && y == 0)
        {
            return 0.0;
        }
        double ax = Math.Abs(x);
        double ay = Math.Abs(y);
        double a = ay <= ax ? Atan(ay / ax) : Math.PI / 2 - Atan(ax / ay);
        if (x < 0)
        {
            a = Math.PI - a;
        }
        return y < 0 ? -a : a;
    }

    /// <summary>The cosine and sine of an angle in degrees, exact at multiples of 90.</summary>
    private static (double Cos, double Sin) Angle(double degrees)
    {
        double d = degrees % 360; // exact, like fmod
        if (d < 0)
        {
            d += 360;
        }
        if (d >= 360)
        {
            d -= 360;
        }
        if (d % 90 == 0)
        {
            return ((int)d / 90) switch
            {
                0 => (1.0, 0.0),
                1 => (0.0, 1.0),
                2 => (-1.0, 0.0),
                _ => (0.0, -1.0),
            };
        }
        var (sin, cos) = SinCos(d * (Math.PI / 180));
        return (cos, sin);
    }

    /// <summary>The matrix m × n: transforming by m, then by n.</summary>
    internal static double[] Multiply(double[] m, double[] n) => new[]
    {
        m[0] * n[0] + m[1] * n[2], m[0] * n[1] + m[1] * n[3],
        m[2] * n[0] + m[3] * n[2], m[2] * n[1] + m[3] * n[3],
        m[4] * n[0] + m[5] * n[2] + n[4], m[4] * n[1] + m[5] * n[3] + n[5],
    };

    /// <summary>A <c>transform</c> attribute's matrix (SVG 1.1, 7.6); null if it is malformed.</summary>
    internal static double[]? ParseTransform(string s)
    {
        double[] result = Identity;
        int pos = Skip(s, 0);
        int n = s.Length;
        while (pos < n)
        {
            int start = pos;
            while (pos < n && s[pos] is >= 'a' and <= 'z' or >= 'A' and <= 'Z')
            {
                pos++;
            }
            string name = s[start..pos];
            while (pos < n && IsWs(s[pos]))
            {
                pos++;
            }
            if (pos >= n || s[pos] != '(')
            {
                return null;
            }
            int close = s.IndexOf(')', pos);
            if (close < 0)
            {
                return null;
            }
            List<double>? args = Numbers(s[(pos + 1)..close]);
            if (args is null)
            {
                return null;
            }
            pos = Skip(s, close + 1);
            int count = args.Count;
            double[] m;
            if (name == "matrix" && count == 6)
            {
                m = args.ToArray();
            }
            else if (name == "translate" && count is 1 or 2)
            {
                m = new[] { 1, 0, 0, 1, args[0], count == 2 ? args[1] : 0.0 };
            }
            else if (name == "scale" && count is 1 or 2)
            {
                m = new[] { args[0], 0, 0, count == 2 ? args[1] : args[0], 0, 0 };
            }
            else if (name == "rotate" && count is 1 or 3)
            {
                var (cos, sin) = Angle(args[0]);
                double cx = count == 3 ? args[1] : 0.0;
                double cy = count == 3 ? args[2] : 0.0;
                m = new[] { cos, sin, -sin, cos, cx - cos * cx + sin * cy, cy - sin * cx - cos * cy };
            }
            else if (name is "skewX" or "skewY" && count == 1)
            {
                var (cos, sin) = Angle(args[0]);
                if (cos == 0)
                {
                    return null;
                }
                double t = sin / cos;
                m = name == "skewX" ? new[] { 1, 0, t, 1, 0, 0 } : new[] { 1, t, 0, 1, 0, 0 };
            }
            else
            {
                return null;
            }
            result = Multiply(m, result);
        }
        return result;
    }

    internal static double[]? Invert(double[] m)
    {
        double det = m[0] * m[3] - m[1] * m[2];
        if (det == 0 || !double.IsFinite(det))
        {
            return null;
        }
        return new[]
        {
            m[3] / det, -m[1] / det, -m[2] / det, m[0] / det,
            (m[2] * m[5] - m[3] * m[4]) / det, (m[1] * m[4] - m[0] * m[5]) / det,
        };
    }

    private static bool IsIdentity(double[] m)
    {
        for (int i = 0; i < 6; i++)
        {
            if (m[i] != Identity[i])
            {
                return false;
            }
        }
        return true;
    }

    // -- paths ---------------------------------------------------------------------

    /// <summary>A path segment in absolute coordinates: 'M', 'L', 'C' or 'Z' with its points.</summary>
    internal sealed record Seg(char Kind, params double[] Pts);

    private static void Arc(List<Seg> path, double x1, double y1, double rx, double ry, double angleDegrees,
        bool large, bool sweep, double x2, double y2)
    {
        if (x1 == x2 && y1 == y2)
        {
            return;
        }
        rx = Math.Abs(rx);
        ry = Math.Abs(ry);
        if (rx == 0 || ry == 0)
        {
            path.Add(new Seg('L', x2, y2));
            return;
        }
        var (cos, sin) = Angle(angleDegrees);
        double dx = (x1 - x2) / 2;
        double dy = (y1 - y2) / 2;
        double x1p = cos * dx + sin * dy;
        double y1p = -sin * dx + cos * dy;
        double lam = (x1p / rx) * (x1p / rx) + (y1p / ry) * (y1p / ry);
        if (lam > 1)
        {
            double root = Math.Sqrt(lam);
            rx = rx * root;
            ry = ry * root;
        }
        double numerator = rx * rx * ry * ry - rx * rx * y1p * y1p - ry * ry * x1p * x1p;
        double denominator = rx * rx * y1p * y1p + ry * ry * x1p * x1p;
        double ratio = denominator > 0 ? numerator / denominator : 0.0;
        double coef = ratio > 0 ? Math.Sqrt(ratio) : 0.0; // NaN too gives 0
        if (large == sweep)
        {
            coef = -coef;
        }
        double cxp = coef * rx * y1p / ry;
        double cyp = -coef * ry * x1p / rx;
        double cx = cos * cxp - sin * cyp + (x1 + x2) / 2;
        double cy = sin * cxp + cos * cyp + (y1 + y2) / 2;
        double ux = (x1p - cxp) / rx;
        double uy = (y1p - cyp) / ry;
        double vx = (-x1p - cxp) / rx;
        double vy = (-y1p - cyp) / ry;
        if (!Finite(rx, ry, cx, cy, ux, uy, vx, vy))
        {
            path.Add(new Seg('L', x2, y2)); // too large or too small to draw as an arc
            return;
        }
        double theta = Atan2(uy, ux);
        double delta = Atan2(ux * vy - uy * vx, ux * vx + uy * vy);
        if (!Finite(theta, delta))
        {
            path.Add(new Seg('L', x2, y2));
            return;
        }
        if (!sweep && delta > 0)
        {
            delta -= 2 * Math.PI;
        }
        else if (sweep && delta < 0)
        {
            delta += 2 * Math.PI;
        }
        int count = (int)Math.Max(1, Math.Ceiling(Math.Abs(delta) / (Math.PI / 2) - 1e-9));
        double step = delta / count;
        var quarter = SinCos(step / 4);
        double t = 4.0 / 3 * (quarter.Sin / quarter.Cos);
        double a = theta;
        for (int i = 0; i < count; i++)
        {
            double b = theta + step * (i + 1);
            var (sinA, cosA) = SinCos(a);
            var (sinB, cosB) = SinCos(b);
            double e1x = cosA - t * sinA;
            double e1y = sinA + t * cosA;
            double e2x = cosB + t * sinB;
            double e2y = sinB - t * cosB;
            double p3x = i == count - 1 ? x2 : cx + rx * cos * cosB - ry * sin * sinB;
            double p3y = i == count - 1 ? y2 : cy + rx * sin * cosB + ry * cos * sinB;
            path.Add(new Seg('C', cx + rx * cos * e1x - ry * sin * e1y, cy + rx * sin * e1x + ry * cos * e1y,
                cx + rx * cos * e2x - ry * sin * e2y, cy + rx * sin * e2x + ry * cos * e2y, p3x, p3y));
            a = b;
        }
    }

    private static bool IsLetter(char c) => c is >= 'a' and <= 'z' or >= 'A' and <= 'Z';

    /// <summary>The segments of path data (SVG 1.1, 8.3), up to the first error.</summary>
    internal static List<Seg> PathData(string d)
    {
        var path = new List<Seg>();
        int n = d.Length;
        int pos = Skip(d, 0);
        char command = '\0';
        double x = 0, y = 0, startX = 0, startY = 0;
        double[]? lastControl = null;
        char lastKind = '\0';
        while (pos < n)
        {
            char ch = d[pos];
            if (IsLetter(ch))
            {
                char upperCh = char.ToUpperInvariant(ch);
                if (!PathArgs.ContainsKey(upperCh) && upperCh != 'Z')
                {
                    break;
                }
                command = ch;
                pos = Skip(d, pos + 1);
                if (upperCh == 'Z')
                {
                    if (path.Count > 0 && path[^1].Kind != 'Z') // closing again does nothing
                    {
                        path.Add(new Seg('Z'));
                    }
                    x = startX;
                    y = startY;
                    lastKind = '\0';
                    continue;
                }
            }
            else if (command is '\0' or 'Z' or 'z')
            {
                break;
            }
            char upper = char.ToUpperInvariant(command);
            if (path.Count == 0 && upper != 'M')
            {
                break;
            }
            int needed = PathArgs[upper];
            var args = new double[needed];
            int got = 0;
            for (int i = 0; i < needed; i++)
            {
                if (upper == 'A' && i is 3 or 4)
                {
                    if (pos < n && d[pos] is '0' or '1')
                    {
                        args[got++] = d[pos] - '0';
                        pos = Skip(d, pos + 1);
                        continue;
                    }
                    break;
                }
                if (ScanNumber(d, pos) is not { } scanned)
                {
                    break;
                }
                args[got++] = scanned.Value;
                pos = Skip(d, scanned.End);
            }
            if (got < needed)
            {
                break;
            }
            bool relative = command is >= 'a' and <= 'z';
            double ox = relative ? x : 0.0;
            double oy = relative ? y : 0.0;
            if (path.Count > 0 && path[^1].Kind == 'Z' && upper != 'M')
            {
                path.Add(new Seg('M', x, y));
            }
            char kind = upper;
            switch (upper)
            {
                case 'M':
                    x = ox + args[0];
                    y = oy + args[1];
                    startX = x;
                    startY = y;
                    path.Add(new Seg('M', x, y));
                    command = relative ? 'l' : 'L';
                    break;
                case 'L':
                    x = ox + args[0];
                    y = oy + args[1];
                    path.Add(new Seg('L', x, y));
                    break;
                case 'H':
                    x = (relative ? x : 0.0) + args[0];
                    path.Add(new Seg('L', x, y));
                    break;
                case 'V':
                    y = (relative ? y : 0.0) + args[0];
                    path.Add(new Seg('L', x, y));
                    break;
                case 'C':
                case 'S':
                {
                    double c1x, c1y;
                    int rest;
                    if (upper == 'C')
                    {
                        c1x = ox + args[0];
                        c1y = oy + args[1];
                        rest = 2;
                    }
                    else
                    {
                        if (lastKind == 'C' && lastControl is not null)
                        {
                            c1x = 2 * x - lastControl[0];
                            c1y = 2 * y - lastControl[1];
                        }
                        else
                        {
                            c1x = x;
                            c1y = y;
                        }
                        rest = 0;
                    }
                    double c2x = ox + args[rest];
                    double c2y = oy + args[rest + 1];
                    x = ox + args[rest + 2];
                    y = oy + args[rest + 3];
                    path.Add(new Seg('C', c1x, c1y, c2x, c2y, x, y));
                    lastControl = new[] { c2x, c2y };
                    kind = 'C';
                    break;
                }
                case 'Q':
                case 'T':
                {
                    double qx, qy, ex, ey;
                    if (upper == 'Q')
                    {
                        qx = ox + args[0];
                        qy = oy + args[1];
                        ex = ox + args[2];
                        ey = oy + args[3];
                    }
                    else
                    {
                        if (lastKind == 'Q' && lastControl is not null)
                        {
                            qx = 2 * x - lastControl[0];
                            qy = 2 * y - lastControl[1];
                        }
                        else
                        {
                            qx = x;
                            qy = y;
                        }
                        ex = ox + args[0];
                        ey = oy + args[1];
                    }
                    path.Add(new Seg('C', x + 2.0 / 3 * (qx - x), y + 2.0 / 3 * (qy - y),
                        ex + 2.0 / 3 * (qx - ex), ey + 2.0 / 3 * (qy - ey), ex, ey));
                    x = ex;
                    y = ey;
                    lastControl = new[] { qx, qy };
                    kind = 'Q';
                    break;
                }
                default: // A
                {
                    double ex = ox + args[5];
                    double ey = oy + args[6];
                    Arc(path, x, y, args[0], args[1], args[2], args[3] != 0, args[4] != 0, ex, ey);
                    x = ex;
                    y = ey;
                    break;
                }
            }
            lastKind = kind;
        }
        return path;
    }

    private static List<Seg> EllipsePath(double cx, double cy, double rx, double ry)
    {
        double kx = rx * Kappa;
        double ky = ry * Kappa;
        return new List<Seg>
        {
            new('M', cx + rx, cy),
            new('C', cx + rx, cy + ky, cx + kx, cy + ry, cx, cy + ry),
            new('C', cx - kx, cy + ry, cx - rx, cy + ky, cx - rx, cy),
            new('C', cx - rx, cy - ky, cx - kx, cy - ry, cx, cy - ry),
            new('C', cx + kx, cy - ry, cx + rx, cy - ky, cx + rx, cy),
            new('Z'),
        };
    }

    private static List<Seg> RectPath(double x, double y, double w, double h, double rx, double ry)
    {
        if (rx <= 0 || ry <= 0)
        {
            return new List<Seg> { new('M', x, y), new('L', x + w, y), new('L', x + w, y + h), new('L', x, y + h), new('Z') };
        }
        double kx = rx * Kappa;
        double ky = ry * Kappa;
        return new List<Seg>
        {
            new('M', x + rx, y), new('L', x + w - rx, y),
            new('C', x + w - rx + kx, y, x + w, y + ry - ky, x + w, y + ry), new('L', x + w, y + h - ry),
            new('C', x + w, y + h - ry + ky, x + w - rx + kx, y + h, x + w - rx, y + h), new('L', x + rx, y + h),
            new('C', x + rx - kx, y + h, x, y + h - ry + ky, x, y + h - ry), new('L', x, y + ry),
            new('C', x, y + ry - ky, x + rx - kx, y, x + rx, y), new('Z'),
        };
    }

    /// <summary>The path as a <see cref="Shape"/>, its points transformed by <paramref name="m"/>.</summary>
    private static Shape ToShape(List<Seg> path, double[]? m, Shape shape)
    {
        foreach (Seg seg in path)
        {
            if (seg.Kind == 'Z')
            {
                shape.Close();
                continue;
            }
            double[] pts = (double[])seg.Pts.Clone();
            if (m is not null)
            {
                for (int i = 0; i < pts.Length; i += 2)
                {
                    double px = pts[i];
                    double py = pts[i + 1];
                    pts[i] = m[0] * px + m[2] * py + m[4];
                    pts[i + 1] = m[1] * px + m[3] * py + m[5];
                }
            }
            if (seg.Kind == 'M')
            {
                shape.MoveTo(pts[0], pts[1]);
            }
            else if (seg.Kind == 'L')
            {
                shape.LineTo(pts[0], pts[1]);
            }
            else
            {
                shape.CurveTo(pts[0], pts[1], pts[2], pts[3], pts[4], pts[5]);
            }
        }
        return shape;
    }

    /// <summary>The path as a <see cref="Shape"/>; null if a point is too far away to write.</summary>
    private static Shape? ShapeOf(List<Seg> path, double[]? m = null)
    {
        try
        {
            return ToShape(path, m, new Shape());
        }
        catch (Exception e) when (e is ArgumentException or InvalidOperationException)
        {
            return null;
        }
    }

    private static bool Draws(List<Seg> path) => path.Any(s => s.Kind is 'L' or 'C');

    // Python's min and max: the first value, replaced only by one that compares less (or more).
    private static double Least(List<double> values)
    {
        double m = values[0];
        foreach (double v in values)
        {
            if (v < m)
            {
                m = v;
            }
        }
        return m;
    }

    private static double Most(List<double> values)
    {
        double m = values[0];
        foreach (double v in values)
        {
            if (v > m)
            {
                m = v;
            }
        }
        return m;
    }

    /// <summary>The tight bounding box (x0, y0, x1, y1) of a path, curves' extremes included.</summary>
    internal static double[]? BBox(List<Seg> path)
    {
        var xs = new List<double>();
        var ys = new List<double>();
        double x = 0, y = 0;
        foreach (Seg seg in path)
        {
            double[] p = seg.Pts;
            if (seg.Kind is 'M' or 'L')
            {
                x = p[0];
                y = p[1];
                xs.Add(x);
                ys.Add(y);
            }
            else if (seg.Kind == 'C')
            {
                Extremes(x, p[0], p[2], p[4], xs);
                Extremes(y, p[1], p[3], p[5], ys);
                x = p[4];
                y = p[5];
            }
        }
        if (xs.Count == 0)
        {
            return null;
        }
        return new[] { Least(xs), Least(ys), Most(xs), Most(ys) };
    }

    private static void Extremes(double p0, double p1, double p2, double p3, List<double> result)
    {
        result.Add(p3);
        double a = -p0 + 3 * p1 - 3 * p2 + p3;
        double b = 2 * (p0 - 2 * p1 + p2);
        double c = p1 - p0;
        var roots = new List<double>();
        if (Math.Abs(a) < 1e-12)
        {
            if (b != 0)
            {
                roots.Add(-c / b);
            }
        }
        else
        {
            double disc = b * b - 4 * a * c;
            if (disc >= 0)
            {
                double root = Math.Sqrt(disc);
                roots.Add((-b + root) / (2 * a));
                roots.Add((-b - root) / (2 * a));
            }
        }
        foreach (double t in roots)
        {
            if (0 < t && t < 1)
            {
                double u = 1 - t;
                result.Add(u * u * u * p0 + 3 * u * u * t * p1 + 3 * u * t * t * p2 + t * t * t * p3);
            }
        }
    }

    // -- styles ------------------------------------------------------------------------

    private sealed class Rule
    {
        internal readonly string? Element;
        internal readonly string? Id;
        internal readonly List<string> Classes;
        internal readonly List<(string Name, string Value)> Declarations;
        internal readonly int Order;
        internal readonly int Specificity;

        internal Rule(string? element, string? id, List<string> classes, List<(string, string)> declarations, int order)
        {
            Element = element;
            Id = id;
            Classes = classes;
            Declarations = declarations;
            Order = order;
            Specificity = (id is not null ? 100 : 0) + 10 * classes.Count + (element is not null ? 1 : 0);
        }

        internal string Bucket() => Id is not null ? "#" + Id : Classes.Count > 0 ? "." + Classes[0] : Element ?? "*";

        internal bool Matches(Node node)
        {
            if (Element is not null && Element != node.Name)
            {
                return false;
            }
            if (Id is not null && node.Get("id") != Id)
            {
                return false;
            }
            return Classes.Count == 0 || node.HasClasses(Classes);
        }
    }

    private static List<Rule> Ordered(IEnumerable<Rule> rules) => rules.OrderBy(r => r.Specificity).ThenBy(r => r.Order).ToList();

    private static List<(string Name, string Value)> Declarations(string text)
    {
        var result = new List<(string, string)>();
        foreach (string part in text.Split(';'))
        {
            int colon = part.IndexOf(':');
            if (colon < 0)
            {
                continue;
            }
            string name = Lower(Strip(part[..colon]));
            string value = Strip(part[(colon + 1)..]);
            if (Ends(value, "!important"))
            {
                value = Strip(value[..^10]);
            }
            if (Properties.Contains(name) && value.Length > 0)
            {
                result.Add((name, value));
            }
        }
        return result;
    }

    private static string StripComments(string text)
    {
        var sb = new StringBuilder();
        int pos = 0;
        while (true)
        {
            int at = Find(text, "/*", pos);
            if (at < 0)
            {
                sb.Append(text, pos, text.Length - pos);
                return sb.ToString();
            }
            sb.Append(text, pos, at - pos);
            int end = Find(text, "*/", at + 2);
            if (end < 0)
            {
                return sb.ToString();
            }
            pos = end + 2;
        }
    }

    private static int Ident(string s, int at)
    {
        while (at < s.Length && s[at] is >= 'a' and <= 'z' or >= 'A' and <= 'Z' or >= '0' and <= '9' or '-' or '_')
        {
            at++;
        }
        return at;
    }

    /// <summary>A compound selector of a type, an id and classes; null for anything else.</summary>
    private static (string? Element, string? Id, List<string> Classes)? Selector(string text)
    {
        string s = Strip(text);
        if (s.Length == 0)
        {
            return null;
        }
        string? element = null;
        string? id = null;
        var classes = new List<string>();
        int pos = 0;
        int n = s.Length;
        if (s[0] == '*')
        {
            pos = 1;
        }
        else if (s[0] is not ('.' or '#'))
        {
            pos = Ident(s, 0);
            if (pos == 0)
            {
                return null;
            }
            element = s[..pos];
        }
        while (pos < n)
        {
            if (s[pos] is not ('.' or '#'))
            {
                return null;
            }
            int end = Ident(s, pos + 1);
            if (end == pos + 1)
            {
                return null;
            }
            if (s[pos] == '.')
            {
                classes.Add(s[(pos + 1)..end]);
            }
            else
            {
                id = s[(pos + 1)..end];
            }
            pos = end;
        }
        return (element, id, classes);
    }

    private static void Stylesheet(string text, List<Rule> rules)
    {
        string s = StripComments(text);
        int pos = 0;
        int n = s.Length;
        while (pos < n)
        {
            int brace = s.IndexOf('{', pos);
            if (brace < 0)
            {
                return;
            }
            string prelude = Strip(s[pos..brace]);
            int depth = 1;
            int end = brace + 1;
            while (end < n && depth > 0)
            {
                if (s[end] == '{')
                {
                    depth++;
                }
                else if (s[end] == '}')
                {
                    depth--;
                }
                end++;
            }
            string body = s[(brace + 1)..Math.Max(brace + 1, end - 1)];
            pos = end;
            int semicolon = prelude.LastIndexOf(';'); // an at-rule without a block, such as @import, before it
            if (semicolon >= 0)
            {
                prelude = Strip(prelude[(semicolon + 1)..]);
            }
            if (Starts(prelude, "@"))
            {
                continue;
            }
            var declarations = Declarations(body);
            foreach (string part in prelude.Split(','))
            {
                if (Selector(part) is { } sel)
                {
                    rules.Add(new Rule(sel.Element, sel.Id, sel.Classes, declarations, rules.Count));
                }
            }
        }
    }

    /// <summary>The computed style of an element: keywords and colors as text, lengths as numbers.</summary>
    private sealed class Style
    {
        internal Dictionary<string, string> Props = new(StringComparer.Ordinal);
        internal double FontSize = 16.0;
        internal double StrokeWidth = 1.0;
        internal double[]? Dash;
        internal double DashOffset;

        internal string Get(string name, string fallback) => Props.TryGetValue(name, out string? v) ? v : fallback;

        internal string? Get(string name) => Props.TryGetValue(name, out string? v) ? v : null;
    }

    // -- the document ------------------------------------------------------------------

    private readonly Node _root;
    private readonly Dictionary<string, Node> _ids = new(StringComparer.Ordinal);
    private readonly List<Rule> _rules = new();
    private readonly Dictionary<string, List<Rule>> _buckets = new(StringComparer.Ordinal);

    /// <summary>Reads an SVG document from its bytes (UTF-8, UTF-16 with a byte order mark, or ISO-8859-1 if declared).</summary>
    public Svg(byte[] data) : this(DecodeBytes(data))
    {
    }

    /// <summary>Reads an SVG document from text.</summary>
    public Svg(string text)
    {
        var all = new List<Node>();
        _root = ParseXml(text, all);
        var stack = new Stack<Node>();
        stack.Push(_root);
        while (stack.Count > 0) // document order, for the first of each id
        {
            Node node = stack.Pop();
            if (node.Get("id") is { } id && !_ids.ContainsKey(id))
            {
                _ids[id] = node;
            }
            if (node.Name == "style" && Lower(node.Attr("type", "text/css")) == "text/css")
            {
                Stylesheet(node.Text(), _rules);
            }
            for (int i = node.Kids.Count - 1; i >= 0; i--)
            {
                stack.Push(node.Kids[i]);
            }
        }
        List<Rule> sorted = Ordered(_rules);
        _rules.Clear();
        _rules.AddRange(sorted);
        foreach (Rule rule in _rules)
        {
            string key = rule.Bucket();
            if (!_buckets.TryGetValue(key, out List<Rule>? bucket))
            {
                _buckets[key] = bucket = new List<Rule>();
            }
            bucket.Add(rule);
        }
        CheckWork();
        double[]? viewBox = ViewBox(_root);
        double? w = RootLength(_root.Get("width"));
        double? h = RootLength(_root.Get("height"));
        double widthPx;
        if (w is null)
        {
            widthPx = viewBox is not null ? viewBox[2] : 300.0;
            if (h is not null && viewBox is not null)
            {
                widthPx = h.Value * viewBox[2] / viewBox[3];
            }
        }
        else
        {
            widthPx = w.Value;
        }
        double heightPx = h ?? (viewBox is not null ? widthPx * viewBox[3] / viewBox[2] : 150.0);
        Width = widthPx * 0.75;
        Height = heightPx * 0.75;
        if (!(0 < Width && Width < double.PositiveInfinity && 0 < Height && Height < double.PositiveInfinity))
        {
            throw new ArgumentException("the SVG's width and height must be positive and finite");
        }
    }

    /// <summary>Reads an SVG file.</summary>
    public static Svg Open(string path) => new(File.ReadAllBytes(path));

    /// <summary>The width in points, from the <c>width</c> attribute or the <c>viewBox</c>; a CSS pixel is 0.75 point.</summary>
    public double Width { get; }

    /// <summary>The height in points.</summary>
    public double Height { get; }

    private static double? RootLength(string? value)
    {
        if (value is null)
        {
            return null;
        }
        var parsed = LengthUnit(value);
        if (parsed is null || parsed.Value.Unit is "%" or "em" or "ex")
        {
            return null;
        }
        double number = parsed.Value.Number * Units[parsed.Value.Unit];
        return number > 0 ? number : null;
    }

    private static double[]? ViewBox(Node node)
    {
        string? value = node.Get("viewBox");
        List<double>? nums = value is not null ? Numbers(value) : null;
        if (nums is null || nums.Count != 4 || nums[2] <= 0 || nums[3] <= 0)
        {
            return null;
        }
        return nums.ToArray();
    }

    private static List<string> Keys(Node node)
    {
        var keys = new List<string> { "*", node.Name };
        if (node.Get("id") is { } id)
        {
            keys.Add("#" + id);
        }
        keys.AddRange(node.Classes.Select(name => "." + name));
        return keys;
    }

    private List<Rule> Candidates(Node node)
    {
        if (_rules.Count == 0)
        {
            return new List<Rule>();
        }
        var found = new List<Rule>();
        foreach (string key in Keys(node))
        {
            if (_buckets.TryGetValue(key, out List<Rule>? bucket))
            {
                found.AddRange(bucket);
            }
        }
        return Ordered(found);
    }

    private Node? Target(Node node)
    {
        string href = Strip(node.Attr("href", ""));
        return Starts(href, "#") && _ids.TryGetValue(href[1..], out Node? t) ? t : null;
    }

    private List<(Node Node, int Depth)> Edges(Node node, int depth)
    {
        var result = new List<(Node, int)>(node.Kids.Count + 1);
        foreach (Node kid in node.Kids)
        {
            result.Add((kid, depth));
        }
        if (node.Name == "use" && !node.BadUse && depth < MaxUseDepth && Target(node) is { } t)
        {
            result.Add((t, depth + 1));
        }
        return result;
    }

    /// <summary>
    /// Finds the <c>use</c> elements of themselves or of an element they are in, and checks that
    /// drawing takes at most <see cref="MaxWork"/>, without recursion.
    /// </summary>
    private void CheckWork()
    {
        var stack = new Stack<Node>();
        stack.Push(_root);
        while (stack.Count > 0)
        {
            Node node = stack.Pop();
            if (node.Name == "use")
            {
                Node? t = Target(node);
                for (Node? ancestor = node; ancestor is not null && t is not null; ancestor = ancestor.Parent)
                {
                    if (ancestor == t)
                    {
                        node.BadUse = true;
                        break;
                    }
                }
            }
            foreach (Node kid in node.Kids)
            {
                stack.Push(kid);
            }
        }
        var bucketWork = _buckets.ToDictionary(e => e.Key, e => e.Value.Sum(r => (long)r.Declarations.Count + r.Classes.Count + 1), StringComparer.Ordinal);
        var work = new Dictionary<long, long>();
        var pending = new List<(Node Node, int Depth, List<(Node Node, int Depth)> Following, int Index)>
        {
            (_root, 0, Edges(_root, 0), 0),
        };
        while (pending.Count > 0)
        {
            var top = pending[^1];
            if (top.Index < top.Following.Count)
            {
                pending[^1] = (top.Node, top.Depth, top.Following, top.Index + 1);
                var edge = top.Following[top.Index];
                if (!work.ContainsKey(Key(edge.Node, edge.Depth)))
                {
                    pending.Add((edge.Node, edge.Depth, Edges(edge.Node, edge.Depth), 0));
                }
                continue;
            }
            pending.RemoveAt(pending.Count - 1);
            Node n = top.Node;
            long total = 1;
            foreach (var attr in n.AttrList)
            {
                total += CodePoints(attr.Value);
            }
            if (bucketWork.Count > 0)
            {
                foreach (string k in Keys(n))
                {
                    total += bucketWork.TryGetValue(k, out long cost) ? cost : 0;
                }
            }
            if (n.Name is "text" or "tspan")
            {
                total += CodePoints(n.Text());
            }
            foreach (var edge in top.Following)
            {
                total += work[Key(edge.Node, edge.Depth)];
            }
            if (total > MaxWork) // the document as a whole takes at least as much
            {
                throw new ArgumentException($"the SVG would take more than {MaxWork} steps to draw");
            }
            work[Key(n, top.Depth)] = total;
        }
    }

    private static long Key(Node node, int depth) => (long)node.Index * 64 + depth;

    /// <summary>Draws the document on <paramref name="page"/>: see <see cref="Page.DrawSvg"/>.</summary>
    internal void Draw(Page page, double x, double y, double? drawWidth, double? drawHeight)
    {
        double w, h;
        if (drawWidth is null && drawHeight is null)
        {
            w = Width;
            h = Height;
        }
        else if (drawWidth is null)
        {
            h = drawHeight!.Value;
            w = h * Width / Height;
        }
        else if (drawHeight is null)
        {
            w = drawWidth.Value;
            h = w * Height / Width;
        }
        else
        {
            w = drawWidth.Value;
            h = drawHeight.Value;
        }
        if (!Finite(x, y, w, h) || w <= 0 || h <= 0)
        {
            throw new ArgumentException("an SVG is drawn at a finite position with a positive width and height");
        }
        new Renderer(this, page).Root(x, y, w, h);
    }

    // -- drawing ---------------------------------------------------------------------

    /// <summary>
    /// What drawing an element depends on besides its style: the viewport's size (for
    /// percentages), the opacity of the groups it is in, and how deep it is.
    /// </summary>
    private sealed record Context(double Width, double Height, double Alpha, int Uses, int Depth)
    {
        internal Context WithSize(double w, double h) => new(w, h, Alpha, Uses, Depth);
    }

    private sealed record Run(string Text, Style Style, double? X, double? Y, double Dx, double Dy);

    private sealed record Placed(string Shown, Style Style, StandardFont Font, double X, double Y);

    /// <summary>A paint: a color with its alpha, or a gradient element.</summary>
    private sealed record PaintValue(double[]? Rgb, double Alpha, Node? Gradient);

    /// <summary>A gradient's paint: a solid color, or a gradient and its matrix to user space.</summary>
    private sealed record GradientPaint(double[]? Rgb, Gradient? Gradient, double[]? Matrix);

    private sealed class Renderer
    {
        private readonly Svg _svg;
        private readonly Page _page;

        internal Renderer(Svg svg, Page page)
        {
            _svg = svg;
            _page = page;
        }

        // -- style

        internal Style StyleOf(Node node, Style parent, Context ctx)
        {
            var declared = new List<(string Name, string Value)>();
            foreach (var attr in node.AttrList)
            {
                if (Properties.Contains(attr.Key))
                {
                    declared.Add((attr.Key, Strip(attr.Value)));
                }
            }
            foreach (Rule rule in _svg.Candidates(node))
            {
                if (rule.Matches(node))
                {
                    declared.AddRange(rule.Declarations);
                }
            }
            if (node.Get("style") is { } styleAttr)
            {
                declared.AddRange(Declarations(styleAttr));
            }
            var s = new Style();
            foreach (var entry in parent.Props)
            {
                if (Inherited.Contains(entry.Key))
                {
                    s.Props[entry.Key] = entry.Value;
                }
            }
            s.FontSize = parent.FontSize;
            s.StrokeWidth = parent.StrokeWidth;
            s.Dash = parent.Dash;
            s.DashOffset = parent.DashOffset;
            // The last value of each property, in the order each was first declared.
            var order = new List<string>();
            var values = new Dictionary<string, string>(StringComparer.Ordinal);
            foreach (var (name, value) in declared)
            {
                if (!values.ContainsKey(name))
                {
                    order.Add(name);
                }
                values[name] = value;
            }
            if (values.TryGetValue("font-size", out string? fontSize))
            {
                string v = Lower(fontSize);
                if (FontSizes.TryGetValue(v, out double named))
                {
                    s.FontSize = named;
                }
                else if (v == "larger")
                {
                    s.FontSize = Math.Min(parent.FontSize * 1.2, 1e9);
                }
                else if (v == "smaller")
                {
                    s.FontSize = parent.FontSize / 1.2;
                }
                else if (v != "inherit" && LengthUnit(v) is { } parsed && parsed.Number >= 0)
                {
                    double number = parsed.Number;
                    string unit = parsed.Unit;
                    double size;
                    if (unit == "%")
                    {
                        size = parent.FontSize * number / 100;
                    }
                    else if (unit is "em" or "ex")
                    {
                        size = parent.FontSize * number * (unit == "ex" ? 0.5 : 1);
                    }
                    else
                    {
                        size = number * Units[unit];
                    }
                    if (double.IsFinite(size))
                    {
                        s.FontSize = size;
                    }
                }
            }
            foreach (string name in order)
            {
                string value = values[name];
                if (name == "font-size")
                {
                    continue;
                }
                if (Lower(value) == "inherit")
                {
                    if (parent.Props.TryGetValue(name, out string? inherited))
                    {
                        s.Props[name] = inherited;
                    }
                    else
                    {
                        s.Props.Remove(name);
                    }
                    continue;
                }
                switch (name)
                {
                    case "stroke-width":
                        if (Length(value, "", s, ctx) is { } w && w >= 0)
                        {
                            s.StrokeWidth = w;
                        }
                        break;
                    case "stroke-dashoffset":
                        if (Length(value, "", s, ctx) is { } offset)
                        {
                            s.DashOffset = offset;
                        }
                        break;
                    case "stroke-dasharray":
                        s.Dash = Dashes(value, s, ctx);
                        break;
                    default:
                        s.Props[name] = value;
                        break;
                }
            }
            return s;
        }

        private double[]? Dashes(string value, Style s, Context ctx)
        {
            if (Lower(Strip(value)) == "none")
            {
                return null;
            }
            var lengths = new List<double>();
            double sum = 0;
            foreach (string part in Words(value.Replace(',', ' ')))
            {
                double? length = Length(part, "", s, ctx);
                if (length is null || length < 0)
                {
                    return null;
                }
                lengths.Add(length.Value);
                sum += length.Value;
            }
            if (lengths.Count == 0 || sum <= 0)
            {
                return null;
            }
            int copies = lengths.Count % 2 == 1 ? 2 : 1;
            var result = new double[lengths.Count * copies];
            for (int i = 0; i < result.Length; i++)
            {
                result[i] = lengths[i % lengths.Count];
            }
            return result;
        }

        /// <summary>A length in user units; <paramref name="axis"/> ("x", "y" or "") says what a percentage is of.</summary>
        internal double? Length(string? value, string axis, Style s, Context ctx)
        {
            if (value is null || LengthUnit(value) is not { } parsed)
            {
                return null;
            }
            double number = parsed.Number;
            double result = parsed.Unit switch
            {
                "%" => axis == "x" ? number * ctx.Width / 100
                    : axis == "y" ? number * ctx.Height / 100
                    : number * Math.Sqrt((ctx.Width * ctx.Width + ctx.Height * ctx.Height) / 2) / 100,
                "em" => number * s.FontSize,
                "ex" => number * s.FontSize / 2,
                _ => number * Units[parsed.Unit],
            };
            return double.IsFinite(result) ? result : null;
        }

        private double Attr(Node node, string name, string axis, Style s, Context ctx) => Length(node.Get(name), axis, s, ctx) ?? 0.0;

        // -- drawing

        internal void Root(double x, double y, double w, double h)
        {
            Node root = _svg._root;
            double[] vb = ViewBox(root) ?? new[] { 0.0, 0.0, _svg.Width / 0.75, _svg.Height / 0.75 };
            var ctx = new Context(vb[2], vb[3], 1.0, 0, 0);
            Style style = StyleOf(root, new Style(), ctx);
            if (Lower(style.Get("display", "")) == "none")
            {
                return;
            }
            using (_page.Transform(1, 0, 0, -1, x, y + h))
            using (_page.Clip(new Shape().Rect(0, 0, w, h)))
            {
                GraphicsScope? scope = Viewport(vb, new[] { 0.0, 0.0, w, h }, root.Attr("preserveAspectRatio", ""));
                if (scope is not null)
                {
                    using (scope)
                    {
                        Children(root, style, ctx);
                    }
                }
            }
        }

        /// <summary>A scope mapping a view box onto a viewport (SVG 1.1, 7.8); null if it cannot be.</summary>
        private GraphicsScope? Viewport(double[] vb, double[] port, string aspect)
        {
            double vx = vb[0], vy = vb[1], vw = vb[2], vh = vb[3];
            double x = port[0], y = port[1], w = port[2], h = port[3];
            List<string> parts = Words(Strip(aspect));
            if (parts.Count > 0 && parts[0] == "defer")
            {
                parts.RemoveAt(0);
            }
            string align = parts.Count > 0 ? parts[0] : "xMidYMid";
            bool slice = parts.Count > 1 && parts[1] == "slice";
            double sx = w / vw;
            double sy = h / vh;
            double tx = x - vx * sx;
            double ty = y - vy * sy;
            if (align != "none")
            {
                bool valid = align.Length == 8 && align[..4] is "xMin" or "xMid" or "xMax" && align[4..] is "YMin" or "YMid" or "YMax";
                if (!valid)
                {
                    align = "xMidYMid";
                }
                double scale = slice ? Math.Max(sx, sy) : Math.Min(sx, sy);
                sx = scale;
                sy = scale;
                double freeX = w - vw * scale;
                double freeY = h - vh * scale;
                tx = x - vx * scale + align[..4] switch { "xMin" => 0.0, "xMid" => freeX / 2, _ => freeX };
                ty = y - vy * scale + align[4..] switch { "YMin" => 0.0, "YMid" => freeY / 2, _ => freeY };
            }
            if (!Finite(sx, sy, tx, ty) || sx * sy == 0) // the page's own test
            {
                return null;
            }
            return _page.Transform(sx, 0, 0, sy, tx, ty);
        }

        private void Children(Node node, Style style, Context ctx)
        {
            if (node.Name == "switch") // the first child drawn; conditions are not tested
            {
                foreach (Node child in node.Kids)
                {
                    if (Drawn.Contains(child.Name))
                    {
                        Element(child, style, ctx);
                        return;
                    }
                }
                return;
            }
            foreach (Node child in node.Kids)
            {
                Element(child, style, ctx);
            }
        }

        private static void Close(List<GraphicsScope> scopes)
        {
            for (int i = scopes.Count - 1; i >= 0; i--)
            {
                scopes[i].Dispose();
            }
        }

        private void Element(Node node, Style parent, Context ctx)
        {
            if (!Drawn.Contains(node.Name) || ctx.Depth >= MaxDepth)
            {
                return;
            }
            Style s = StyleOf(node, parent, ctx);
            if (Lower(s.Get("display", "")) == "none")
            {
                return;
            }
            double[] matrix = Identity;
            if (node.Get("transform") is { } transform && ParseTransform(transform) is { } parsed)
            {
                matrix = parsed;
            }
            if (!IsIdentity(matrix) && Invert(matrix) is null)
            {
                return;
            }
            double alpha = ctx.Alpha * Opacity(s.Get("opacity"));
            if (alpha <= 0)
            {
                return;
            }
            var inner = new Context(ctx.Width, ctx.Height, alpha, ctx.Uses, ctx.Depth + 1);
            var scopes = new List<GraphicsScope>();
            try
            {
                if (!IsIdentity(matrix))
                {
                    scopes.Add(_page.Transform(matrix[0], matrix[1], matrix[2], matrix[3], matrix[4], matrix[5]));
                }
                string? clip = s.Get("clip-path");
                if (clip is not null && Lower(clip) != "none")
                {
                    object? scope = ClipOf(node, clip, s, inner);
                    if (scope is false)
                    {
                        return;
                    }
                    if (scope is GraphicsScope g)
                    {
                        scopes.Add(g);
                    }
                }
                Draw(node, s, inner);
            }
            finally
            {
                Close(scopes);
            }
        }

        private void Draw(Node node, Style s, Context ctx)
        {
            switch (node.Name)
            {
                case "g" or "a" or "switch":
                    Children(node, s, ctx);
                    break;
                case "svg":
                    Nested(node, s, ctx, null, null, false);
                    break;
                case "use":
                    Use(node, s, ctx);
                    break;
                case "text":
                    Text(node, s, ctx);
                    break;
                case "image":
                    DrawImage(node, s, ctx);
                    break;
                default:
                    if (ShapePath(node, s, ctx) is { } path && Draws(path))
                    {
                        PaintPath(path, s, ctx);
                    }
                    break;
            }
        }

        /// <summary>A nested <c>svg</c>, or the <c>symbol</c> or <c>svg</c> a <c>use</c> draws, with its own viewport.</summary>
        private void Nested(Node node, Style s, Context ctx, double? sizeW, double? sizeH, bool sized)
        {
            double x = Attr(node, "x", "x", s, ctx);
            double y = Attr(node, "y", "y", s, ctx);
            double? w = Length(node.Get("width"), "x", s, ctx);
            double? h = Length(node.Get("height"), "y", s, ctx);
            if (sized)
            {
                w = sizeW ?? w;
                h = sizeH ?? h;
            }
            double width = w ?? ctx.Width;
            double height = h ?? ctx.Height;
            if (width <= 0 || height <= 0)
            {
                return;
            }
            if (node.Name == "symbol")
            {
                x = 0.0;
                y = 0.0;
            }
            double[]? vb = ViewBox(node);
            Context inner = ctx.WithSize(vb is not null ? vb[2] : width, vb is not null ? vb[3] : height);
            using (_page.Clip(new Shape().Rect(x, y, width, height)))
            {
                if (vb is null)
                {
                    if (x != 0 || y != 0)
                    {
                        using (_page.Transform(1, 0, 0, 1, x, y))
                        {
                            Children(node, s, inner);
                        }
                    }
                    else
                    {
                        Children(node, s, inner);
                    }
                }
                else
                {
                    GraphicsScope? scope = Viewport(vb, new[] { x, y, width, height }, node.Attr("preserveAspectRatio", ""));
                    if (scope is not null)
                    {
                        using (scope)
                        {
                            Children(node, s, inner);
                        }
                    }
                }
            }
        }

        private void Use(Node node, Style s, Context ctx)
        {
            Node? t = _svg.Target(node);
            if (t is null || node.BadUse || ctx.Uses >= MaxUseDepth)
            {
                return;
            }
            var inner = new Context(ctx.Width, ctx.Height, ctx.Alpha, ctx.Uses + 1, ctx.Depth + 1);
            double x = Attr(node, "x", "x", s, ctx);
            double y = Attr(node, "y", "y", s, ctx);
            GraphicsScope? scope = x != 0 || y != 0 ? _page.Transform(1, 0, 0, 1, x, y) : null;
            try
            {
                if (t.Name is "symbol" or "svg")
                {
                    Style ts = StyleOf(t, s, inner);
                    if (Lower(ts.Get("display", "")) == "none")
                    {
                        return;
                    }
                    Nested(t, ts, inner, Length(node.Get("width"), "x", s, ctx), Length(node.Get("height"), "y", s, ctx), true);
                }
                else
                {
                    Element(t, s, inner);
                }
            }
            finally
            {
                scope?.Dispose();
            }
        }

        /// <summary>A clipping scope for <c>clip-path</c>; null for no clipping, false to draw nothing.</summary>
        private object? ClipOf(Node node, string value, Style s, Context ctx)
        {
            string v = Strip(value);
            if (!(Starts(v, "url(") && Ends(v, ")")))
            {
                return null;
            }
            string reference = Strip(Strip(v[4..^1]), "\"'");
            Node? clipNode = Starts(reference, "#") && _svg._ids.TryGetValue(reference[1..], out Node? found) ? found : null;
            if (clipNode is null || clipNode.Name != "clipPath")
            {
                return null;
            }
            var shape = new Shape();
            double[] baseMatrix = Identity;
            if (clipNode.Get("transform") is { } transform && ParseTransform(transform) is { } parsed)
            {
                baseMatrix = parsed;
            }
            if (Lower(clipNode.Attr("clipPathUnits", "")) == "objectboundingbox")
            {
                double[]? box = Bounds(node, s, ctx);
                if (box is null || box[2] <= box[0] || box[3] <= box[1])
                {
                    return false;
                }
                baseMatrix = Multiply(baseMatrix, new[] { box[2] - box[0], 0.0, 0.0, box[3] - box[1], box[0], box[1] });
            }
            Style clipStyle = StyleOf(clipNode, s, ctx);
            bool? evenOdd = null;
            foreach (Node child in clipNode.Kids)
            {
                double[]? m;
                Node shapeNode;
                Style ss;
                if (child.Name == "use")
                {
                    Node? t = _svg.Target(child);
                    if (t is null || !Shapes.Contains(t.Name))
                    {
                        continue;
                    }
                    Style cs = StyleOf(child, clipStyle, ctx);
                    Style ts = StyleOf(t, cs, ctx);
                    m = MatrixOf(t);
                    double[]? outer = MatrixOf(child);
                    double[] offset = { 1.0, 0.0, 0.0, 1.0, Attr(child, "x", "x", cs, ctx), Attr(child, "y", "y", cs, ctx) };
                    m = m is not null && outer is not null ? Multiply(Multiply(m, offset), outer) : null;
                    shapeNode = t;
                    ss = ts;
                }
                else if (Shapes.Contains(child.Name))
                {
                    ss = StyleOf(child, clipStyle, ctx);
                    m = MatrixOf(child);
                    shapeNode = child;
                }
                else
                {
                    continue;
                }
                if (m is null || Lower(ss.Get("display", "")) == "none" || Hidden.Contains(Lower(ss.Get("visibility", ""))))
                {
                    continue;
                }
                List<Seg>? path = ShapePath(shapeNode, ss, ctx);
                if (path is null || !Draws(path))
                {
                    continue;
                }
                if (ShapeOf(path, Multiply(m, baseMatrix)) is null)
                {
                    continue;
                }
                evenOdd ??= Lower(ss.Get("clip-rule", "")) == "evenodd";
                ToShape(path, Multiply(m, baseMatrix), shape);
            }
            if (shape.IsEmpty)
            {
                return false;
            }
            return _page.Clip(shape, evenOdd ?? false);
        }

        /// <summary>An element's own transform; null if it cannot be inverted.</summary>
        private static double[]? MatrixOf(Node node)
        {
            double[] m = Identity;
            if (node.Get("transform") is { } transform && ParseTransform(transform) is { } parsed)
            {
                m = parsed;
            }
            return Invert(m) is not null ? m : null;
        }

        private double[]? Bounds(Node node, Style s, Context ctx)
        {
            List<Seg>? path = Shapes.Contains(node.Name) ? ShapePath(node, s, ctx) : null;
            return path is { Count: > 0 } ? BBox(path) : null;
        }

        private List<Seg>? ShapePath(Node node, Style s, Context ctx)
        {
            switch (node.Name)
            {
                case "rect":
                {
                    double w = Attr(node, "width", "x", s, ctx);
                    double h = Attr(node, "height", "y", s, ctx);
                    if (w <= 0 || h <= 0)
                    {
                        return null;
                    }
                    double? rx = Length(node.Get("rx"), "x", s, ctx);
                    double? ry = Length(node.Get("ry"), "y", s, ctx);
                    rx = rx is not null && rx < 0 ? null : rx;
                    ry = ry is not null && ry < 0 ? null : ry;
                    rx ??= ry ?? 0.0;
                    ry ??= rx;
                    return RectPath(Attr(node, "x", "x", s, ctx), Attr(node, "y", "y", s, ctx), w, h,
                        Math.Min(rx.Value, w / 2), Math.Min(ry.Value, h / 2));
                }
                case "circle":
                {
                    double r = Attr(node, "r", "", s, ctx);
                    if (r <= 0)
                    {
                        return null;
                    }
                    return EllipsePath(Attr(node, "cx", "x", s, ctx), Attr(node, "cy", "y", s, ctx), r, r);
                }
                case "ellipse":
                {
                    double? rx = Length(node.Get("rx"), "x", s, ctx);
                    double? ry = Length(node.Get("ry"), "y", s, ctx);
                    rx ??= ry;
                    ry ??= rx;
                    if (rx is null || ry is null || rx <= 0 || ry <= 0)
                    {
                        return null;
                    }
                    return EllipsePath(Attr(node, "cx", "x", s, ctx), Attr(node, "cy", "y", s, ctx), rx.Value, ry.Value);
                }
                case "line":
                    return new List<Seg>
                    {
                        new('M', Attr(node, "x1", "x", s, ctx), Attr(node, "y1", "y", s, ctx)),
                        new('L', Attr(node, "x2", "x", s, ctx), Attr(node, "y2", "y", s, ctx)),
                    };
                case "polyline" or "polygon":
                {
                    List<double> nums = Points(node.Attr("points", ""));
                    if (nums.Count < 4)
                    {
                        return null;
                    }
                    var path = new List<Seg> { new('M', nums[0], nums[1]) };
                    for (int i = 2; i < nums.Count - 1; i += 2)
                    {
                        path.Add(new Seg('L', nums[i], nums[i + 1]));
                    }
                    if (node.Name == "polygon")
                    {
                        path.Add(new Seg('Z'));
                    }
                    return path;
                }
                case "path":
                    return PathData(node.Attr("d", ""));
                default:
                    return null;
            }
        }

        // -- painting

        /// <summary>A paint: null, a color with its alpha, or a gradient element.</summary>
        private PaintValue? PaintOf(string? value, Style s)
        {
            if (value is null)
            {
                return null;
            }
            string v = Strip(value);
            if (Starts(v, "url("))
            {
                int close = v.IndexOf(')');
                if (close < 0)
                {
                    return null;
                }
                string reference = Strip(Strip(v[4..close]), "\"'");
                Node? t = Starts(reference, "#") && _svg._ids.TryGetValue(reference[1..], out Node? found) ? found : null;
                if (t is not null && t.Name is "linearGradient" or "radialGradient")
                {
                    return new PaintValue(null, 1.0, t);
                }
                string fallback = Strip(v[(close + 1)..]);
                return fallback.Length > 0 && !Starts(fallback, "url(") ? PaintOf(fallback, s) : null;
            }
            string lowered = Lower(v);
            if (lowered == "none")
            {
                return null;
            }
            if (lowered == "currentcolor")
            {
                v = s.Get("color", "black");
                if (Lower(Strip(v)) == "currentcolor")
                {
                    v = "black";
                }
            }
            double[]? c = ParseColor(v);
            return c is null ? null : new PaintValue(new[] { c[0], c[1], c[2] }, c[3], null);
        }

        private void PaintPath(List<Seg> path, Style s, Context ctx)
        {
            if (Hidden.Contains(Lower(s.Get("visibility", ""))))
            {
                return;
            }
            if (PaintOf(s.Get("fill", "black"), s) is { } fill)
            {
                double alpha = ctx.Alpha * Opacity(s.Get("fill-opacity"));
                bool evenOdd = Lower(s.Get("fill-rule", "")) == "evenodd";
                FillOrStroke(path, fill, alpha, s, ctx, false, evenOdd);
            }
            if (PaintOf(s.Get("stroke"), s) is { } stroke && s.StrokeWidth > 0)
            {
                double alpha = ctx.Alpha * Opacity(s.Get("stroke-opacity"));
                FillOrStroke(path, stroke, alpha, s, ctx, true, false);
            }
        }

        private void FillOrStroke(List<Seg> path, PaintValue paint, double alpha, Style s, Context ctx, bool stroke, bool evenOdd)
        {
            double[]? matrix = null;
            Gradient? gradient = null;
            double[]? rgb;
            if (paint.Gradient is null)
            {
                alpha *= paint.Alpha;
                rgb = paint.Rgb;
            }
            else
            {
                GradientPaint? made = GradientOf(paint.Gradient, path, ctx);
                if (made is null)
                {
                    return;
                }
                rgb = made.Rgb;
                gradient = made.Gradient;
                matrix = made.Matrix;
            }
            if (alpha <= 0)
            {
                return;
            }
            double width = s.StrokeWidth;
            double[]? dash = null;
            double dashPhase = 0;
            LineCap? cap = null;
            LineJoin? join = null;
            if (stroke)
            {
                cap = Lower(s.Get("stroke-linecap", "butt")) switch
                {
                    "round" => LineCap.Round,
                    "square" => LineCap.Square,
                    _ => LineCap.Butt,
                };
                join = Lower(s.Get("stroke-linejoin", "miter")) switch
                {
                    "round" => LineJoin.Round,
                    "bevel" => LineJoin.Bevel,
                    _ => LineJoin.Miter,
                };
                if (s.Dash is not null)
                {
                    dash = s.Dash;
                    dashPhase = s.DashOffset;
                }
            }
            Shape? shape;
            if (gradient is not null)
            {
                double[]? inverse = Invert(matrix!);
                shape = inverse is not null ? ShapeOf(path, inverse) : null;
                if (stroke && shape is not null)
                {
                    width = width / Math.Sqrt(Math.Abs(matrix![0] * matrix[3] - matrix[1] * matrix[2]));
                    if (s.Dash is not null)
                    {
                        double factor = width / s.StrokeWidth;
                        dash = s.Dash.Select(d => d * factor).ToArray();
                        dashPhase = s.DashOffset * factor;
                    }
                }
            }
            else
            {
                shape = ShapeOf(path);
            }
            if (shape is null || !double.IsFinite(width))
            {
                return;
            }
            if (dash is not null)
            {
                double sum = 0;
                bool ok = double.IsFinite(dashPhase);
                foreach (double d in dash)
                {
                    ok &= double.IsFinite(d);
                    sum += d;
                }
                if (!(ok && sum > 0))
                {
                    dash = null;
                    dashPhase = 0;
                }
            }
            var scopes = new List<GraphicsScope>();
            try
            {
                if (alpha < 1)
                {
                    scopes.Add(_page.Opacity(alpha));
                }
                if (gradient is not null)
                {
                    scopes.Add(_page.Transform(matrix![0], matrix[1], matrix[2], matrix[3], matrix[4], matrix[5]));
                }
                ShapeStyle style;
                if (stroke)
                {
                    style = new ShapeStyle
                    {
                        Stroke = gradient is null ? Paint.Rgb(rgb![0], rgb[1], rgb[2]) : null,
                        StrokePattern = gradient,
                        Fill = null,
                        LineWidth = width,
                        Dash = dash,
                        DashPhase = dashPhase,
                        Cap = cap,
                        Join = join,
                    };
                }
                else
                {
                    style = new ShapeStyle
                    {
                        Stroke = null,
                        Fill = gradient is null ? Paint.Rgb(rgb![0], rgb[1], rgb[2]) : null,
                        FillPattern = gradient,
                        EvenOdd = evenOdd,
                    };
                }
                _page.DrawShape(shape, style);
            }
            finally
            {
                Close(scopes);
            }
        }

        /// <summary>The gradient and those it takes attributes and stops from (<c>href</c>).</summary>
        private List<Node> GradientChain(Node node)
        {
            var chain = new List<Node> { node };
            while (chain.Count < 16)
            {
                Node? t = _svg.Target(chain[^1]);
                if (t is null || t.Name is not ("linearGradient" or "radialGradient") || chain.Contains(t))
                {
                    break;
                }
                chain.Add(t);
            }
            return chain;
        }

        /// <summary>A gradient and its matrix to user space, a solid color, or null to paint nothing.</summary>
        private GradientPaint? GradientOf(Node node, List<Seg> path, Context ctx)
        {
            List<Node> chain = GradientChain(node);
            string? AttrOf(string name)
            {
                foreach (Node g in chain)
                {
                    if (g.Get(name) is { } v && (g.Name == node.Name || name is "gradientUnits" or "gradientTransform" or "spreadMethod"))
                    {
                        return v;
                    }
                }
                return null;
            }
            Node? stopsNode = chain.FirstOrDefault(g => g.Kids.Any(c => c.Name == "stop"));
            var stops = new List<(double Offset, double[] Rgb)>();
            var s = new Style(); // gradients inherit from where they are, not from what they paint
            if (stopsNode is not null)
            {
                Style gs = StyleOf(stopsNode, s, ctx);
                double last = 0.0;
                foreach (Node stop in stopsNode.Kids)
                {
                    if (stop.Name != "stop")
                    {
                        continue;
                    }
                    Style ss = StyleOf(stop, gs, ctx);
                    string offsetText = Strip(stop.Attr("offset", "0"));
                    double offset = 0.0;
                    if (ScanNumber(offsetText, 0) is { } scanned)
                    {
                        offset = offsetText[scanned.End..] == "%" ? scanned.Value / 100 : scanned.Value;
                    }
                    offset = Math.Min(1.0, Math.Max(last, offset));
                    string stopColor = ss.Get("stop-color", "black");
                    if (Lower(Strip(stopColor)) == "currentcolor")
                    {
                        stopColor = ss.Get("color", "black");
                    }
                    double[]? c = ParseColor(stopColor);
                    stops.Add((offset, c is not null ? new[] { c[0], c[1], c[2] } : new[] { 0.0, 0, 0 }));
                    last = offset;
                }
            }
            if (stops.Count == 0)
            {
                return null;
            }
            if (stops.Count == 1)
            {
                return new GradientPaint(stops[0].Rgb, null, null);
            }
            // Stops at the same offset (a hard edge): the later one moves just past the earlier.
            var cleaned = new List<(double Offset, double[] Rgb)>();
            foreach (var (stopOffset, rgb) in stops)
            {
                double offset = stopOffset;
                if (cleaned.Count > 0 && offset <= cleaned[^1].Offset)
                {
                    offset = cleaned[^1].Offset + 1e-5;
                    if (offset > 1)
                    {
                        cleaned[^1] = (cleaned[^1].Offset, rgb);
                        continue;
                    }
                }
                cleaned.Add((offset, rgb));
            }
            if (cleaned.Count == 1)
            {
                return new GradientPaint(cleaned[0].Rgb, null, null);
            }
            bool bboxUnits = Lower(AttrOf("gradientUnits") ?? "") != "userspaceonuse";
            double[] matrix = Identity;
            if (AttrOf("gradientTransform") is { } transformText && ParseTransform(transformText) is { } parsed)
            {
                matrix = parsed;
            }
            Context unitCtx = ctx;
            if (bboxUnits)
            {
                double[]? box = BBox(path);
                if (box is null || box[2] <= box[0] || box[3] <= box[1])
                {
                    return null;
                }
                matrix = Multiply(matrix, new[] { box[2] - box[0], 0.0, 0.0, box[3] - box[1], box[0], box[1] });
                unitCtx = ctx.WithSize(1.0, 1.0);
            }
            double Coord(string name, string axis, string def)
            {
                string text = AttrOf(name) ?? def;
                if (bboxUnits)
                {
                    if (LengthUnit(text) is { } p)
                    {
                        return p.Unit == "%" ? p.Number / 100 : p.Number;
                    }
                    return LengthUnit(def) is { } d && d.Unit == "%" ? d.Number / 100 : 0.0;
                }
                return Length(text, axis, s, unitCtx) ?? Length(def, axis, s, unitCtx) ?? 0.0;
            }
            var gradientStops = cleaned.Select(c => new Gradient.Stop(c.Offset, Paint.Rgb(c.Rgb[0], c.Rgb[1], c.Rgb[2]))).ToList();
            Gradient made;
            if (node.Name == "linearGradient")
            {
                double x1 = Coord("x1", "x", "0%");
                double y1 = Coord("y1", "y", "0%");
                double x2 = Coord("x2", "x", "100%");
                double y2 = Coord("y2", "y", "0%");
                if (x1 == x2 && y1 == y2)
                {
                    return new GradientPaint(cleaned[^1].Rgb, null, null);
                }
                made = new LinearGradient(x1, y1, x2, y2, gradientStops);
            }
            else
            {
                double cx = Coord("cx", "x", "50%");
                double cy = Coord("cy", "y", "50%");
                double r = Coord("r", "", "50%");
                double fx = AttrOf("fx") is not null ? Coord("fx", "x", "50%") : cx;
                double fy = AttrOf("fy") is not null ? Coord("fy", "y", "50%") : cy;
                double fr = Math.Max(0.0, Coord("fr", "", "0%"));
                if (r <= 0)
                {
                    return new GradientPaint(cleaned[^1].Rgb, null, null);
                }
                made = new RadialGradient(fx, fy, Math.Min(fr, r), cx, cy, r, gradientStops);
            }
            if (Invert(matrix) is null)
            {
                return null;
            }
            return new GradientPaint(null, made, matrix);
        }

        // -- text and images

        private double? First(string? value, string axis, Style style, Context ctx)
        {
            if (value is null)
            {
                return null;
            }
            List<string> parts = Words(value.Replace(',', ' '));
            return parts.Count == 0 ? null : Length(parts[0], axis, style, ctx);
        }

        private void Collect(Node element, Style style, int depth, List<Run> runs, Context ctx)
        {
            double? pendingX = First(element.Get("x"), "x", style, ctx);
            double? pendingY = First(element.Get("y"), "y", style, ctx);
            double pendingDx = First(element.Get("dx"), "x", style, ctx) ?? 0.0;
            double pendingDy = First(element.Get("dy"), "y", style, ctx) ?? 0.0;
            foreach (object child in element.Children)
            {
                if (child is string text)
                {
                    string t = text.Replace("\n", "", StringComparison.Ordinal).Replace("\r", "", StringComparison.Ordinal).Replace('\t', ' ');
                    if (t.Length > 0)
                    {
                        runs.Add(new Run(t, style, pendingX, pendingY, pendingDx, pendingDy));
                        pendingX = pendingY = null;
                        pendingDx = pendingDy = 0.0;
                    }
                }
                else if (child is Node node && node.Name is "tspan" or "a" && depth < 32)
                {
                    Style cs = StyleOf(node, style, ctx);
                    if (Lower(cs.Get("display", "")) != "none")
                    {
                        int before = runs.Count;
                        Collect(node, cs, depth + 1, runs, ctx);
                        bool pendingSet = pendingX is not null || pendingY is not null || pendingDx != 0.0 || pendingDy != 0.0;
                        if (runs.Count > before && pendingSet)
                        {
                            Run run = runs[before];
                            runs[before] = run with
                            {
                                X = run.X ?? pendingX,
                                Y = run.Y ?? pendingY,
                                Dx = run.Dx + pendingDx,
                                Dy = run.Dy + pendingDy,
                            };
                            pendingX = pendingY = null;
                            pendingDx = pendingDy = 0.0;
                        }
                    }
                }
            }
        }

        /// <summary>A <c>text</c> element and its <c>tspan</c> children, as runs in the standard fonts.</summary>
        private void Text(Node node, Style s, Context ctx)
        {
            var runs = new List<Run>();
            Collect(node, s, 0, runs, ctx);
            // White space (xml:space default): spaces collapsed, and trimmed at the ends.
            bool previousSpace = true;
            for (int r = 0; r < runs.Count; r++)
            {
                var sb = new StringBuilder();
                foreach (char ch in runs[r].Text)
                {
                    if (ch == ' ')
                    {
                        if (previousSpace)
                        {
                            continue;
                        }
                        previousSpace = true;
                    }
                    else
                    {
                        previousSpace = false;
                    }
                    sb.Append(ch);
                }
                runs[r] = runs[r] with { Text = sb.ToString() };
            }
            while (runs.Count > 0 && Ends(runs[^1].Text, " "))
            {
                string text = runs[^1].Text[..^1];
                if (text.Length == 0)
                {
                    runs.RemoveAt(runs.Count - 1);
                }
                else
                {
                    runs[^1] = runs[^1] with { Text = text };
                }
            }
            // Chunks start at runs with an absolute position; each is anchored on its own.
            double cx = 0.0, cy = 0.0;
            var chunks = new List<List<Run>>();
            foreach (Run run in runs)
            {
                if (run.X is not null || chunks.Count == 0)
                {
                    chunks.Add(new List<Run>());
                }
                chunks[^1].Add(run);
            }
            foreach (List<Run> chunk in chunks)
            {
                var placed = new List<Placed>();
                foreach (Run run in chunk)
                {
                    if (run.X is { } x)
                    {
                        cx = x;
                    }
                    if (run.Y is { } y)
                    {
                        cy = y;
                    }
                    cx += run.Dx;
                    cy += run.Dy;
                    StandardFont font = FontOf(run.Style);
                    string shown = Showable(font, run.Text);
                    double w = run.Style.FontSize > 0 ? font.Width(shown, run.Style.FontSize) : 0.0;
                    placed.Add(new Placed(shown, run.Style, font, cx, cy));
                    cx += w;
                }
                string anchor = Lower(chunk[0].Style.Get("text-anchor", "start"));
                double shift = 0.0;
                if (anchor is "middle" or "end" && placed.Count > 0)
                {
                    double total = cx - placed[0].X;
                    shift = anchor == "middle" ? -total / 2 : -total;
                }
                foreach (Placed p in placed)
                {
                    DrawRun(p.Shown, p.Style, p.Font, p.X + shift, p.Y, ctx);
                }
            }
        }

        private static readonly HashSet<string> Serif = new(StringComparer.Ordinal)
        {
            "serif", "times", "times new roman", "times-roman", "georgia", "cambria", "garamond",
        };

        private static readonly HashSet<string> Mono = new(StringComparer.Ordinal)
        {
            "monospace", "courier", "courier new", "consolas", "menlo", "monaco", "lucida console",
        };

        private static readonly HashSet<string> Sans = new(StringComparer.Ordinal)
        {
            "sans-serif", "helvetica", "arial", "verdana", "tahoma", "segoe ui", "system-ui", "liberation sans", "dejavu sans",
        };

        private static StandardFont FontOf(Style s)
        {
            string families = Lower(s.Get("font-family", "sans-serif"));
            string baseName = "Helvetica";
            foreach (string family in families.Split(','))
            {
                string name = Strip(Strip(Strip(family), "\"'"));
                if (Serif.Contains(name))
                {
                    baseName = "Times";
                    break;
                }
                if (Mono.Contains(name))
                {
                    baseName = "Courier";
                    break;
                }
                if (Sans.Contains(name))
                {
                    break;
                }
            }
            string weight = Lower(Strip(s.Get("font-weight", "normal")));
            bool numeric = weight.Length is > 0 and <= 4 && weight.All(c => c is >= '0' and <= '9');
            bool bold = weight is "bold" or "bolder" || (numeric && int.Parse(weight, CultureInfo.InvariantCulture) >= 600);
            bool italic = Lower(Strip(s.Get("font-style", "normal"))) is "italic" or "oblique";
            string fontName = baseName == "Times"
                ? bold ? italic ? "Times-BoldItalic" : "Times-Bold" : italic ? "Times-Italic" : "Times-Roman"
                : baseName + (bold ? italic ? "-BoldOblique" : "-Bold" : italic ? "-Oblique" : "");
            return StandardFont.Of(fontName);
        }

        private void DrawRun(string text, Style s, StandardFont font, double x, double y, Context ctx)
        {
            if (Strip(text, " ").Length == 0 || !(s.FontSize > 0) || !Finite(x, y))
            {
                return;
            }
            if (Hidden.Contains(Lower(s.Get("visibility", ""))))
            {
                return;
            }
            if (PaintOf(s.Get("fill", "black"), s) is not { } paint)
            {
                return;
            }
            double alpha = ctx.Alpha * Opacity(s.Get("fill-opacity"));
            double[] rgb;
            if (paint.Gradient is null)
            {
                rgb = paint.Rgb!;
                alpha *= paint.Alpha;
            }
            else
            {
                // Text is filled with the gradient's first color.
                Node? stop = GradientChain(paint.Gradient).SelectMany(g => g.Kids).FirstOrDefault(c => c.Name == "stop");
                if (stop is null)
                {
                    return;
                }
                double[]? parsed = ParseColor(StyleOf(stop, new Style(), ctx).Get("stop-color", "black"));
                rgb = parsed is not null ? new[] { parsed[0], parsed[1], parsed[2] } : new[] { 0.0, 0, 0 };
            }
            if (alpha <= 0)
            {
                return;
            }
            var scopes = new List<GraphicsScope>();
            try
            {
                if (alpha < 1)
                {
                    scopes.Add(_page.Opacity(alpha));
                }
                scopes.Add(_page.Transform(1, 0, 0, -1, x, y));
                _page.DrawText(text, 0, 0, font.Name, s.FontSize, Paint.Rgb(rgb[0], rgb[1], rgb[2]));
            }
            finally
            {
                Close(scopes);
            }
        }

        private void DrawImage(Node node, Style s, Context ctx)
        {
            if (Hidden.Contains(Lower(s.Get("visibility", ""))))
            {
                return;
            }
            if (!node.ImageRead)
            {
                node.Image = DataImage(node.Attr("href", ""));
                node.ImageRead = true;
            }
            Image? image = node.Image;
            if (image is null)
            {
                return;
            }
            double x = Attr(node, "x", "x", s, ctx);
            double y = Attr(node, "y", "y", s, ctx);
            double? w = Length(node.Get("width"), "x", s, ctx);
            double? h = Length(node.Get("height"), "y", s, ctx);
            double iw = image.Width;
            double ih = image.Height;
            double width, height;
            if (w is null && h is null)
            {
                width = iw;
                height = ih;
            }
            else if (w is null)
            {
                height = h!.Value;
                width = height * iw / ih;
            }
            else if (h is null)
            {
                width = w.Value;
                height = width * ih / iw;
            }
            else
            {
                width = w.Value;
                height = h.Value;
            }
            if (!(0 < width && width < double.PositiveInfinity && 0 < height && height < double.PositiveInfinity))
            {
                return;
            }
            var scopes = new List<GraphicsScope>();
            try
            {
                if (ctx.Alpha < 1)
                {
                    scopes.Add(_page.Opacity(ctx.Alpha));
                }
                scopes.Add(_page.Clip(new Shape().Rect(x, y, width, height)));
                GraphicsScope? scope = Viewport(new[] { 0.0, 0.0, iw, ih }, new[] { x, y, width, height }, node.Attr("preserveAspectRatio", ""));
                if (scope is null)
                {
                    return;
                }
                scopes.Add(scope);
                scopes.Add(_page.Transform(1, 0, 0, -1, 0, ih));
                _page.DrawImage(image, 0, 0, iw, ih);
            }
            finally
            {
                Close(scopes);
            }
        }
    }

    /// <summary>The numbers of a <c>points</c> attribute, up to the first error, in pairs.</summary>
    private static List<double> Points(string value)
    {
        var result = new List<double>();
        int pos = Skip(value, 0);
        while (pos < value.Length)
        {
            if (ScanNumber(value, pos) is not { } scanned)
            {
                break;
            }
            result.Add(scanned.Value);
            pos = Skip(value, scanned.End);
        }
        if (result.Count % 2 == 1)
        {
            result.RemoveAt(result.Count - 1);
        }
        return result;
    }

    /// <summary>The text with characters the font cannot show as <c>?</c>.</summary>
    private static string Showable(StandardFont font, string text)
    {
        if (font.CanEncode(text))
        {
            return text;
        }
        var sb = new StringBuilder();
        for (int i = 0; i < text.Length; i++)
        {
            string ch = i + 1 < text.Length && char.IsSurrogatePair(text[i], text[i + 1]) ? text.Substring(i++, 2) : text[i].ToString();
            sb.Append(font.CanEncode(ch) ? ch : "?");
        }
        return sb.ToString();
    }

    /// <summary>The image of a <c>data:</c> URI with base64 data; null for anything else.</summary>
    private static Image? DataImage(string href)
    {
        href = Strip(href);
        if (href.Length < 5 || Lower(href[..5]) != "data:")
        {
            return null;
        }
        int comma = href.IndexOf(',');
        if (comma < 0 || !Ends(Lower(href[5..comma]), ";base64"))
        {
            return null;
        }
        string body = string.Concat(href[(comma + 1)..].Where(c => !IsWs(c)));
        int end = body.Length;
        while (end > 0 && body[end - 1] == '=')
        {
            end--;
        }
        if (body.Length % 4 != 0 || body.Length - end > 2
            || !body[..end].All(c => c is >= 'A' and <= 'Z' or >= 'a' and <= 'z' or >= '0' and <= '9' or '+' or '/'))
        {
            return null;
        }
        try
        {
            return Image.FromBytes(Convert.FromBase64String(body));
        }
        catch (ArgumentException)
        {
            return null;
        }
        catch (FormatException)
        {
            return null;
        }
    }
}
