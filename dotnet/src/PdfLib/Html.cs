using System.Globalization;
using System.Text;
using System.Text.RegularExpressions;

namespace PdfLib;

/// <summary>
/// HTML and CSS to PDF, for <see cref="Document.AddHtml"/>: a small layout engine for documents,
/// not a web browser. The same as the Python package's <c>pdflib.html</c>; see the README for the
/// HTML and CSS it understands.
/// </summary>
internal static class Html
{
    private const int MaxDepth = 200; // deeper elements are folded into their parent

    internal static bool Ws(int c) => c is ' ' or '\t' or '\n' or '\r' or '\f';

    /// <summary>ASCII lower case: tag, attribute and property names.</summary>
    internal static string Lower(string text)
    {
        var chars = text.ToCharArray();
        for (int i = 0; i < chars.Length; i++)
        {
            if (chars[i] is >= 'A' and <= 'Z')
            {
                chars[i] = (char)(chars[i] + 32);
            }
        }
        return new string(chars);
    }

    private static bool Letter(char c) => c is >= 'a' and <= 'z' or >= 'A' and <= 'Z';

    private static bool Digit(char c) => c is >= '0' and <= '9';

    private static bool Hex(char c) => Digit(c) || c is >= 'a' and <= 'f' or >= 'A' and <= 'F';

    /// <summary><paramref name="text"/> without HTML whitespace (and <paramref name="extra"/>) at either end.</summary>
    internal static string Strip(string text, string extra = "")
    {
        int start = 0;
        int end = text.Length;
        while (start < end && (Ws(text[start]) || extra.Contains(text[start])))
        {
            start++;
        }
        while (end > start && (Ws(text[end - 1]) || extra.Contains(text[end - 1])))
        {
            end--;
        }
        return text[start..end];
    }

    private static string RStrip(string text)
    {
        int end = text.Length;
        while (end > 0 && Ws(text[end - 1]))
        {
            end--;
        }
        return text[..end];
    }

    /// <summary>Split at HTML whitespace.</summary>
    internal static List<string> Split(string text)
    {
        var output = new List<string>();
        int start = -1;
        for (int i = 0; i <= text.Length; i++)
        {
            bool space = i == text.Length || Ws(text[i]);
            if (space)
            {
                if (start >= 0)
                {
                    output.Add(text[start..i]);
                }
                start = -1;
            }
            else if (start < 0)
            {
                start = i;
            }
        }
        return output;
    }

    /// <summary>Split a CSS value at whitespace, but not inside parentheses.</summary>
    private static List<string> Values(string text)
    {
        var output = new List<string>();
        var value = new StringBuilder();
        int depth = 0;
        foreach (string word in Split(text))
        {
            value.Append(value.Length == 0 ? "" : " ").Append(word);
            depth = Math.Max(0, depth + word.Count(c => c == '(') - word.Count(c => c == ')'));
            if (depth == 0)
            {
                output.Add(value.ToString());
                value.Clear();
            }
        }
        if (value.Length > 0)
        {
            output.Add(value.ToString());
        }
        return output;
    }

    private static string Chars(int codePoint) => char.ConvertFromUtf32(codePoint);

    /// <summary>The code points of <paramref name="text"/>, each as a string; a lone surrogate as itself.</summary>
    private static IEnumerable<(int CodePoint, string Text)> CodePoints(string text)
    {
        for (int i = 0; i < text.Length;)
        {
            if (char.IsHighSurrogate(text[i]) && i + 1 < text.Length && char.IsLowSurrogate(text[i + 1]))
            {
                yield return (char.ConvertToUtf32(text[i], text[i + 1]), text.Substring(i, 2));
                i += 2;
            }
            else
            {
                yield return (text[i], text[i].ToString());
                i++;
            }
        }
    }

    // -- entities

    private const string Latin1 = "nbsp iexcl cent pound curren yen brvbar sect uml copy ordf laquo not shy "
        + "reg macr deg plusmn sup2 sup3 acute micro para middot cedil sup1 ordm raquo frac14 frac12 frac34 iquest "
        + "Agrave Aacute Acirc Atilde Auml Aring AElig Ccedil Egrave Eacute Ecirc Euml Igrave Iacute Icirc Iuml ETH "
        + "Ntilde Ograve Oacute Ocirc Otilde Ouml times Oslash Ugrave Uacute Ucirc Uuml Yacute THORN szlig agrave "
        + "aacute acirc atilde auml aring aelig ccedil egrave eacute ecirc euml igrave iacute icirc iuml eth ntilde "
        + "ograve oacute ocirc otilde ouml divide oslash ugrave uacute ucirc uuml yacute thorn yuml";
    private const string Other = "amp 38 lt 60 gt 62 quot 34 apos 39 OElig 338 oelig 339 Scaron 352 "
        + "scaron 353 Yuml 376 fnof 402 circ 710 tilde 732 ensp 8194 emsp 8195 thinsp 8201 zwnj 8204 zwj 8205 "
        + "lrm 8206 rlm 8207 ndash 8211 mdash 8212 lsquo 8216 rsquo 8217 sbquo 8218 ldquo 8220 rdquo 8221 "
        + "bdquo 8222 dagger 8224 Dagger 8225 bull 8226 hellip 8230 permil 8240 prime 8242 Prime 8243 "
        + "lsaquo 8249 rsaquo 8250 euro 8364 trade 8482 larr 8592 uarr 8593 rarr 8594 darr 8595 harr 8596 "
        + "minus 8722 le 8804 ge 8805 ne 8800 infin 8734";
    private static readonly Dictionary<string, string> Entities = MakeEntities();

    private static Dictionary<string, string> MakeEntities()
    {
        var output = new Dictionary<string, string>();
        string[] names = Latin1.Split(' ');
        for (int i = 0; i < names.Length; i++)
        {
            output[names[i]] = Chars(0xA0 + i);
        }
        string[] other = Other.Split(' ');
        for (int i = 0; i < other.Length; i += 2)
        {
            output[other[i]] = Chars(int.Parse(other[i + 1], CultureInfo.InvariantCulture));
        }
        return output;
    }

    /// <summary>Character references replaced; unknown ones kept as written.</summary>
    internal static string Decode(string text)
    {
        if (!text.Contains('&'))
        {
            return text;
        }
        var output = new StringBuilder();
        int i = 0;
        int n = text.Length;
        while (i < n)
        {
            int j = text.IndexOf('&', i);
            if (j < 0)
            {
                output.Append(text, i, n - i);
                break;
            }
            output.Append(text, i, j - i);
            int k = j + 1;
            if (k < n && text[k] == '#')
            {
                k++;
                bool hexadecimal = k < n && text[k] is 'x' or 'X';
                if (hexadecimal)
                {
                    k++;
                }
                int start = k;
                while (k < n && (Digit(text[k]) || (hexadecimal && Hex(text[k]))))
                {
                    k++;
                }
                if (k > start)
                {
                    long value = k - start <= 8
                        ? long.Parse(text[start..k], hexadecimal ? NumberStyles.HexNumber : NumberStyles.None,
                            CultureInfo.InvariantCulture)
                        : 0;
                    if (value == 0 || value > 0x10FFFF || value is >= 0xD800 and <= 0xDFFF)
                    {
                        value = 0xFFFD;
                    }
                    output.Append(Chars((int)value));
                    i = k < n && text[k] == ';' ? k + 1 : k;
                    continue;
                }
            }
            else
            {
                while (k < n && k - j <= 10 && (Letter(text[k]) || Digit(text[k])))
                {
                    k++;
                }
                if (k < n && text[k] == ';' && Entities.TryGetValue(text[(j + 1)..k], out string? named))
                {
                    output.Append(named);
                    i = k + 1;
                    continue;
                }
            }
            output.Append('&');
            i = j + 1;
        }
        return output.ToString();
    }

    // -- parsing

    internal sealed class Node
    {
        internal Node(string tag, Dictionary<string, string> attrs)
        {
            Tag = tag;
            Attrs = attrs;
        }

        internal string Tag { get; }

        /// <summary>The attributes; their order does not matter.</summary>
        internal Dictionary<string, string> Attrs { get; }

        internal List<object> Kids { get; } = new(); // Node or string
    }

    private static readonly HashSet<string> Void = new()
    {
        "area", "base", "br", "col", "embed", "hr", "img", "input", "link", "meta", "param", "source", "track", "wbr",
    };
    private static readonly HashSet<string> Raw = new() { "script", "style", "title", "textarea" };
    private static readonly HashSet<string> ClosesP = new()
    {
        "address", "article", "aside", "blockquote", "div", "dl", "fieldset", "figcaption", "figure", "footer",
        "form", "h1", "h2", "h3", "h4", "h5", "h6", "header", "hr", "main", "nav", "ol", "p", "pre", "section",
        "table", "ul", "li", "dd", "dt", "center", "details", "summary",
    };
    private static readonly HashSet<string> Scope = new()
    {
        "#root", "html", "table", "td", "th", "caption", "button", "template",
    };
    private static readonly HashSet<string> Headings = new() { "h1", "h2", "h3", "h4", "h5", "h6" };
    private static readonly HashSet<string> TableParts = new()
    {
        "table", "td", "th", "tr", "thead", "tbody", "tfoot", "caption",
    };
    private static readonly HashSet<string> LiScope = new(Scope) { "ul", "ol" };
    private static readonly HashSet<string> DlScope = new(Scope) { "dl" };

    internal sealed class Parser
    {
        internal Parser()
        {
            Stack = new List<Node> { Root };
        }

        internal Node Root { get; } = new("#root", new Dictionary<string, string>());

        internal List<Node> Stack { get; }

        internal List<string> Styles { get; } = new();

        internal string? Title { get; set; }

        private readonly StringBuilder _pending = new(); // text not yet added to the open element

        internal void Text(string text) => _pending.Append(text);

        /// <summary>Adds the text read since the last tag to the open element.</summary>
        internal void Flush()
        {
            if (_pending.Length > 0)
            {
                Stack[^1].Kids.Add(_pending.ToString());
                _pending.Clear();
            }
        }

        /// <summary>Close the innermost open element among targets, unless a boundaries element is met first.</summary>
        internal void Close(ICollection<string> targets, ICollection<string> boundaries)
        {
            for (int i = Stack.Count - 1; i > 0; i--)
            {
                string tag = Stack[i].Tag;
                if (targets.Contains(tag))
                {
                    Stack.RemoveRange(i, Stack.Count - i);
                    return;
                }
                if (boundaries.Contains(tag))
                {
                    return;
                }
            }
        }

        internal Node Start(string tag, Dictionary<string, string> attrs, bool selfClosing)
        {
            Flush();
            if (ClosesP.Contains(tag))
            {
                Close(new[] { "p" }, Scope);
            }
            switch (tag)
            {
                case "li":
                    Close(new[] { "li" }, LiScope);
                    break;
                case "dd" or "dt":
                    Close(new[] { "dd", "dt" }, DlScope);
                    break;
                case "tr":
                    Close(new[] { "tr" }, new[] { "table" });
                    break;
                case "td" or "th":
                    Close(new[] { "td", "th" }, new[] { "tr", "table" });
                    break;
                case "thead" or "tbody" or "tfoot":
                    Close(new[] { "thead", "tbody", "tfoot" }, new[] { "table" });
                    break;
            }
            if (Headings.Contains(tag) && Headings.Contains(Stack[^1].Tag))
            {
                Stack.RemoveAt(Stack.Count - 1);
            }
            var node = new Node(tag, attrs);
            Stack[^1].Kids.Add(node);
            if (!Void.Contains(tag) && !selfClosing && Stack.Count < MaxDepth)
            {
                Stack.Add(node);
            }
            return node;
        }

        internal void End(string tag)
        {
            Flush();
            if (tag == "br")
            {
                Start("br", new Dictionary<string, string>(), true);
                return;
            }
            Close(new[] { tag }, TableParts.Contains(tag) ? Array.Empty<string>() : new[] { "td", "th", "table", "caption" });
        }
    }

    private static bool NameEnd(char c) => Ws(c) || c is '/' or '>';

    internal static Parser Parse(string source)
    {
        source = source.Replace("\r\n", "\n").Replace('\r', '\n');
        string lowered = Lower(source);
        var p = new Parser();
        int n = source.Length;
        int i = 0;
        while (i < n)
        {
            int j = source.IndexOf('<', i);
            if (j < 0)
            {
                p.Text(Decode(source[i..]));
                break;
            }
            if (j > i)
            {
                p.Text(Decode(source[i..j]));
            }
            i = j;
            if (string.CompareOrdinal(source, i, "<!--", 0, 4) == 0)
            {
                int k = source.IndexOf("-->", i + 4, StringComparison.Ordinal);
                i = k < 0 ? n : k + 3;
            }
            else if (i + 1 < n && source[i + 1] is '!' or '?')
            {
                int k = source.IndexOf('>', i);
                i = k < 0 ? n : k + 1;
            }
            else if (i + 2 < n && source[i + 1] == '/' && Letter(source[i + 2]))
            {
                int k = i + 2;
                while (k < n && !NameEnd(source[k]))
                {
                    k++;
                }
                string name = lowered[(i + 2)..k];
                k = source.IndexOf('>', k);
                i = k < 0 ? n : k + 1;
                p.End(name);
            }
            else if (i + 1 < n && Letter(source[i + 1]))
            {
                int k = i + 1;
                while (k < n && !NameEnd(source[k]))
                {
                    k++;
                }
                string name = lowered[(i + 1)..k];
                var attrs = new Dictionary<string, string>();
                bool selfClosing = false;
                while (k < n)
                {
                    while (k < n && Ws(source[k]))
                    {
                        k++;
                    }
                    if (k >= n)
                    {
                        break;
                    }
                    if (source[k] == '>')
                    {
                        k++;
                        break;
                    }
                    if (k + 1 < n && source[k] == '/' && source[k + 1] == '>')
                    {
                        selfClosing = true;
                        k += 2;
                        break;
                    }
                    if (source[k] == '/')
                    {
                        k++;
                        continue;
                    }
                    int start = k;
                    k++;
                    while (k < n && !Ws(source[k]) && source[k] is not ('=' or '/' or '>'))
                    {
                        k++;
                    }
                    string key = lowered[start..k];
                    while (k < n && Ws(source[k]))
                    {
                        k++;
                    }
                    string value = "";
                    if (k < n && source[k] == '=')
                    {
                        k++;
                        while (k < n && Ws(source[k]))
                        {
                            k++;
                        }
                        if (k < n && source[k] is '"' or '\'')
                        {
                            int close = source.IndexOf(source[k], k + 1);
                            if (close < 0)
                            {
                                close = n;
                            }
                            value = source[(k + 1)..close];
                            k = close + 1;
                        }
                        else
                        {
                            start = k;
                            while (k < n && !Ws(source[k]) && source[k] != '>')
                            {
                                k++;
                            }
                            value = source[start..k];
                        }
                    }
                    attrs.TryAdd(key, Decode(value));
                }
                i = Math.Min(k, n);
                Node node = p.Start(name, attrs, selfClosing);
                if (Raw.Contains(name) && !selfClosing)
                {
                    int end = lowered.IndexOf("</" + name, i, StringComparison.Ordinal);
                    if (end < 0)
                    {
                        end = n;
                    }
                    string raw = source[i..end];
                    if (ReferenceEquals(p.Stack[^1], node))
                    {
                        p.Stack.RemoveAt(p.Stack.Count - 1);
                    }
                    switch (name)
                    {
                        case "style":
                            p.Styles.Add(raw);
                            break;
                        case "title":
                            p.Title ??= string.Join(" ", Split(Decode(raw)));
                            break;
                        case "textarea":
                            node.Kids.Add(Decode(raw));
                            break;
                    }
                    end = source.IndexOf('>', end);
                    i = end < 0 ? n : end + 1;
                }
                else if (name == "pre" && i < n && source[i] == '\n')
                {
                    i++; // a newline just after <pre> is not part of its text
                }
            }
            else
            {
                p.Text("<");
                i++;
            }
        }
        p.Flush();
        return p;
    }

    // -- CSS

    /// <summary>The most work the style sheets may take: for each element, the rules that may apply to it and their declarations.</summary>
    internal const long MaxStyleWork = 50_000_000;

    private const int MaxBoxes = 16; // floats and flex containers deeper in each other are ordinary blocks
    private const int MaxBeside = 200; // floats next to each other; more go below them
    private const double Slack = 0.001; // added to the width of text, for it not to wrap
    private const double Near = 1e-6; // lengths closer than this are the same

    private static readonly Regex Selector =
        new(@"^(\*|[a-zA-Z][a-zA-Z0-9-]*)?((?:[.#][a-zA-Z0-9_-]+)*)\z", RegexOptions.CultureInvariant);
    private static readonly Regex PartPattern = new(@"[.#][a-zA-Z0-9_-]+", RegexOptions.CultureInvariant);
    private static readonly Regex Number =
        new(@"^([+-]?(?:[0-9]+(?:\.[0-9]*)?|\.[0-9]+))([a-z%]*)\z", RegexOptions.CultureInvariant);

    private static double ParseNumber(string text) =>
        double.Parse(text, NumberStyles.Float, CultureInfo.InvariantCulture);

    internal readonly record struct Declaration(string Name, string Value);

    internal sealed class Rule
    {
        internal Rule(string? tag, List<string> ids, List<string> classes, int order, List<Declaration> declarations)
        {
            Tag = tag;
            Ids = ids;
            Classes = classes;
            Specificity = ids.Count * 10000 + classes.Count * 100 + (tag is not null ? 1 : 0);
            Order = order;
            Declarations = declarations;
        }

        internal string? Tag { get; }

        internal List<string> Ids { get; }

        internal List<string> Classes { get; }

        internal int Specificity { get; }

        internal int Order { get; }

        internal List<Declaration> Declarations { get; }

        /// <summary>The key the rule is found by: every element it matches has this key among its own.</summary>
        internal string Bucket => Ids.Count > 0 ? "#" + Ids[0] : Classes.Count > 0 ? "." + Classes[0] : Tag ?? "*";

        /// <summary>Whether the rule applies to <paramref name="node"/>, whose class names are <paramref name="classes"/>.</summary>
        internal bool Matches(Node node, HashSet<string> classes)
        {
            if (Tag is not null && Tag != node.Tag)
            {
                return false;
            }
            foreach (string id in Ids)
            {
                if (!node.Attrs.TryGetValue("id", out string? have) || have != id)
                {
                    return false;
                }
            }
            return Classes.All(classes.Contains);
        }
    }

    /// <summary>
    /// The rules of a document's style sheets, by what they select, so that each element is tried
    /// only against those that may apply to it.
    /// </summary>
    internal sealed class RuleIndex
    {
        private readonly Dictionary<string, List<Rule>> _buckets;

        internal RuleIndex(IEnumerable<Rule> rules) =>
            _buckets = rules.GroupBy(r => r.Bucket).ToDictionary(g => g.Key, g => g.ToList(), StringComparer.Ordinal);

        private static HashSet<string> ClassesOf(Node node) =>
            new(Split(node.Attrs.GetValueOrDefault("class", "")), StringComparer.Ordinal);

        private static List<string> Keys(Node node, HashSet<string> classes)
        {
            var keys = new List<string> { "*", node.Tag };
            if (node.Attrs.TryGetValue("id", out string? id))
            {
                keys.Add("#" + id);
            }
            keys.AddRange(classes.Select(name => "." + name));
            return keys;
        }

        /// <summary>The rules that apply to <paramref name="node"/>, in the order they apply.</summary>
        internal IEnumerable<Rule> Matching(Node node)
        {
            if (_buckets.Count == 0)
            {
                return Array.Empty<Rule>();
            }
            var classes = ClassesOf(node);
            return Keys(node, classes)
                .SelectMany(key => _buckets.TryGetValue(key, out var rules) ? rules : Enumerable.Empty<Rule>())
                .Where(r => r.Matches(node, classes)).OrderBy(r => r.Specificity).ThenBy(r => r.Order);
        }

        /// <summary>
        /// Refuses style sheets that would take more than <see cref="MaxStyleWork"/> to apply to
        /// <paramref name="root"/> and what is in it.
        /// </summary>
        internal void CheckWork(Node root)
        {
            if (_buckets.Count == 0)
            {
                return;
            }
            var work = _buckets.ToDictionary(b => b.Key, b => b.Value.Sum(r => r.Declarations.Count + 1L), StringComparer.Ordinal);
            long total = 0;
            var stack = new Stack<Node>();
            stack.Push(root);
            while (stack.Count > 0)
            {
                Node node = stack.Pop();
                foreach (string key in Keys(node, ClassesOf(node)))
                {
                    total += work.GetValueOrDefault(key);
                }
                if (total > MaxStyleWork)
                {
                    throw new ArgumentException($"the HTML's style sheets would take more than {MaxStyleWork} steps to apply");
                }
                foreach (Node kid in node.Kids.OfType<Node>())
                {
                    stack.Push(kid);
                }
            }
        }
    }

    internal static List<Declaration> Declarations(string text)
    {
        var output = new List<Declaration>();
        foreach (string item in text.Split(';'))
        {
            int colon = item.IndexOf(':');
            if (colon < 0)
            {
                continue;
            }
            string name = Lower(Strip(item[..colon]));
            string value = Strip(item[(colon + 1)..]);
            if (Lower(value).EndsWith("important", StringComparison.Ordinal))
            {
                // "!important", or "! important": no priority here
                string head = RStrip(value[..^9]);
                if (head.EndsWith('!'))
                {
                    value = Strip(head[..^1]);
                }
            }
            if (name.Length > 0 && value.Length > 0)
            {
                output.Add(new Declaration(name, value));
            }
        }
        return output;
    }

