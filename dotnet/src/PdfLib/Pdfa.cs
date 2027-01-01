using System.Buffers.Binary;
using System.Text;

namespace PdfLib;

/// <summary>
/// PDF/A (ISO 19005-2 and -3), levels B and U: documents made to be kept. A PDF/A file is
/// self-contained: every font is embedded, colours are tied to an ICC profile through an output
/// intent, and the document describes itself in XMP metadata. Encryption is not allowed, and every
/// annotation has an appearance. Level U adds that every character maps to Unicode; the TrueType
/// fonts this library embeds always carry a ToUnicode map, so a document that meets level B here
/// meets U too.
/// </summary>
internal static class Pdfa
{
    /// <summary>The levels this library writes: part 2 or 3, level B or U.</summary>
    internal static readonly string[] Levels = { "2A", "2B", "2U", "3A", "3B", "3U" };

    /// <summary>The output condition the profile describes, as the ICC registry names it.</summary>
    internal const string OutputCondition = "sRGB IEC61966-2.1";

    internal static string CheckLevel(string level)
    {
        string normalized = level?.ToUpperInvariant() ?? "";
        if (Array.IndexOf(Levels, normalized) < 0)
        {
            throw new ArgumentException($"PDF/A level must be one of 2A, 2B, 2U, 3A, 3B, 3U, got '{level}'");
        }
        return normalized;
    }

    private static void S15(List<byte> output, double value)
    {
        var b = new byte[4];
        BinaryPrimitives.WriteInt32BigEndian(b, (int)Math.Floor(value * 65536 + 0.5));
        output.AddRange(b);
    }

    private static void U32(List<byte> output, uint value)
    {
        var b = new byte[4];
        BinaryPrimitives.WriteUInt32BigEndian(b, value);
        output.AddRange(b);
    }

    private static void U16(List<byte> output, int value)
    {
        output.Add((byte)(value >> 8));
        output.Add((byte)value);
    }

    private static byte[] Xyz(double x, double y, double z)
    {
        var b = new List<byte>(Encoding.ASCII.GetBytes("XYZ \0\0\0\0"));
        S15(b, x);
        S15(b, y);
        S15(b, z);
        return b.ToArray();
    }

    private static byte[] TextTag(string value) => Encoding.ASCII.GetBytes("text\0\0\0\0" + value + "\0");

    private static byte[] Desc(string value)
    {
        byte[] ascii = Encoding.ASCII.GetBytes(value + "\0");
        // The ASCII description, then empty Unicode and ScriptCode descriptions (ICC.1:2001 6.5.17).
        var b = new List<byte>(Encoding.ASCII.GetBytes("desc\0\0\0\0"));
        U32(b, (uint)ascii.Length);
        b.AddRange(ascii);
        b.AddRange(new byte[8 + 3 + 67]);
        return b.ToArray();
    }

    /// <summary>
    /// An ICC version 2 display profile for sRGB (IEC 61966-2-1), built from the standard's
    /// primaries and transfer function, adapted to D50 as ICC.1 asks.
    /// </summary>
    internal static byte[] SrgbProfile()
    {
        const int n = 1024;
        var curve = new List<byte>(Encoding.ASCII.GetBytes("curv\0\0\0\0"));
        U32(curve, n);
        for (int i = 0; i < n; i++)
        {
            double v = (double)i / (n - 1);
            double linear = v <= 0.04045 ? v / 12.92 : Math.Pow((v + 0.055) / 1.055, 2.4);
            U16(curve, (int)Math.Floor(linear * 65535 + 0.5));
        }
        byte[] curveBytes = curve.ToArray();
        var tags = new List<(string Signature, byte[] Body)>
        {
            ("desc", Desc(OutputCondition)),
            ("cprt", TextTag("No copyright, use freely")),
            ("wtpt", Xyz(0.9642, 1.0, 0.8249)),
            ("rXYZ", Xyz(0.4360747, 0.2225045, 0.0139322)),
            ("gXYZ", Xyz(0.3850649, 0.7168786, 0.0971045)),
            ("bXYZ", Xyz(0.1430804, 0.0606169, 0.7141733)),
            ("rTRC", curveBytes),
            ("gTRC", curveBytes),
            ("bTRC", curveBytes),
        };
        var table = new List<byte>();
        U32(table, (uint)tags.Count);
        var data = new List<byte>();
        int start = 128 + 4 + 12 * tags.Count;
        var placed = new List<(byte[] Body, int Offset)>(); // the curves share one copy
        foreach (var (signature, body) in tags)
        {
            int offset = -1;
            foreach (var (b, o) in placed)
            {
                if (b.AsSpan().SequenceEqual(body))
                {
                    offset = o;
                }
            }
            if (offset < 0)
            {
                offset = start + data.Count;
                placed.Add((body, offset));
                data.AddRange(body);
                data.AddRange(new byte[(4 - body.Length % 4) % 4]);
            }
            table.AddRange(Encoding.ASCII.GetBytes(signature));
            U32(table, (uint)offset);
            U32(table, (uint)body.Length);
        }
        var header = new List<byte>();
        U32(header, (uint)(128 + table.Count + data.Count));
        U32(header, 0);
        U32(header, 0x02100000);
        header.AddRange(Encoding.ASCII.GetBytes("mntrRGB XYZ "));
        foreach (int part in new[] { 2026, 1, 1, 0, 0, 0 })
        {
            U16(header, part);
        }
        header.AddRange(Encoding.ASCII.GetBytes("acsp"));
        header.AddRange(new byte[24]);
        U32(header, 0);
        S15(header, 0.9642);
        S15(header, 1.0);
        S15(header, 0.8249);
        header.AddRange(new byte[48]);
        header.AddRange(table);
        header.AddRange(data);
        return header.ToArray();
    }

