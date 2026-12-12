namespace PdfLib;

/// <summary>
/// A page of a <see cref="Document"/>. Draw on it with the <c>Draw</c> methods, or use
/// <see cref="Content"/> for direct access to the content stream.
/// </summary>
public sealed class Page
{
    private readonly Document _document;
    private readonly List<KeyValuePair<string, string>> _fonts = new(); // resource name -> font name
    private readonly List<KeyValuePair<string, Image>> _images = new(); // resource name -> image

    internal Page(Document document, double width, double height)
    {
        if (!(width > 0 && height > 0))
        {
            throw new ArgumentException("page width and height must be positive");
        }
        _document = document;
        Width = width;
        Height = height;
    }

    /// <summary>The page width in points.</summary>
    public double Width { get; }

    /// <summary>The page height in points.</summary>
    public double Height { get; }

    /// <summary>The page's content stream.</summary>
    public ContentBuilder Content { get; } = new();

    /// <summary>Resource names of the fonts this page uses, with font names, in order of first use.</summary>
    public IReadOnlyList<KeyValuePair<string, string>> Fonts => _fonts;

    /// <summary>Resource names of the images this page uses, in order of first use.</summary>
    public IReadOnlyList<KeyValuePair<string, Image>> Images => _images;

    /// <summary>
    /// Draws <paramref name="image"/> with its lower-left corner at (x, y). Without a width and
    /// height, each pixel is one point; with only one of them, the other follows from the image's
    /// aspect ratio. An image drawn several times, on any pages, is stored once.
    /// </summary>
    public void DrawImage(Image image, double x, double y, double? width = null, double? height = null)
    {
        double w;
        double h;
        if (width is null && height is null)
        {
            w = image.Width;
            h = image.Height;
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
        if (!(w > 0 && h > 0))
        {
            throw new ArgumentException("image width and height must be positive");
        }
        string resource = _document.ImageResource(image);
        if (!_images.Exists(i => i.Key == resource))
        {
            _images.Add(new(resource, image));
        }
        Content.SaveState().Transform(w, 0, 0, h, x, y).DrawXObject(resource).RestoreState();
    }

    private string FontResource(StandardFont font)
    {
        string resource = _document.FontResource(font);
        if (!_fonts.Exists(f => f.Key == resource))
        {
            _fonts.Add(new(resource, font.Name));
        }
        return resource;
    }

    private static void CheckSize(double size)
    {
        if (!(double.IsFinite(size) && size > 0))
        {
            throw new ArgumentException($"font size must be a positive finite number, got {size}", nameof(size));
        }
    }

    /// <summary>Draws one line of text with its baseline starting at (x, y). Returns its width in points.</summary>
    public double DrawText(string text, double x, double y, string font = "Helvetica", double size = 12, Color? color = null)
    {
        CheckSize(size);
        StandardFont f = StandardFont.Of(font);
        byte[] codes = f.Encode(text);
        Content.SaveState();
        if (color is { } c)
        {
            Content.SetFillRgb(c.Red, c.Green, c.Blue);
        }
        Content.BeginText().SetFont(FontResource(f), size).MoveText(x, y).ShowText(codes).EndText();
        Content.RestoreState();
        return f.CodeWidth(codes) * size / 1000;
    }

    /// <summary>
    /// Draws text wrapped to <paramref name="width"/> points. <paramref name="y"/> is the top of the
    /// box; the first baseline sits one font ascent below it. Lines break at spaces and at newlines;
    /// a word wider than the box is broken between characters. <paramref name="leading"/> (the
    /// distance between baselines) defaults to 1.2 times the size.
    /// Returns the y coordinate of the bottom of the last line.
    /// </summary>
    public double DrawTextBox(string text, double x, double y, double width, string font = "Helvetica",
        double size = 12, double? leading = null, Align align = Align.Left, Color? color = null)
    {
        if (!(width > 0))
        {
            throw new ArgumentException("width must be positive", nameof(width));
        }
        CheckSize(size);
        StandardFont f = StandardFont.Of(font);
        double lead = leading ?? size * 1.2;
        List<byte[]> lines = f.Wrap(text, size, width);
        string resource = FontResource(f);
        Content.SaveState();
        if (color is { } c)
        {
            Content.SetFillRgb(c.Red, c.Green, c.Blue);
        }
        Content.BeginText().SetFont(resource, size);
        double baseline = y - f.Ascent * size / 1000;
        foreach (byte[] codes in lines)
        {
            double lineWidth = f.CodeWidth(codes) * size / 1000;
            double offset = align switch
            {
                Align.Center => (width - lineWidth) / 2,
                Align.Right => width - lineWidth,
                _ => 0.0,
            };
            Content.SetTextMatrix(1, 0, 0, 1, x + offset, baseline);
            if (codes.Length > 0)
            {
                Content.ShowText(codes);
            }
            baseline -= lead;
        }
        Content.EndText().RestoreState();
        return baseline + lead + f.Descent * size / 1000;
    }

    /// <summary>Draws a straight line.</summary>
    public void DrawLine(double x1, double y1, double x2, double y2, double lineWidth = 1, Color? color = null)
    {
        Content.SaveState().SetLineWidth(lineWidth);
        if (color is { } c)
        {
            Content.SetStrokeRgb(c.Red, c.Green, c.Blue);
        }
        Content.MoveTo(x1, y1).LineTo(x2, y2).Stroke().RestoreState();
    }

    /// <summary>
    /// Draws a rectangle with its lower-left corner at (x, y). With no colors given it is outlined
    /// in black; pass <paramref name="noStroke"/> for no outline and a <paramref name="fill"/> color
    /// to fill it.
    /// </summary>
    public void DrawRect(double x, double y, double width, double height, Color? stroke = null, Color? fill = null,
        double lineWidth = 1, bool noStroke = false)
    {
        Color? outline = noStroke ? null : stroke ?? Color.Black;
        if (outline is null && fill is null)
        {
            return;
        }
        Content.SaveState();
        if (outline is { } s)
        {
            Content.SetLineWidth(lineWidth).SetStrokeRgb(s.Red, s.Green, s.Blue);
        }
        if (fill is { } f)
        {
            Content.SetFillRgb(f.Red, f.Green, f.Blue);
        }
        Content.Rectangle(x, y, width, height);
        if (outline is not null && fill is not null)
        {
            Content.FillAndStroke();
        }
        else if (fill is not null)
        {
            Content.Fill();
        }
        else
        {
            Content.Stroke();
        }
        Content.RestoreState();
    }
}

/// <summary>
/// A new PDF document built from pages; <see cref="Save"/> or <see cref="ToBytes"/> writes it.
/// </summary>
/// <example>
/// <code>
/// var doc = new Document();
/// doc.Info.Title = "Hello";
/// var page = doc.AddPage(PageSize.A4);
/// page.DrawText("Hello, world", 72, 770, font: "Helvetica-Bold", size: 24);
/// doc.Save("hello.pdf");
/// </code>
/// </example>
public sealed class Document
{
    private readonly List<Page> _pages = new();
    private readonly List<string> _fonts = new(); // font names in order of first use; F1, F2, ...
    private readonly List<Image> _images = new(); // images in order of first use; Im1, Im2, ...
    private (string User, string? Owner, Permission Permissions)? _encryption;