    /// <summary>Adds the rules of a style sheet, after those in <paramref name="rules"/>.</summary>
    internal static void Stylesheet(string text, List<Rule> rules)
    {
        var uncommented = new StringBuilder(); // comments become spaces
        int from = 0;
        while (true)
        {
            int start = text.IndexOf("/*", from, StringComparison.Ordinal);
            if (start < 0)
            {
                uncommented.Append(text, from, text.Length - from);
                break;
            }
            uncommented.Append(text, from, start - from).Append(' ');
            int close = text.IndexOf("*/", start + 2, StringComparison.Ordinal);
            if (close < 0)
            {
                break;
            }
            from = close + 2;
        }
        text = uncommented.ToString();
        int n = text.Length;
        int i = 0;
        int semicolon = -1; // the next of each, n for none: found once, not again for every at-rule
        int open = -1;
        while (i < n)
        {
            while (i < n && Ws(text[i]))
            {
                i++;
            }
            if (i >= n)
            {
                break;
            }
            if (text[i] == '@') // @media, @page, @import ...: skipped, with their blocks
            {
                if (semicolon < i)
                {
                    semicolon = text.IndexOf(';', i);
                    semicolon = semicolon < 0 ? n : semicolon;
                }
                if (open < i)
                {
                    open = text.IndexOf('{', i);
                    open = open < 0 ? n : open;
                }
                if (open == n || semicolon < open)
                {
                    i = semicolon + 1;
                    continue;
                }
                int depth = 0;
                int k = open;
                while (k < n)
                {
                    if (text[k] == '{')
                    {
                        depth++;
                    }
                    else if (text[k] == '}')
                    {
                        depth--;
                        if (depth == 0)
                        {
                            break;
                        }
                    }
                    k++;
                }
                i = k + 1;
                continue;
            }
            int brace = text.IndexOf('{', i);
            if (brace < 0)
            {
                break;
            }
            int end = text.IndexOf('}', brace);
            if (end < 0)
            {
                end = n;
            }
            var declarations = Declarations(text[(brace + 1)..end]);
            foreach (string raw in text[i..brace].Split(','))
            {
                string selector = Strip(raw);
                Match m = Selector.Match(selector);
                if (selector.Length == 0 || !m.Success)
                {
                    continue;
                }
                string? tag = m.Groups[1].Success && m.Groups[1].Value.Length > 0 && m.Groups[1].Value != "*"
                    ? Lower(m.Groups[1].Value) : null;
                var ids = new List<string>();
                var classes = new List<string>();
                foreach (Match part in PartPattern.Matches(m.Groups[2].Value))
                {
                    (part.Value[0] == '#' ? ids : classes).Add(part.Value[1..]);
                }
                rules.Add(new Rule(tag, ids, classes, rules.Count, declarations));
            }
            i = end + 1;
        }
    }

    private const string Ua = """
        html, body, div, p, h1, h2, h3, h4, h5, h6, ul, ol, dl, dt, dd, blockquote, pre, hr, address, article, aside,
        footer, header, main, nav, section, figure, figcaption, center, form, fieldset, details, summary, caption
        { display: block }
        li { display: list-item }
        table { display: table; margin-top: 0.5em; margin-bottom: 0.5em }
        head, script, style, title, meta, link, template, base, area, map, col, colgroup { display: none }
        p, ul, ol, dl, blockquote, figure, pre { margin-top: 1em; margin-bottom: 1em }
        h1 { font-size: 2em; margin-top: 0.67em; margin-bottom: 0.67em }
        h2 { font-size: 1.5em; margin-top: 0.83em; margin-bottom: 0.83em }
        h3 { font-size: 1.17em; margin-top: 1em; margin-bottom: 1em }
        h4 { margin-top: 1.33em; margin-bottom: 1.33em }
        h5 { font-size: 0.83em; margin-top: 1.67em; margin-bottom: 1.67em }
        h6 { font-size: 0.67em; margin-top: 2.33em; margin-bottom: 2.33em }
        h1, h2, h3, h4, h5, h6, b, strong, th { font-weight: bold }
        ul, ol { padding-inline-start: 30pt }
        blockquote, figure { margin-left: 30pt; margin-right: 30pt }
        dd { margin-inline-start: 30pt }
        pre, code, kbd, samp, tt { font-family: monospace }
        pre { white-space: pre }
        hr { margin: 0.5em auto }
        i, em, cite, var, dfn, address { font-style: italic }
        u, ins { text-decoration: underline }
        s, strike, del { text-decoration: line-through }
        small { font-size: smaller }
        big { font-size: larger }
        sub { vertical-align: sub; font-size: smaller }
        sup { vertical-align: super; font-size: smaller }
        mark { background-color: yellow }
        center, th, caption { text-align: center }
        """;
    private static readonly Dictionary<string, List<Declaration>> UaRules = MakeUaRules();

    private static Dictionary<string, List<Declaration>> MakeUaRules()
    {
        var rules = new List<Rule>();
        Stylesheet(Ua, rules);
        var output = new Dictionary<string, List<Declaration>>();
        foreach (Rule rule in rules)
        {
            string key = rule.Tag ?? "";
            if (!output.TryGetValue(key, out var list))
            {
                output[key] = list = new List<Declaration>();
            }
            list.AddRange(rule.Declarations);
        }
        return output;
    }

    private static readonly Dictionary<string, (int R, int G, int B)> Named = new()
    {
        ["black"] = (0, 0, 0), ["silver"] = (192, 192, 192), ["gray"] = (128, 128, 128), ["grey"] = (128, 128, 128),
        ["white"] = (255, 255, 255), ["maroon"] = (128, 0, 0), ["red"] = (255, 0, 0), ["purple"] = (128, 0, 128),
        ["fuchsia"] = (255, 0, 255), ["magenta"] = (255, 0, 255), ["green"] = (0, 128, 0), ["lime"] = (0, 255, 0),
        ["olive"] = (128, 128, 0), ["yellow"] = (255, 255, 0), ["navy"] = (0, 0, 128), ["blue"] = (0, 0, 255),
        ["teal"] = (0, 128, 128), ["aqua"] = (0, 255, 255), ["cyan"] = (0, 255, 255), ["orange"] = (255, 165, 0),
        ["darkgray"] = (169, 169, 169), ["darkgrey"] = (169, 169, 169), ["lightgray"] = (211, 211, 211),
        ["lightgrey"] = (211, 211, 211), ["brown"] = (165, 42, 42), ["pink"] = (255, 192, 203),
        ["gold"] = (255, 215, 0), ["darkblue"] = (0, 0, 139), ["darkred"] = (139, 0, 0), ["darkgreen"] = (0, 100, 0),
    };

    internal static readonly double[] Transparent = { -1, -1, -1 }; // "no color"

    /// <summary>A CSS color as RGB from 0 to 1, <see cref="Transparent"/>, or null if not one.</summary>
    internal static double[]? ParseColor(string value)
    {
        string v = Lower(Strip(value));
        if (v == "transparent")
        {
            return Transparent;
        }
        if (Named.TryGetValue(v, out var named))
        {
            return new[] { named.R / 255.0, named.G / 255.0, named.B / 255.0 };
        }
        if (v.StartsWith('#'))
        {
            string h = v[1..];
            if (!h.All(c => "0123456789abcdef".Contains(c)))
            {
                return null;
            }
            static int Nibble(char c) => c <= '9' ? c - '0' : c - 'a' + 10;
            if (h.Length is 3 or 4)
            {
                h = string.Concat(h.Select(c => new string(c, 2)));
            }
            if (h.Length is 6 or 8)
            {
                double Part(int i) => (Nibble(h[i]) * 16 + Nibble(h[i + 1])) / 255.0;
                return OnWhite(Part(0), Part(2), Part(4), h.Length == 8 ? Part(6) : 1.0);
            }
            return null;
        }
        if ((v.StartsWith("rgb(", StringComparison.Ordinal) || v.StartsWith("rgba(", StringComparison.Ordinal))
            && v.EndsWith(')'))
        {
            string inner = v[(v.IndexOf('(') + 1)..^1].Replace(',', ' ').Replace('/', ' ');
            var parts = Split(inner);
            if (parts.Count < 3)
            {
                return null;
            }
            var output = new double[3];
            for (int i = 0; i < 3; i++)
            {
                Match m = Number.Match(parts[i]);
                if (!m.Success || m.Groups[2].Value is not ("" or "%"))
                {
                    return null;
                }
                double number = ParseNumber(m.Groups[1].Value);
                if (m.Groups[2].Value == "%")
                {
                    number = number * 255 / 100;
                }
                output[i] = Math.Min(255.0, Math.Max(0.0, number)) / 255;
            }
            double alpha = 1.0;
            if (parts.Count > 3)
            {
                Match m = Number.Match(parts[3]);
                if (!m.Success || m.Groups[2].Value is not ("" or "%"))
                {
                    return null;
                }
                alpha = Math.Min(1.0, Math.Max(0.0, ParseNumber(m.Groups[1].Value) / (m.Groups[2].Value == "%" ? 100 : 1)));
            }
            return OnWhite(output[0], output[1], output[2], alpha);
        }
        return null;
    }

    /// <summary>A color that lets some of what is behind it through, as it looks on white paper.</summary>
    private static double[] OnWhite(double r, double g, double b, double alpha)
    {
        if (alpha == 0)
        {
            return Transparent;
        }
        if (alpha == 1)
        {
            return new[] { r, g, b };
        }
        double rest = 1 - alpha;
        return new[] { r * alpha + rest, g * alpha + rest, b * alpha + rest };
    }

    /// <summary>A CSS length in points; null if not one. Numbers without a unit are pixels.</summary>
    internal static double? Length(string value, double em, double @base)
    {
        Match m = Number.Match(Lower(Strip(value)));
        if (!m.Success)
        {
            return null;
        }
        double n = ParseNumber(m.Groups[1].Value);
        return m.Groups[2].Value switch
        {
            "" or "px" => n * 0.75,
            "pt" => n,
            "pc" => n * 12,
            "in" => n * 72,
            "cm" => n * 72 / 2.54,
            "mm" => n * 72 / 25.4,
            "em" => n * em,
            "rem" => n * @base,
            "ex" => n * em / 2,
            _ => null,
        };
    }

    private static readonly Dictionary<string, double> Sizes = new()
    {
        ["xx-small"] = 0.5625, ["x-small"] = 0.625, ["small"] = 0.8125, ["medium"] = 1.0, ["large"] = 1.125,
        ["x-large"] = 1.5, ["xx-large"] = 2.0, ["xxx-large"] = 3.0,
    };
    private static readonly string[] FontTagSizes = { "x-small", "small", "medium", "large", "x-large", "xx-large", "xxx-large" };
    private static readonly HashSet<string> ListTypes = new()
    {
        "disc", "circle", "square", "decimal", "lower-alpha", "lower-latin", "upper-alpha", "upper-latin",
        "lower-roman", "upper-roman", "none",
    };
    private static readonly Dictionary<string, string> TypeAttr = new()
    {
        ["1"] = "decimal", ["a"] = "lower-alpha", ["A"] = "upper-alpha", ["i"] = "lower-roman", ["I"] = "upper-roman",
        ["disc"] = "disc", ["circle"] = "circle", ["square"] = "square",
    };

    /// <summary>How far a round corner reaches across and down; these can be percentages.</summary>
    internal readonly record struct Radius(double Across, bool OfWidth, double Down, bool OfHeight);

    internal sealed class Style
    {
        internal List<string> Family = new();
        internal bool Bold;
        internal bool Italic;
        internal double Size = 12;
        internal Color? Color;
        internal bool Underline;
        internal bool Strike;
        internal string Align = "start"; // left, center, right, start or end
        internal double LineHeight = 1.2;
        internal double? LhAbs;
        internal bool Pre;
        internal string? ListStyle;
        internal double Rise;
        internal string Display = "inline";
        internal Color? Background;
        internal double[] Margin = { 0, 0, 0, 0 }; // top, right, bottom, left
        internal double[] Padding = { 0, 0, 0, 0 };
        internal bool BreakBefore;
        internal bool BreakAfter;
        internal double? Width;
        internal double? WidthPct;
        internal double? Height;
        internal bool Border;
        internal bool Rtl;
        internal string Bidi = "normal"; // the unicode-bidi property
        internal string Floats = "none"; // left, right or none
        internal string Clear = "none"; // left, right, both or none
        internal bool Contain; // floats inside do not reach out of the block, nor do those outside reach in
        internal bool BorderBox; // the width includes the padding
        internal bool Flex; // a flex container; the next ones are for it
        internal string Direction = "row"; // or column, row-reverse, column-reverse
        internal string Wrap = "nowrap"; // or wrap, wrap-reverse
        internal string Justify = "normal";
        internal string AlignItems = "stretch"; // or start, end, center
        internal double RowGap;
        internal double ColumnGap;
        internal string AlignSelf = "auto"; // for what is in a flex container, as the next ones
        internal double Grow;
        internal double Shrink = 1.0;
        internal double? Basis; // both null: the width
        internal double? BasisPct;
        internal int Order;
        internal double? MinWidth;
        internal double? MaxWidth;
        internal bool AutoLeft; // whether the margins are auto
        internal bool AutoRight;
        internal double[] BorderWidths = { 0, 0, 0, 0 }; // as for margins
        internal string[] BorderStyles = { "none", "none", "none", "none" };
        internal double[]?[] BorderColors = new double[]?[4]; // null is the color of the text
        internal Radius[] Radii = new Radius[4]; // from the top left corner on, clockwise
        internal double[] Edges = { 0, 0, 0, 0 }; // the padding and the border of each side, when all is known
        internal bool Rule; // something says how an hr looks
        internal double? MinHeight;
        internal bool InRtl; // what it is in goes from right to left

        /// <summary>A style with all the same properties.</summary>
        internal Style Copy() => (Style)MemberwiseClone();

        /// <summary>A new style with this one's inherited properties.</summary>
        internal Style Child() => new()
        {
            Family = Family, Bold = Bold, Italic = Italic, Size = Size, Color = Color, Underline = Underline,
            Strike = Strike, Align = Align, LineHeight = LineHeight, LhAbs = LhAbs, Pre = Pre, ListStyle = ListStyle,
            Rise = Rise, Rtl = Rtl, InRtl = Rtl,
        };

        /// <summary>Where lines are aligned to: left, center or right; for <c>justify</c>, where its last line is.</summary>
        internal string Side() => Align is "start" or "end" ? Rtl == (Align == "start") ? "right" : "left"
            : Align == "justify" ? Rtl ? "right" : "left" : Align;

        /// <summary>The characters that open and close what <c>unicode-bidi</c> asks for (UAX #9).</summary>
        internal (string Open, string Close) Controls() => Bidi switch
        {
            "embed" => (Rtl ? "\u202b" : "\u202a", "\u202c"),
            "bidi-override" => (Rtl ? "\u202e" : "\u202d", "\u202c"),
            "isolate" => (Rtl ? "\u2067" : "\u2066", "\u2069"),
            "isolate-override" => (Rtl ? "\u2067\u202e" : "\u2066\u202d", "\u202c\u2069"),
            "plaintext" => ("\u2068", "\u2069"),
            _ => ("", ""),
        };
    }

    private static void SetFontSize(Style s, string value, Style parent, double @base)
    {
        string v = Lower(Strip(value));
        double? size;
        if (Sizes.TryGetValue(v, out double factor))
        {
            size = @base * factor;
        }
        else if (v == "smaller")
        {
            size = parent.Size / 1.2;
        }
        else if (v == "larger")
        {
            size = parent.Size * 1.2;
        }
        else if (v.EndsWith('%'))
        {
            Match m = Number.Match(v);
            size = m.Success && m.Groups[2].Value == "%" ? parent.Size * ParseNumber(m.Groups[1].Value) / 100 : null;
        }
        else
        {
            size = Length(v, parent.Size, @base);
        }
        if (size is double z && z > 0)
        {
            s.Size = Math.Min(z, 1000.0);
        }
    }

    /// <summary>The four sides of a <c>margin</c> or <c>padding</c> shorthand.</summary>
    private static double[]? BoxSides(List<string> values, double em, double @base)
    {
        var sides = new List<double>();
        foreach (string v in values.Take(4))
        {
            double? length = Lower(v) == "auto" ? 0.0 : Length(v, em, @base);
            if (length is null)
            {
                return null;
            }
            sides.Add(Math.Max(0.0, length.Value));
        }
        return sides.Count switch
        {
            0 => null,
            1 => new[] { sides[0], sides[0], sides[0], sides[0] },
            2 => new[] { sides[0], sides[1], sides[0], sides[1] },
            3 => new[] { sides[0], sides[1], sides[2], sides[1] },
            _ => new[] { sides[0], sides[1], sides[2], sides[3] },
        };
    }

    private static readonly Dictionary<string, int> Sides = new() { ["top"] = 0, ["right"] = 1, ["bottom"] = 2, ["left"] = 3 };

    private static readonly HashSet<string> BorderStyles = new()
    {
        "none", "hidden", "solid", "dashed", "dotted", "double", "groove", "ridge", "inset", "outset",
    };
    private static readonly Dictionary<string, double> BorderWidths = new()
    {
        ["thin"] = 0.75, ["medium"] = 2.25, ["thick"] = 3.75,
    };
    private static readonly Dictionary<string, int> Corners = new()
    {
        ["border-top-left-radius"] = 0, ["border-top-right-radius"] = 1, ["border-bottom-right-radius"] = 2,
        ["border-bottom-left-radius"] = 3,
    };

    private static double? BorderWidth(string word, double em, double @base)
    {
        double? width = BorderWidths.TryGetValue(word, out double named) ? named : Length(word, em, @base);
        return width >= 0 ? width : null;
    }

    /// <summary>One value is for all sides, two are for top and bottom and for left and right, and the left is as the right.</summary>
    private static int Which(int side, int count) => side < count ? side : side >= 2 && side - 2 < count ? side - 2 : 0;

    /// <summary><c>border</c> and its relatives, for all sides or one: <paramref name="name"/> is without <c>border-</c>.</summary>
    private static void SetBorder(Style s, string name, string value, double @base)
    {
        int only = -1;
        int dash = name.IndexOf('-');
        if (Sides.TryGetValue(dash < 0 ? name : name[..dash], out int named))
        {
            only = named;
            name = dash < 0 ? "" : name[(dash + 1)..];
        }
        else if (name.StartsWith("inline-start", StringComparison.Ordinal)
            || name.StartsWith("inline-end", StringComparison.Ordinal))
        {
            bool start = name.StartsWith("inline-start", StringComparison.Ordinal);
            only = s.Rtl == start ? 1 : 3;
            name = name[Math.Min(name.Length, start ? 13 : 11)..];
        }
        var words = Values(value);
        int count = words.Count;
        if (count is 0 or > 4)
        {
            return;
        }
        if (name is "width" or "style" or "color")
        {
            var widths = new double[count];
            var styles = new string[count];
            var colors = new double[]?[count];
            for (int i = 0; i < count; i++)
            {
                string low = Lower(words[i]);
                if (name == "width")
                {
                    if (BorderWidth(low, s.Size, @base) is not double width)
                    {
                        return;
                    }
                    widths[i] = width;
                }
                else if (name == "style")
                {
                    if (!BorderStyles.Contains(low))
                    {
                        return;
                    }
                    styles[i] = low;
                }
                else
                {
                    colors[i] = ParseColor(words[i]);
                    if (colors[i] is null && low != "currentcolor")
                    {
                        return;
                    }
                }
            }
            for (int side = 0; side < 4; side++)
            {
                if (only >= 0 && side != only)
                {
                    continue;
                }
                int i = only >= 0 ? 0 : Which(side, count);
                if (name == "width")
                {
                    s.BorderWidths[side] = widths[i];
                }
                else if (name == "style")
                {
                    s.BorderStyles[side] = styles[i];
                }
                else
                {
                    s.BorderColors[side] = colors[i];
                }
            }
            s.Rule = true;
        }
        else if (name.Length == 0)
        {
            double width = 2.25;
            string style = "none";
            double[]? color = null;
            foreach (string word in words)
            {
                string low = Lower(word);
                if (BorderStyles.Contains(low))
                {
                    style = low;
                }
                else if (BorderWidth(low, s.Size, @base) is double length)
                {
                    width = length;
                }
                else if (low != "currentcolor")
                {
                    color = ParseColor(word);
                    if (color is null)
                    {
                        return;
                    }
                }
            }
            for (int side = 0; side < 4; side++)
            {
                if (only < 0 || side == only)
                {
                    s.BorderWidths[side] = width;
                    s.BorderStyles[side] = style;
                    s.BorderColors[side] = color;
                }
            }
            s.Rule = true;
        }
    }

    /// <summary><c>border-radius</c>, or that of a corner.</summary>
    private static void SetRadii(Style s, string name, string value, double @base)
    {
        var halves = new List<List<(double Length, bool Percent)>>();
        foreach (string half in value.Split('/'))
        {
            var found = new List<(double, bool)>();
            foreach (string word in Split(Lower(half)))
            {
                Match m = Number.Match(word);
                bool percent = m.Success && m.Groups[2].Value == "%";
                double? length = percent ? ParseNumber(m.Groups[1].Value) : Length(word, s.Size, @base);
                if (length is not double given || given < 0)
                {
                    return;
                }
                found.Add((given, percent));
            }
            if (found.Count is 0 or > 4)
            {
                return;
            }
            halves.Add(found);
        }
        if (halves.Count > 2)
        {
            return;
        }
        var across = halves[0];
        var down = halves[^1];
        if (Corners.TryGetValue(name, out int corner))
        {
            s.Radii[corner] = new Radius(across[0].Length, across[0].Percent, across[^1].Length, across[^1].Percent);
            return;
        }
        for (int i = 0; i < 4; i++)
        {
            var x = across[Which(i, across.Count)];
            var y = down[Which(i, down.Count)];
            s.Radii[i] = new Radius(x.Length, x.Percent, y.Length, y.Percent);
        }
    }

