using System.Text;

namespace PdfLib;

/// <summary>The values of a form's fields apart from the form, as FDF and XFDF files hold them.</summary>
/// <remarks>
/// <para>Implemented from ISO 32000-1:2008, 12.7.7 "Forms Data Format": an FDF file is written as a PDF
/// file is, and its catalog has an FDF dictionary with the fields, a tree like that of the form, and
/// the file they are for; and from ISO 19444-1, XFDF 3.0, which says the same in XML.</para>
/// <para>Get the data of a form with <see cref="PdfReader.GetFormData"/>, or read a file with
/// <see cref="Read"/>; write it with <see cref="ToFdf"/> or <see cref="ToXfdf"/>; fill in a form with
/// <see cref="Editor.SetFields"/>. Only the fields and their values are read and written, not
/// annotations, rich text, scripts or pages.</para>
/// </remarks>
public sealed class FormData
{
    /// <summary>The most characters of names and values that are written: fields can share a long value.</summary>
    internal const long MaxCharacters = 64 * 1024 * 1024;
    private const int MaxLevels = 64; // of the tree of fields, as forms are read

    /// <summary>
    /// The values of each field by its full name: one, or several or none for a list box, and none for
    /// a field without a value. The value of a check box or radio button is the name of a state, as in
    /// <see cref="FormField"/>.
    /// </summary>
    public Dictionary<string, IReadOnlyList<string>> Values { get; } = new(StringComparer.Ordinal);

    /// <summary>
    /// The names of the fields whose values are states of check boxes and radio buttons: FDF writes
    /// such values in a way of its own.
    /// </summary>
    public HashSet<string> States { get; } = new(StringComparer.Ordinal);

    /// <summary>The name of the file with the form, or null.</summary>
    public string? File { get; set; }

    /// <summary>Reads an FDF or an XFDF file, whichever it is.</summary>
    /// <exception cref="PdfSyntaxException">It is neither.</exception>
    /// <exception cref="PdfUnsupportedException">Its values are in an encoding other than those of PDF or Unicode.</exception>
    public static FormData Read(byte[] data)
    {
        string start = Encoding.Latin1.GetString(data, 0, Math.Min(1024, data.Length));
        if (start.Contains("%FDF-", StringComparison.Ordinal))
        {
            return ReadFdf(data);
        }
        string text = Xml.Strip(start);
        if (!new[] { "<", "\u00ef\u00bb\u00bf", "\u00fe\u00ff", "\u00ff\u00fe" }
            .Any(s => text.StartsWith(s, StringComparison.Ordinal)))
        {
            throw new PdfSyntaxException("the file is neither FDF nor XFDF");
        }
        try
        {
            return ReadXfdf(data);
        }
        catch (ArgumentException e)
        {
            throw new PdfSyntaxException(e.Message);
        }
    }

    /// <summary>Reads an FDF or XFDF file from disk.</summary>
    public static FormData Open(string path) => Read(System.IO.File.ReadAllBytes(path));

    /// <summary>A name in the tree of fields: the values of the field with that name, and the names below it.</summary>
    private sealed class Entry
    {
        internal string Name = ""; // the full name of the field, if there is one
        internal IReadOnlyList<string>? Values;
        internal readonly Dictionary<string, Entry> Kids = new(StringComparer.Ordinal);
        internal readonly List<string> Order = new();
    }

    /// <summary>The data as an FDF file. Names are split at their periods.</summary>
    public byte[] ToFdf()
    {
        var fdf = new PdfDictionary();
        PdfArray fields = FdfFields(Tree());
        if (File is not null)
        {
            // An F string has no encoding that every reader knows (7.11.2).
            fdf.Set("F", File.All(c => c < 0x80) ? PdfString.Text(File) : new PdfDictionary()
                .Set("Type", new PdfName("Filespec")).Set("F", PdfString.Text(File)).Set("UF", PdfString.Text(File)));
        }
        fdf.Set("Fields", fields);
        using var output = new MemoryStream();
        output.Write(Encoding.Latin1.GetBytes("%FDF-1.2\n%\u00e2\u00e3\u00cf\u00d3\n1 0 obj\n"));
        new PdfDictionary().Set("FDF", fdf).WriteTo(output);
        output.Write(Encoding.Latin1.GetBytes("\nendobj\ntrailer\n<< /Root 1 0 R >>\n%%EOF\n"));
        return output.ToArray();
    }