    private static string Xml(string value)
    {
        foreach (char ch in value)
        {
            if (ch < 0x20 && ch != '\t' && ch != '\n' && ch != '\r')
            {
                throw new ArgumentException("document information for PDF/A and PDF/UA cannot hold control characters");
            }
        }
        return value.Replace("&", "&amp;").Replace("<", "&lt;").Replace(">", "&gt;");
    }

    /// <summary>Describes the PDF/UA identification, as PDF/A asks of properties it does not know (ISO 19005-2 6.6.2.3).</summary>
    private static readonly string[] UaSchema =
    {
        "<rdf:Description rdf:about=\"\" xmlns:pdfaExtension=\"http://www.aiim.org/pdfa/ns/extension/\""
            + " xmlns:pdfaSchema=\"http://www.aiim.org/pdfa/ns/schema#\""
            + " xmlns:pdfaProperty=\"http://www.aiim.org/pdfa/ns/property#\">",
        "<pdfaExtension:schemas><rdf:Bag><rdf:li rdf:parseType=\"Resource\">",
        "<pdfaSchema:schema>PDF/UA identification</pdfaSchema:schema>",
        "<pdfaSchema:namespaceURI>http://www.aiim.org/pdfua/ns/id/</pdfaSchema:namespaceURI>",
        "<pdfaSchema:prefix>pdfuaid</pdfaSchema:prefix>",
        "<pdfaSchema:property><rdf:Seq><rdf:li rdf:parseType=\"Resource\">",
        "<pdfaProperty:name>part</pdfaProperty:name><pdfaProperty:valueType>Integer</pdfaProperty:valueType>",
        "<pdfaProperty:category>internal</pdfaProperty:category>",
        "<pdfaProperty:description>The part of ISO 14289 the document conforms to</pdfaProperty:description>",
        "</rdf:li></rdf:Seq></pdfaSchema:property>",
        "</rdf:li></rdf:Bag></pdfaExtension:schemas>",
        "</rdf:Description>",
    };

    /// <summary>
    /// The XMP metadata packet: the PDF/A identification if there is a <paramref name="level"/>, the
    /// PDF/UA one with <paramref name="ua"/>, and the document information, which must match the
    /// Info dictionary (ISO 19005-2 6.6.3).
    /// </summary>
    internal static byte[] Xmp(DocumentInfo info, string? level, bool ua = false)
    {
        var lines = new List<string>
        {
            "<?xpacket begin=\"﻿\" id=\"W5M0MpCehiHzreSzNTczkc9d\"?>",
            "<x:xmpmeta xmlns:x=\"adobe:ns:meta/\">",
            "<rdf:RDF xmlns:rdf=\"http://www.w3.org/1999/02/22-rdf-syntax-ns#\">",
            "<rdf:Description rdf:about=\"\"" + (level is not null ? " xmlns:pdfaid=\"http://www.aiim.org/pdfa/ns/id/\"" : "")
                + " xmlns:dc=\"http://purl.org/dc/elements/1.1/\" xmlns:pdf=\"http://ns.adobe.com/pdf/1.3/\""
                + " xmlns:xmp=\"http://ns.adobe.com/xap/1.0/\""
                + (ua ? " xmlns:pdfuaid=\"http://www.aiim.org/pdfua/ns/id/\">" : ">"),
        };
        if (level is not null)
        {
            lines.Add($"<pdfaid:part>{level[0]}</pdfaid:part>");
            lines.Add($"<pdfaid:conformance>{level[1]}</pdfaid:conformance>");
        }
        if (ua)
        {
            lines.Add("<pdfuaid:part>1</pdfuaid:part>");
        }
        if (!string.IsNullOrEmpty(info.Title))
        {
            lines.Add($"<dc:title><rdf:Alt><rdf:li xml:lang=\"x-default\">{Xml(info.Title)}</rdf:li></rdf:Alt></dc:title>");
        }
        if (!string.IsNullOrEmpty(info.Author))
        {
            lines.Add($"<dc:creator><rdf:Seq><rdf:li>{Xml(info.Author)}</rdf:li></rdf:Seq></dc:creator>");
        }
        if (!string.IsNullOrEmpty(info.Subject))
        {
            lines.Add($"<dc:description><rdf:Alt><rdf:li xml:lang=\"x-default\">{Xml(info.Subject)}</rdf:li></rdf:Alt></dc:description>");
        }
        if (!string.IsNullOrEmpty(info.Keywords))
        {
            lines.Add($"<pdf:Keywords>{Xml(info.Keywords)}</pdf:Keywords>");
        }
        if (!string.IsNullOrEmpty(info.Producer))
        {
            lines.Add($"<pdf:Producer>{Xml(info.Producer)}</pdf:Producer>");
        }
        if (!string.IsNullOrEmpty(info.Creator))
        {
            lines.Add($"<xmp:CreatorTool>{Xml(info.Creator)}</xmp:CreatorTool>");
        }
        lines.Add("</rdf:Description>");
        if (level is not null && ua)
        {
            lines.AddRange(UaSchema);
        }
        lines.AddRange(new[] { "</rdf:RDF>", "</x:xmpmeta>", "<?xpacket end=\"w\"?>" });
        return new UTF8Encoding(false).GetBytes(string.Join("\n", lines) + "\n");
    }