    private static Color ToColor(double[] c) => new(c[0], c[1], c[2]);

    private static bool Digits(string v) => v.Length > 0 && v.All(Digit);

    /// <summary>Sets <c>flex-basis</c>; returns whether <paramref name="v"/> is one.</summary>
    private static bool SetBasis(Style s, string v, double em)
    {
        Match m = Number.Match(v);
        if (v is "auto" or "content")
        {
            s.Basis = null;
            s.BasisPct = null;
        }
        else if (m.Success && m.Groups[2].Value == "%" && ParseNumber(m.Groups[1].Value) >= 0)
        {
            s.Basis = null;
            s.BasisPct = ParseNumber(m.Groups[1].Value);
        }
        else
        {
            if (Length(v, s.Size, em) is not double length || length < 0)
            {
                return false;
            }
            s.Basis = length;
            s.BasisPct = null;
        }
        return true;
    }

    /// <summary>A number of at least 0, or null.</summary>
    private static double? Factor(string v)
    {
        Match m = Number.Match(v);
        return m.Success && m.Groups[2].Length == 0 && ParseNumber(m.Groups[1].Value) is >= 0 and <= 1e6 and var number ? number : null;
    }

    /// <summary>The <c>flex</c> shorthand.</summary>
    private static void SetFlex(Style s, string v, double em)
    {
        if (v is "none" or "auto" or "initial")
        {
            s.Grow = v == "auto" ? 1.0 : 0.0;
            s.Shrink = v == "none" ? 0.0 : 1.0;
            s.Basis = null;
            s.BasisPct = null;
            return;
        }
        var factors = new List<double>();
        string? basis = null;
        foreach (string word in Split(v))
        {
            if (Factor(word) is double factor && factors.Count < 2)
            {
                factors.Add(factor);
            }
            else if (basis is null)
            {
                basis = word;
            }
            else
            {
                return;
            }
        }
        if ((factors.Count > 0 || basis is not null) && SetBasis(s, basis ?? "0", em))
        {
            s.Grow = factors.Count > 0 ? factors[0] : 1.0;
            s.Shrink = factors.Count > 1 ? factors[1] : 1.0;
        }
    }

    private static string Alignment(string v, string otherwise) => v switch
    {
        "stretch" or "normal" => "stretch",
        "flex-start" or "start" or "self-start" or "baseline" => "start",
        "flex-end" or "end" or "self-end" => "end",
        "center" => "center",
        _ => otherwise,
    };

    private static void SetAuto(Style s, string name, int side, string v)
    {
        if (name[0] == 'm' && side == 3)
        {
            s.AutoLeft = v == "auto";
        }
        else if (name[0] == 'm' && side == 1)
        {
            s.AutoRight = v == "auto";
        }
    }

    private static void Apply(Style s, string name, string value, Style parent, double @base)
    {
        string v = Lower(value);
        switch (name)
        {
            case "display":
                switch (v)
                {
                    case "none" or "block" or "inline" or "list-item" or "table":
                        s.Display = v;
                        s.Flex = false;
                        break;
                    case "inline-block" or "inline-flex" or "inline-grid":
                        s.Display = "inline";
                        s.Flex = false;
                        break;
                    case "flex" or "grid" or "flow-root":
                        s.Display = "block";
                        s.Contain = true;
                        s.Flex = v == "flex";
                        break;
                }
                break;
            case "flex-direction" or "flex-wrap" or "flex-flow":
                foreach (string word in Split(v))
                {
                    if (word is "row" or "row-reverse" or "column" or "column-reverse" && name != "flex-wrap")
                    {
                        s.Direction = word;
                    }
                    else if (word is "nowrap" or "wrap" or "wrap-reverse" && name != "flex-direction")
                    {
                        s.Wrap = word;
                    }
                }
                break;
            case "justify-content":
                if (v is "normal" or "stretch" or "flex-start" or "start" or "left" or "center" or "flex-end" or "end" or "right"
                    or "space-between" or "space-around" or "space-evenly")
                {
                    s.Justify = v;
                }
                break;
            case "align-items":
                s.AlignItems = Alignment(v, s.AlignItems);
                break;
            case "align-self":
                s.AlignSelf = v == "auto" ? v : Alignment(v, s.AlignSelf);
                break;
            case "gap" or "grid-gap" or "row-gap" or "column-gap":
            {
                List<double?> gaps = Split(v).Take(2).Select(word => word == "normal" ? 0.0 : Length(word, s.Size, @base)).ToList();
                if (gaps.Count > 0 && gaps.All(gap => gap >= 0))
                {
                    if (name != "column-gap")
                    {
                        s.RowGap = gaps[0]!.Value;
                    }
                    if (name != "row-gap")
                    {
                        s.ColumnGap = gaps[^1]!.Value;
                    }
                }
                break;
            }
            case "flex":
                SetFlex(s, v, @base);
                break;
            case "flex-basis":
                SetBasis(s, v, @base);
                break;
            case "flex-grow" or "flex-shrink":
                if (Factor(v) is double factor)
                {
                    if (name == "flex-grow")
                    {
                        s.Grow = factor;
                    }
                    else
                    {
                        s.Shrink = factor;
                    }
                }
                break;
            case "order":
                s.Order = Integer(v, s.Order);
                break;
            case "min-width" or "max-width" or "min-height":
            {
                double? limit = Length(v, s.Size, @base);
                if (v is "auto" or "none" || limit >= 0)
                {
                    if (name == "min-height")
                    {
                        s.MinHeight = limit;
                    }
                    else if (name == "min-width")
                    {
                        s.MinWidth = limit;
                    }
                    else
                    {
                        s.MaxWidth = limit;
                    }
                }
                break;
            }
            case "float" or "clear":
                if (v is "inline-start" or "inline-end")
                {
                    v = parent.Rtl == (v == "inline-start") ? "right" : "left";
                }
                if (v is "left" or "right" or "none" || (v == "both" && name == "clear"))
                {
                    if (name == "float")
                    {
                        s.Floats = v;
                    }
                    else
                    {
                        s.Clear = v;
                    }
                }
                break;
            case "overflow" or "overflow-x" or "overflow-y":
                s.Contain = v switch { "hidden" or "auto" or "scroll" => true, "visible" or "clip" => false, _ => s.Contain };
                break;
            case "box-sizing":
                if (v is "border-box" or "content-box")
                {
                    s.BorderBox = v == "border-box";
                }
                break;
            case "color":
            {
                double[]? c = ParseColor(value);
                if (c is not null && !ReferenceEquals(c, Transparent))
                {
                    s.Color = ToColor(c);
                }
                break;
            }
            case "background-color" or "background":
                foreach (string word in name == "background" ? Values(value) : new List<string> { value })
                {
                    double[]? c = ParseColor(word);
                    if (c is not null)
                    {
                        s.Background = ReferenceEquals(c, Transparent) ? null : ToColor(c);
                        s.Rule = true;
                        break;
                    }
                }
                break;
            case "font-family":
                s.Family = value.Split(',').Select(f => Lower(Strip(f, "\"'"))).Where(f => f.Length > 0).ToList();
                break;
            case "font-weight":
                if (v is "bold" or "bolder")
                {
                    s.Bold = true;
                }
                else if (v is "normal" or "lighter")
                {
                    s.Bold = false;
                }
                else if (Digits(v))
                {
                    s.Bold = v.Length > 9 || int.Parse(v, CultureInfo.InvariantCulture) >= 600;
                }
                break;
            case "font-style":
                if (v is "italic" or "oblique")
                {
                    s.Italic = true;
                }
                else if (v == "normal")
                {
                    s.Italic = false;
                }
                break;
            case "text-align":
                switch (v)
                {
                    case "left" or "right" or "center" or "start" or "end" or "justify":
                        s.Align = v;
                        break;
                }
                break;
            case "text-decoration" or "text-decoration-line":
            {
                var words = Split(v);
                if (words.Contains("none"))
                {
                    s.Underline = false;
                    s.Strike = false;
                }
                if (words.Contains("underline"))
                {
                    s.Underline = true;
                }
                if (words.Contains("line-through"))
                {
                    s.Strike = true;
                }
                break;
            }
            case "line-height":
            {
                Match m = Number.Match(v);
                if (v == "normal")
                {
                    s.LineHeight = 1.2;
                    s.LhAbs = null;
                }
                else if (m.Success && m.Groups[2].Value == "")
                {
                    s.LineHeight = Math.Max(0.0, ParseNumber(m.Groups[1].Value));
                    s.LhAbs = null;
                }
                else if (m.Success && m.Groups[2].Value == "%")
                {
                    s.LhAbs = Math.Max(0.0, s.Size * ParseNumber(m.Groups[1].Value) / 100);
                }
                else if (Length(v, s.Size, @base) is double length)
                {
                    s.LhAbs = Math.Max(0.0, length);
                }
                break;
            }
            case "white-space":
                if (v is "pre" or "pre-wrap" or "break-spaces")
                {
                    s.Pre = true;
                }
                else if (v is "normal" or "nowrap" or "pre-line")
                {
                    s.Pre = false;
                }
                break;
            case "margin" or "padding":
            {
                double[]? sides = BoxSides(Split(value), s.Size, @base);
                if (sides is not null)
                {
                    if (name == "margin")
                    {
                        s.Margin = sides;
                        List<string> words = Split(v);
                        int count = Math.Min(words.Count, 4); // the left one is the last, the second, or the only one
                        s.AutoLeft = words[count == 4 ? 3 : count == 1 ? 0 : 1] == "auto";
                        s.AutoRight = words[count == 1 ? 0 : 1] == "auto";
                    }
                    else
                    {
                        s.Padding = sides;
                    }
                }
                break;
            }
            case "unicode-bidi":
                if (v is "normal" or "embed" or "isolate" or "bidi-override" or "isolate-override" or "plaintext")
                {
                    s.Bidi = v;
                }
                break;
            case "margin-inline-start" or "margin-inline-end" or "padding-inline-start" or "padding-inline-end":
            {
                if (BoxSides(new List<string> { value }, s.Size, @base) is { } sides)
                {
                    int inlineSide = s.Rtl == name.EndsWith("start", StringComparison.Ordinal) ? 1 : 3;
                    (name[0] == 'm' ? s.Margin : s.Padding)[inlineSide] = sides[0];
                    SetAuto(s, name, inlineSide, v);
                }
                break;
            }
            case "page-break-before" or "break-before":
                s.BreakBefore = v is "always" or "page" or "left" or "right";
                break;
            case "page-break-after" or "break-after":
                s.BreakAfter = v is "always" or "page" or "left" or "right";
                break;
            case "vertical-align":
                if (v == "sub")
                {
                    s.Rise = parent.Rise - parent.Size * 0.2;
                }
                else if (v == "super")
                {
                    s.Rise = parent.Rise + parent.Size * 0.35;
                }
                else if (v == "baseline")
                {
                    s.Rise = parent.Rise;
                }
                break;
            case "list-style-type" or "list-style":
                foreach (string word in Split(v))
                {
                    if (ListTypes.Contains(word))
                    {
                        s.ListStyle = word;
                        break;
                    }
                }
                break;
            case "width" or "height":
            {
                Match m = Number.Match(v);
                if (name == "width" && m.Success && m.Groups[2].Value == "%")
                {
                    s.WidthPct = Math.Max(0.0, ParseNumber(m.Groups[1].Value));
                    s.Width = null;
                }
                else if (Length(v, s.Size, @base) is double length && length >= 0)
                {
                    if (name == "width")
                    {
                        s.Width = length;
                        s.WidthPct = null;
                    }
                    else
                    {
                        s.Height = length;
                        s.Rule = true;
                    }
                }
                break;
            }
            case "border":
            {
                SetBorder(s, "", value, @base);
                var words = Values(v);
                bool zero = words.Any(w => Length(w, s.Size, @base) is double l && l == 0);
                s.Border = words.Count > 0 && !words.Contains("none") && !words.Contains("hidden") && !zero;
                break;
            }
            default:
            {
                int dash = name.IndexOf('-');
                if ((name.StartsWith("margin-", StringComparison.Ordinal)
                        || name.StartsWith("padding-", StringComparison.Ordinal))
                    && Sides.TryGetValue(name[(dash + 1)..], out int side))
                {
                    double[]? sides = BoxSides(new List<string> { value }, s.Size, @base);
                    if (sides is not null)
                    {
                        (name[0] == 'm' ? s.Margin : s.Padding)[side] = sides[0];
                        SetAuto(s, name, side, v);
                    }
                }
                else if (name == "border-radius" || Corners.ContainsKey(name))
                {
                    SetRadii(s, name, value, @base);
                }
                else if (name.StartsWith("border-", StringComparison.Ordinal))
                {
                    SetBorder(s, name[7..], value, @base);
                }
                break;
            }
        }
    }

    // -- layout

    private static readonly Dictionary<string, string[]> Standard = new()
    {
        ["helvetica"] = new[] { "Helvetica", "Helvetica-Bold", "Helvetica-Oblique", "Helvetica-BoldOblique" },
        ["times"] = new[] { "Times-Roman", "Times-Bold", "Times-Italic", "Times-BoldItalic" },
        ["courier"] = new[] { "Courier", "Courier-Bold", "Courier-Oblique", "Courier-BoldOblique" },
    };
    private static readonly Dictionary<string, string> Aliases = new()
    {
        ["sans-serif"] = "helvetica", ["arial"] = "helvetica", ["helvetica neue"] = "helvetica",
        ["verdana"] = "helvetica", ["system-ui"] = "helvetica", ["tahoma"] = "helvetica", ["segoe ui"] = "helvetica",
        ["serif"] = "times", ["times new roman"] = "times", ["times-roman"] = "times", ["georgia"] = "times",
        ["cambria"] = "times", ["monospace"] = "courier", ["courier new"] = "courier", ["consolas"] = "courier",
        ["menlo"] = "courier", ["monaco"] = "courier", ["ui-monospace"] = "courier",
    };
    private static readonly Color Gray = new(0.5, 0.5, 0.5);

    /// <summary>Text in one style (a word, part of one, or a space), or an image.</summary>
    internal sealed class Part
    {
        internal Part(Style style, string? link, string text, double width, Image? image = null, double height = 0,
            string alt = "")
        {
            Style = style;
            Link = link;
            Text = text;
            Width = width;
            Image = image;
            Height = height;
            Alt = alt;
        }

        internal Style Style { get; }

        internal string? Link { get; }

        internal string Text { get; set; }

        internal double Width { get; set; }

        internal Image? Image { get; }

        internal double Height { get; }

        internal string Alt { get; }

        internal StringBuilder? Buffer { get; set; } // while the text is being collected

        internal bool Decorative { get; init; } // an image with alt="": not read out

        internal Segment? Segment { get; set; } // where it is in complex text

        internal int Start { get; set; }

        internal int End { get; set; }

        /// <summary>The characters from <paramref name="start"/> to <paramref name="end"/> of its segment, in its
        /// style.</summary>
        internal Part Slice(int start, int end) =>
            new(Style, Link, Image is null ? Segment!.Text(start, end) : Text, Image is null ? 0 : Width, Image, Height, Alt)
            {
                Decorative = Decorative, Segment = Segment, Start = start, End = end,
            };
    }

    /// <summary>
    /// The text of a paragraph up to a line break: what the bidirectional algorithm works on. An image
    /// is one character in it. The controls that elements ask for are only here.
    /// </summary>
    internal sealed class Segment
    {
        private readonly bool _rtl;
        private readonly bool _plain; // the direction is that of the first letter
        private readonly Dictionary<Font, Paragraph> _inFonts = new(ReferenceEqualityComparer.Instance);
        private Paragraph? _paragraph;

        internal Segment(bool rtl, bool plain)
        {
            _rtl = rtl;
            _plain = plain;
        }

        internal List<int> Chars { get; } = new();

        internal List<Part> Parts { get; } = new();

        internal string Text(int start, int end)
        {
            var output = new StringBuilder();
            for (int i = start; i < end; i++)
            {
                output.Append(UnicodeText.ToText(Chars[i]));
            }
            return output.ToString();
        }

        internal bool IsComplex() => _rtl || Chars.Any(c => UnicodeText.IsIgnorable(c) && c is not (>= 0x202A and <= 0x2069))
            || UnicodeText.IsComplex(Text(0, Chars.Count));

        internal Paragraph In(Font font)
        {
            _paragraph ??= new Paragraph(font, Text(0, Chars.Count), false, _plain ? -1 : _rtl ? 1 : 0);
            if (!_inFonts.TryGetValue(font, out Paragraph? found))
            {
                _inFonts[font] = found = _paragraph.InFont(font);
            }
            return found;
        }
    }

    /// <summary>What lines break between: a word (perhaps in several styles, with images). The floats are those that
    /// come before it, or in it; there may be no parts then.</summary>
    private sealed record Atom(Part? Space, List<Part> Parts, List<string> Anchors, double Width, List<Box> Floats);

    /// <summary>An element laid out on its own, at a place that others leave to it: a float. The link is the address
    /// of the one it is in; the width and height are with its margins.</summary>
    private sealed record Box(Node Node, Style Style, string? Link, double Width, double Height, string Clear);

    /// <summary>An element in a flex container, or text, with its style.</summary>
    private sealed record Child(Node Node, Style Style);

    /// <summary>A style for a box, and the width the element says it has, with its margins, or null.</summary>
    private sealed record Sized(Style Style, double? Width);

    /// <summary>What is in a flex container, with its widths; they include its margins.</summary>
    private sealed class FlexItem
    {
        internal FlexItem(Child child)
        {
            Node = child.Node;
            Style = child.Style;
            AutoLeft = Style.AutoLeft;
            AutoRight = Style.AutoRight;
            Align = Style.AlignSelf;
            Grow = Style.Grow;
            Shrink = Style.Shrink;
        }

        internal Node Node { get; }

        internal Style Style { get; set; }

        internal bool AutoLeft { get; }

        internal bool AutoRight { get; }

        internal string Align { get; }

        internal double Grow { get; }

        internal double Shrink { get; }

        internal double Inner { get; set; } // its padding and margins

        internal double Base { get; set; } // its width before it grows or shrinks

        internal double Least { get; set; }

        internal double Most { get; set; } = double.PositiveInfinity;

        internal double Width { get; set; }

        internal double Wanted { get; set; }

        internal bool Frozen { get; set; }

        internal double Weight(bool growing) => growing ? Grow : Shrink * Math.Max(0.0, Base - Inner);
    }

    /// <summary>A float drawn on this page, at the left or not, with the side of it that faces the text.</summary>
    private sealed record FloatBeside(bool Left, double Edge, double Top, double Bottom);

    /// <summary>The narrowest and the widest that content makes an element.</summary>
    private sealed record Widths(double Low, double High);

    /// <summary>The caption of a table, how many columns it has, and its rows.</summary>
    private sealed record TableCells((Node Node, Style Style)? Caption, int Columns, List<BuiltRow> Built);

    private sealed class Line
    {
        internal List<Part> Parts = new();
        internal readonly List<string> Anchors = new();
        internal double Width;
        internal bool Full; // the text goes on on the next line, and not because of a line break
    }

    private enum ItemKind { Text, Break, Image, Anchor, Open, Close, Float }

    /// <summary>Inline content: text, a line break, an image, an anchor, the controls around an element, or a float.</summary>
    private sealed record Item(ItemKind Kind, string? Text, Style? Style, string? Link, Part? Part, Box? Box = null);

    private sealed class ListState
    {
        internal ListState(bool ordered, int counter)
        {
            Ordered = ordered;
            Counter = counter;
        }

        internal bool Ordered { get; }

        internal int Counter { get; set; }
    }

    private sealed record Anchor(Page Page, double Top);

    /// <summary>A link drawn: its page, rectangle and address, and in a tagged document its element and text.</summary>
    private sealed record PendingLink(Page Page, double X, double Y, double Width, double Height, string Href,
        Structure.Element? Element, string Text);

    /// <summary>The marker of a list item, and its edge next to the item.</summary>
    private sealed record Marker(string Text, Style Style, double Edge);

    /// <summary>The rows of one part of a table: a <c>thead</c>, <c>tbody</c> or <c>tfoot</c>.</summary>
    private sealed class RowGroup
    {
        internal int Count { get; set; }
    }

    /// <summary>A row, and its index in its part of the table.</summary>
    private sealed record RowEntry(Node Row, Style Style, RowGroup Group, int Index)
    {
        /// <summary>How many rows a cell of the row spans: as it says, but not past the group; 0 is up to its end.</summary>
        internal int Span(Node cell)
        {
            int left = Group.Count - Index;
            int span = Integer(cell.Attrs.GetValueOrDefault("rowspan", ""), 1);
            return span == 0 ? left : Math.Min(Math.Max(span, 1), left);
        }
    }

    /// <summary>The cells of a row, with the columns known then and how many of them are free.</summary>
    private sealed record BuiltRow(List<Cell> Cells, Color? Background, bool Header, int Known, int Free);

    private sealed class Layout
    {
        private readonly Document _doc;
        private readonly double _pageWidth;
        private readonly double _pageHeight;
        private readonly double _top;
        private double _bottom;
        private double _left;
        private double _right;
        private readonly double _base;
        private readonly Dictionary<string, TrueTypeFont?[]> _fonts;
        private readonly string _defaultFamily;
        private readonly string? _baseDir;
        private readonly bool _bookmarks;
        private readonly Dictionary<string, Font> _fontCache;
        private readonly Dictionary<string, Image?> _images;
        private double _y;
        private double _pending; // a vertical margin not yet applied: margins collapse
        private bool _pageUsed;
        private bool _forceBreak;
        private List<HtmlFrame> _frames = new(); // the boxes that what comes now is in, each in the one before it