    private PdfArray FdfFields(Entry entry)
    {
        var output = new PdfArray();
        foreach (string part in entry.Order)
        {
            Entry kid = entry.Kids[part];
            if (kid.Values is not null)
            {
                PdfDictionary d = new PdfDictionary().Set("T", PdfString.Text(part));
                List<PdfObject> texts = kid.Values
                    .Select(v => States.Contains(kid.Name) ? (PdfObject)new PdfName(v) : PdfString.Text(v)).ToList();
                if (texts.Count > 0)
                {
                    d.Set("V", texts.Count == 1 ? texts[0] : new PdfArray(texts));
                }
                output.Add(d);
            }
            if (kid.Order.Count > 0)
            {
                output.Add(new PdfDictionary().Set("T", PdfString.Text(part)).Set("Kids", FdfFields(kid)));
            }
        }
        return output;
    }

    /// <summary>The data as an XFDF file. Names are split at their periods.</summary>
    /// <exception cref="ArgumentException">
    /// The data has one of the few characters that XML has no way to write, such as most control
    /// characters; FDF can hold them.
    /// </exception>
    public byte[] ToXfdf()
    {
        var output = new StringBuilder("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
            + "<xfdf xmlns=\"http://ns.adobe.com/xfdf/\" xml:space=\"preserve\">\n");
        if (File is not null)
        {
            output.Append("<f href=\"").Append(Escaped(File, true)).Append("\"/>\n");
        }
        output.Append("<fields>\n");
        XfdfFields(Tree(), output);
        return new UTF8Encoding(false).GetBytes(output.Append("</fields>\n</xfdf>\n").ToString());
    }

    private static void XfdfFields(Entry entry, StringBuilder output)
    {
        foreach (string part in entry.Order)
        {
            Entry kid = entry.Kids[part];
            string start = $"<field name=\"{Escaped(part, true)}\"";
            if (kid.Values is not null)
            {
                output.Append(start).Append(kid.Values.Count == 0 ? "/>\n" : ">");
                foreach (string value in kid.Values)
                {
                    output.Append("<value>").Append(Escaped(value, false)).Append("</value>");
                }
                output.Append(kid.Values.Count == 0 ? "" : "</field>\n");
            }
            if (kid.Order.Count > 0)
            {
                output.Append(start).Append(">\n");
                XfdfFields(kid, output);
                output.Append("</field>\n");
            }
        }
    }

    private Entry Tree()
    {
        var root = new Entry();
        long left = MaxCharacters;
        foreach (var (name, values) in Values)
        {
            if (name.Length == 0)
            {
                throw new ArgumentException("a field needs a name");
            }
            left -= name.Length;
            for (int i = 0; i < values.Count && left >= 0; i++)
            {
                left -= values[i].Length + 1;
            }
            if (left < 0)
            {
                throw new ArgumentException($"the names and values are longer than {MaxCharacters} characters together");
            }
            string[] parts = name.Split('.');
            if (parts.Contains("")) // read back, it would not be there
            {
                parts = new[] { name };
            }
            else if (parts.Length > MaxLevels)
            {
                parts = parts[..(MaxLevels - 1)].Append(string.Join('.', parts[(MaxLevels - 1)..])).ToArray();
            }
            Entry entry = root;
            foreach (string part in parts)
            {
                if (!entry.Kids.TryGetValue(part, out Entry? kid))
                {
                    kid = entry.Kids[part] = new Entry();
                    entry.Order.Add(part);
                }
                entry = kid;
            }
            entry.Name = name;
            entry.Values = values;
        }
        return root;
    }

    /// <summary>Adds what a file says of a field; the last value counts, if it does so twice.</summary>
    internal void Add(string name, IReadOnlyList<string> texts, bool state)
    {
        if (name.Length > 0 && (texts.Count > 0 || !Values.ContainsKey(name)))
        {
            Values[name] = texts;
            _ = state ? States.Add(name) : States.Remove(name);
        }
    }

    // -- FDF -------------------------------------------------------------------------------------

