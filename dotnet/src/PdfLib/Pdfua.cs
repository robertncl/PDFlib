namespace PdfLib;

/// <summary>
/// PDF/UA-1 (ISO 14289-1): documents that people who use screen readers and other assistive
/// technology can read. <see cref="Document"/> writes what it asks when <see cref="Document.PdfUa"/>
/// is set, and refuses what it can see does not conform. Whether the tags fit the content, and the
/// alternate text is any good, only a person can tell.
/// </summary>
internal static class Pdfua
{
    /// <summary>What some structure types must be in (ISO 32000-1, 14.8.4.3).</summary>
    private static readonly Dictionary<string, string[]> Parents = new()
    {
        ["TR"] = new[] { "Table", "THead", "TBody", "TFoot" }, ["TH"] = new[] { "TR" }, ["TD"] = new[] { "TR" },
        ["THead"] = new[] { "Table" }, ["TBody"] = new[] { "Table" }, ["TFoot"] = new[] { "Table" },
        ["LI"] = new[] { "L" }, ["LBody"] = new[] { "LI" }, ["TOCI"] = new[] { "TOC" },
    };

    /// <summary>Throws InvalidOperationException if the document is not, as far as can be seen, PDF/UA-1.</summary>
    internal static void Check(Document doc, IEnumerable<Font> fonts, IEnumerable<Permission> granted,
        IEnumerable<Layer> layers, Structure.Element structure)
    {
        if (doc.Version == "2.0")
        {
            throw new InvalidOperationException($"PDF/UA-1 is based on PDF 1.7; the document is version {doc.Version}");
        }
        if (!doc.Tagged)
        {
            throw new InvalidOperationException("PDF/UA needs a tagged document");
        }
        if (string.IsNullOrWhiteSpace(doc.Info.Title))
        {
            throw new InvalidOperationException("PDF/UA needs a title in the document information");
        }
        if (string.IsNullOrEmpty(doc.Language))
        {
            throw new InvalidOperationException("PDF/UA needs the document's language, such as \"en-US\"");
        }
        var standard = fonts.OfType<StandardFont>().Select(f => f.Name).OrderBy(n => n, StringComparer.Ordinal).ToList();
        if (standard.Count > 0)
        {
            throw new InvalidOperationException(
                "PDF/UA needs every font embedded; use a TrueTypeFont instead of " + string.Join(", ", standard));
        }
        if (granted.Any(p => (p & Permission.ExtractForAccessibility) == 0))
        {
            throw new InvalidOperationException("PDF/UA needs the permission to extract for accessibility");
        }
        if (layers.Any(layer => layer.Printable is not null))
        {
            throw new InvalidOperationException(
                "PDF/UA does not allow a layer's printing to differ from its showing (no AS entry)");
        }
        int number = 0;
        foreach (Page page in doc.Pages)
        {
            number++;
            if (page.Annotations.Any(a => a is Annotation.TextBox { Font: StandardFont }))
            {
                throw new InvalidOperationException(
                    "free text and stamp annotations need an embedded font for PDF/UA: a TrueTypeFont");
            }
            if (page.Fields.Any(f => f.Font is StandardFont))
            {
                throw new InvalidOperationException("form fields need an embedded font for PDF/UA: a TrueTypeFont");
            }
            if (page.Fields.FirstOrDefault(f => string.IsNullOrWhiteSpace(f.Tooltip)) is { } undescribed)
            {
                throw new InvalidOperationException(
                    $"PDF/UA needs a tooltip, a description, for each form field; '{undescribed.Name}' has none");
            }
            if (page.Annotations.Any(a => string.IsNullOrWhiteSpace(a.Contents)))
            {
                throw new InvalidOperationException(
                    $"PDF/UA needs contents, a description, for each annotation; one on page {number} has none");
            }
            if (page.Links.Any(link => link.Action?.Address is null && string.IsNullOrWhiteSpace(link.Contents)))
            {
                throw new InvalidOperationException(
                    $"PDF/UA needs contents, a description, for each link; one on page {number} has none");
            }
        }
        int level = 0; // of the last heading
        bool plain = false; // whether there is an H
        foreach (Structure.Element element in Structure.Preorder(structure))
        {
            string tag = element.Role;
            if (tag is "Figure" or "Formula" && string.IsNullOrWhiteSpace(element.Alt))
            {
                throw new InvalidOperationException($"PDF/UA needs alternate text for each {tag}: "
                    + "draw it in Page.Mark with alt, or as an Artifact if it is decoration");
            }
            if (Parents.TryGetValue(tag, out string[]? parents) && !parents.Contains(element.Parent?.Role))
            {
                throw new InvalidOperationException($"a {tag} element must be in a {string.Join(" or ", parents)}");
            }
            if (tag == "H")
            {
                plain = true;
            }
            else if (tag.Length == 2 && tag[0] == 'H' && tag[1] is >= '1' and <= '6')
            {
                int next = tag[1] - '0';
                if (next > level + 1)
                {
                    throw new InvalidOperationException(
                        $"headings must not skip a level: {tag} comes " + (level > 0 ? $"after H{level}" : "first"));
                }
                level = next;
            }
            if (plain && level > 0)
            {
                throw new InvalidOperationException("headings are either all H or all H1 to H6");
            }
        }
    }
}