        // Those that have no place yet: they get it with what is first in them, for no page to end between the
        // two. _lead is the space they take before it: their margins and upper edges.
        private List<HtmlFrame> _waiting = new();
        private double _lead;
        private List<string> _pendingAnchors = new();
        private List<(int Level, string Title)> _pendingHeadings = new();
        private Marker? _marker;
        private readonly Dictionary<string, Anchor> _anchors = new();
        private readonly List<PendingLink> _links = new();
        private readonly List<(int Level, Bookmark Bookmark)> _outline = new();
        private readonly List<ListState> _lists = new();
        private Structure.Element? _element; // the structure element of the paragraph being drawn
        private (string Href, Structure.Element Element)? _link; // the link text drawn last
        private List<FloatBeside> _floats = new();
        // What floats draw, and the lowest edge of theirs. It waits until no background can be painted over it.
        private List<byte[]> _over = new();
        private double _overBottom;
        private readonly double _tallest;
        private int _depth; // how many boxes the layout is in
        private int _nested; // these, and the floats that are too high to be one
        private bool _fixed; // in a box, where pages do not end
        private string? _within; // the address of the link that the box is in
        private bool _sizing; // only looking for widths
        // What is known of the elements in the box being laid out, and whether it is still needed after the box.
        private int _hold;
        private readonly Dictionary<Node, Style> _styles;
        private readonly Dictionary<Node, Widths> _widths;
        private readonly Dictionary<(Node Node, double Width), double> _heights;
        private readonly Dictionary<Node, List<Child>> _items;
        // The pages, and which one this is. Columns next to each other go on on the same ones.
        private readonly List<Page> _pages = new();
        private int _at;
        // For each row of columns, what was drawn before on the pages that it is on.
        private readonly List<Dictionary<int, ContentBuilder>> _captures = new();
        private double _fill; // how high the next box is at least
        private readonly Table.Work _work; // what its tables take, with those that are only measured

        /// <summary>A layout that draws in a document of its own, to see how high something in <paramref name="of"/> is.</summary>
        private Layout(Layout of)
        {
            _rules = of._rules;
            _doc = new Document();
            _pageWidth = of._pageWidth;
            _pageHeight = of._pageHeight;
            _top = of._top;
            _bottom = of._bottom;
            _left = of._left;
            _right = of._right;
            _base = of._base;
            _fonts = of._fonts;
            _fontCache = of._fontCache;
            _images = of._images;
            _defaultFamily = of._defaultFamily;
            _baseDir = of._baseDir;
            Page = _doc.AddPage(_pageWidth, _pageHeight);
            _y = of._y;
            _tallest = of._tallest;
            _depth = of._depth;
            _nested = of._nested;
            _hold = 1;
            _styles = of._styles;
            _widths = of._widths;
            _heights = of._heights;
            _items = of._items;
            _work = of._work;
            _pages.Add(Page);
            _lists.AddRange(of._lists.Select(list => new ListState(list.Ordered, list.Counter)));
        }

        internal Layout(Document doc, HtmlOptions o, RuleIndex rules)
        {
            _fonts = new();
            _fontCache = new();
            _images = new();
            _styles = new();
            _widths = new();
            _heights = new();
            _items = new();
            _work = new();
            _rules = rules;
            _doc = doc;
            _pageWidth = o.PageSize.Width;
            _pageHeight = o.PageSize.Height;
            _top = _pageHeight - o.MarginTop;
            _bottom = o.MarginBottom;
            _left = o.MarginLeft;
            _right = _pageWidth - o.MarginRight;
            _base = o.Size;
            foreach (string family in o.FontOrder)
            {
                _fonts[Lower(family)] = o.Fonts[family];
            }
            _defaultFamily = Lower(o.Font);
            _baseDir = o.BaseDirectory;
            _bookmarks = o.Bookmarks;
            Page = doc.AddPage(_pageWidth, _pageHeight);
            _y = _top;
            _tallest = _top - _bottom;
            _pages.Add(Page);
        }

        private readonly RuleIndex _rules;

        internal Page Page { get; private set; }

        // -- styles and fonts

        private Style StyleOf(Node node, Style parent, string parentTag)
        {
            if (_depth == 0 && !_sizing)
            {
                return FindStyle(node, parent, parentTag);
            }
            if (!_styles.TryGetValue(node, out Style? found))
            {
                _styles[node] = found = FindStyle(node, parent, parentTag);
            }
            return found;
        }

        private Style FindStyle(Node node, Style parent, string parentTag)
        {
            Style s = parent.Child();
            Array.Fill(s.BorderWidths, BorderWidths["medium"]); // if they have a style
            var declarations = new List<Declaration>(UaRules.GetValueOrDefault(node.Tag) ?? new List<Declaration>());
            if (node.Tag is "ul" or "ol" && parentTag is "li" or "ul" or "ol")
            {
                declarations.Add(new("margin-top", "0"));
                declarations.Add(new("margin-bottom", "0"));
            }
            var a = node.Attrs;
            if (node.Tag == "a" && a.ContainsKey("href"))
            {
                declarations.Add(new("color", "#0000ee"));
                declarations.Add(new("text-decoration", "underline"));
            }
            string direction = Lower(Strip(a.GetValueOrDefault("dir", "")));
            if (direction is not ("ltr" or "rtl" or "auto") && node.Tag == "bdi")
            {
                direction = "auto";
            }
            if (direction is "ltr" or "rtl" or "auto")
            {
                bool rtl = direction == "auto" ? FirstDirection(node) == 1 : direction == "rtl";
                declarations.Add(new("direction", rtl ? "rtl" : "ltr"));
                declarations.Add(new("unicode-bidi", node.Tag == "bdo" ? "isolate-override" : "isolate"));
            }
            if (a.ContainsKey("hidden"))
            {
                declarations.Add(new("display", "none"));
            }
            if (a.TryGetValue("align", out string? align)
                && node.Tag is "p" or "div" or "h1" or "h2" or "h3" or "h4" or "h5" or "h6" or "td" or "th" or "tr" or "caption")
            {
                declarations.Add(new("text-align", align));
            }
            if (a.TryGetValue("bgcolor", out string? bgcolor))
            {
                declarations.Add(new("background-color", bgcolor));
            }
            if (node.Tag == "font")
            {
                if (a.TryGetValue("color", out string? color))
                {
                    declarations.Add(new("color", color));
                }
                if (a.TryGetValue("face", out string? face))
                {
                    declarations.Add(new("font-family", face));
                }
                string size = a.GetValueOrDefault("size", "");
                if (size.Length == 1 && size[0] is >= '1' and <= '7')
                {
                    declarations.Add(new("font-size", FontTagSizes[size[0] - '1']));
                }
            }
            if (node.Tag is "img" or "table" or "hr")
            {
                foreach (string key in new[] { "width", "height" })
                {
                    if ((key == "width" || node.Tag != "hr") && a.TryGetValue(key, out string? dimension))
                    {
                        declarations.Add(new(key, dimension));
                    }
                }
            }
            if (node.Tag is "img" or "table" && Lower(Strip(a.GetValueOrDefault("align", ""))) is "left" or "right")
            {
                declarations.Add(new("float", Strip(a["align"])));
            }
            if (node.Tag == "br" && a.TryGetValue("clear", out string? clear))
            {
                clear = Lower(Strip(clear));
                declarations.Add(new("clear", clear == "all" ? "both" : clear));
            }
            if (node.Tag == "table" && a.TryGetValue("border", out string? border))
            {
                string b = Strip(border);
                declarations.Add(new("border", b.Length == 0 || b == "0" ? "none" : "1px"));
            }
            if (node.Tag is "ol" or "ul" or "li" && TypeAttr.TryGetValue(a.GetValueOrDefault("type", ""), out string? type))
            {
                declarations.Add(new("list-style-type", type));
            }
            foreach (Rule rule in _rules.Matching(node))
            {
                declarations.AddRange(rule.Declarations);
            }
            if (a.TryGetValue("style", out string? style))
            {
                declarations.AddRange(Declarations(style));
            }
            foreach (Declaration d in declarations) // first what other declarations depend on
            {
                if (d.Name == "font-size")
                {
                    SetFontSize(s, d.Value, parent, _base);
                }
                else if (d.Name == "direction" && Lower(d.Value) is "ltr" or "rtl")
                {
                    s.Rtl = Lower(d.Value) == "rtl";
                }
            }
            foreach (Declaration d in declarations)
            {
                if (d.Name != "font-size")
                {
                    Apply(s, d.Name, d.Value, parent, _base);
                }
            }
            if (s.Display == "table" || node.Tag == "table")
            {
                Array.Fill(s.BorderStyles, "none"); // those are its cells'
            }
            if (node.Tag is "img" or "table") // these do not vanish
            {
                s.Width = s.Width == 0 ? null : s.Width;
                s.Height = s.Height == 0 ? null : s.Height;
            }
            for (int i = 0; i < 4; i++)
            {
                if (s.BorderStyles[i] is "none" or "hidden")
                {
                    s.BorderWidths[i] = 0.0;
                }
                s.Edges[i] = s.Padding[i] + s.BorderWidths[i];
            }
            return s;
        }

        private Font FontOf(Style s)
        {
            string key = string.Join("\u0000", s.Family) + "\u0001" + s.Bold + s.Italic;
            if (!_fontCache.TryGetValue(key, out Font? font))
            {
                _fontCache[key] = font = FindFont(s);
            }
            return font;
        }

        private Font FindFont(Style s)
        {
            int variant = (s.Bold ? 1 : 0) + (s.Italic ? 2 : 0); // regular, bold, italic, bold italic
            var names = new List<string>(s.Family) { _defaultFamily, "helvetica" };
            foreach (string candidate in names)
            {
                string name = candidate;
                if (_fonts.TryGetValue(name, out var family))
                {
                    foreach (int v in new[] { variant, variant & 1, variant & 2, 0 })
                    {
                        if (v < family.Length && family[v] is { } f)
                        {
                            return f;
                        }
                    }
                }
                name = Aliases.GetValueOrDefault(name, name);
                if (Standard.TryGetValue(name, out string[]? standard))
                {
                    return StandardFont.Of(standard[variant]);
                }
            }
            throw new InvalidOperationException("helvetica is always found");
        }

        /// <summary><paramref name="text"/> with the characters <paramref name="font"/> cannot show replaced by <c>?</c>.</summary>
        private static string Clean(Font font, string text)
        {
            if (font.CanEncode(text))
            {
                return text;
            }
            string question = font.CanEncode("?") ? "?" : "";
            var output = new StringBuilder();
            foreach (var (_, ch) in CodePoints(text))
            {
                output.Append(ch == "\n" || font.CanEncode(ch) ? ch : question);
            }
            return output.ToString();
        }

        private double WidthOf(Style s, string text)
        {
            Font font = FontOf(s);
            return font.Line(Clean(font, text)).Width * s.Size / 1000;
        }

        /// <summary>Height above and below the baseline of a line box for <paramref name="s"/>, half-leading included.</summary>
        private (double Above, double Below) Metrics(Style s)
        {
            Font font = FontOf(s);
            double ascent = font.Ascent * s.Size / 1000;
            double descent = -font.Descent * s.Size / 1000;
            double leading = s.LhAbs ?? s.LineHeight * s.Size;
            double half = (leading - (ascent + descent)) / 2;
            return (ascent + half + s.Rise, descent + half - s.Rise);
        }

        // -- pages

        /// <summary>The page after this one: a new one, or one that a column before this one has made.</summary>
        private Page NextPage()
        {
            _at++;
            if (_at == _pages.Count)
            {
                _pages.Add(_doc.AddPage(_pageWidth, _pageHeight));
            }
            Page next = _pages[_at];
            Capture(next);
            return next;
        }

        /// <summary>Keep what is drawn on a page from now on apart, for the rows of columns it is in.</summary>
        private void Capture(Page on)
        {
            foreach (Dictionary<int, ContentBuilder> captured in _captures)
            {
                if (captured.TryAdd(_at, on.Content))
                {
                    on.Content = new ContentBuilder();
                }
            }
        }

        private void NewPage()
        {
            Flush(Page);
            BreakFrames();
            _floats = new();
            Page = NextPage();
            ResumeFrames(Page);
            _y = _top;
            _pending = 0.0;
            foreach (HtmlFrame frame in _waiting)
            {
                _lead -= frame.Gap;
                frame.Gap = 0.0;
            }
            _pageUsed = false;
        }

        /// <summary>Draw the parts of the boxes that are on this page: they go on on the next one.</summary>
        private void BreakFrames()
        {
            for (int i = _frames.Count - 1; i >= 0; i--)
            {
                HtmlFrame frame = _frames[i];
                frame.Paint(_bottom, false);
                frame.Done += Math.Max(0.0, frame.Top - _bottom);
            }
        }

        private void ResumeFrames(Page on)
        {
            foreach (HtmlFrame frame in _frames)
            {
                frame.Begin(on, _top);
                frame.First = false;
            }
        }

        /// <summary>As <see cref="NextPage"/>, in a table.</summary>
        private Page NextTablePage()
        {
            BreakFrames();
            Page next = NextPage();
            ResumeFrames(next);
            return next;
        }

        /// <summary>Where what comes next goes, if this page has room for it.</summary>
        private double NextTop() => _y - _lead - _pending;

        /// <summary>Move down <paramref name="dy"/>.</summary>
        private void Advance(double dy)
        {
            if (dy <= 0)
            {
                return;
            }
            if (_over.Count > 0 && _y <= _overBottom + Near)
            {
                Flush(Page);
            }
            _y -= dy;
        }

        /// <summary>As <see cref="Advance"/>, but not past the end of the page.</summary>
        private void Down(double dy)
        {
            if (_y - dy >= _bottom)
            {
                Advance(dy);
            }
        }

        /// <summary>Take up the pending space if there is room; if not, what comes next starts a page.</summary>
        private void Settle()
        {
            if (NextTop() >= _bottom)
            {
                Leave();
            }
        }

        /// <summary>What comes next is in <paramref name="frame"/>.</summary>
        private void Wait(HtmlFrame frame)
        {
            if (!frame.Collapses)
            {
                FixMargin();
                frame.Gap += _pending;
                _lead += _pending + frame.Style.Edges[0];
                _pending = 0.0;
            }
            _waiting.Add(frame);
        }

        /// <summary>The pending margin does not grow any more: put it before the boxes that it goes through.</summary>
        private void FixMargin()
        {
            int i = _waiting.Count;
            while (i > 0 && _waiting[i - 1].Collapses)
            {
                i--;
                _waiting[i].Collapses = false;
            }
            if (i < _waiting.Count)
            {
                _waiting[i].Gap += _pending;
                _lead += _pending;
                _pending = 0.0;
            }
        }

        /// <summary>Take up the pending space, and give the boxes that wait their place: margins that follow come
        /// after it. If there are <paramref name="height"/> points for what is next on the page, they stay.</summary>
        private void Leave(double height = 0.0)
        {
            double room = _fixed ? double.PositiveInfinity : Math.Max(0.0, _y - _bottom - height);
            FixMargin();
            foreach (HtmlFrame frame in _waiting)
            {
                double gap = Math.Min(frame.Gap, room);
                Advance(gap);
                room -= gap;
                frame.Begin(Page, _y);
                _frames.Add(frame);
                double edge = Math.Min(frame.Style.Edges[0], room);
                Advance(edge);
                room -= edge;
                if (edge > 0)
                {
                    _pageUsed = true;
                }
            }
            _waiting = new();
            _lead = 0.0;
            Advance(Math.Min(_pending, room));
            _pending = 0.0;
        }

        /// <summary>The room that margins leave at least, before what can go on on the next page.</summary>
        private double SomeLines(Style s) => Math.Min(_tallest / 2, 4 * s.Size);

        /// <summary>The end of a box: its lower edge, and then it is drawn. <paramref name="closed"/> if margins do
        /// not go through its lower edge; it reaches down to <paramref name="low"/> at least.</summary>
        private void FinishFrame(HtmlFrame frame, bool closed, double low)
        {
            Style s = frame.Style;
            double edge = s.Edges[2];
            double height = Math.Max(s.Height ?? 0.0, s.MinHeight ?? 0.0);
            if (s.BorderBox)
            {
                height -= s.Edges[0] + edge;
            }
            closed = closed || edge > 0 || height > 0;
            if (_waiting.Count > 0) // there is nothing in it
            {
                if (frame.Collapses && !closed)
                {
                    _waiting.RemoveAt(_waiting.Count - 1);
                    return;
                }
                double needed = Math.Max(height, 0.0) + edge;
                Fit(needed <= _tallest - _lead ? needed : 0.0);
                Leave(edge);
            }
            if (closed)
            {
                Down(_pending);
                _pending = 0.0;
                double rest = height - (frame.Done + frame.Top - _y - s.Edges[0]);
                if (rest > 0)
                {
                    Advance(_fixed ? rest : Math.Min(rest, Math.Max(0.0, _y - edge - _bottom)));
                }
                if (_y - edge > low)
                {
                    Advance(_y - edge - low);
                }
                if (!_fixed && _y - edge < _bottom) // the padding gives way, but not the border
                {
                    if (_y - s.BorderWidths[2] < _bottom - Near)
                    {
                        NewPage();
                        edge = s.BorderWidths[2];
                    }
                    else
                    {
                        edge = _y - _bottom;
                    }
                }
                Advance(edge);
            }
            frame.Paint(_y, true);
            if (frame.Top - _y > Near)
            {
                _pageUsed = true;
            }
            _frames.RemoveAt(_frames.Count - 1);
        }

        /// <summary>Draw what floats have left for later.</summary>
        private void Flush(Page on)
        {
            foreach (byte[] data in _over)
            {
                on.Content.Raw(data);
            }
            _over = new();
        }

        /// <summary>Go on to a new page if this one does not have room for <paramref name="height"/> points.</summary>
        private void Fit(double height)
        {
            if (_pageUsed && !_fixed && (_forceBreak || NextTop() - height < _bottom))
            {
                NewPage();
            }
            _forceBreak = false;
        }

        /// <summary>Make room for <paramref name="height"/> points, on a new page if this one is full, and apply the pending margin.</summary>
        private void Ensure(double height)
        {
            Fit(height);
            Leave(height);
        }

        /// <summary>Something is drawn from <paramref name="top"/> down: anchors and headings waiting for a place get it.</summary>
        private void Placed(double top)
        {
            _pageUsed = true;
            foreach (string name in _pendingAnchors)
            {
                _anchors.TryAdd(name, new Anchor(Page, top));
            }
            _pendingAnchors = new List<string>();
            foreach (var (level, title) in _pendingHeadings)
            {
                while (_outline.Count > 0 && _outline[^1].Level >= level)
                {
                    _outline.RemoveAt(_outline.Count - 1);
                }
                Bookmark bookmark = _outline.Count == 0
                    ? _doc.AddBookmark(title, Page, top, true)
                    : _outline[^1].Bookmark.Add(title, Page, top, true);
                _outline.Add((level, bookmark));
            }
            _pendingHeadings = new List<(int, string)>();
        }

        // -- blocks

        /// <summary>Lay out the children of a block: runs of inline content as paragraphs, and blocks.</summary>
        internal void Flow(Node node, Style s, string tag)
        {
            var items = new List<Item>();
            foreach (object kid in node.Kids)
            {
                if (kid is string text)
                {
                    items.Add(new Item(ItemKind.Text, text, s, _within, null));
                    continue;
                }
                var k = (Node)kid;
                Style ks = StyleOf(k, s, node.Tag);
                if (ks.Display == "none")
                {
                    continue;
                }
                if (IsFloat(k, ks))
                {
                    Box box = BoxOf(k, ks, _within);
                    if (box.Height <= _tallest)
                    {
                        items.Add(new Item(ItemKind.Float, null, null, null, null, box));
                        continue;
                    }
                    Paragraph(items, s, tag); // it needs pages of its own
                    items = new List<Item>();
                    Tall(box);
                    continue;
                }
                if (ks.Display is "block" or "list-item" or "table")
                {
                    Paragraph(items, s, tag);
                    items = new List<Item>();
                    Block(k, ks, false);
                }
                else
                {
                    Inline(k, ks, _within, items);
                }
            }
            Paragraph(items, s, tag);
        }