    private static FormData ReadFdf(byte[] data)
    {
        var reader = new PdfReader(data);
        if (reader.Resolve(reader.Catalog.Get("FDF")) is not PdfDictionary fdf)
        {
            throw new PdfSyntaxException("the file has no FDF dictionary");
        }
        var output = new FormData();
        PdfObject? file = reader.Resolve(fdf.Get("F"));
        if (file is PdfDictionary spec)
        {
            file = reader.Resolve(spec.Get("UF")) as PdfString ?? reader.Resolve(spec.Get("F"));
        }
        output.File = (file as PdfString)?.ToText();
        var texts = new Forms.ValueReader(reader, (reader.Resolve(fdf.Get("Encoding")) as PdfName)?.Value);
        if (reader.Resolve(fdf.Get("Fields")) is PdfArray fields)
        {
            foreach (Forms.Node node in Forms.TreeNodes(reader, fields))
            {
                PdfObject? value = reader.Resolve(node.Dictionary.Get("V"));
                output.Add(node.Name, texts.All(value), value is PdfName);
            }
        }
        return output;
    }

    // -- XFDF ------------------------------------------------------------------------------------

    private static string Escaped(string text, bool attribute)
    {
        var output = new StringBuilder();
        for (int i = 0; i < text.Length; i++)
        {
            char c = text[i];
            if (i + 1 < text.Length && char.IsSurrogatePair(c, text[i + 1]))
            {
                output.Append(c).Append(text[++i]);
                continue;
            }
            if ((c < ' ' && c is not ('\t' or '\n' or '\r')) || c >= '\ufffe' || char.IsSurrogate(c))
            {
                throw new ArgumentException($"XML has no way to write the character U+{(int)c:X4}: use FDF");
            }
            output.Append(c switch
            {
                '&' => "&amp;",
                '<' => "&lt;",
                '>' => "&gt;",
                '\r' => "&#13;",
                '"' when attribute => "&quot;",
                '\t' when attribute => "&#9;",
                '\n' when attribute => "&#10;",
                _ => null,
            } ?? c.ToString());
        }
        return output.ToString();
    }

    private static FormData ReadXfdf(byte[] data)
    {
        int start = 0;
        while (start < data.Length && Xml.IsWs((char)data[start]))
        {
            start++;
        }
        // Line breaks are single newlines, unless written as character references (XML 1.0, 2.11).
        string text = Xml.Decode(data[start..], "the XFDF").Replace("\r\n", "\n", StringComparison.Ordinal).Replace('\r', '\n');
        Xml.Node root = Xml.Parse(text, "the XFDF");
        if (root.Name != "xfdf")
        {
            throw new ArgumentException($"the document element is <{root.Name}>, not <xfdf>");
        }
        var output = new FormData();
        var stack = new Stack<(Xml.Node Node, string Parent)>();
        void Push(Xml.Node parent, string name)
        {
            for (int i = parent.Kids.Count - 1; i >= 0; i--)
            {
                if (parent.Kids[i].Name == "field")
                {
                    stack.Push((parent.Kids[i], name));
                }
            }
        }
        for (int i = root.Kids.Count - 1; i >= 0; i--)
        {
            Xml.Node kid = root.Kids[i];
            if (kid.Name == "f")
            {
                output.File = kid.Get("href") ?? output.File;
            }
            else if (kid.Name == "fields")
            {
                Push(kid, "");
            }
        }
        long count = 0;
        long characters = 0;
        while (stack.Count > 0)
        {
            var (node, parent) = stack.Pop();
            string part = node.Attr("name", "");
            string name = parent.Length == 0 ? part : part.Length == 0 ? parent : parent + "." + part;
            count++;
            characters += name.Length;
            if (count > Forms.MaxNodes || characters > Forms.MaxNameBytes)
            {
                throw new ArgumentException("the XFDF has too many fields, or too long names");
            }
            List<string> values = node.Kids.Where(k => k.Name == "value").Select(k => k.Text()).ToList();
            if (values.Count > 0 || !node.Kids.Exists(k => k.Name == "field"))
            {
                output.Add(name, values, false);
            }
            Push(node, name);
        }
        return output;
    }
}