    internal static PdfStream MetadataStream(DocumentInfo info, string? level, bool ua = false) =>
        new(Xmp(info, level, ua), new PdfDictionary().Set("Type", new PdfName("Metadata")).Set("Subtype", new PdfName("XML")));

    internal static PdfDictionary OutputIntent(PdfReference profile)
    {
        var condition = new PdfString(Encoding.ASCII.GetBytes(OutputCondition));
        return new PdfDictionary()
            .Set("Type", new PdfName("OutputIntent"))
            .Set("S", new PdfName("GTS_PDFA1"))
            .Set("OutputConditionIdentifier", condition)
            .Set("RegistryName", new PdfString(Encoding.ASCII.GetBytes("http://www.color.org")))
            .Set("Info", condition)
            .Set("DestOutputProfile", profile);
    }

    /// <summary>
    /// Throws InvalidOperationException if the document does what PDF/A does not allow (ISO 19005-2, 6.5.1);
    /// <paramref name="actions"/> are its own and its bookmarks'. Of the commands, all but Print are allowed.
    /// </summary>
    internal static void CheckActions(bool scripts, List<Page> pages, List<PdfAction> actions)
    {
        if (scripts)
        {
            throw new InvalidOperationException("PDF/A does not allow scripts");
        }
        if (pages.Exists(page => page.OnOpen is not null || page.OnClose is not null))
        {
            throw new InvalidOperationException("PDF/A does not allow actions for opening and closing a page");
        }
        if (pages.SelectMany(page => page.Fields).Any(f => f.Action is not null || f.Scripts is not null)) // 6.4.1
        {
            throw new InvalidOperationException("PDF/A does not allow actions of push buttons and scripts of fields");
        }
        IEnumerable<PdfAction> linked = pages.SelectMany(page => page.Links).Select(link => link.Action).OfType<PdfAction>();
        foreach (PdfAction action in actions.Concat(linked).SelectMany(first => first.All()))
        {
            if (action.Kind is not ("GoTo" or "GoToR" or "URI" or "SubmitForm" or "Named") || action.Command == "Print")
            {
                throw new InvalidOperationException($"PDF/A does not allow {action.Command ?? action.Kind} actions");
            }
        }
    }

    internal static PdfStream ProfileStream() => new(SrgbProfile(), new PdfDictionary().Set("N", 3));

    /// <summary>Throws InvalidOperationException if the document holds what this library cannot write as PDF/A.</summary>
    internal static void Check(string level, string version, bool encrypted, IEnumerable<Font> fonts,
        IReadOnlyList<Page> pages, IEnumerable<Image> images)
    {
        if (version == "2.0")
        {
            throw new InvalidOperationException($"PDF/A-{level} is based on PDF 1.7; the document is version {version}");
        }
        if (encrypted)
        {
            throw new InvalidOperationException("PDF/A does not allow encryption");
        }
        var standard = fonts.OfType<StandardFont>().Select(f => f.Name).OrderBy(n => n, StringComparer.Ordinal).ToList();
        if (standard.Count > 0)
        {
            throw new InvalidOperationException(
                "PDF/A needs every font embedded; use a TrueTypeFont instead of " + string.Join(", ", standard));
        }
        foreach (Page page in pages)
        {
            if (!(page.Width is >= 3 and <= 14400 && page.Height is >= 3 and <= 14400))
            {
                throw new InvalidOperationException("PDF/A pages are from 3 to 14400 points wide and high");
            }
            if (page.Annotations.Any(a => a is Annotation.TextBox { Font: StandardFont }))
            {
                throw new InvalidOperationException(
                    "free text and stamp annotations need an embedded font for PDF/A: a TrueTypeFont");
            }
            if (page.Fields.Any(f => f.Font is StandardFont))
            {
                throw new InvalidOperationException("form fields need an embedded font for PDF/A: a TrueTypeFont");
            }
            if (page.UsesCmyk)
            {
                throw new InvalidOperationException("PDF/A with an sRGB output intent cannot use CMYK colors");
            }
        }
        foreach (Image image in images)
        {
            if (image.XObject.Dictionary["ColorSpace"] is PdfName { Value: "DeviceCMYK" })
            {
                throw new InvalidOperationException("PDF/A with an sRGB output intent cannot hold CMYK images");
            }
        }
    }
}