        private void Block(Node node, Style s, bool boxed)
        {
            double least = _fill;
            _fill = 0.0;
            double beginY = _y;
            if (s.BreakBefore)
            {
                _forceBreak = true;
            }
            string tag = node.Tag;
            bool table = s.Display == "table" || tag == "table";
            _pending = Math.Max(_pending, s.Margin[0] + (table ? s.Padding[0] : 0.0));
            double savedLeft = _left;
            double savedRight = _right;
            _left += Math.Min(s.Margin[3], Math.Max(0.0, _right - _left - 1)); // what is in it stays on the page
            _right = Math.Max(_right - s.Margin[1], _left + 1);
            bool cleared = Clear(s.Clear);
            Page firstPage = Page;
            double startY = _y;
            double startLead = _lead;
            double startPending = _pending;
            if ((s.Contain || table || tag == "hr") && Beside())
            {
                MakeWay(node, s);
            }
            if (tag == "img" && !boxed && (s.Background is not null || s.Edges.Any(e => e > 0)))
            {
                Sized sized = SizedOf(node, s, _within, _right - _left);
                s = sized.Style;
                Narrow(s, (sized.Width ?? 0.0) - s.Margin[1] - s.Margin[3]);
            }
            else if (!boxed && !table && tag != "img")
            {
                Narrow(s, WidthOf(s, savedRight - savedLeft));
            }
            List<FloatBeside> outside = _floats;
            if (s.Contain)
            {
                _floats = new();
            }
            HtmlFrame? frame = null;
            bool closed = boxed || s.Contain;
            if (!table && (closed || s.Background is not null || s.Edges[0] > 0 || s.Edges[2] > 0
                || s.BorderWidths[1] > 0 || s.BorderWidths[3] > 0 || s.Height is not null || s.MinHeight is not null))
            {
                frame = new HtmlFrame(s, _left, _right, !closed && s.Edges[0] == 0);
                Wait(frame);
            }
            _left += Math.Min(s.Edges[3], Math.Max(0.0, _right - _left - 1));
            _right = Math.Max(_right - s.Edges[1], _left + 1);
            if (node.Attrs.TryGetValue("id", out string? id))
            {
                _pendingAnchors.Add(id);
            }
            if (Headings.Contains(tag) && _bookmarks)
            {
                string title = string.Join(" ", Split(Plain(node)));
                if (title.Length > 0)
                {
                    _pendingHeadings.Add((tag[1] - '0', title));
                }
            }
            string? structure = tag switch
            {
                "ul" or "ol" => "L",
                "li" => "LI",
                "blockquote" => "BlockQuote",
                _ => null,
            };
            StructureGroup? group = structure is not null && _doc.Tagged ? _doc.Group(structure) : null;
            bool flex = s.Flex && _nested < MaxBoxes;
            if (tag is "ul" or "ol")
            {
                bool ordered = tag == "ol";
                int start = ordered ? Integer(node.Attrs.GetValueOrDefault("start", ""), 1) : 1;
                _lists.Add(new ListState(ordered, start));
                if (flex)
                {
                    Flex(node, s);
                }
                else
                {
                    Flow(node, s, "P");
                }
                _lists.RemoveAt(_lists.Count - 1);
            }
            else if (s.Display == "list-item")
            {
                ListItem(node, s);
            }
            else if (s.Display == "table" || tag == "table")
            {
                TableOf(node, s);
            }
            else if (tag == "hr" && s.Rule)
            {
                // it is its box
            }
            else if (tag == "hr")
            {
                Ensure(1);
                double lineTop = _y;
                Placed(lineTop);
                Advance(1);
                Page.DrawLine(_left, lineTop - 0.5, _right, lineTop - 0.5, 1, Gray);
            }
            else if (tag == "img")
            {
                var items = new List<Item>();
                Inline(node, s, _within, items);
                Paragraph(items, s, "P");
            }
            else if (flex)
            {
                Flex(node, s);
            }
            else // "#" is for text in it
            {
                bool heading = Headings.Contains(tag.StartsWith('#') ? tag[1..] : tag);
                Flow(node, s, heading ? "H" + tag[^1] : "P");
            }
            group?.Dispose();
            _left = savedLeft;
            _right = savedRight;
            if (s.Contain && Clear("both"))
            {
                Leave();
            }
            if (frame is not null)
            {
                FinishFrame(frame, closed, least > 0 ? beginY - least + s.Margin[2] : double.PositiveInfinity);
            }
            if (cleared && ReferenceEquals(Page, firstPage) && _y == startY && _lead == startLead
                && _pending == startPending)
            {
                Leave(); // an empty block, there to clear floats
            }
            if (s.Contain)
            {
                _floats = ReferenceEquals(Page, firstPage) ? outside : new();
            }
            _pending = Math.Max(_pending, s.Margin[2] + (table ? s.Padding[2] : 0.0));
            if (s.BreakAfter)
            {
                _forceBreak = true;
            }
        }

        /// <summary>How wide the box of a block in <paramref name="room"/> is, as it says; no limit if it says nothing.</summary>
        private static double WidthOf(Style s, double room)
        {
            double width = double.PositiveInfinity;
            if (s.Width is double given)
            {
                width = Across(s, given);
            }
            else if (s.WidthPct is double percent && percent > 0)
            {
                width = Across(s, room * percent / 100);
            }
            if (s.MaxWidth is double most)
            {
                width = Math.Min(width, Across(s, most));
            }
            return s.MinWidth is double least ? Math.Max(width, Across(s, least)) : width;
        }

        /// <summary>Make the block that comes now <paramref name="width"/> wide, or as wide as there is room, and put it in its place.</summary>
        private void Narrow(Style s, double width)
        {
            double free = _right - _left - Math.Max(1.0, width);
            if (free <= Near)
            {
                return;
            }
            if (s.AutoLeft || (s.InRtl && !s.AutoRight))
            {
                _left += s.AutoLeft && s.AutoRight ? free / 2 : free;
            }
            _right = _left + width;
        }

        // -- floats

        private bool IsFloat(Node node, Style s)
        {
            return s.Floats != "none" && node.Tag != "br" && _nested < MaxBoxes;
        }

        /// <summary>Whether there are floats next to what comes now; forgets those that end above.</summary>
        private bool Beside()
        {
            double at = NextTop();
            _floats.RemoveAll(f => !(f.Bottom < at - Near));
            return _floats.Count > 0;
        }

        /// <summary>The left and right edges of what floats leave free from <c>from</c> down.</summary>
        private double[] Band(double from, double height)
        {
            double l = _left;
            double r = _right;
            double low = from - height;
            foreach (FloatBeside f in _floats)
            {
                if (f.Bottom < from - Near && (f.Top > low + Near || f.Top >= from - Near))
                {
                    if (f.Left)
                    {
                        l = Math.Max(l, f.Edge);
                    }
                    else
                    {
                        r = Math.Min(r, f.Edge);
                    }
                }
            }
            return new double[] { l, r };
        }

        /// <summary>The first bottom edge of a float below <c>from</c>.</summary>
        private double BelowNext(double from)
        {
            double found = double.NegativeInfinity;
            foreach (FloatBeside f in _floats)
            {
                if (f.Bottom < from - Near)
                {
                    found = Math.Max(found, f.Bottom);
                }
            }
            return found == double.NegativeInfinity ? from : found;
        }

        /// <summary><c>from</c>, or below the floats at <c>sides</c> if that is lower.</summary>
        private double Below(string sides, double from)
        {
            foreach (FloatBeside f in _floats)
            {
                if (sides == "both" || sides == (f.Left ? "left" : "right"))
                {
                    from = Math.Min(from, f.Bottom);
                }
            }
            return from;
        }

        /// <summary>What comes now goes below the floats at <c>sides</c>; whether that moves it.</summary>
        private bool Clear(string sides)
        {
            if (sides != "none" && _floats.Count > 0)
            {
                double from = NextTop();
                double low = Below(sides, from);
                if (low < from)
                {
                    _pending = _y - _lead - low;
                    return true;
                }
            }
            return false;
        }

        /// <summary>Put a block that floats do not reach into beside them, or below if it is too wide.</summary>
        private void MakeWay(Node node, Style s)
        {
            double inner = s.Edges[1] + s.Edges[3];
            double need;
            if (s.Width is double given)
            {
                need = given + inner;
            }
            else if (s.WidthPct is double percent)
            {
                need = (_right - _left - inner) * percent / 100 + inner;
            }
            else
            {
                need = Natural(node, s).Low - s.Margin[1] - s.Margin[3];
            }
            need = Math.Min(need, _right - _left);
            double start = NextTop();
            double from = start;
            double[] free;
            while (true)
            {
                free = Band(from, double.PositiveInfinity);
                if (need <= free[1] - free[0] + Near || (free[0] == _left && free[1] == _right))
                {
                    break;
                }
                double low = BelowNext(from);
                if (low >= from)
                {
                    break;
                }
                from = low;
            }
            if (from < start)
            {
                _pending = _y - _lead - from;
            }
            _left = free[0];
            _right = free[1];
        }

        /// <summary>The narrowest and the widest that an element's content makes it, with its margins.</summary>
        private Widths Natural(Node node, Style s)
        {
            if (_widths.TryGetValue(node, out Widths? found))
            {
                return found;
            }
            bool before = _sizing;
            _sizing = true;
            double low = 0.0;
            double high = 0.0;
            var items = new List<Item>();
            if (s.Display == "table" || node.Tag == "table")
            {
                Widths w = NaturalTable(node, s);
                low = w.Low;
                high = w.High;
            }
            else if (s.Flex && node.Tag is not ("img" or "hr"))
            {
                Widths w = NaturalFlex(node, s);
                low = w.Low;
                high = w.High;
            }
            else if (node.Tag == "img")
            {
                Inline(node, s, null, items);
                Widths w = NaturalRun(items, s);
                low = w.Low;
                high = w.High;
            }
            else
            {
                foreach (object kid in node.Kids)
                {
                    if (kid is string text)
                    {
                        items.Add(new Item(ItemKind.Text, text, s, null, null));
                        continue;
                    }
                    var k = (Node)kid;
                    Style ks = StyleOf(k, s, node.Tag);
                    if (ks.Display == "none")
                    {
                        continue;
                    }
                    if (ks.Floats != "none" && k.Tag != "br")
                    {
                        items.Add(new Item(ItemKind.Float, null, null, null, null, new Box(k, ks, null, 0, 0, ks.Clear)));
                    }
                    else if (ks.Display is "block" or "list-item" or "table")
                    {
                        Widths a = NaturalRun(items, s);
                        items = new();
                        Widths b = Natural(k, ks);
                        if (ks.Width is double own && k.Tag is not ("img" or "table"))
                        {
                            b = new Widths(Outer(ks, own), Outer(ks, own));
                        }
                        low = Math.Max(low, Math.Max(a.Low, b.Low));
                        high = Math.Max(high, Math.Max(a.High, b.High));
                    }
                    else
                    {
                        Inline(k, ks, null, items);
                    }
                }
                Widths rest = NaturalRun(items, s);
                low = Math.Max(low, rest.Low);
                high = Math.Max(high, rest.High);
            }
            _sizing = before;
            double inner = s.Edges[1] + s.Edges[3];
            if (s.Width is double width && (s.Floats != "none" || node.Tag == "table") && node.Tag != "img")
            {
                low = s.BorderBox ? Math.Max(0.0, width - inner) : width;
                high = low;
            }
            double outer = inner + s.Margin[1] + s.Margin[3];
            found = new Widths(low + outer, high + outer);
            _widths[node] = found;
            return found;
        }

        /// <summary>As <c>natural</c>, for a run of inline content.</summary>
        private Widths NaturalRun(List<Item> items, Style s)
        {
            double low = 0.0;
            double high = 0.0;
            if (items.Count == 0)
            {
                return new Widths(low, high);
            }
            double line = 0.0;
            double beside = 0.0;
            foreach (object atomOrBreak in Atoms(items, s, new()))
            {
                if (atomOrBreak is Style)
                {
                    line = 0.0;
                    continue;
                }
                var atom = (Atom)atomOrBreak;
                foreach (Box box in atom.Floats)
                {
                    Widths w = Natural(box.Node, box.Style);
                    low = Math.Max(low, w.Low);
                    beside += w.High + Slack;
                }
                if (atom.Space is not null && line > 0)
                {
                    line += PartWidth(atom.Space);
                }
                line += atom.Width;
                low = Math.Max(low, atom.Width);
                high = Math.Max(high, line);
            }
            return new Widths(low, high + beside);
        }

        /// <summary>A float with its width, and the height it will take.</summary>
        private Box BoxOf(Node node, Style s, string? link)
        {
            if (_sizing)
            {
                return new Box(node, s, link, 0, 0, s.Clear);
            }
            double room = _right - _left;
            Sized sized = SizedOf(node, s, link, room);
            if (sized.Width is not double w)
            {
                Widths natural = Natural(node, sized.Style);
                w = Math.Min(Math.Max(natural.Low, room), natural.High + Slack);
            }
            w = Math.Max(1.0, Math.Min(w, room));
            return new Box(node, sized.Style, link, w, HeightOf(node, sized.Style, link, w), s.Clear);
        }

        /// <summary>A style for a box in <paramref name="room"/>, and the width the element says it has.</summary>
        private Sized SizedOf(Node node, Style of, string? link, double room)
        {
            double inner = of.Edges[1] + of.Edges[3];
            double margins = of.Margin[1] + of.Margin[3];
            double? width = of.Width;
            if (width is null && of.WidthPct is double percent && percent > 0)
            {
                width = room * percent / 100;
            }
            Style s = of.Copy();
            s.BreakBefore = false;
            s.BreakAfter = false;
            s.Clear = "none";
            if (width is double given && s.BorderBox)
            {
                width = Math.Max(1.0, given - inner);
            }
            s.BorderBox = false; // from now on
            s.Width = width;
            s.WidthPct = null;
            if (node.Tag == "img")
            {
                var image = new List<Item>();
                double before = _right;
                _right = _left + Math.Max(1.0, room - inner - margins);
                ImageOf(node, s, link, image);
                _right = before;
                if (image.Count > 0 && image[0].Kind == ItemKind.Image)
                {
                    width = image[0].Part!.Width;
                    s.LhAbs = 0.0; // nothing but the image
                }
                else
                {
                    width = null;
                }
            }
            return new Sized(s, width + (inner + margins));
        }

        /// <summary>How high an element is as a box of a width.</summary>
        private double HeightOf(Node node, Style s, string? link, double width)
        {
            if (!_heights.TryGetValue((node, width), out double height))
            {
                var trial = new Layout(this);
                height = trial._top - trial.DrawBox(new Box(node, s, link, width, 0, "none"), _left, trial._top, 0.0, false);
                _heights[(node, width)] = height;
            }
            return height;
        }

        /// <summary>The address that the content of <paramref name="node"/> links to, if the element itself is in <paramref name="link"/>.</summary>
        private static string? LinkOf(Node node, string? link) =>
            node.Tag == "a" && node.Attrs.TryGetValue("href", out string? href) ? Strip(href) : link;

        /// <summary>Draw a box with its top left corner at (x, from), margins included; returns its bottom. It is at
        /// least <paramref name="height"/> high. With <paramref name="marked"/>, the marker of the list item it is in goes with its
        /// first line.</summary>
        private double DrawBox(Box box, double x, double from, double height, bool marked)
        {
            double savedLeft = _left;
            double savedRight = _right;
            double savedBottom = _bottom;
            double savedY = _y;
            double savedPending = _pending;
            bool savedBreak = _forceBreak;
            List<HtmlFrame> savedFrames = _frames;
            List<HtmlFrame> savedWaiting = _waiting;
            double savedLead = _lead;
            Marker? savedMarker = _marker;
            Structure.Element? savedElement = _element;
            var savedLink = _link;
            List<FloatBeside> savedFloats = _floats;
            List<byte[]> savedOver = _over;
            double savedOverBottom = _overBottom;
            string? savedWithin = _within;
            bool savedFixed = _fixed;
            ContentBuilder content = Page.Content;
            Page.Content = new ContentBuilder();
            _left = x;
            _right = x + box.Width;
            _bottom = -1e9;
            _y = from;
            _pending = 0.0;
            _forceBreak = false;
            _frames = new();
            _waiting = new();
            _lead = 0.0;
            _marker = marked ? _marker : null;
            _element = null;
            _link = null;
            _floats = new();
            _over = new();
            _overBottom = from;
            Node node = box.Node;
            _within = LinkOf(node, box.Link);
            _fill = height;
            _fixed = true;
            _depth++;
            _nested++;
            Style s = box.Style;
            bool contain = s.Contain;
            s.Contain = true;
            Block(node, s, true);
            s.Contain = contain;
            Advance(_pending);
            Flush(Page);
            _depth--;
            _nested--;
            double end = _y;
            byte[] data = Page.Content.Data;
            Page.Content = content;
            _left = savedLeft;
            _right = savedRight;
            _bottom = savedBottom;
            _y = savedY;
            _pending = savedPending;
            _forceBreak = savedBreak;
            _frames = savedFrames;
            _waiting = savedWaiting;
            _lead = savedLead;
            _marker = marked ? null : savedMarker;
            _element = savedElement;
            _link = savedLink;
            _floats = savedFloats;
            _over = savedOver;
            _overBottom = _over.Count == 0 ? end : Math.Min(savedOverBottom, end);
            _within = savedWithin;
            _fixed = savedFixed;
            _over.Add(data);
            _pageUsed = true;
            Forget();
            return end;
        }

        private void Forget()
        {
            if (_depth == 0 && _hold == 0)
            {
                _styles.Clear();
                _widths.Clear();
                _heights.Clear();
                _items.Clear();
            }
        }

        /// <summary>Lay out a float that is higher than a page: as a block of its width.</summary>
        private void Tall(Box box)
        {
            Clear(box.Clear);
            double savedLeft = _left;
            double savedRight = _right;
            if (box.Style.Floats == "left")
            {
                _right = _left + box.Width;
            }
            else
            {
                _left = _right - box.Width;
            }
            _nested++;
            _hold++; // the floats in it have been measured with it
            Block(box.Node, box.Style, false);
            _hold--;
            _nested--;
            Forget();
            _left = savedLeft;
            _right = savedRight;
        }

        /// <summary>Draw a float at the first place that has room for it.</summary>
        private void PutFloat(Box box)
        {
            Beside();
            if (_forceBreak)
            {
                Fit(0);
            }
            double from = NextTop();
            foreach (FloatBeside f in _floats) // not above an earlier one
            {
                from = Math.Min(from, f.Top);
            }
            from = Below(box.Clear, from);
            if (_floats.Count >= MaxBeside)
            {
                from = Below("both", from);
            }
            double l;
            double r;
            while (true)
            {
                double[] free = Band(from, 0.0);
                l = free[0];
                r = free[1];
                if (box.Width <= r - l + Near || (l == _left && r == _right))
                {
                    break;
                }
                from = BelowNext(from);
            }
            if (!_fixed && from - box.Height < _bottom - Near)
            {
                if (_pageUsed)
                {
                    NewPage();
                }
                Leave(box.Height);
                from = _y;
                l = _left;
                r = _right;
            }
            bool atLeft = box.Style.Floats == "left";
            double end = DrawBox(box, atLeft ? l : r - box.Width, from, 0.0, false);
            if (from - end > Near)
            {
                _floats.Add(new FloatBeside(atLeft, atLeft ? l + box.Width : r - box.Width, from, end));
            }
        }

        /// <summary>Lay out inline content line by line, beside floats and with floats in it.</summary>
        private void Wrapped(List<object> atoms, Style s, string tag)
        {
            int last = -1;
            for (int n = 0; n < atoms.Count; n++)
            {
                if (atoms[n] is Atom word && word.Floats.Count > 0)
                {
                    last = n;
                }
            }
            var (above, below) = Metrics(s);
            double least = above + below;
            double height = least;
            int tries = 0;
            int i = 0;
            var later = new List<Box>(); // floats that go below the line
            while (i < atoms.Count)
            {
                if (i > last && !Beside())
                {
                    foreach (Line whole in Lines(atoms.GetRange(i, atoms.Count - i), _right - _left))
                    {
                        Place(whole, s, tag);
                    }
                    return;
                }
                Fit(height);
                double from = NextTop();
                double[] free = Band(from, height);
                var line = new Line();
                Atom? rest = null; // what is left of a word that is too long for the line
                Style? ended = null;
                bool stuck = false;
                int j = i;
                while (j < atoms.Count)
                {
                    if (atoms[j] is Style style)
                    {
                        ended = style;
                        j++;
                        break;
                    }
                    var atom = (Atom)atoms[j];
                    var own = new List<Box>(atom.Floats);
                    atom.Floats.Clear();
                    foreach (Box box in own)
                    {
                        if (later.Count > 0 || (line.Parts.Count > 0 && line.Width + box.Width > free[1] - free[0]))
                        {
                            later.Add(box);
                        }
                        else
                        {
                            PutFloat(box);
                            from = NextTop();
                            free = Band(from, height);
                        }
                    }
                    double room = free[1] - free[0];
                    Part? sp = null;
                    if (atom.Space is not null && line.Parts.Count > 0)
                    {
                        sp = atom.Space;
                        sp.Width = PartWidth(sp);
                    }
                    if (line.Parts.Count > 0 && line.Width + (sp is not null ? sp.Width : 0.0) + atom.Width > room)
                    {
                        line.Full = true;
                        break;
                    }
                    if (line.Parts.Count == 0 && atom.Width > room)
                    {
                        if (free[0] > _left || free[1] < _right)
                        {
                            stuck = true;
                            break;
                        }
                        line.Parts = new();
                        List<Part> others = SplitFirst(atom.Parts, room, line.Parts);
                        line.Width = Sum(line.Parts);
                        line.Anchors.AddRange(atom.Anchors);
                        if (others.Count > 0)
                        {
                            line.Full = true;
                            rest = new Atom(null, others, new(), Sum(others), new());
                            break;
                        }
                        j++;
                        continue;
                    }
                    line.Anchors.AddRange(atom.Anchors);
                    if (sp is not null)
                    {
                        line.Parts.Add(sp);
                        line.Width += sp.Width;
                    }
                    line.Parts.AddRange(atom.Parts);
                    line.Width += atom.Width;
                    j++;
                }
                if (stuck) // no room for the first word beside the floats
                {
                    _pending = _y - _lead - BelowNext(from);
                    height = least;
                    continue;
                }
                if (line.Parts.Count > 0 || ended is not null)
                {
                    var (a, b) = Extent(line, s);
                    double real = a + b;
                    if (real > height + Near && tries < 8)
                    {
                        bool crowded = _pageUsed && !_fixed && from - real < _bottom;
                        double[] now = Band(from, real);
                        if (crowded || now[0] != free[0] || now[1] != free[1])
                        {
                            height = real;
                            tries++;
                            continue;
                        }
                    }
                    double savedLeft = _left;
                    double savedRight = _right;
                    if (_marker is not null)
                    {
                        _marker = new Marker(_marker.Text, _marker.Style,
                                _marker.Edge + (_marker.Style.Rtl ? free[1] - _right : free[0] - _left));
                    }
                    _left = free[0];
                    _right = free[1];
                    Place(line, s, tag);
                    _left = savedLeft;
                    _right = savedRight;
                }
                else
                {
                    _pendingAnchors.AddRange(line.Anchors);
                }
                i = j;
                if (rest is not null)
                {
                    atoms[i] = rest;
                    if (i == last) // its floats have been drawn
                    {
                        last--;
                    }
                }
                height = least;
                tries = 0;
                foreach (Box box in later)
                {
                    PutFloat(box);
                }
                later = new();
                if (ended is not null && Clear(ended.Clear))
                {
                    Leave();
                }
            }
        }