    /// <summary>Makes an empty document of the given PDF version.</summary>
    public Document(string version = "1.7")
    {
        _ = new PdfWriter(version); // validates the version
        Version = version;
    }

    /// <summary>The PDF version written in the header.</summary>
    public string Version { get; }

    /// <summary>The document information.</summary>
    public DocumentInfo Info { get; } = new();

    /// <summary>The pages, in order.</summary>
    public IReadOnlyList<Page> Pages => _pages;

    /// <summary>Adds a page of the given size (A4 when none is given).</summary>
    public Page AddPage(PageSize? size = null)
    {
        PageSize s = size ?? PageSize.A4;
        return AddPage(s.Width, s.Height);
    }

    /// <summary>Adds a page <paramref name="width"/> by <paramref name="height"/> points.</summary>
    public Page AddPage(double width, double height)
    {
        var page = new Page(this, width, height);
        _pages.Add(page);
        return page;
    }

    internal string FontResource(StandardFont font)
    {
        int index = _fonts.IndexOf(font.Name);
        if (index < 0)
        {
            _fonts.Add(font.Name);
            index = _fonts.Count - 1;
        }
        return $"F{index + 1}";
    }

    internal string ImageResource(Image image)
    {
        int index = _images.FindIndex(i => ReferenceEquals(i, image));
        if (index < 0)
        {
            _images.Add(image);
            index = _images.Count - 1;
        }
        return $"Im{index + 1}";
    }