        /// <summary>Adds the first piece of <c>splitWord</c> to <c>piece</c>, and returns what is left.</summary>
        private List<Part> SplitFirst(List<Part> parts, double available, List<Part> piece)
        {
            double used = 0.0;
            for (int n = 0; n < parts.Count; n++)
            {
                Part part = parts[n];
                if (part.Image is not null)
                {
                    if (piece.Count > 0 && used + part.Width > available)
                    {
                        return parts.GetRange(n, parts.Count - n);
                    }
                    piece.Add(part);
                    used += part.Width;
                    continue;
                }
                Part first;
                Part second;
                if (part.Segment is not null)
                {
                    double size = part.Style.Size;
                    Paragraph paragraph = part.Segment.In(FontOf(part.Style));
                    double limit = (available - used) * 1000 / size;
                    List<int> cuts = Cuts(part, paragraph);
                    var (index, text) = paragraph.Longest(part.Start, cuts, 0, limit);
                    if (text.Width > limit && piece.Count > 0)
                    {
                        return parts.GetRange(n, parts.Count - n);
                    }
                    double width = text.Width * size / 1000;
                    int cut = cuts[index];
                    if (cut == part.End)
                    {
                        piece.Add(part);
                        part.Width = width;
                        used += width;
                        continue;
                    }
                    first = part.Slice(part.Start, cut);
                    second = part.Slice(cut, part.End);
                    first.Width = width;
                    second.Width = Math.Max(0.0, part.Width - width); // near enough: the line it starts measures it
                }
                else
                {
                    double taken = 0.0;
                    int i = 0;
                    while (i < part.Text.Length)
                    {
                        string ch = UnicodeText.ToText(char.ConvertToUtf32(part.Text, i));
                        double w = WidthOf(part.Style, ch);
                        if ((piece.Count > 0 || i > 0) && used + taken + w > available)
                        {
                            break;
                        }
                        taken += w;
                        i += ch.Length;
                    }
                    if (i == part.Text.Length)
                    {
                        piece.Add(part);
                        used += taken;
                        continue;
                    }
                    if (i == 0)
                    {
                        return parts.GetRange(n, parts.Count - n);
                    }
                    first = new Part(part.Style, part.Link, part.Text[..i], taken);
                    second = new Part(part.Style, part.Link, part.Text[i..], Math.Max(0.0, part.Width - taken));
                }
                piece.Add(first);
                var others = new List<Part>();
                others.Add(second);
                others.AddRange(parts.GetRange(n + 1, parts.Count - (n + 1)));
                return others;
            }
            return new();
        }

        // -- flex containers

        /// <summary>What a flex container lays out: its elements, and the text between them, in their order.</summary>
        private List<Child> FlexItems(Node node, Style s)
        {
            if (_items.TryGetValue(node, out List<Child>? known))
            {
                return known;
            }
            var found = new List<Child>();
            var text = new List<string>();
            foreach (object kid in node.Kids)
            {
                if (kid is string words)
                {
                    text.Add(words);
                    continue;
                }
                var k = (Node)kid;
                Style ks = StyleOf(k, s, node.Tag);
                if (ks.Display == "none" || k.Tag == "br")
                {
                    continue;
                }
                EndText(node, s, text, found);
                if (ks.Floats != "none" || ks.Clear != "none")
                {
                    ks = ks.Copy();
                    ks.Floats = "none";
                    ks.Clear = "none";
                }
                found.Add(new Child(k, ks));
            }
            EndText(node, s, text, found);
            found = found.OrderBy(c => c.Style.Order).ToList(); // which keeps those of one order as they are
            _items[node] = found;
            return found;
        }

        /// <summary>Makes an item of the text collected, if there is any.</summary>
        private void EndText(Node node, Style s, List<string> text, List<Child> found)
        {
            if (Strip(string.Concat(text)).Length > 0)
            {
                var made = new Node(node.Tag.StartsWith('#') ? node.Tag : "#" + node.Tag, new Dictionary<string, string>());
                made.Kids.AddRange(text);
                Style style = s.Child();
                style.Display = "block";
                found.Add(new Child(made, style));
            }
            text.Clear();
        }

        private Widths NaturalFlex(Node node, Style s)
        {
            double low = 0.0;
            double high = 0.0;
            bool row = s.Direction.StartsWith("row", StringComparison.Ordinal);
            bool first = true;
            foreach (Child child in FlexItems(node, s))
            {
                Widths w = Natural(child.Node, child.Style);
                double a = w.Low;
                double b = w.High;
                if (child.Style.Width is not null && child.Node.Tag != "img" && child.Node.Tag != "table")
                {
                    b = Outer(child.Style, child.Style.Width.Value);
                    a = Math.Min(a, b);
                }
                a += Slack;
                b += Slack;
                if (!row)
                {
                    low = Math.Max(low, a);
                    high = Math.Max(high, b);
                    continue;
                }
                double gap = first ? 0.0 : s.ColumnGap;
                first = false;
                high += b + gap;
                low = s.Wrap == "nowrap" ? low + a + gap : Math.Max(low, a);
            }
            return new Widths(low, high);
        }

        /// <summary>The width with its margins of an element that has <c>width</c> in its style.</summary>
        private static double Outer(Style s, double width)
        {
            return Across(s, width) + (s.Margin[1] + s.Margin[3]);
        }

        /// <summary>As <see cref="Outer"/>, without the margins.</summary>
        private static double Across(Style s, double width)
        {
            double inner = s.Edges[1] + s.Edges[3];
            return s.BorderBox ? Math.Max(width, inner) : width + inner;
        }

        /// <summary>Lay out the children of a flex container.</summary>
        private void Flex(Node node, Style s)
        {
            _hold++;
            List<Child> found = FlexItems(node, s);
            double room = _right - _left;
            if (s.Direction.StartsWith("column", StringComparison.Ordinal))
            {
                bool backwards = s.Direction == "column-reverse";
                for (int i = 0; i < found.Count; i++)
                {
                    if (i > 0)
                    {
                        Settle();
                        _pending = Math.Max(_pending, s.RowGap);
                    }
                    FlexBlock(found[backwards ? found.Count - 1 - i : i], s, room);
                }
            }
            else
            {
                var rows = new List<List<FlexItem>>();
                double used = 0.0;
                foreach (Child child in found)
                {
                    FlexItem item = FlexItemOf(child, room);
                    // What cannot shrink enough goes to the next line, even if the container does not wrap: it
                    // would be off the page.
                    double size = s.Wrap == "nowrap" && item.Shrink > 0 ? item.Least : item.Width;
                    if (rows.Count == 0 || used + s.ColumnGap + size > room + Near)
                    {
                        rows.Add(new List<FlexItem>());
                        used = size;
                    }
                    else
                    {
                        used += s.ColumnGap + size;
                    }
                    rows[^1].Add(item);
                }
                bool backwards = s.Wrap == "wrap-reverse";
                for (int i = 0; i < rows.Count; i++)
                {
                    if (i > 0)
                    {
                        Settle();
                        _pending = Math.Max(_pending, s.RowGap);
                    }
                    FlexLine(rows[backwards ? rows.Count - 1 - i : i], s, room);
                }
            }
            _hold--;
            Forget();
        }

        private FlexItem FlexItemOf(Child child, double room)
        {
            Style ks = child.Style;
            var item = new FlexItem(child);
            Sized sized = SizedOf(child.Node, ks, _within, room);
            item.Style = sized.Style;
            double? given = sized.Width;
            Widths natural = Natural(child.Node, ks);
            double low = child.Node.Tag == "img" && given is double g ? g : natural.Low;
            item.Inner = ks.Edges[1] + ks.Edges[3] + ks.Margin[1] + ks.Margin[3];
            item.Base = given ?? natural.High + Slack;
            if (ks.Basis is double basis)
            {
                item.Base = Outer(ks, basis);
            }
            else if (ks.BasisPct is double percent)
            {
                item.Base = Outer(ks, room * percent / 100);
            }
            item.Least = given is double w ? Math.Min(low + Slack, w) : low + Slack;
            Limit(item, ks, room);
            item.Width = Math.Min(Math.Max(item.Base, item.Least), item.Most);
            return item;
        }

        /// <summary>Apply {@code min-width} and {@code max-width}. Nothing is wider than the container.</summary>
        private void Limit(FlexItem item, Style ks, double room)
        {
            if (ks.MinWidth is double minWidth)
            {
                item.Least = Outer(ks, minWidth);
            }
            item.Least = Math.Max(1.0, Math.Min(item.Least, room));
            item.Most = ks.MaxWidth is double maxWidth ? Math.Max(item.Least, Math.Min(Outer(ks, maxWidth), room)) : room;
            if (item.Node.Tag != "img")
            {
                item.Style.Width = null; // it is as wide as its box
            }
        }

        /// <summary>Let the items of a line grow or shrink into <c>space</c> (9.7 of CSS Flexible Box Layout).</summary>
        private static void Share(List<FlexItem> line, double space)
        {
            double total = 0.0;
            foreach (FlexItem item in line)
            {
                total += item.Width;
            }
            bool growing = total < space;
            foreach (FlexItem item in line)
            {
                double factor = growing ? item.Grow : item.Shrink;
                item.Frozen = factor == 0 || (growing ? item.Base > item.Width : item.Base < item.Width);
            }
            double first = 0.0;
            for (int round = 0; round < 50; round++)
            {
                double free = space;
                double factors = 0.0;
                double weights = 0.0;
                foreach (FlexItem item in line)
                {
                    free -= item.Frozen ? item.Width : item.Base;
                    if (!item.Frozen)
                    {
                        factors += growing ? item.Grow : item.Shrink;
                        weights += item.Weight(growing);
                    }
                }
                if (round == 0)
                {
                    first = free;
                }
                if (factors == 0)
                {
                    break;
                }
                if (growing && factors < 1 && first * factors < free)
                {
                    free = first * factors;
                }
                double change = 0.0;
                foreach (FlexItem item in line)
                {
                    item.Wanted = item.Width;
                    if (!item.Frozen)
                    {
                        item.Wanted = item.Base + (weights > 0 ? free * item.Weight(growing) / weights : 0.0);
                        item.Width = Math.Min(Math.Max(item.Wanted, item.Least), item.Most);
                        change += item.Width - item.Wanted;
                    }
                }
                if (change == 0)
                {
                    break;
                }
                foreach (FlexItem item in line)
                {
                    if (change > 0 ? item.Width > item.Wanted : item.Width < item.Wanted)
                    {
                        item.Frozen = true;
                    }
                }
            }
        }

        /// <summary>Lay out a row of a flex container.</summary>
        private void FlexLine(List<FlexItem> line, Style s, double room)
        {
            int count = line.Count;
            double gaps = s.ColumnGap * (count - 1);
            Share(line, room - gaps);
            double free = room - gaps;
            int autos = 0;
            foreach (FlexItem item in line)
            {
                free -= item.Width;
                autos += (item.AutoLeft ? 1 : 0) + (item.AutoRight ? 1 : 0);
            }
            free = Math.Max(0.0, free);
            bool backwards = s.Direction == "row-reverse";
            bool flipped = s.Rtl != backwards; // the first one is at the right
            double start = 0.0;
            double between = 0.0;
            if (autos == 0) // if not, they take what is left
            {
                between = s.Justify switch
                {
                    "space-between" => count > 1 ? free / (count - 1) : 0.0,
                    "space-around" => free / count,
                    "space-evenly" => free / (count + 1),
                    _ => 0.0,
                };
                start = s.Justify switch
                {
                    "center" => free / 2,
                    "space-around" => between / 2,
                    "space-evenly" => between,
                    "flex-end" => free,
                    "start" => backwards ? free : 0.0,
                    "end" => backwards ? 0.0 : free,
                    "left" => flipped ? free : 0.0,
                    "right" => flipped ? 0.0 : free,
                    _ => 0.0,
                };
            }
            double height = 0.0;
            var boxes = new List<Box>();
            var xs = new double[count];
            for (int i = 0; i < count; i++)
            {
                FlexItem item = line[i];
                double itemHeight = HeightOf(item.Node, item.Style, _within, item.Width);
                height = Math.Max(height, itemHeight);
                boxes.Add(new Box(item.Node, item.Style, _within, item.Width, itemHeight, "none"));
                if (flipped ? item.AutoRight : item.AutoLeft)
                {
                    start += free / autos;
                }
                xs[i] = flipped ? _right - start - item.Width : _left + start;
                start += item.Width + s.ColumnGap + between;
                if (flipped ? item.AutoLeft : item.AutoRight)
                {
                    start += free / autos;
                }
            }
            if (height <= _tallest)
            {
                Fit(height);
                if (!_pageUsed && !_fixed)
                {
                    Leave(height); // margins that are too high give way
                }
            }
            if (!_fixed && (height > _tallest || NextTop() - height < _bottom - Near))
            {
                Columns(boxes, xs);
                return;
            }
            Ensure(height);
            double from = _y;
            List<byte[]> savedOver = _over;
            double savedOverBottom = _overBottom;
            _over = new();
            for (int i = 0; i < count; i++)
            {
                FlexItem item = line[i];
                Box box = boxes[i];
                string align = item.Align == "auto" ? s.AlignItems : item.Align;
                double low = align switch { "end" => height - box.Height, "center" => (height - box.Height) / 2, _ => 0.0 };
                bool stretched = align == "stretch" && item.Node.Tag != "img";
                DrawBox(box, xs[i], from - low, stretched ? height : 0.0, i == 0);
            }
            List<byte[]> drawn = _over;
            _over = new();
            Advance(height);
            _over = drawn;
            Flush(Page);
            _over = savedOver;
            _overBottom = savedOverBottom;
        }

        /// <summary>Lay out boxes next to each other that are too high for a page: each goes on on the next pages.</summary>
        private void Columns(List<Box> boxes, double[] xs)
        {
            Fit(0);
            Leave(SomeLines(boxes[0].Style));
            Page firstPage = Page;
            int first = _at;
            double from = _y;
            bool used = _pageUsed;
            var captured = new Dictionary<int, ContentBuilder>();
            _captures.Add(captured);
            Capture(Page);
            double savedLeft = _left;
            double savedRight = _right;
            List<HtmlFrame> savedFrames = _frames;
            Structure.Element? savedElement = _element;
            var savedLink = _link;
            List<FloatBeside> savedFloats = _floats;
            List<byte[]> savedOver = _over;
            double savedOverBottom = _overBottom;
            string? savedWithin = _within;
            int last = _at;
            double low = from;
            for (int i = 0; i < boxes.Count; i++)
            {
                Box box = boxes[i];
                Page = firstPage;
                _at = first;
                _y = from;
                _pageUsed = used;
                _pending = 0.0;
                _forceBreak = false;
                _left = xs[i];
                _right = xs[i] + box.Width;
                _frames = new();
                _element = null;
                _link = null;
                _floats = new();
                _over = new();
                _within = LinkOf(box.Node, box.Link);
                if (i > 0)
                {
                    _marker = null;
                }
                bool contain = box.Style.Contain;
                box.Style.Contain = true;
                _nested++;
                Block(box.Node, box.Style, true);
                _nested--;
                box.Style.Contain = contain;
                Down(_pending);
                Flush(Page);
                if (_at > last || (_at == last && _y < low))
                {
                    last = _at;
                    low = _y;
                }
            }
            _left = savedLeft;
            _right = savedRight;
            _frames = savedFrames;
            _element = savedElement;
            _link = savedLink;
            _floats = savedFloats;
            _over = savedOver;
            _overBottom = savedOverBottom;
            _within = savedWithin;
            _marker = null;
            _captures.RemoveAt(_captures.Count - 1);
            for (int i = first; i <= last; i++)
            {
                Page on = _pages[i];
                byte[] drawn = on.Content.Data;
                on.Content = captured[i];
                if (i > first)
                {
                    ResumeFrames(on);
                }
                if (drawn.Length > 0)
                {
                    on.Content.Raw(drawn);
                }
                if (i < last)
                {
                    BreakFrames();
                }
            }
            if (last != first)
            {
                Flush(firstPage);
                _floats = new();
            }
            Page = _pages[last];
            _at = last;
            _y = low;
            _pending = 0.0;
            _forceBreak = false;
            _pageUsed = true;
        }

        /// <summary>Lay out what is in a flex container that is a column.</summary>
        private void FlexBlock(Child child, Style s, double room)
        {
            Style ks = child.Style;
            Node node = child.Node;
            var item = new FlexItem(child);
            Sized sized = SizedOf(node, ks, _within, room);
            item.Style = sized.Style;
            item.Style.BreakBefore = ks.BreakBefore;
            item.Style.BreakAfter = ks.BreakAfter;
            string align = item.Align == "auto" ? s.AlignItems : item.Align;
            Limit(item, ks, room);
            bool autos = item.AutoLeft || item.AutoRight;
            double width = room;
            if (sized.Width is double given)
            {
                width = given;
            }
            else if (align != "stretch" || autos)
            {
                Widths natural = Natural(node, ks);
                width = Math.Min(Math.Max(natural.Low, room), natural.High + Slack);
            }
            width = Math.Max(1.0, Math.Min(Math.Min(width, item.Most), room));
            if (ks.MinWidth is not null)
            {
                width = Math.Max(width, item.Least);
            }
            double free = room - width;
            double start = align == "end" ? free : align == "center" ? free / 2 : 0.0;
            if (s.Rtl)
            {
                start = free - start;
            }
            if (autos)
            {
                start = !item.AutoLeft ? 0.0 : !item.AutoRight ? free : free / 2;
            }
            double savedLeft = _left;
            double savedRight = _right;
            string? savedWithin = _within;
            _left += start;
            _right = _left + width;
            _within = LinkOf(node, _within);
            item.Style.Contain = true;
            _nested++;
            Block(node, item.Style, true);
            _nested--;
            _left = savedLeft;
            _right = savedRight;
            _within = savedWithin;
        }

        // -- lists and tables

        private void ListItem(Node node, Style s)
        {
            string text = "";
            if (_lists.Count > 0)
            {
                ListState entry = _lists[^1];
                if (node.Attrs.TryGetValue("value", out string? value) && entry.Ordered)
                {
                    entry.Counter = Integer(value, entry.Counter);
                }
                int unordered = _lists.Count(l => !l.Ordered);
                string kind = s.ListStyle ?? (entry.Ordered ? "decimal" : new[] { "disc", "circle", "square" }[(unordered - 1) % 3]);
                text = MarkerText(kind, entry.Counter, FontOf(s));
                entry.Counter++;
            }
            else if (s.ListStyle is not null and not "none")
            {
                text = MarkerText(s.ListStyle, 1, FontOf(s));
            }
            _marker = text.Length == 0 ? null : new Marker(text, s,
                s.Rtl ? _right + s.Size / 2 : _left - s.Size / 2);
            Flow(node, s, "LBody");
            _marker = null;
        }

        private void Rows(Node parent, Style ps, List<RowEntry>? into, List<RowEntry> header, List<RowEntry> body,
            List<RowEntry> foot, ref (Node Node, Style Style)? caption)
        {
            var group = new RowGroup(); // the rows of this part of the table, which cells do not reach out of
            foreach (object kid in parent.Kids)
            {
                if (kid is not Node k)
                {
                    continue;
                }
                Style ks = StyleOf(k, ps, parent.Tag);
                if (ks.Display == "none")
                {
                    continue;
                }
                switch (k.Tag)
                {
                    case "tr":
                        (into ?? body).Add(new RowEntry(k, ks, group, group.Count++));
                        break;
                    case "thead":
                        Rows(k, ks, header, header, body, foot, ref caption);
                        break;
                    case "tfoot":
                        Rows(k, ks, foot, header, body, foot, ref caption);
                        break;
                    case "tbody":
                        Rows(k, ks, body, header, body, foot, ref caption);
                        break;
                    case "caption":
                        caption ??= (k, ks);
                        break;
                }
                if (k.Tag is "thead" or "tbody" or "tfoot")
                {
                    group = new RowGroup();
                }
            }
        }

        private TableCells CellsOf(Node node, Style s)
        {
            var header = new List<RowEntry>();
            var body = new List<RowEntry>();
            var foot = new List<RowEntry>();
            (Node Node, Style Style)? caption = null;
            Rows(node, s, null, header, body, foot, ref caption);
            if (header.Count == 0) // leading rows of th cells only are header rows, with all their cells reach into
            {
                int count = 0;
                int reach = 0;
                for (int i = 0; i < body.Count && AllTh(body[i].Row); i++)
                {
                    foreach (Node k in body[i].Row.Kids.OfType<Node>())
                    {
                        reach = Math.Max(reach, i + body[i].Span(k));
                    }
                    if (reach <= i + 1)
                    {
                        count = i + 1;
                    }
                }
                header = body.GetRange(0, count);
                body = body.GetRange(count, body.Count - count);
            }
            if (body.Count == 0 && foot.Count == 0) // nothing to repeat headers above
            {
                body = header;
                header = new List<RowEntry>();
            }
            var all = new List<RowEntry>(header);
            all.AddRange(body);
            all.AddRange(foot);
            var built = new List<BuiltRow>();
            var covers = new List<int>(); // for each column, the row after the last one that a cell covers it in
            for (int r = 0; r < all.Count; r++)
            {
                RowEntry entry = all[r];
                var cells = new List<Cell>();
                int column = 0;
                foreach (object kid in entry.Row.Kids)
                {
                    if (kid is not Node k || k.Tag is not ("td" or "th"))
                    {
                        continue;
                    }
                    Style cs = StyleOf(k, entry.Style, "tr");
                    if (cs.Display == "none")
                    {
                        continue;
                    }
                    Font font = FontOf(cs);
                    int span = Math.Min(Math.Max(Integer(k.Attrs.GetValueOrDefault("colspan", ""), 1), 1), 1000);
                    while (column < covers.Count && covers[column] > r)
                    {
                        column++;
                    }
                    for (int i = 1; i < span; i++) // it ends where a cell of a row above begins
                    {
                        if (column + i < covers.Count && covers[column + i] > r)
                        {
                            span = i;
                        }
                    }
                    int height = entry.Span(k);
                    int grown = column + span - covers.Count;
                    if (grown > 1) // more columns than cells
                    {
                        _work.Add(50L * (grown - 1));
                    }
                    for (int i = column; i < column + span; i++)
                    {
                        if (i < covers.Count)
                        {
                            covers[i] = r + height;
                        }
                        else
                        {
                            covers.Add(r + height);
                        }
                    }
                    column += span;
                    cells.Add(new Cell(Clean(font, CellText(k)))
                    {
                        Colspan = span, Rowspan = height, Font = font, Size = cs.Size, Color = cs.Color ?? Color.Black,
                        Background = cs.Background, Align = AlignOf(cs.Side()),
                        BaseLevel = cs.Bidi == "plaintext" ? -1 : cs.Rtl ? 1 : 0,
                    });
                }
                _work.Add(2L * covers.Count - 200L * cells.Count);
                built.Add(new BuiltRow(cells, entry.Style.Background, r < header.Count, covers.Count,
                    covers.Count(end => end <= r)));
            }
            return new TableCells(caption, covers.Count, built);
        }

        private double TablePadding(Node node, Style s)
        {
            double? padding = node.Attrs.TryGetValue("cellpadding", out string? cellpadding)
                ? Length(cellpadding, s.Size, _base) : null;
            return padding is null || padding < 0 ? 3.0 : padding.Value;
        }

        /// <summary>The narrowest and the widest that the text of its cells makes a table; its columns are equal.</summary>
        private Widths NaturalTable(Node node, Style s)
        {
            TableCells found = CellsOf(node, s);
            double low = 0.0;
            double high = 0.0;
            foreach (Cell cell in found.Built.SelectMany(row => row.Cells))
            {
                double a = 0.0;
                double b = 0.0;
                foreach (string text in cell.Text.Split('\n'))
                {
                    b = Math.Max(b, cell.Font!.Line(text).Width * cell.Size!.Value / 1000);
                    foreach (string word in text.Split(' '))
                    {
                        a = Math.Max(a, cell.Font.Line(word).Width * cell.Size.Value / 1000);
                    }
                }
                low = Math.Max(low, a / cell.Colspan);
                high = Math.Max(high, b / cell.Colspan);
            }
            double extra = 2 * TablePadding(node, s) + Slack;
            return new Widths((low + extra) * found.Columns, (high + extra) * found.Columns);
        }

        private void TableOf(Node node, Style s)
        {
            TableCells found = CellsOf(node, s);
            int columns = found.Columns;
            if (found.Caption is { } c)
            {
                Paragraph(new List<Item> { new(ItemKind.Text, CellText(c.Node), c.Style, null, null) }, c.Style, "Caption");
            }
            if (columns == 0)
            {
                return;
            }
            double available = _right - _left;
            double width = available;
            if (s.Width is double w)
            {
                width = Math.Min(w, available);
            }
            else if (s.WidthPct is double pct && pct > 0)
            {
                width = Math.Min(available * pct / 100, available);
            }
            var table = Table.Columns(columns);
            table.Font = FontOf(s);
            table.Size = s.Size;
            table.Color = s.Color ?? Color.Black;
            table.Padding = Math.Min(TablePadding(node, s), width / columns / 4); // in the narrowest columns
            table.BorderWidth = s.Border ? 0.75 : 0.0;
            table.BorderColor = Color.Black;
            table.HeaderBackground = null;
            table.Rtl = s.Rtl;
            table.Counted = _work;
            foreach (BuiltRow row in found.Built)
            {
                int missing = row.Free + columns - row.Known;
                _work.Add(100L * missing);
                var cells = new List<object>(row.Cells);
                cells.AddRange(Enumerable.Repeat(new Cell(""), missing));
                if (row.Header)
                {
                    table.AddHeaderRow(cells, row.Background);
                }
                else
                {
                    table.AddRow(cells, row.Background);
                }
            }
            Fit(0);
            Leave(SomeLines(s));
            Placed(_y);
            TableResult result = _doc.AddTableOn(table, s.Rtl ? _right - width : _left, _y, width, _bottom, Page, _top, false, NextTablePage);
            if (!ReferenceEquals(result.Page, Page))
            {
                Flush(Page);
                _floats = new();
            }
            Page = result.Page;
            _y = result.Bottom;
            _pageUsed = true;
        }

        // -- inline content

        /// <summary>Adds an inline element's content to <paramref name="items"/>.</summary>
        private void Inline(Node node, Style s, string? link, List<Item> items)
        {
            if (node.Attrs.TryGetValue("id", out string? id))
            {
                items.Add(new Item(ItemKind.Anchor, id, null, null, null));
            }
            if (node.Tag == "a" && node.Attrs.TryGetValue("name", out string? name))
            {
                items.Add(new Item(ItemKind.Anchor, name, null, null, null));
            }
            if (node.Tag == "br")
            {
                items.Add(new Item(ItemKind.Break, null, s, null, null));
                return;
            }
            if (node.Tag == "img")
            {
                ImageOf(node, s, link, items);
                return;
            }
            if (node.Tag == "a" && node.Attrs.TryGetValue("href", out string? href))
            {
                link = Strip(href);
            }
            var (open, close) = s.Controls();
            if (open.Length > 0)
            {
                items.Add(new Item(ItemKind.Open, open, null, null, null));
            }
            foreach (object kid in node.Kids)
            {
                if (kid is string text)
                {
                    items.Add(new Item(ItemKind.Text, text, s, link, null));
                }
                else
                {
                    var k = (Node)kid;
                    Style ks = StyleOf(k, s, node.Tag);
                    if (ks.Display == "none")
                    {
                        continue;
                    }
                    if (IsFloat(k, ks))
                    {
                        Box box = BoxOf(k, ks, link);
                        if (box.Height <= _tallest)
                        {
                            items.Add(new Item(ItemKind.Float, null, null, null, null, box));
                            continue;
                        }
                    }
                    Inline(k, ks, link, items);
                }
            }
            if (open.Length > 0)
            {
                items.Add(new Item(ItemKind.Close, close, null, null, null));
            }
        }

        private void ImageOf(Node node, Style s, string? link, List<Item> items)
        {
            Image? image = Load(Strip(node.Attrs.GetValueOrDefault("src", "")));
            string alt = node.Attrs.GetValueOrDefault("alt", "");
            if (image is null)
            {
                if (alt.Length > 0)
                {
                    items.Add(new Item(ItemKind.Text, alt, s, link, null));
                }
                return;
            }
            double available = _sizing ? double.PositiveInfinity : _right - _left;
            double? width = s.Width ?? (s.WidthPct is double pct && pct > 0 && !_sizing ? available * pct / 100 : null);
            double? height = s.Height;
            double w;
            double h;
            if (width is null && height is null)
            {
                w = image.Width * 0.75;
                h = image.Height * 0.75;
            }
            else if (width is null)
            {
                h = height!.Value;
                w = h * image.Width / image.Height;
            }
            else if (height is null)
            {
                w = width.Value;
                h = w * image.Height / image.Width;
            }
            else
            {
                w = width.Value;
                h = height.Value;
            }
            if (w > available)
            {
                h = h * available / w;
                w = available;
            }
            if (h > _tallest)
            {
                w = w * _tallest / h;
                h = _tallest;
            }
            if (w > 0 && h > 0)
            {
                items.Add(new Item(ItemKind.Image, null, null, null, new Part(s, link, "", w, image, h, alt)
                {
                    Decorative = node.Attrs.ContainsKey("alt") && Strip(alt).Length == 0 && link is null,
                }));
            }
        }

        /// <summary>The image at <paramref name="src"/>; one image for each data URI or file, however often it is used.</summary>
        private Image? Load(string src)
        {
            string key = src;
            string? path = null;
            bool data = src.Length >= 5 && Lower(src[..5]) == "data:";
            if (!data && _baseDir is not null && src.Length > 0 && !src.Contains("://", StringComparison.Ordinal)
                && !src.StartsWith('/') && !src.StartsWith('\\'))
            {
                try
                {
                    // Links are followed first (as Java's toRealPath and Python's realpath do), so
                    // that a link under the base directory cannot lead outside it.
                    string root = RealPath(_baseDir);
                    path = RealPath(Path.Combine(root, Unquote(src)));
                    string prefix = root.EndsWith(Path.DirectorySeparatorChar) ? root : root + Path.DirectorySeparatorChar;
                    key = path.StartsWith(prefix, StringComparison.Ordinal) ? path : "";
                }
                catch (Exception e) when (e is ArgumentException or NotSupportedException or IOException
                                              or UnauthorizedAccessException)
                {
                    path = null;
                    key = "";
                }
            }
            if (_images.TryGetValue(key, out Image? cached))
            {
                return cached;
            }
            byte[]? bytes = null;
            if (data)
            {
                int comma = src.IndexOf(',');
                if (comma > 0 && Lower(src[5..comma]).EndsWith(";base64", StringComparison.Ordinal))
                {
                    var payload = new StringBuilder(string.Concat(Split(src[(comma + 1)..])));
                    while (payload.Length % 4 != 0)
                    {
                        payload.Append('=');
                    }
                    try
                    {
                        bytes = Convert.FromBase64String(payload.ToString());
                    }
                    catch (FormatException)
                    {
                        bytes = null;
                    }
                }
            }
            else if (path is not null && key.Length > 0)
            {
                try
                {
                    bytes = File.ReadAllBytes(path);
                }
                catch (Exception e) when (e is IOException or UnauthorizedAccessException)
                {
                    bytes = null;
                }
            }
            Image? image = null;
            if (bytes is not null)
            {
                try
                {
                    image = Image.FromBytes(bytes);
                }
                catch (Exception e) when (e is ArgumentException or PdfException)
                {
                    // not an image, or a kind not supported: the alt text shows
                    image = null;
                }
            }
            _images[key] = image;
            return image;
        }

        /// <summary>
        /// The absolute form of <paramref name="path"/> with every symbolic link (or junction) in
        /// it followed. Parts that do not exist are kept as they are.
        /// </summary>
        private static string RealPath(string path, int links = 0)
        {
            string full = Path.GetFullPath(path);
            string current = Path.GetPathRoot(full) ?? "";
            string[] parts = full[current.Length..].Split(
                new[] { Path.DirectorySeparatorChar, Path.AltDirectorySeparatorChar }, StringSplitOptions.RemoveEmptyEntries);
            for (int i = 0; i < parts.Length; i++)
            {
                string next = Path.Combine(current, parts[i]);
                FileSystemInfo info = Directory.Exists(next) ? new DirectoryInfo(next) : new FileInfo(next);
                if (info.LinkTarget is string target)
                {
                    if (links >= 40)
                    {
                        throw new IOException("too many symbolic links");
                    }
                    string resolved = Path.GetFullPath(target, current);
                    string rest = string.Join(Path.DirectorySeparatorChar, parts[(i + 1)..]);
                    return RealPath(rest.Length == 0 ? resolved : Path.Combine(resolved, rest), links + 1);
                }
                current = next;
            }
            return current;
        }

        /// <summary>Lay out a run of inline content as lines.</summary>
        private void Paragraph(List<Item> items, Style s, string tag)
        {
            if (items.Count == 0)
            {
                return;
            }
            var leftover = new List<string>();
            List<object> atoms = Atoms(items, s, leftover);
            _element = null;
            _link = null;
            if (Beside() || atoms.Any(a => a is Atom { Floats.Count: > 0 }))
            {
                Wrapped(atoms, s, tag);
            }
            else
            {
                foreach (Line line in Lines(atoms, _right - _left))
                {
                    Place(line, s, tag);
                }
            }
            _element = null;
            _link = null;
            _pendingAnchors.AddRange(leftover);
        }

        /// <summary>Break inline content into words; a style stands for a line break in that style.</summary>
        private List<object> Atoms(List<Item> items, Style block, List<string> leftover)
        {
            var atoms = new List<object>();
            var parts = new List<Part>();
            Part? space = null;
            var anchors = new List<string>();
            var floats = new List<Box>();
            int column = 0;
            var opened = new List<string>(); // the controls open now
            if (block.Bidi is "bidi-override" or "isolate-override")
            {
                opened.Add(block.Controls().Open);
            }
            Segment segment = NewSegment();
            int segmentStart = 0; // the first atom of the segment

            Segment NewSegment()
            {
                var made = new Segment(block.Rtl, block.Bidi == "plaintext");
                made.Chars.AddRange(opened.SelectMany(UnicodeText.CodePoints));
                return made;
            }

            // Measures the words of the segment, now that it is whole.
            void EndSegment()
            {
                if (segment.IsComplex())
                {
                    foreach (Part part in segment.Parts)
                    {
                        part.Segment = segment;
                        if (part.Image is null)
                        {
                            CleanPart(part);
                        }
                    }
                }
                for (int i = segmentStart; i < atoms.Count; i++)
                {
                    var atom = (Atom)atoms[i];
                    double total = 0;
                    foreach (Part part in atom.Parts)
                    {
                        if (part.Image is null)
                        {
                            part.Width = PartWidth(part);
                        }
                        total += part.Width;
                    }
                    atoms[i] = atom with { Width = total };
                }
            }

            void LineBreak(Style s)
            {
                Flush();
                LeaveFloats();
                EndSegment();
                atoms.Add(s);
                segment = NewSegment();
                segmentStart = atoms.Count;
                space = null;
                column = 0;
            }

            // Puts a part, which starts with a character, in the segment.
            Part Begin(Part part, int c)
            {
                part.Start = segment.Chars.Count;
                part.End = part.Start + 1;
                segment.Chars.Add(c);
                segment.Parts.Add(part);
                return part;
            }

            void Flush()
            {
                if (parts.Count > 0)
                {
                    foreach (Part part in parts)
                    {
                        if (part.Image is null)
                        {
                            part.Text = part.Buffer!.ToString();
                            part.Buffer = null;
                        }
                    }
                    atoms.Add(new Atom(space, parts, anchors, 0, floats));
                    parts = new List<Part>();
                    space = null;
                    anchors = new List<string>();
                    floats = new List<Box>();
                }
            }

            // Floats with no word after them on the line.
            void LeaveFloats()
            {
                if (floats.Count > 0)
                {
                    atoms.Add(new Atom(null, new(), new(), 0, floats));
                    floats = new List<Box>();
                }
            }

            void Add(string ch, Style s, string? link)
            {
                Part? last = parts.Count > 0 ? parts[^1] : null;
                int c = char.ConvertToUtf32(ch, 0);
                if (last is not null && last.Image is null && ReferenceEquals(last.Style, s) && last.Link == link
                    && last.End == segment.Chars.Count)
                {
                    last.Buffer!.Append(ch);
                    segment.Chars.Add(c);
                    last.End++;
                }
                else
                {
                    parts.Add(Begin(new Part(s, link, "", 0) { Buffer = new StringBuilder(ch) }, c));
                }
            }

            foreach (Item item in items)
            {
                switch (item.Kind)
                {
                    case ItemKind.Text:
                    {
                        Style s = item.Style!;
                        foreach (var (cp, ch) in CodePoints(item.Text!))
                        {
                            if (cp is 0xAD or 0x200B or 0xFEFF)
                            {
                                continue;
                            }
                            if (s.Pre)
                            {
                                if (cp == '\n')
                                {
                                    LineBreak(s);
                                }
                                else if (cp == '\t')
                                {
                                    int count = 8 - column % 8;
                                    for (int c = 0; c < count; c++)
                                    {
                                        Add(" ", s, item.Link);
                                    }
                                    column += count;
                                }
                                else
                                {
                                    Add(cp == 0xA0 ? " " : ch, s, item.Link);
                                    column++;
                                }
                            }
                            else if (Ws(cp))
                            {
                                Flush();
                                space ??= Begin(new Part(s, item.Link, " ", 0), ' ');
                            }
                            else
                            {
                                Add(cp == 0xA0 ? " " : ch, s, item.Link);
                            }
                        }
                        break;
                    }
                    case ItemKind.Break:
                        LineBreak(item.Style!);
                        break;
                    case ItemKind.Image:
                        parts.Add(Begin(item.Part!, 0xFFFC));
                        break;
                    case ItemKind.Open:
                        opened.Add(item.Text!);
                        segment.Chars.AddRange(UnicodeText.CodePoints(item.Text!));
                        break;
                    case ItemKind.Close:
                        opened.RemoveAt(opened.Count - 1);
                        segment.Chars.AddRange(UnicodeText.CodePoints(item.Text!));
                        break;
                    case ItemKind.Float:
                        floats.Add(item.Box!);
                        break;
                    default:
                        anchors.Add(item.Text!);
                        break;
                }
            }
            Flush();
            LeaveFloats();
            EndSegment();
            leftover.AddRange(anchors);
            return atoms;
        }

        /// <summary>As <see cref="Clean"/>, for a part of a segment.</summary>
        private void CleanPart(Part part)
        {
            Font font = FontOf(part.Style);
            int question = font.CanEncode("?") ? '?' : 0x200B; // which is not drawn
            List<int> chars = part.Segment!.Chars;
            for (int i = part.Start; i < part.End; i++)
            {
                if (!PdfLib.Paragraph.Has(font, chars[i]))
                {
                    chars[i] = question;
                }
            }
            part.Text = part.Segment.Text(part.Start, part.End);
        }

        private double PartWidth(Part part) => part.Segment is null ? WidthOf(part.Style, part.Text)
            : part.Segment.In(FontOf(part.Style)).Line(part.Start, part.End).Width * part.Style.Size / 1000;

        private List<Line> Lines(List<object> atoms, double available)
        {
            var lines = new List<Line>();
            var line = new Line();
            foreach (object obj in atoms)
            {
                if (obj is Style)
                {
                    lines.Add(line);
                    line = new Line();
                    continue;
                }
                var atom = (Atom)obj;
                Part? sp = null;
                if (atom.Space is not null && line.Parts.Count > 0)
                {
                    sp = atom.Space;
                    sp.Width = PartWidth(sp);
                }
                if (line.Parts.Count > 0 && line.Width + (sp?.Width ?? 0.0) + atom.Width > available)
                {
                    line.Full = true;
                    lines.Add(line);
                    line = new Line();
                    sp = null;
                }
                line.Anchors.AddRange(atom.Anchors);
                if (line.Parts.Count == 0 && atom.Width > available)
                {
                    List<List<Part>> pieces = SplitWord(atom.Parts, available);
                    for (int i = 0; i < pieces.Count - 1; i++)
                    {
                        line.Parts = pieces[i];
                        line.Width = Sum(line.Parts);
                        line.Full = true;
                        lines.Add(line);
                        line = new Line();
                    }
                    line.Parts = new List<Part>(pieces[^1]);
                    line.Width = Sum(line.Parts);
                    continue;
                }
                if (sp is not null)
                {
                    line.Parts.Add(sp);
                    line.Width += sp.Width;
                }
                line.Parts.AddRange(atom.Parts);
                line.Width += atom.Width;
            }
            if (line.Parts.Count > 0)
            {
                lines.Add(line);
            }
            else
            {
                _pendingAnchors.AddRange(line.Anchors);
            }
            return lines;
        }

        private static double Sum(List<Part> parts)
        {
            double total = 0;
            foreach (Part p in parts)
            {
                total += p.Width;
            }
            return total;
        }

        /// <summary>Where a part of a word may be cut, and its end.</summary>
        private static List<int> Cuts(Part part, Paragraph paragraph) =>
            Enumerable.Range(part.Start + 1, part.End - part.Start - 1).Where(paragraph.CanBreak).Append(part.End).ToList();

        /// <summary>A word too wide for a line, broken between characters.</summary>
        private List<List<Part>> SplitWord(List<Part> parts, double available)
        {
            var pieces = new List<List<Part>>();
            var piece = new List<Part>();
            double used = 0.0;
            foreach (Part part in parts)
            {
                if (part.Image is not null)
                {
                    if (piece.Count > 0 && used + part.Width > available)
                    {
                        pieces.Add(piece);
                        piece = new List<Part>();
                        used = 0.0;
                    }
                    piece.Add(part);
                    used += part.Width;
                    continue;
                }
                if (part.Segment is not null)
                {
                    double size = part.Style.Size;
                    Paragraph paragraph = part.Segment.In(FontOf(part.Style));
                    List<int> cuts = Cuts(part, paragraph);
                    int start = part.Start;
                    int low = 0;
                    while (low < cuts.Count)
                    {
                        double limit = (available - used) * 1000 / size;
                        var (reached, text) = paragraph.Longest(start, cuts, low, limit);
                        if (text.Width > limit && piece.Count > 0)
                        {
                            pieces.Add(piece);
                            piece = new List<Part>();
                            used = 0.0;
                            continue;
                        }
                        Part some = part.Slice(start, cuts[reached]);
                        some.Width = text.Width * size / 1000;
                        piece.Add(some);
                        used += some.Width;
                        start = cuts[reached];
                        low = reached + 1;
                    }
                    continue;
                }
                var chunk = new StringBuilder();
                double chunkWidth = 0.0;
                foreach (var (_, ch) in CodePoints(part.Text))
                {
                    double w = WidthOf(part.Style, ch);
                    if ((piece.Count > 0 || chunk.Length > 0) && used + chunkWidth + w > available)
                    {
                        if (chunk.Length > 0)
                        {
                            piece.Add(new Part(part.Style, part.Link, chunk.ToString(), chunkWidth));
                        }
                        pieces.Add(piece);
                        piece = new List<Part>();
                        used = 0.0;
                        chunk.Clear();
                        chunkWidth = 0.0;
                    }
                    chunk.Append(ch);
                    chunkWidth += w;
                }
                if (chunk.Length > 0)
                {
                    piece.Add(new Part(part.Style, part.Link, chunk.ToString(), chunkWidth));
                    used += chunkWidth;
                }
            }
            pieces.Add(piece);
            return pieces;
        }