    /// <summary>
    /// Encrypts the file when it is written, with AES-256; see <see cref="PdfWriter.Encrypt"/>.
    /// New keys are made each time it is written.
    /// </summary>
    public void Encrypt(string userPassword = "", string? ownerPassword = null, Permission permissions = Permission.All)
    {
        _encryption = (userPassword ?? "", ownerPassword, permissions);
    }

    /// <summary>
    /// Writes the document. The object order is fixed so every language writes the same bytes:
    /// page tree root, fonts, images (each soft mask before its image), then per page its content
    /// and page dictionary, then catalog and info.
    /// </summary>
    public byte[] ToBytes()
    {
        if (_pages.Count == 0)
        {
            throw new InvalidOperationException("a document needs at least one page");
        }
        var writer = new PdfWriter(Version);
        PdfReference pagesRef = writer.Reserve();
        var fontRefs = _fonts.ToDictionary(name => name, name => writer.Add(StandardFont.Of(name).ToDictionary()));
        var imageRefs = new Dictionary<Image, PdfReference>(ReferenceEqualityComparer.Instance);
        foreach (Image image in _images)
        {
            PdfStream xobject = image.XObject;
            if (image.SMask is not null)
            {
                var dict = new PdfDictionary();
                foreach (var (key, value) in xobject.Dictionary)
                {
                    dict.Set(key, value);
                }
                dict.Set("SMask", writer.Add(image.SMask));
                xobject = new PdfStream(xobject.Data, dict);
            }
            imageRefs[image] = writer.Add(xobject);
        }
        var kids = new PdfArray();
        foreach (Page page in _pages)
        {
            PdfReference content = writer.Add(new PdfStream(page.Content.Data));
            var resources = new PdfDictionary();
            if (page.Fonts.Count > 0)
            {
                var fontDict = new PdfDictionary();
                foreach (var (resource, name) in page.Fonts)
                {
                    fontDict.Set(resource, fontRefs[name]);
                }
                resources.Set("Font", fontDict);
            }
            if (page.Images.Count > 0)
            {
                var xobjects = new PdfDictionary();
                foreach (var (resource, image) in page.Images)
                {
                    xobjects.Set(resource, imageRefs[image]);
                }
                resources.Set("XObject", xobjects);
            }
            kids.Add(writer.Add(new PdfDictionary()
                .Set("Type", new PdfName("Page"))
                .Set("Parent", pagesRef)
                .Set("MediaBox", PdfArray.Of(0, 0, page.Width, page.Height))
                .Set("Resources", resources)
                .Set("Contents", content)));
        }
        writer.Set(pagesRef, new PdfDictionary().Set("Type", new PdfName("Pages")).Set("Kids", kids).Set("Count", kids.Count));
        PdfReference root = writer.Add(new PdfDictionary().Set("Type", new PdfName("Catalog")).Set("Pages", pagesRef));
        PdfDictionary? infoDict = Info.ToDictionary();
        PdfReference? info = infoDict is null ? null : writer.Add(infoDict);
        if (_encryption is var (user, owner, permissions))
        {
            writer.Encrypt(user, owner, permissions);
        }
        return writer.ToBytes(root, info);
    }

    /// <summary>Writes the document to <paramref name="path"/>.</summary>
    public void Save(string path) => File.WriteAllBytes(path, ToBytes());
}