        /// <summary>The height of a line above and below its baseline.</summary>
        private (double Above, double Below) Extent(Line line, Style s)
        {
            var (above, below) = Metrics(s); // every line holds the block's own text height
            foreach (Part part in line.Parts)
            {
                double a;
                double b;
                if (part.Image is null)
                {
                    (a, b) = Metrics(part.Style);
                }
                else
                {
                    a = part.Height + part.Style.Rise;
                    b = -part.Style.Rise;
                }
                above = Math.Max(above, a);
                below = Math.Max(below, b);
            }
            return (above, below);
        }

        private void Place(Line line, Style s, string tag)
        {
            var (above, below) = Extent(line, s);
            Ensure(above + below);
            double lineTop = _y;
            foreach (string name in line.Anchors)
            {
                _anchors.TryAdd(name, new Anchor(Page, lineTop));
            }
            Placed(lineTop);
            Advance(above + below);
            double baseline = lineTop - above;
            Page pg = Page;
            ContentBuilder c = pg.Content;

            bool justified = s.Align == "justify" && line.Full;
            var runs = new List<Part>();
            foreach (Part part in justified ? CutAtSpaces(line.Parts) : line.Parts)
            {
                Part? last = runs.Count > 0 && !justified ? runs[^1] : null;
                if (part.Image is null && last is not null && last.Image is null && ReferenceEquals(last.Style, part.Style)
                    && last.Link == part.Link && (part.Segment is null || last.End == part.Start))
                {
                    last.Text += part.Text;
                    last.End = part.End;
                }
                else if (part.Segment is not null)
                {
                    runs.Add(part.Slice(part.Start, part.End));
                }
                else
                {
                    runs.Add(new Part(part.Style, part.Link, part.Text, part.Width, part.Image, part.Height, part.Alt)
                    {
                        Decorative = part.Decorative,
                    });
                }
            }
            List<int> levels = new();
            List<int> order = Enumerable.Range(0, runs.Count).ToList();
            bool complex = runs.Count > 0 && runs[0].Segment is not null;
            if (complex)
            {
                (runs, levels, order) = LevelRuns(runs);
            }
            var shaped = new List<TextLine?>();
            foreach (Part run in runs)
            {
                if (run.Image is null)
                {
                    Font font = FontOf(run.Style);
                    TextLine text;
                    if (complex)
                    {
                        text = run.Segment!.In(font).Run(run.Start, run.End, levels[shaped.Count]);
                    }
                    else
                    {
                        run.Text = Clean(font, run.Text);
                        text = font.Line(run.Text);
                    }
                    shaped.Add(text);
                    run.Width = text.Width * run.Style.Size / 1000;
                }
                else
                {
                    shaped.Add(null);
                }
            }
            double total = 0;
            foreach (Part run in runs)
            {
                total += run.Width;
            }
            double available = _right - _left;
            if (justified && total < available) // the spaces take what is left
            {
                List<Part> spaces = runs.FindAll(r => r.Image is null && r.Text == " ");
                if (spaces.Count > 0)
                {
                    double extra = (available - total) / spaces.Count;
                    foreach (Part run in spaces)
                    {
                        run.Width += extra;
                    }
                    total = available;
                }
            }
            double x = _left;
            if (total < available)
            {
                if (s.Side() == "center")
                {
                    x += (available - total) / 2;
                }
                else if (s.Side() == "right")
                {
                    x += available - total;
                }
            }
            else if (s.Rtl)
            {
                x += available - total;
            }
            var xs = new double[runs.Count];
            foreach (int i in order)
            {
                xs[i] = x;
                x += runs[i].Width;
            }

            for (int i = 0; i < runs.Count; i++) // backgrounds of inline elements
            {
                Part run = runs[i];
                if (run.Image is null && !ReferenceEquals(run.Style, s) && run.Style.Background is { } bg && run.Width > 0)
                {
                    var (a, b) = Metrics(run.Style);
                    pg.DrawRect(xs[i], baseline - b, run.Width, a + b, fill: bg, noStroke: true);
                }
            }

            if (_marker is { } mk)
            {
                _marker = null;
                Font font = FontOf(mk.Style);
                string text = Clean(font, mk.Text);
                TextLine label = mk.Style.Rtl ? new Paragraph(font, text, true, 1).Line() : font.Line(text);
                double mx = mk.Style.Rtl ? mk.Edge : mk.Edge - label.Width * mk.Style.Size / 1000;
                bool opened = Structure.Begin(pg, "Lbl");
                string resource = pg.FontResource(font, text, new[] { label });
                c.SaveState();
                if (mk.Style.Color is { } mc)
                {
                    c.SetFillRgb(mc.Red, mc.Green, mc.Blue);
                }
                c.BeginText().SetFont(resource, mk.Style.Size).SetTextMatrix(1, 0, 0, 1, mx, baseline);
                label.Show(c, mk.Style.Size);
                c.EndText().RestoreState();
                Structure.End(pg, opened);
            }

            var elements = new Structure.Element?[runs.Count]; // each link's, in a tagged document
            // The text is drawn together, but in a tagged document each link's is a part of its own.
            var parts = new List<List<int>>();
            for (int i = 0; i < runs.Count; i++)
            {
                if (runs[i].Image is null)
                {
                    if (parts.Count == 0 || (Structure.Tagging(pg) && runs[parts[^1][0]].Link != runs[i].Link))
                    {
                        parts.Add(new List<int>());
                    }
                    parts[^1].Add(i);
                }
            }
            foreach (List<int> part in parts)
            {
                bool opened = false;
                if (Structure.Tagging(pg))
                {
                    _element ??= new Structure.Element(tag, _doc.CurrentGroup);
                    Structure.Element? link = LinkElement(runs[part[0]].Link);
                    foreach (int i in part)
                    {
                        elements[i] = link;
                    }
                    opened = Structure.BeginPart(pg, link ?? _element);
                }
                c.SaveState().BeginText();
                string? currentResource = null;
                double currentSize = 0;
                Color color = Color.Black;
                foreach (int i in part)
                {
                    Part run = runs[i];
                    Font font = FontOf(run.Style);
                    string resource = pg.FontResource(font, run.Text, new[] { shaped[i]! });
                    if (resource != currentResource || currentSize != run.Style.Size)
                    {
                        c.SetFont(resource, run.Style.Size);
                        currentResource = resource;
                        currentSize = run.Style.Size;
                    }
                    Color runColor = run.Style.Color ?? Color.Black;
                    if (runColor != color)
                    {
                        c.SetFillRgb(runColor.Red, runColor.Green, runColor.Blue);
                        color = runColor;
                    }
                    c.SetTextMatrix(1, 0, 0, 1, xs[i], baseline + run.Style.Rise);
                    shaped[i]!.Show(c, run.Style.Size);
                }
                c.EndText().RestoreState();
                Structure.End(pg, opened);
            }

            for (int i = 0; i < runs.Count; i++)
            {
                Part run = runs[i];
                if (run.Image is not null)
                {
                    if (Structure.Tagging(pg) && run.Link is not null)
                    {
                        elements[i] = LinkElement(run.Link);
                    }
                    string resource = pg.UseImage(run.Image);
                    bool opened = Structure.Begin(pg, run.Decorative ? "Artifact" : "Figure",
                        run.Alt.Length == 0 ? null : run.Alt, null, elements[i]);
                    c.SaveState().Transform(run.Width, 0, 0, run.Height, xs[i], baseline + run.Style.Rise);
                    c.DrawXObject(resource).RestoreState();
                    Structure.End(pg, opened);
                }
            }

            for (int i = 0; i < runs.Count; i++) // underline and line-through
            {
                Part run = runs[i];
                Style st = run.Style;
                if (run.Image is null && run.Width > 0 && (st.Underline || st.Strike))
                {
                    Color color = st.Color ?? Color.Black;
                    if (st.Underline)
                    {
                        double ly = baseline + st.Rise - st.Size / 10;
                        pg.DrawLine(xs[i], ly, xs[i] + run.Width, ly, st.Size / 20, color);
                    }
                    if (st.Strike)
                    {
                        double ly = baseline + st.Rise + st.Size * 3 / 10;
                        pg.DrawLine(xs[i], ly, xs[i] + run.Width, ly, st.Size / 20, color);
                    }
                }
            }

            for (int i = 0; i < runs.Count; i++)
            {
                Part run = runs[i];
                if (run.Link is null || run.Width <= 0)
                {
                    continue;
                }
                double y0;
                double h;
                if (run.Image is null)
                {
                    var (a, b) = Metrics(run.Style);
                    y0 = baseline - b;
                    h = a + b;
                }
                else
                {
                    y0 = baseline + run.Style.Rise;
                    h = run.Height;
                }
                string text = run.Image is null ? run.Text : run.Alt;
                if (_links.Count > 0)
                {
                    PendingLink last = _links[^1];
                    if (ReferenceEquals(last.Page, pg) && last.Href == run.Link
                        && ReferenceEquals(last.Element, elements[i]) && last.Y == y0 && last.Height == h
                        && Math.Abs(last.X + last.Width - xs[i]) < 1e-6)
                    {
                        _links[^1] = last with { Width = last.Width + run.Width, Text = last.Text + text };
                        continue;
                    }
                    if (complex && ReferenceEquals(last.Page, pg) && last.Href == run.Link
                        && ReferenceEquals(last.Element, elements[i]) && last.Y == y0 && last.Height == h
                        && Math.Abs(xs[i] + run.Width - last.X) < 1e-6) // it goes on to the left
                    {
                        _links[^1] = last with { X = xs[i], Width = last.Width + run.Width, Text = last.Text + text };
                        continue;
                    }
                }
                _links.Add(new PendingLink(pg, xs[i], y0, run.Width, h, run.Link, elements[i], text));
            }
        }

        /// <summary>
        /// The runs of a line of complex text, cut where the direction changes; the level of each;
        /// and their indexes from left to right.
        /// </summary>
        private (List<Part> Runs, List<int> Levels, List<int> Order) LevelRuns(List<Part> runs)
        {
            Paragraph paragraph = runs[0].Segment!.In(FontOf(runs[0].Style));
            int start = runs[0].Start;
            int[] found = paragraph.LineLevels(start, runs[^1].End);
            var output = new List<Part>();
            var levels = new List<int>();
            // Index, or -1 for a control, which keeps what is around it apart; not used; level.
            var order = new List<int[]>();
            int at = start;
            foreach (Part run in runs)
            {
                for (int i = at; i < run.Start; i++)
                {
                    order.Add(new[] { -1, 0, found[i - start] });
                }
                int first = run.Start;
                for (int i = first + 1; i <= run.End; i++)
                {
                    if (i == run.End || found[i - start] != found[first - start])
                    {
                        order.Add(new[] { output.Count, 0, found[first - start] });
                        levels.Add(found[first - start]);
                        output.Add(run.Slice(first, i));
                        first = i;
                    }
                }
                at = run.End;
            }
            UnicodeText.Reorder(order);
            return (output, levels, order.Where(o => o[0] >= 0).Select(o => o[0]).ToList());
        }

        /// <summary>
        /// The structure element of the link to <paramref name="href"/> in the paragraph being drawn:
        /// the last one, if it goes on, or a new one. Null if not in a link.
        /// </summary>
        private Structure.Element? LinkElement(string? href)
        {
            if (href is null)
            {
                _link = null;
            }
            else if (_link?.Href != href)
            {
                _link = (href, new Structure.Element("Link", _element ?? _doc.CurrentGroup));
            }
            return _link?.Element;
        }

        internal void Finish()
        {
            Flush(Page);
            foreach (PendingLink link in _links)
            {
                double[] rect = Page.LinkRect(link.X, link.Y, link.Width, link.Height);
                string? contents = link.Element is null ? null : Strip(link.Text);
                if (link.Href.StartsWith('#'))
                {
                    if (_anchors.TryGetValue(link.Href[1..], out Anchor? target))
                    {
                        link.Page.AddLink(new Page.Link(rect, null, target.Page, target.Top, contents), link.Element);
                    }
                }
                else if (Uri(link.Href) is { } uri)
                {
                    link.Page.AddLink(new Page.Link(rect, PdfAction.Uri(uri), null, null, contents), link.Element);
                }
            }
        }
    }

    private static Align AlignOf(string align) => align switch
    {
        "center" => PdfLib.Align.Center,
        "right" => PdfLib.Align.Right,
        _ => PdfLib.Align.Left,
    };

    /// <summary>The parts of a line with every space a part of its own.</summary>
    private static List<Part> CutAtSpaces(List<Part> parts)
    {
        var output = new List<Part>();
        foreach (Part part in parts)
        {
            if (part.Image is not null || !part.Text.Contains(' ') || part.Text == " ")
            {
                output.Add(part);
                continue;
            }
            int[] chars = UnicodeText.CodePoints(part.Text);
            int start = 0;
            for (int i = 0; i <= chars.Length; i++)
            {
                if (i == chars.Length || chars[i] == ' ')
                {
                    foreach (var (a, b) in new[] { (start, i), (i, Math.Min(i + 1, chars.Length)) })
                    {
                        if (a < b)
                        {
                            output.Add(part.Segment is not null ? part.Slice(part.Start + a, part.Start + b)
                                : new Part(part.Style, part.Link, string.Concat(chars[a..b].Select(UnicodeText.ToText)), 0));
                        }
                    }
                    start = i + 1;
                }
            }
        }
        return output;
    }

    internal static int Integer(string text, int defaultValue)
    {
        text = Strip(text);
        string digits = text.StartsWith('-') || text.StartsWith('+') ? text[1..] : text;
        if (!Digits(digits) || digits.Length > 9)
        {
            return defaultValue;
        }
        return int.Parse(text, NumberStyles.AllowLeadingSign, CultureInfo.InvariantCulture);
    }

    internal static string MarkerText(string kind, int n, Font font)
    {
        if (kind == "none")
        {
            return "";
        }
        string[]? candidates = kind switch
        {
            "disc" => new[] { "•", "*" },
            "circle" => new[] { "◦", "–", "-" },
            "square" => new[] { "▪", "■", "·", "-" },
            _ => null,
        };
        if (candidates is not null)
        {
            foreach (string c in candidates)
            {
                if (font.CanEncode(c))
                {
                    return c;
                }
            }
            return "";
        }
        if (kind is "lower-alpha" or "lower-latin" or "upper-alpha" or "upper-latin" && n > 0)
        {
            string letters = "";
            while (n > 0)
            {
                n--;
                letters = (char)('a' + n % 26) + letters;
                n /= 26;
            }
            return (kind.StartsWith("upper", StringComparison.Ordinal) ? letters.ToUpperInvariant() : letters) + ".";
        }
        if (kind is "lower-roman" or "upper-roman" && n is > 0 and < 4000)
        {
            int[] values = { 1000, 900, 500, 400, 100, 90, 50, 40, 10, 9, 5, 4, 1 };
            string[] letters = { "m", "cm", "d", "cd", "c", "xc", "l", "xl", "x", "ix", "v", "iv", "i" };
            var numerals = new StringBuilder();
            for (int i = 0; i < values.Length; i++)
            {
                while (n >= values[i])
                {
                    numerals.Append(letters[i]);
                    n -= values[i];
                }
            }
            string output = numerals.ToString();
            return (kind == "upper-roman" ? output.ToUpperInvariant() : output) + ".";
        }
        return n.ToString(CultureInfo.InvariantCulture) + ".";
    }

    internal static string Plain(Node node)
    {
        var output = new StringBuilder();
        foreach (object kid in node.Kids)
        {
            if (kid is string text)
            {
                output.Append(text);
            }
            else if (((Node)kid).Tag is not ("script" or "style"))
            {
                output.Append(Plain((Node)kid));
            }
        }
        return output.ToString();
    }

    /// <summary>The direction of the first letter in <paramref name="node"/>, as for <c>dir="auto"</c>; see
    /// <see cref="UnicodeText.Direction"/>.</summary>
    private static int FirstDirection(Node node)
    {
        foreach (object kid in node.Kids)
        {
            int found = -1;
            if (kid is string text)
            {
                found = UnicodeText.Direction(text);
            }
            else if (kid is Node k && k.Tag is not ("script" or "style" or "bdi") && !k.Attrs.ContainsKey("dir"))
            {
                found = FirstDirection(k);
            }
            if (found >= 0)
            {
                return found;
            }
        }
        return -1;
    }

    private static readonly HashSet<string> CellBlocks = new()
    {
        "p", "div", "li", "h1", "h2", "h3", "h4", "h5", "h6", "pre", "ul", "ol",
    };

    private static void CellWalk(Node n, List<StringBuilder> lines)
    {
        foreach (object kid in n.Kids)
        {
            if (kid is string text)
            {
                lines[^1].Append(text);
                continue;
            }
            var k = (Node)kid;
            if (k.Tag == "br")
            {
                lines.Add(new StringBuilder());
            }
            else if (k.Tag is not ("script" or "style"))
            {
                bool block = CellBlocks.Contains(k.Tag);
                if (block)
                {
                    lines.Add(new StringBuilder());
                }
                CellWalk(k, lines);
                if (block)
                {
                    lines.Add(new StringBuilder());
                }
            }
        }
    }

    /// <summary>A table cell's text: whitespace collapsed, lines at <c>br</c> and between blocks.</summary>
    internal static string CellText(Node node)
    {
        var lines = new List<StringBuilder> { new() };
        CellWalk(node, lines);
        var cleaned = lines.Select(l => string.Join(" ", Split(l.ToString().Replace(' ', ' ')))).ToList();
        while (cleaned.Count > 0 && cleaned[0].Length == 0)
        {
            cleaned.RemoveAt(0);
        }
        while (cleaned.Count > 0 && cleaned[^1].Length == 0)
        {
            cleaned.RemoveAt(cleaned.Count - 1);
        }
        return string.Join("\n", cleaned);
    }

    internal static bool AllTh(Node row)
    {
        bool any = false;
        foreach (object kid in row.Kids)
        {
            if (kid is Node { Tag: "td" or "th" } k)
            {
                if (k.Tag != "th")
                {
                    return false;
                }
                any = true;
            }
        }
        return any;
    }

    /// <summary>Percent-decoding of a relative URL path.</summary>
    internal static string Unquote(string path)
    {
        byte[] raw = Encoding.UTF8.GetBytes(path);
        var output = new List<byte>();
        int i = 0;
        while (i < raw.Length)
        {
            if (raw[i] == '%' && i + 2 < raw.Length && Hex((char)raw[i + 1]) && Hex((char)raw[i + 2]))
            {
                output.Add(byte.Parse(Encoding.ASCII.GetString(raw, i + 1, 2), NumberStyles.HexNumber,
                    CultureInfo.InvariantCulture));
                i += 3;
            }
            else
            {
                output.Add(raw[i]);
                i++;
            }
        }
        return Encoding.UTF8.GetString(output.ToArray());
    }

    /// <summary>A link's address as printable ASCII, other characters percent-encoded; null for script links.</summary>
    internal static string? Uri(string href)
    {
        if (href.Length == 0 || Lower(href).StartsWith("javascript:", StringComparison.Ordinal))
        {
            return null;
        }
        var output = new StringBuilder();
        foreach (var (cp, ch) in CodePoints(href))
        {
            if (cp is >= 0x21 and <= 0x7E)
            {
                output.Append((char)cp);
            }
            else
            {
                foreach (byte b in Encoding.UTF8.GetBytes(ch))
                {
                    output.Append('%').Append(b.ToString("X2", CultureInfo.InvariantCulture));
                }
            }
        }
        return output.ToString();
    }

    internal static Page Render(Document document, string html, HtmlOptions? options)
    {
        ArgumentNullException.ThrowIfNull(html);
        HtmlOptions o = options ?? new HtmlOptions();
        double[] margins = { o.MarginTop, o.MarginRight, o.MarginBottom, o.MarginLeft };
        if (margins.Any(m => !(m >= 0)))
        {
            throw new ArgumentException("margins are four numbers of at least 0: top, right, bottom, left");
        }
        if (o.MarginTop + o.MarginBottom >= o.PageSize.Height || o.MarginRight + o.MarginLeft >= o.PageSize.Width)
        {
            throw new ArgumentException("the margins leave no room on the page");
        }
        if (!(o.Size > 0 && o.Size <= 1000))
        {
            throw new ArgumentException("size must be a positive number of points, up to 1000");
        }
        Parser parsed = Parse(html);
        var sheets = new List<Rule>();
        foreach (string sheet in parsed.Styles)
        {
            Stylesheet(sheet, sheets);
        }
        var rules = new RuleIndex(sheets);
        rules.CheckWork(parsed.Root); // before anything is drawn
        var layout = new Layout(document, o, rules);
        var root = new Style { Size = o.Size, Family = new List<string> { Lower(o.Font) }, Display = "block" };
        layout.Flow(parsed.Root, root, "P");
        layout.Finish();
        if (!string.IsNullOrEmpty(parsed.Title) && document.Info.Title is null)
        {
            document.Info.Title = parsed.Title;
        }
        return layout.Page;
    }
}
