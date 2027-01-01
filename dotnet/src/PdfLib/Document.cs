namespace PdfLib;

/// <summary>What a <see cref="Page"/>'s drawing methods need from the document it belongs to.</summary>
internal interface IPageOwner
{
    /// <summary>The resource name for a font, the same for every page of the owner; <paramref name="text"/> is drawn with it,
    /// broken into <paramref name="lines"/> if it is.</summary>
    string FontResource(Font font, string text, IEnumerable<TextLine>? lines = null);

    /// <summary>The resource name for an image, the same for every page of the owner.</summary>
    string ImageResource(Image image);

    /// <summary>Throws ArgumentException unless <paramref name="page"/> belongs to this owner and can be linked to.</summary>
    void CheckPage(Page page);

    /// <summary>Throws ArgumentException if the owner already has a field called <paramref name="name"/>; else takes it.</summary>
    void ClaimFieldName(string name);

    /// <summary>Whether it is tagged, and the structure elements made so far.</summary>
    Structure.Tags Tags { get; }
}

/// <summary>
/// A page of a <see cref="Document"/>. Draw on it with the <c>Draw</c> methods, or use
/// <see cref="Content"/> for direct access to the content stream.
/// </summary>
public class Page
{
    private readonly IPageOwner _document;
    private PdfAction? _onOpen;
    private PdfAction? _onClose;
    private readonly List<KeyValuePair<string, Font>> _fonts = new(); // resource name -> font
    private readonly List<KeyValuePair<string, Image>> _images = new(); // resource name -> image
    private readonly List<Link> _links = new();
    private readonly List<Annotation.New> _annotations = new(); // other annotations, in order

    /// <summary>The next marked-content identifier, in a tagged document (14.7.4.4).</summary>
    internal int NextMcid { get; set; }

    /// <summary>Whether marked content is open.</summary>
    internal bool Marking { get; set; }

    /// <summary>The structure element of the marked content open; null also in an artifact.</summary>
    internal Structure.Element? Marked { get; set; }

    // Graphics state parameter dictionaries (8.4.5) this page uses: resource name -> opacity.
    private readonly List<KeyValuePair<string, double>> _opacities = new();

    /// <summary>The open graphics scopes (opacity, transformation, clipping, layers), innermost last.</summary>
    internal List<GraphicsScope> Scopes { get; } = new();

    private readonly List<KeyValuePair<string, Layer>> _properties = new(); // layers drawn in, in order of first use

    /// <summary>Whether a CMYK color was used, which PDF/A with an sRGB output intent forbids.</summary>
    internal bool UsesCmyk { get; private set; }

    /// <summary>The ColorSpace resources this page uses, besides the devices' spaces.</summary>
    internal UsedSpaces ColorSpaces { get; } = new();

    private int _rotation;

    internal SortedDictionary<PageBox, double[]> Boxes { get; } = new(); // x, y, width, height, in the spec's order

    /// <summary>
    /// How far a viewer turns the page clockwise when it shows it: 0, 90, 180 or 270 degrees
    /// (Rotate, 7.7.3.3). Set it to any multiple of 90.
    /// </summary>
    public virtual int Rotation
    {
        get => _rotation;
        set
        {
            if (value % 90 != 0)
            {
                throw new ArgumentException("a page turns by a multiple of 90 degrees", nameof(value));
            }
            _rotation = ((value % 360) + 360) % 360;
        }
    }

    /// <summary>A page box (14.11.2) as x, y, width and height, or null if the page does not set it.</summary>
    public double[]? GetBox(PageBox box) => Boxes.TryGetValue(box, out double[]? value) ? (double[])value.Clone() : null;

    /// <summary>Sets a page box (14.11.2): the crop box is the region shown and printed, for example.</summary>
    public void SetBox(PageBox box, double x, double y, double width, double height)
    {
        if (!(double.IsFinite(x) && double.IsFinite(y) && double.IsFinite(width) && double.IsFinite(height)))
        {
            throw new ArgumentException("coordinates must be finite numbers");
        }
        if (!(width > 0 && height > 0))
        {
            throw new ArgumentException("a page box needs a positive width and height");
        }
        Boxes[box] = new[] { x, y, width, height };
    }

    /// <summary>Removes a page box, so the page uses its default.</summary>
    public void RemoveBox(PageBox box) => Boxes.Remove(box);

    /// <summary>The page boxes set, as PDF arrays (lower left and upper right corners), in the spec's order.</summary>
    internal void PutBoxes(PdfDictionary pageDict)
    {
        foreach (var (box, v) in Boxes)
        {
            pageDict.Set(Navigation.Key(box), PdfArray.Of(v[0], v[1], v[0] + v[2], v[1] + v[3]));
        }
    }

    /// <summary>A link annotation (12.5.6.5): an action, or a page of the document and the top of the view.</summary>
    internal sealed record Link(double[] Rect, PdfAction? Action, Page? Target, double? Top, string? Contents,
        Layer? Layer = null, Structure.Place? Place = null);

    internal Page(IPageOwner document, double width, double height)
    {
        if (!(width > 0 && height > 0))
        {
            throw new ArgumentException("page width and height must be positive");
        }
        _document = document;
        Width = width;
        Height = height;
    }

    /// <summary>The document this page belongs to.</summary>
    public Document? Document => _document as Document;

    /// <summary>
    /// In a tagged document, makes what is drawn on this page until the returned object is disposed
    /// one structure element of type <paramref name="tag"/> (a standard structure type, such as
    /// <c>"H1"</c>, <c>"Figure"</c> or <c>"Span"</c>), with alternate text <paramref name="alt"/>;
    /// or, with <c>"Artifact"</c>, marks it as decoration that is not part of the content. Drawing
    /// calls inside make no elements of their own.
    /// <code>
    /// using (page.Mark("H1"))
    /// {
    ///     page.DrawText("Results", 72, 760, size: 20);
    /// }
    /// </code>
    /// </summary>
    /// <exception cref="InvalidOperationException">The document is not tagged, or marked content is already open.</exception>
    public MarkedContent Mark(string tag, string? alt = null)
    {
        if (!_document.Tags.On)
        {
            throw new InvalidOperationException("the document is not tagged; set Tagged first");
        }
        Structure.CheckTag(tag, _document.Tags.Roles, true);
        if (Marking)
        {
            throw new InvalidOperationException("marked content is already open on this page");
        }
        Structure.Begin(this, tag, alt);
        return new MarkedContent(this);
    }

    internal IPageOwner Owner => _document;

    internal IReadOnlyList<Link> Links => _links;

    internal IReadOnlyList<Annotation.New> Annotations => _annotations;

    /// <summary>The page that links, annotations and fields added to this one go on.</summary>
    internal virtual Page AnnotationPage => this;

    /// <summary>Adds <paramref name="annotation"/>, in the layer open here.</summary>
    internal void Annotate(Annotation.New annotation)
    {
        if (annotation is Annotation.TextBox { Font: TrueTypeFont font } box)
        {
            _document.FontResource(font, box.Text + " ", box.Lines());
        }
        annotation.Layer = CurrentLayer();
        annotation.Place = Structure.PlaceOf(this, "Annot");
        AnnotationPage._annotations.Add(annotation);
    }

    /// <summary>The innermost layer open on this page, which links, annotations and fields added now go in.</summary>
    internal Layer? CurrentLayer()
    {
        for (int i = Scopes.Count - 1; i >= 0; i--)
        {
            if (Scopes[i].Layer is Layer layer)
            {
                return layer;
            }
        }
        return null;
    }

    private readonly List<Forms.NewField> _fields = new(); // form fields made here, in order

    internal IReadOnlyList<Forms.NewField> Fields => _fields;

    /// <summary>Adds <paramref name="field"/>, its widgets in the layer open here.</summary>
    internal void AddField(Forms.NewField field)
    {
        _document.ClaimFieldName(field.Name);
        Forms.RecordText(_document, field.Font, field.Texts, field.Typed, field.Lines());
        field.Layer = CurrentLayer();
        for (int i = 0; i < field.WidgetCount; i++)
        {
            if (Structure.PlaceOf(this, "Form") is { } place)
            {
                field.Places.Add(place);
            }
        }
        AnnotationPage._fields.Add(field);
    }

    // -- form fields (12.7) ----------------------------------------------------------------------

    /// <summary>
    /// A text field (12.7.4.3) named <paramref name="name"/>, unique in the document and without
    /// periods, showing <paramref name="value"/>. The options set the font (one of the standard 14),
    /// size (0 fits the text), color, alignment, border and background, and make it multiline, a
    /// password, limited in length, divided into cells, read-only or required, and give it <see cref="FieldScripts"/>.
    /// </summary>
    public void AddTextField(string name, double x, double y, double width, double height, string value = "",
        FieldOptions? options = null) =>
        AddField(new Forms.TextField(name, Annotation.Box(x, y, width, height), value, options ?? new FieldOptions()));

    /// <summary>
    /// A push button (12.7.4.2.2), with <paramref name="caption"/> in the middle. A click on it does
    /// <paramref name="action"/>, such as <see cref="PdfAction.SubmitForm"/>, <see cref="PdfAction.ResetForm"/> or
    /// <see cref="PdfAction.JavaScript"/>. The options set the font, size, color, border, background and tooltip. A
    /// push button has no value.
    /// </summary>
    public void AddPushButton(string name, double x, double y, double width, double height, string caption,
        PdfAction? action = null, FieldOptions? options = null) =>
        AddField(new Forms.PushButton(name, Annotation.Box(x, y, width, height), caption,
            PdfAction.Check(action, _document), options ?? new FieldOptions()));

    /// <summary>
    /// A check box (12.7.4.2.3), <paramref name="size"/> points square. Its states are <c>Yes</c> and
    /// <c>Off</c>; the options' color is the check mark's.
    /// </summary>
    public void AddCheckbox(string name, double x, double y, double size = 12, bool isChecked = false,
        FieldOptions? options = null) =>
        AddField(new Forms.Checkbox(name, x, y, size, isChecked, options ?? new FieldOptions()));

    /// <summary>
    /// Radio buttons (12.7.4.2.4), of which one at most is on, each <paramref name="size"/> points
    /// square; <paramref name="selected"/> is the value of the one that is on at first, or null.
    /// </summary>
    public void AddRadioGroup(string name, IReadOnlyList<(string Value, double X, double Y)> buttons,
        string? selected = null, double size = 12, FieldOptions? options = null) =>
        AddField(new Forms.RadioGroup(name, buttons, selected, size, options ?? new FieldOptions()));

    /// <summary>
    /// A drop-down list (a combo box, 12.7.4.4) of <paramref name="options"/>, showing
    /// <paramref name="value"/> (or null). With <see cref="FieldOptions.Editable"/> the user may also
    /// type a value that is not an option.
    /// </summary>
    public void AddComboBox(string name, double x, double y, double width, double height,
        IReadOnlyList<string> options, string? value = null, FieldOptions? fieldOptions = null) =>
        AddField(new Forms.Choice(name, Annotation.Box(x, y, width, height), options, value, true,
            fieldOptions ?? new FieldOptions()));

    /// <summary>
    /// A list of options to choose one from (a list box, 12.7.4.4); <paramref name="value"/> is the
    /// chosen one, or null. With <see cref="FieldOptions.Multiple"/> any number can be chosen, at
    /// first those of <see cref="FieldOptions.Chosen"/>.
    /// </summary>
    public void AddListBox(string name, double x, double y, double width, double height,
        IReadOnlyList<string> options, string? value = null, FieldOptions? fieldOptions = null) =>
        AddField(new Forms.Choice(name, Annotation.Box(x, y, width, height), options, value, false,
            fieldOptions ?? new FieldOptions()));

    // -- annotations (12.5) ----------------------------------------------------------------------

    /// <summary>
    /// A note (a text annotation, 12.5.6.4): an icon at (x, y), 20 by 18 points, that opens
    /// <paramref name="text"/> in a pop-up. <paramref name="icon"/> is one of <see cref="Annotation.NoteIcons"/>;
    /// <paramref name="open"/> shows the pop-up at first. The color defaults to yellow.
    /// </summary>
    public void AddNote(double x, double y, string text, string? author = null, Color? color = null, bool open = false,
        string icon = "Note", double? opacity = null) =>
        Annotate(new Annotation.Note(x, y, text, author, color, open, icon, opacity));

    /// <summary>Highlights the rectangle, as with a marker pen (12.5.6.10); yellow by default.</summary>
    public void AddHighlight(double x, double y, double width, double height, Color? color = null,
        string? contents = null, string? author = null, double? opacity = null) =>
        Annotate(new Annotation.Markup("Highlight", Annotation.Box(x, y, width, height), color ?? new Color(1, 1, 0),
            contents, author, opacity));

    /// <summary>Underlines the text in the rectangle (12.5.6.10); red by default.</summary>
    public void AddUnderline(double x, double y, double width, double height, Color? color = null,
        string? contents = null, string? author = null, double? opacity = null) =>
        Annotate(new Annotation.Markup("Underline", Annotation.Box(x, y, width, height), color ?? new Color(1, 0, 0),
            contents, author, opacity));

    /// <summary>Strikes out the text in the rectangle (12.5.6.10); red by default.</summary>
    public void AddStrikeOut(double x, double y, double width, double height, Color? color = null,
        string? contents = null, string? author = null, double? opacity = null) =>
        Annotate(new Annotation.Markup("StrikeOut", Annotation.Box(x, y, width, height), color ?? new Color(1, 0, 0),
            contents, author, opacity));

    /// <summary>Underlines the text in the rectangle with a wavy line (12.5.6.10); red by default.</summary>
    public void AddSquiggly(double x, double y, double width, double height, Color? color = null,
        string? contents = null, string? author = null, double? opacity = null) =>
        Annotate(new Annotation.Markup("Squiggly", Annotation.Box(x, y, width, height), color ?? new Color(1, 0, 0),
            contents, author, opacity));

    /// <summary>
    /// A rectangle annotation (Square, 12.5.6.8): outlined in <paramref name="color"/> (red by default;
    /// pass <paramref name="noOutline"/> for none) and filled with <paramref name="fill"/> (null for no fill).
    /// </summary>
    public void AddSquare(double x, double y, double width, double height, Color? color = null, Color? fill = null,
        double lineWidth = 1, string? contents = null, string? author = null, double? opacity = null,
        bool noOutline = false) =>
        Annotate(new Annotation.Shape("Square", Annotation.Box(x, y, width, height),
            noOutline ? null : color ?? new Color(1, 0, 0), fill, lineWidth, contents, author, opacity));

    /// <summary>An ellipse annotation (Circle, 12.5.6.8) inside the rectangle; see <see cref="AddSquare"/>.</summary>
    public void AddCircle(double x, double y, double width, double height, Color? color = null, Color? fill = null,
        double lineWidth = 1, string? contents = null, string? author = null, double? opacity = null,
        bool noOutline = false) =>
        Annotate(new Annotation.Shape("Circle", Annotation.Box(x, y, width, height),
            noOutline ? null : color ?? new Color(1, 0, 0), fill, lineWidth, contents, author, opacity));

    /// <summary>A line annotation (12.5.6.7) from (x1, y1) to (x2, y2); red by default.</summary>
    public void AddLine(double x1, double y1, double x2, double y2, Color? color = null, double lineWidth = 1,
        string? contents = null, string? author = null, double? opacity = null) =>
        Annotate(new Annotation.Line(x1, y1, x2, y2, color ?? new Color(1, 0, 0), lineWidth, contents, author, opacity));

    /// <summary>
    /// Freehand drawing (an ink annotation, 12.5.6.13): each stroke is a list of points joined by
    /// straight lines; red by default.
    /// </summary>
    public void AddInk(IReadOnlyList<IReadOnlyList<(double X, double Y)>> strokes, Color? color = null,
        double lineWidth = 2, string? contents = null, string? author = null, double? opacity = null) =>
        Annotate(new Annotation.Ink(strokes, color ?? new Color(1, 0, 0), lineWidth, contents, author, opacity));

    /// <summary>
    /// Text shown in a box on the page (FreeText, 12.5.6.6), wrapped to its width, in
    /// Helvetica and black by default. An embedded font is written with the characters used. <paramref name="border"/> is the box's outline color, or null.
    /// </summary>
    public void AddFreeText(double x, double y, double width, double height, string text, Font? font = null,
        double size = 12, Color? color = null, Color? border = null, Align align = Align.Left, string? author = null,
        double? opacity = null) =>
        Annotate(new Annotation.TextBox("FreeText", Annotation.Box(x, y, width, height), text, font ?? "Helvetica", size,
            color ?? Color.Black, border, align, author, opacity));

    /// <summary>
    /// A rubber stamp (12.5.6.12): <paramref name="text"/> in a frame, centered, as large as fits on
    /// one line; dark red Helvetica-Bold by default.
    /// </summary>
    public void AddStamp(double x, double y, double width, double height, string text, Color? color = null,
        Font? font = null, string? author = null, double? opacity = null)
    {
        double[] rect = Annotation.Box(x, y, width, height);
        font ??= "Helvetica-Bold";
        long textWidth = font.Line(text).Width;
        double size = Math.Min(height * 0.6, (width - 8) * 1000 / Math.Max(1, textWidth));
        if (!(size > 0))
        {
            throw new ArgumentException("the stamp is too small for its text");
        }
        Annotate(new Annotation.TextBox("Stamp", rect, text, font, size, color ?? new Color(0.8, 0, 0), null,
            Align.Center, author, opacity));
    }

    /// <summary>
    /// Makes the rectangle with its lower left corner at (x, y) a link that opens
    /// <paramref name="uri"/>, such as a web address (a URI action, 12.6.4.7). The rectangle is
    /// not drawn; draw text or a shape there to show it.
    /// </summary>
    /// <remarks>
    /// <paramref name="contents"/> describes the link for people who cannot see it (Contents). In a
    /// tagged document, open a <c>Link</c> with <see cref="Mark"/> around the text and the link, so
    /// that they are read together.
    /// </remarks>
    public void AddLink(double x, double y, double width, double height, string uri, string? contents = null)
    {
        AddActionLink(x, y, width, height, PdfAction.Uri(uri), contents);
    }

    /// <summary>
    /// Makes the rectangle with its lower left corner at (x, y) a link that does <paramref name="action"/> when it is
    /// clicked. <paramref name="contents"/> describes the link, as in
    /// <see cref="AddLink(double, double, double, double, string, string?)"/>.
    /// </summary>
    public void AddActionLink(double x, double y, double width, double height, PdfAction action, string? contents = null)
    {
        ArgumentNullException.ThrowIfNull(action);
        PdfAction.Check(action, _document);
        AddLink(new Link(LinkRect(x, y, width, height), action, null, null, contents));
    }

    /// <summary>What happens when a viewer opens the page (12.6.3), or null.</summary>
    public PdfAction? OnOpen
    {
        get => _onOpen;
        set => _onOpen = PdfAction.Check(value, _document);
    }

    /// <summary>What happens when a viewer goes from the page to another one, or null.</summary>
    public PdfAction? OnClose
    {
        get => _onClose;
        set => _onClose = PdfAction.Check(value, _document);
    }

    /// <summary>
    /// Makes the rectangle with its lower left corner at (x, y) a link to a page of this document.
    /// With <paramref name="top"/>, the view opens with that height of the page at its top edge;
    /// otherwise the whole page shows.
    /// </summary>
    public void AddPageLink(double x, double y, double width, double height, Page target, double? top = null,
        string? contents = null)
    {
        _document.CheckPage(target);
        double[] rect = LinkRect(x, y, width, height);
        AddLink(new Link(rect, null, target, Document.CheckTop(top), contents));
    }

    /// <summary>
    /// Adds <paramref name="link"/>, in the layer open here and in <paramref name="element"/> of the
    /// structure tree, or if that is null where <see cref="Structure.PlaceOf"/> finds.
    /// </summary>
    internal void AddLink(Link link, Structure.Element? element = null) => AnnotationPage._links.Add(link with
    {
        Layer = CurrentLayer(),
        Place = Structure.PlaceOf(this, "Link", element),
        Contents = string.IsNullOrEmpty(link.Contents) ? null : link.Contents,
    });

    internal static double[] LinkRect(double x, double y, double width, double height)
    {
        if (!(double.IsFinite(x) && double.IsFinite(y) && double.IsFinite(width) && double.IsFinite(height)
            && width > 0 && height > 0))
        {
            throw new ArgumentException("a link needs a finite position and a positive width and height");
        }
        return new[] { x, y, x + width, y + height };
    }

    /// <summary>The page width in points.</summary>
    public double Width { get; }

    /// <summary>The page height in points.</summary>
    public double Height { get; }

    /// <summary>The page's content stream.</summary>
    public ContentBuilder Content { get; internal set; } = new();

    /// <summary>Resource names of the fonts this page uses, with font names, in order of first use.</summary>
    public IReadOnlyList<KeyValuePair<string, string>> Fonts =>
        _fonts.Select(f => new KeyValuePair<string, string>(f.Key, f.Value.Name)).ToList();

    /// <summary>Resource names of the fonts this page uses, with the fonts.</summary>
    internal IReadOnlyList<KeyValuePair<string, Font>> FontMap => _fonts;

    /// <summary>Resource names of the images this page uses, in order of first use.</summary>
    public IReadOnlyList<KeyValuePair<string, Image>> Images => _images;

    /// <summary>
    /// Draws <paramref name="svg"/> as vector graphics with its lower-left corner at (x, y). Without
    /// a width and height it is drawn at its own size; with only one of them, the other follows from
    /// its aspect ratio; with both, its <c>preserveAspectRatio</c> decides how it fits.
    /// </summary>
    public void DrawSvg(Svg svg, double x, double y, double? width = null, double? height = null)
    {
        ArgumentNullException.ThrowIfNull(svg);
        svg.Draw(this, x, y, width, height);
    }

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
        bool marked = Structure.Begin(this, "Figure");
        Content.SaveState().Transform(w, 0, 0, h, x, y).DrawXObject(resource).RestoreState();
        Structure.End(this, marked);
    }

    /// <summary>The resource name of <paramref name="image"/> on this page, which now uses it.</summary>
    internal string UseImage(Image image)
    {
        string resource = _document.ImageResource(image);
        if (!_images.Exists(i => i.Key == resource))
        {
            _images.Add(new(resource, image));
        }
        return resource;
    }

    internal string FontResource(Font font, string text, IEnumerable<TextLine>? lines = null)
    {
        string resource = _document.FontResource(font, text, lines);
        if (!_fonts.Exists(f => f.Key == resource))
        {
            _fonts.Add(new(resource, font));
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
    public double DrawText(string text, double x, double y, string font = "Helvetica", double size = 12, Paint? color = null) =>
        DrawText(text, x, y, StandardFont.Of(font), size, color);

    /// <summary>
    /// Draws one line of text with its baseline starting at (x, y), in a standard font or a
    /// <see cref="TrueTypeFont"/>. Returns its width in points.
    /// </summary>
    public double DrawText(string text, double x, double y, Font font, double size = 12, Paint? color = null)
    {
        CheckSize(size);
        Font f = font ?? throw new ArgumentNullException(nameof(font));
        TextLine line = f.Line(text);
        string resource = FontResource(f, text);
        bool marked = Structure.Begin(this, "P");
        Content.SaveState();
        if (color is { } c)
        {
            SetPaint(c, false);
        }
        line.Show(Content.BeginText().SetFont(resource, size).MoveText(x, y), size);
        Content.EndText();
        Content.RestoreState();
        Structure.End(this, marked);
        return line.Width * size / 1000;
    }

    /// <summary>
    /// Draws text wrapped to <paramref name="width"/> points. <paramref name="y"/> is the top of the
    /// box; the first baseline sits one font ascent below it. Lines break at spaces and at newlines;
    /// a word wider than the box is broken between characters. <paramref name="leading"/> (the
    /// distance between baselines) defaults to 1.2 times the size.
    /// Returns the y coordinate of the bottom of the last line.
    /// </summary>
    public double DrawTextBox(string text, double x, double y, double width, string font = "Helvetica",
        double size = 12, double? leading = null, Align align = Align.Left, Paint? color = null) =>
        DrawTextBox(text, x, y, width, StandardFont.Of(font), size, leading, align, color);

    /// <summary>As the other <c>DrawTextBox</c>, in a standard font or a <see cref="TrueTypeFont"/>.</summary>
    public double DrawTextBox(string text, double x, double y, double width, Font font,
        double size = 12, double? leading = null, Align align = Align.Left, Paint? color = null)
    {
        if (!(width > 0))
        {
            throw new ArgumentException("width must be positive", nameof(width));
        }
        CheckSize(size);
        Font f = font ?? throw new ArgumentNullException(nameof(font));
        double lead = leading ?? size * 1.2;
        List<TextLine> lines = f.WrapLines(text, size, width);
        string resource = FontResource(f, text, lines);
        bool marked = Structure.Begin(this, "P");
        Content.SaveState();
        if (color is { } c)
        {
            SetPaint(c, false);
        }
        Content.BeginText().SetFont(resource, size);
        double baseline = y - f.Ascent * size / 1000;
        foreach (TextLine line in lines)
        {
            double lineWidth = line.Width * size / 1000;
            double offset = align switch
            {
                Align.Center => (width - lineWidth) / 2,
                Align.Right => width - lineWidth,
                _ => 0.0,
            };
            Content.SetTextMatrix(1, 0, 0, 1, x + offset, baseline);
            line.Show(Content, size);
            baseline -= lead;
        }
        Content.EndText().RestoreState();
        Structure.End(this, marked);
        return baseline + lead + f.Descent * size / 1000;
    }

    /// <summary>
    /// Draws <paramref name="table"/> with its top left corner at (x, <paramref name="top"/>),
    /// <paramref name="width"/> points wide: its header rows, then its other rows from
    /// <paramref name="start"/> (an index among the rows that are not headers) for as long as they
    /// fit above <paramref name="bottom"/>. Returns where it stopped: the next row to draw, on
    /// another page, and the y of the table's bottom edge. Nothing is drawn if not even one row
    /// fits. <see cref="Document.AddTable"/> adds pages as needed.
    /// </summary>
    public TableResult DrawTable(Table table, double x, double top, double width, double bottom = 0, int start = 0) =>
        (table ?? throw new ArgumentNullException(nameof(table))).Draw(this, x, top, width, bottom, start, new());

    /// <summary>
    /// Draws <paramref name="table"/> like <see cref="DrawTable(Table, double, double, double, double, int)"/>,
    /// from where an earlier call stopped: <paramref name="from"/> is its result, so a row that was
    /// split goes on with its next lines (give the same width). With <paramref name="split"/>, the
    /// row that does not fit is split: the lines of its cells that fit are drawn, and the result
    /// goes on with the rest. Otherwise nothing of that row is drawn.
    /// </summary>
    public TableResult DrawTable(Table table, double x, double top, double width, double bottom, TableResult? from,
        bool split = false) =>
        (table ?? throw new ArgumentNullException(nameof(table)))
            .Draw(this, x, top, width, bottom, from?.NextRow ?? 0, from?.Cells ?? new(), split);

    /// <summary>Draws a straight line.</summary>
    public void DrawLine(double x1, double y1, double x2, double y2, double lineWidth = 1, Paint? color = null) =>
        DrawLine(x1, y1, x2, y2, lineWidth, color, null);

    /// <summary>
    /// Draws a straight line in the style's stroke color, width, dash pattern and cap; nothing if the
    /// style has no stroke color.
    /// </summary>
    public void DrawLine(double x1, double y1, double x2, double y2, ShapeStyle style)
    {
        if (style.StrokeValue is { } stroke)
        {
            DrawLine(x1, y1, x2, y2, style.LineWidth, stroke, style);
        }
    }

    private void DrawLine(double x1, double y1, double x2, double y2, double lineWidth, object? color, ShapeStyle? style)
    {
        if (!(double.IsFinite(lineWidth) && lineWidth >= 0))
        {
            throw new ArgumentException("line width must be a finite number, at least 0", nameof(lineWidth));
        }
        bool marked = Structure.Begin(this, "Artifact");
        Content.SaveState();
        if (style is null)
        {
            Content.SetLineWidth(lineWidth);
        }
        else
        {
            style.ApplyStroke(Content);
        }
        if (color is { } c)
        {
            SetPaint(c, true);
        }
        Content.MoveTo(x1, y1).LineTo(x2, y2).Stroke().RestoreState();
        Structure.End(this, marked);
    }

    /// <summary>
    /// Draws a rectangle with its lower-left corner at (x, y). With no colors given it is outlined
    /// in black; pass <paramref name="noStroke"/> for no outline and a <paramref name="fill"/> color
    /// to fill it.
    /// </summary>
    public void DrawRect(double x, double y, double width, double height, Paint? stroke = null, Paint? fill = null,
        double lineWidth = 1, bool noStroke = false) =>
        DrawRect(x, y, width, height, 0, new ShapeStyle
        {
            Stroke = noStroke ? null : stroke ?? Color.Black, Fill = fill, LineWidth = lineWidth,
        });

    /// <summary>
    /// Draws a rectangle with its lower-left corner at (x, y), its corners rounded with
    /// <paramref name="radius"/> (0 for square corners), in <paramref name="style"/>.
    /// </summary>
    public void DrawRect(double x, double y, double width, double height, double radius, ShapeStyle style)
    {
        if (radius != 0)
        {
            DrawShape(new Shape().Rect(x, y, width, height, radius), style);
            return;
        }
        object? outline = style.StrokeValue;
        object? fill = style.FillValue;
        if (outline is null && fill is null)
        {
            return;
        }
        bool marked = Structure.Begin(this, "Artifact");
        Content.SaveState();
        if (outline is { } s)
        {
            if (style.HasStrokeOptions)
            {
                style.ApplyStroke(Content);
            }
            else
            {
                Content.SetLineWidth(style.LineWidth);
            }
            SetPaint(s, true);
        }
        if (fill is { } f)
        {
            SetPaint(f, false);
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
        Structure.End(this, marked);
    }

    /// <summary>
    /// Draws <paramref name="barcode"/> (such as a <see cref="Code128"/>, <see cref="EAN13"/> or
    /// <see cref="QRCode"/>) with its lower-left corner at (x, y), <paramref name="width"/> points
    /// wide. <paramref name="height"/> is, by default, what makes a matrix's modules square, the nominal height
    /// for EAN and UPC, and 15% of the width (at least 18 points) for other linear barcodes.
    /// <paramref name="color"/> (black by default) paints the dark modules. Leave the quiet zone
    /// around it clear: 11 modules on either side of EAN and UPC, 10 beside other linear barcodes, 4
    /// all round a QR Code, 1 round Data Matrix, 2 round PDF417. In a tagged
    /// document the barcode is a Figure whose alternate description is <paramref name="alt"/>, or
    /// the text it encodes.
    /// </summary>
    public void DrawBarcode(Barcode barcode, double x, double y, double width, double? height = null, Paint? color = null,
        string? alt = null) =>
        DrawBarcodeWith(barcode, x, y, width, height, color ?? Color.Black, alt);

    /// <summary>
    /// Draws <paramref name="barcode"/> like <see cref="DrawBarcode(Barcode, double, double, double, double?, Paint?, string?)"/>,
    /// its dark modules painted with <paramref name="pattern"/>.
    /// </summary>
    public void DrawBarcode(Barcode barcode, double x, double y, double width, double? height, Pattern pattern,
        string? alt = null) =>
        DrawBarcodeWith(barcode, x, y, width, height, pattern ?? throw new ArgumentNullException(nameof(pattern)), alt);

    /// <summary>
    /// Draws a linear barcode like <see cref="DrawBarcode(Barcode, double, double, double, double?, Paint?, string?)"/>,
    /// with its text in <paramref name="font"/> below the bars, <paramref name="fontSize"/> points
    /// high (by default, as large as is usual and fits). The text is part of
    /// <paramref name="height"/>, or added to the default height. EAN-13 and UPC have digits in the
    /// quiet zone, beside the bars.
    /// </summary>
    public void DrawBarcode(LinearBarcode barcode, double x, double y, double width, Font font, double? fontSize = null,
        double? height = null, Paint? color = null, string? alt = null) =>
        DrawBarcodeWithText(barcode, x, y, width, height, color ?? Color.Black, alt, font, fontSize);

    /// <summary>
    /// Draws a linear barcode with its text like <see cref="DrawBarcode(LinearBarcode, double, double, double, Font, double?, double?, Paint?, string?)"/>,
    /// painted with <paramref name="pattern"/>.
    /// </summary>
    public void DrawBarcode(LinearBarcode barcode, double x, double y, double width, Font font, double? fontSize,
        double? height, Pattern pattern, string? alt = null) =>
        DrawBarcodeWithText(barcode, x, y, width, height, pattern ?? throw new ArgumentNullException(nameof(pattern)), alt, font, fontSize);

    private void DrawBarcodeWithText(LinearBarcode barcode, double x, double y, double width, double? givenHeight,
        object paint, string? alt, Font font, double? fontSize)
    {
        ArgumentNullException.ThrowIfNull(barcode);
        ArgumentNullException.ThrowIfNull(font);
        Barcode.CheckExtent(width, nameof(width));
        if (givenHeight is { } given)
        {
            Barcode.CheckExtent(given, "height");
        }
        double module = width / barcode.Columns;
        var lines = new List<TextLine>();
        double size = barcode.DefaultSize(width);
        foreach (var piece in barcode.Pieces)
        {
            TextLine line = font.Line(piece.Text);
            lines.Add(line);
            if (line.Width > 0)
            {
                size = Math.Min(size, piece.Columns * module * 1000 / line.Width);
            }
        }
        size = fontSize ?? size;
        CheckSize(size);
        double room = 1.1 * size;
        double height = givenHeight ?? barcode.DefaultHeight(width) + room;
        if (height <= 2 * room)
        {
            throw new ArgumentException("the text leaves no room for the bars", nameof(givenHeight));
        }
        Shape shape = barcode.ShapeAboveText(x, y, width, height, room);
        bool marked = Structure.Begin(this, "Figure", alt ?? barcode.Text);
        Content.SaveState();
        SetPaint(paint, false);
        shape.WriteTo(Content);
        Content.Fill();
        Content.BeginText();
        for (int i = 0; i < lines.Count; i++)
        {
            var (text, center, _, above) = barcode.Pieces[i];
            TextLine line = lines[i];
            Content.SetFont(FontResource(font, text), size);
            double baseline = y + 0.25 * size + (above ? height - room : 0);
            Content.SetTextMatrix(1, 0, 0, 1, x + center * module - line.Width * size / 2000, baseline);
            line.Show(Content, size);
        }
        Content.EndText();
        Content.RestoreState();
        Structure.End(this, marked);
    }

    private void DrawBarcodeWith(Barcode barcode, double x, double y, double width, double? height, object paint, string? alt)
    {
        ArgumentNullException.ThrowIfNull(barcode);
        double h = height ?? barcode.DefaultHeight(width);
        Shape shape = barcode.Shape(x, y, width, h);
        bool marked = Structure.Begin(this, "Figure", alt ?? barcode.Text);
        Content.SaveState();
        SetPaint(paint, false);
        shape.WriteTo(Content);
        Content.Fill();
        Content.RestoreState();
        Structure.End(this, marked);
    }

    /// <summary>
    /// Strokes <paramref name="shape"/> with the style's outline (black by default) and fills it with
    /// its fill (none by default): see <see cref="ShapeStyle"/>.
    /// </summary>
    public void DrawShape(Shape shape, ShapeStyle? style = null)
    {
        if (shape is null || shape.IsEmpty)
        {
            throw new ArgumentException("DrawShape needs a Shape with at least one subpath", nameof(shape));
        }
        style ??= new ShapeStyle();
        object? outline = style.StrokeValue;
        object? fill = style.FillValue;
        if (outline is null && fill is null)
        {
            return;
        }
        bool marked = Structure.Begin(this, "Artifact");
        Content.SaveState();
        if (outline is { } s)
        {
            style.ApplyStroke(Content);
            SetPaint(s, true);
        }
        if (fill is { } f)
        {
            SetPaint(f, false);
        }
        shape.WriteTo(Content);
        if (outline is not null && fill is not null)
        {
            if (style.EvenOdd)
            {
                Content.FillAndStrokeEvenOdd();
            }
            else
            {
                Content.FillAndStroke();
            }
        }
        else if (fill is not null)
        {
            if (style.EvenOdd)
            {
                Content.FillEvenOdd();
            }
            else
            {
                Content.Fill();
            }
        }
        else
        {
            Content.Stroke();
        }
        Content.RestoreState();
        Structure.End(this, marked);
    }

    /// <summary>Draws a circle centered at (x, y).</summary>
    public void DrawCircle(double x, double y, double radius, ShapeStyle? style = null) =>
        DrawShape(new Shape().Circle(x, y, radius), style);

    /// <summary>Draws the ellipse that fits the rectangle with its lower-left corner at (x, y).</summary>
    public void DrawEllipse(double x, double y, double width, double height, ShapeStyle? style = null) =>
        DrawShape(new Shape().Ellipse(x, y, width, height), style);

    /// <summary>Draws the closed polygon through the points <c>x0, y0, x1, y1, ...</c>.</summary>
    public void DrawPolygon(ShapeStyle? style, params double[] xy) => DrawShape(new Shape().Polygon(xy), style);

    /// <summary>Draws straight lines through the points <c>x0, y0, x1, y1, ...</c>, not closed.</summary>
    public void DrawPolyline(ShapeStyle? style, params double[] xy) => DrawShape(new Shape().Polyline(xy), style);

    /// <summary>
    /// Makes what is drawn on this page until the returned scope is disposed partly transparent:
    /// <paramref name="alpha"/> from 0 (invisible) to 1 (opaque), for strokes and fills, text and
    /// images (11.3.7.2).
    /// </summary>
    public GraphicsScope Opacity(double alpha)
    {
        if (!(alpha is >= 0 and <= 1))
        {
            throw new ArgumentException("opacity is a number from 0 to 1", nameof(alpha));
        }
        string? resource = null;
        foreach (var (name, value) in _opacities)
        {
            if (value == alpha)
            {
                resource = name;
                break;
            }
        }
        if (resource is null)
        {
            resource = "GS" + (_opacities.Count + 1);
            _opacities.Add(new(resource, alpha));
        }
        Content.SaveState().SetGraphicsState(resource);
        return new GraphicsScope(this);
    }

    private readonly List<KeyValuePair<string, BlendMode>> _blendModes = new(); // ExtGState BM, in order of first use
    private readonly List<KeyValuePair<string, MaskEntry>> _softMasks = new(); // ExtGState SMask, in order of first use

    /// <summary>A soft mask this page uses: a gray gradient over a box, in the coordinates in force when it is set.</summary>
    internal sealed record MaskEntry(Gradient Gradient, double[] BBox);

    /// <summary>
    /// Blends what is drawn on this page until the returned scope is disposed with what is under it
    /// by <paramref name="mode"/> (11.3.5).
    /// </summary>
    /// <example><code>
    /// using (page.Blend(BlendMode.Multiply))
    /// {
    ///     page.DrawShape(new Shape().Circle(200, 400, 80), new ShapeStyle { Stroke = null, Fill = Paint.Rgb(1, 0.8, 0) });
    /// }
    /// </code></example>
    public GraphicsScope Blend(BlendMode mode)
    {
        if (!Enum.IsDefined(mode))
        {
            throw new ArgumentException("unknown blend mode", nameof(mode));
        }
        string? resource = null;
        foreach (var (name, value) in _blendModes)
        {
            if (value == mode)
            {
                resource = name;
                break;
            }
        }
        if (resource is null)
        {
            resource = "BM" + (_blendModes.Count + 1);
            _blendModes.Add(new(resource, mode));
        }
        Content.SaveState().SetGraphicsState(resource);
        return new GraphicsScope(this);
    }

    /// <summary>
    /// Fades what is drawn on this page until the returned scope is disposed by
    /// <paramref name="gradient"/>, a gray <see cref="LinearGradient"/> or
    /// <see cref="RadialGradient"/>: where it is 1 the drawing shows, where it is 0 it is hidden,
    /// and in between it is partly transparent (a luminosity soft mask, 11.6.5.2). Its coordinates
    /// are those in force when the scope opens, like a drawing's, and it covers the page.
    /// </summary>
    public GraphicsScope SoftMask(Gradient gradient)
    {
        ArgumentNullException.ThrowIfNull(gradient);
        if (!gradient.IsGray)
        {
            throw new ArgumentException("a soft mask's gradient is gray: 0 hides, 1 shows", nameof(gradient));
        }
        double[] bbox = AreaIn(Matrix(), Area());
        if (!_maskNames.TryGetValue(gradient, out Dictionary<string, string>? names))
        {
            _maskNames[gradient] = names = new Dictionary<string, string>(StringComparer.Ordinal);
        }
        string key = ValuesKey(bbox);
        if (!names.TryGetValue(key, out string? resource))
        {
            names[key] = resource = "SM" + (_softMasks.Count + 1);
            _softMasks.Add(new(resource, new MaskEntry(gradient, bbox)));
        }
        Content.SaveState().SetGraphicsState(resource);
        return new GraphicsScope(this);
    }

    /// <summary>The page's area (x0, y0, x1, y1) in its default coordinates.</summary>
    internal virtual double[] Area() => new[] { 0, 0, Width, Height };

    /// <summary>The transformation the open scopes apply, from the coordinates drawn in to the page's.</summary>
    private double[] Matrix()
    {
        double[] m = { 1, 0, 0, 1, 0, 0 };
        foreach (GraphicsScope scope in Scopes)
        {
            if (scope.Matrix is not null)
            {
                m = Multiply(scope.Matrix, m);
            }
        }
        return m;
    }

    /// <summary>The matrix m × n: transforming by m, then by n.</summary>
    internal static double[] Multiply(double[] m, double[] n) => new[]
    {
        m[0] * n[0] + m[1] * n[2], m[0] * n[1] + m[1] * n[3],
        m[2] * n[0] + m[3] * n[2], m[2] * n[1] + m[3] * n[3],
        m[4] * n[0] + m[5] * n[2] + n[4], m[4] * n[1] + m[5] * n[3] + n[5],
    };

    /// <summary>
    /// The smallest rectangle, in the coordinates that <paramref name="m"/> maps to the page's, that
    /// covers <paramref name="area"/> (x0, y0, x1, y1) of the page.
    /// </summary>
    internal static double[] AreaIn(double[] m, double[] area)
    {
        double a = m[0], b = m[1], c = m[2], d = m[3], e = m[4], f = m[5];
        double det = a * d - b * c;
        double ia = d / det, ib = -b / det, ic = -c / det, id = a / det, ie = (c * f - d * e) / det, iff = (b * e - a * f) / det;
        double[][] corners = { new[] { area[0], area[1] }, new[] { area[2], area[1] }, new[] { area[0], area[3] }, new[] { area[2], area[3] } };
        double x0 = double.PositiveInfinity, y0 = double.PositiveInfinity, x1 = double.NegativeInfinity, y1 = double.NegativeInfinity;
        foreach (double[] p in corners)
        {
            double x = ia * p[0] + ic * p[1] + ie;
            double y = ib * p[0] + id * p[1] + iff;
            x0 = Math.Min(x0, x);
            y0 = Math.Min(y0, y);
            x1 = Math.Max(x1, x);
            y1 = Math.Max(y1, y);
        }
        return new[] { x0, y0, x1, y1 };
    }

    /// <summary>
    /// Transforms what is drawn on this page until the returned scope is disposed by the matrix
    /// [a b c d e f] (8.3.4): a point (x, y) is drawn at (a·x + c·y + e, b·x + d·y + f).
    /// </summary>
    public GraphicsScope Transform(double a, double b, double c, double d, double e, double f)
    {
        if (new[] { a, b, c, d, e, f }.Any(v => !double.IsFinite(v)))
        {
            throw new ArgumentException("the numbers must be finite");
        }
        if (a * d - b * c == 0)
        {
            throw new ArgumentException("the matrix cannot be inverted");
        }
        Content.SaveState().Transform(a, b, c, d, e, f);
        return new GraphicsScope(this, matrix: new[] { a, b, c, d, e, f });
    }

    /// <summary>
    /// Rotates what is drawn on this page until the returned scope is disposed by
    /// <paramref name="degrees"/> counterclockwise about (x, y).
    /// </summary>
    public GraphicsScope Rotated(double degrees, double x = 0, double y = 0)
    {
        if (!(double.IsFinite(degrees) && double.IsFinite(x) && double.IsFinite(y)))
        {
            throw new ArgumentException("the numbers must be finite");
        }
        double cos, sin;
        if (degrees % 90 == 0) // exact, rather than nearly 0 or 1
        {
            int quarter = (int)(((degrees % 360) + 360) % 360) / 90;
            cos = new double[] { 1, 0, -1, 0 }[quarter];
            sin = new double[] { 0, 1, 0, -1 }[quarter];
        }
        else
        {
            double radians = degrees * (Math.PI / 180);
            cos = Math.Cos(radians);
            sin = Math.Sin(radians);
        }
        return Transform(cos, sin, -sin, cos, x - cos * x + sin * y, y - sin * x - cos * y);
    }

    /// <summary>
    /// Draws only inside <paramref name="shape"/> on this page until the returned scope is disposed
    /// (8.5.4). With <paramref name="evenOdd"/>, areas where subpaths overlap an even number of
    /// times are outside.
    /// </summary>
    public GraphicsScope Clip(Shape shape, bool evenOdd = false)
    {
        if (shape is null || shape.IsEmpty)
        {
            throw new ArgumentException("Clip needs a Shape with at least one subpath", nameof(shape));
        }
        Content.SaveState();
        shape.WriteTo(Content);
        Content.Clip(evenOdd).EndPath();
        return new GraphicsScope(this);
    }

    private readonly List<KeyValuePair<string, Gradient>> _shadings = new(); // Shading resources, in order of first use

    // The resource of each gradient, and of each soft mask with its box, to find it again at once.
    private readonly Dictionary<Gradient, string> _shadingNames = new(ReferenceEqualityComparer.Instance);
    private readonly Dictionary<Gradient, Dictionary<string, string>> _maskNames = new(ReferenceEqualityComparer.Instance);

    /// <summary>
    /// Fills <paramref name="shape"/> with <paramref name="gradient"/> (a <see cref="LinearGradient"/>
    /// or <see cref="RadialGradient"/>), whose coordinates are on the page, like the shape's. With
    /// <paramref name="evenOdd"/>, areas where subpaths overlap an even number of times are not filled.
    /// </summary>
    public void FillGradient(Shape shape, Gradient gradient, bool evenOdd = false)
    {
        if (shape is null || shape.IsEmpty)
        {
            throw new ArgumentException("FillGradient needs a Shape with at least one subpath", nameof(shape));
        }
        ArgumentNullException.ThrowIfNull(gradient);
        if (!_shadingNames.TryGetValue(gradient, out string? resource))
        {
            _shadingNames[gradient] = resource = $"Sh{_shadings.Count + 1}";
            _shadings.Add(new(resource, gradient));
        }
        if (gradient.IsCmyk)
        {
            UsesCmyk = true;
        }
        bool marked = Structure.Begin(this, "Artifact");
        Content.SaveState();
        shape.WriteTo(Content);
        Content.Clip(evenOdd).EndPath();
        Content.PaintShading(resource);
        Content.RestoreState();
        Structure.End(this, marked);
    }

    internal bool HasShadings => _shadings.Count > 0;

    /// <summary>The Shading resources for this page's gradients, in order of first use.</summary>
    internal PdfDictionary ShadingResources(WrittenSpaces spaces)
    {
        var resources = new PdfDictionary();
        foreach (var (name, gradient) in _shadings)
        {
            resources.Set(name, gradient.ToDictionary(spaces));
        }
        return resources;
    }

    /// <summary>
    /// Draws in <paramref name="layer"/> (from <see cref="PdfLib.Document.AddLayer"/>) until the
    /// returned scope is disposed: what is drawn shows, hides and prints with the layer (8.11.3.2),
    /// and so do the annotations, links and form fields added. It nests with the other scopes, and marked content opened inside it must close first.
    /// </summary>
    /// <example><code>
    /// using (page.Layer(notes))
    /// {
    ///     page.DrawText("Check these figures", 72, 700);
    /// }
    /// </code></example>
    /// <exception cref="ArgumentException">The layer belongs to another document.</exception>
    /// <exception cref="InvalidOperationException">Marked content is open on the page.</exception>
    public GraphicsScope Layer(Layer layer)
    {
        if (layer is null || layer.Owner != _document)
        {
            throw new ArgumentException("the layer belongs to another document", nameof(layer));
        }
        if (Marking)
        {
            throw new InvalidOperationException("a layer cannot start inside marked content; open it first");
        }
        string? name = null;
        foreach (var (resource, used) in _properties)
        {
            if (used == layer)
            {
                name = resource;
                break;
            }
        }
        if (name is null)
        {
            name = "OC" + (_properties.Count + 1);
            _properties.Add(new(name, layer));
        }
        Content.BeginMarkedContent("OC", name);
        return new GraphicsScope(this, layer);
    }

    /// <summary>The layers this page draws in (Properties resources), by resource name, in order of first use.</summary>
    public IReadOnlyList<KeyValuePair<string, Layer>> Layers => _properties;

    /// <summary>Resource names of the opacities this page uses (ExtGState), in order of first use.</summary>
    public IReadOnlyList<KeyValuePair<string, double>> Opacities => _opacities;

    /// <summary>Resource names of the blend modes this page uses (ExtGState), in order of first use.</summary>
    public IReadOnlyList<KeyValuePair<string, BlendMode>> BlendModes => _blendModes;

    /// <summary>Whether this page uses opacities, blend modes or soft masks (ExtGState resources).</summary>
    internal bool HasExtGStates => _opacities.Count > 0 || _blendModes.Count > 0 || _softMasks.Count > 0;

    /// <summary>
    /// The ExtGState resources: for opacities, stroking (CA) and nonstroking (ca) alike; for blend
    /// modes, BM; for soft masks, a luminosity SMask whose group, a form painting the gradient, is
    /// added to the document.
    /// </summary>
    internal PdfDictionary ExtGStateResources(WrittenSpaces spaces)
    {
        var states = new PdfDictionary();
        foreach (var (name, alpha) in _opacities)
        {
            states.Set(name, new PdfDictionary()
                .Set("Type", new PdfName("ExtGState")).Set("CA", new PdfReal(alpha)).Set("ca", new PdfReal(alpha)));
        }
        foreach (var (name, mode) in _blendModes)
        {
            states.Set(name, new PdfDictionary().Set("Type", new PdfName("ExtGState")).Set("BM", new PdfName(mode.ToString())));
        }
        foreach (var (name, mask) in _softMasks)
        {
            var dict = new PdfDictionary().Set("Type", new PdfName("XObject")).Set("Subtype", new PdfName("Form"))
                .Set("BBox", PdfArray.Of(mask.BBox[0], mask.BBox[1], mask.BBox[2], mask.BBox[3]))
                .Set("Group", new PdfDictionary().Set("Type", new PdfName("Group"))
                    .Set("S", new PdfName("Transparency")).Set("CS", new PdfName("DeviceGray")))
                .Set("Resources", new PdfDictionary().Set("Shading", new PdfDictionary().Set("Sh1", mask.Gradient.ToDictionary(spaces))));
            var group = new PdfStream(new ContentBuilder().PaintShading("Sh1").Data, dict);
            states.Set(name, new PdfDictionary().Set("Type", new PdfName("ExtGState")).Set("SMask", new PdfDictionary()
                .Set("Type", new PdfName("Mask")).Set("S", new PdfName("Luminosity")).Set("G", spaces.Add(group))));
        }
        return states;
    }

    private readonly List<KeyValuePair<string, (Pattern Pattern, double[]? Matrix)>> _patterns = new(); // in order of first use

    // The resource of each pattern drawn with each matrix (empty for none), to find it again at once.
    private readonly Dictionary<Pattern, Dictionary<string, string>> _patternNames = new(ReferenceEqualityComparer.Instance);

    /// <summary>The exact values (-0.0 as 0.0, as == has it), as the bits of each: equal when they are.</summary>
    private static string ValuesKey(double[] values) =>
        string.Join(",", values.Select(v => BitConverter.DoubleToInt64Bits(v + 0.0)));

    private void SetPaint(object value, bool stroke)
    {
        if (value is Pattern pattern)
        {
            double[] m = Matrix();
            double[]? matrix = SameValues(m, new double[] { 1, 0, 0, 1, 0, 0 }) ? null : m;
            string key = matrix is null ? "" : ValuesKey(matrix);
            if (!_patternNames.TryGetValue(pattern, out Dictionary<string, string>? names))
            {
                _patternNames[pattern] = names = new Dictionary<string, string>(StringComparer.Ordinal);
            }
            if (!names.TryGetValue(key, out string? resource))
            {
                resource = "P" + (_patterns.Count + 1);
                _patterns.Add(new(resource, (pattern, matrix)));
                names[key] = resource;
            }
            if (pattern.UsesCmyk)
            {
                UsesCmyk = true;
            }
            if (stroke)
            {
                Content.SetStrokePattern(resource);
            }
            else
            {
                Content.SetFillPattern(resource);
            }
            return;
        }
        UsesCmyk |= ColorSpaces.SetPaint(Content, (Paint)value, stroke);
    }

    /// <summary>Whether two lists of numbers (or both null) hold the same values, 0 and -0 alike.</summary>
    internal static bool SameValues(double[]? a, double[]? b)
    {
        if (a is null || b is null)
        {
            return a is null && b is null;
        }
        if (a.Length != b.Length)
        {
            return false;
        }
        for (int i = 0; i < a.Length; i++)
        {
            if (a[i] != b[i])
            {
                return false;
            }
        }
        return true;
    }

    /// <summary>Whether this page strokes or fills with patterns (Pattern resources).</summary>
    internal bool HasPatterns => _patterns.Count > 0;

    /// <summary>The Pattern resources: tiling patterns added to the document, shading patterns direct.</summary>
    internal PdfDictionary PatternResources(WrittenSpaces spaces)
    {
        var resources = new PdfDictionary();
        foreach (var (name, use) in _patterns)
        {
            resources.Set(name, use.Pattern.ToPattern(use.Matrix, spaces));
        }
        return resources;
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
public sealed class Document : IPageOwner
{
    private readonly List<Page> _pages = new();
    private readonly List<Font> _fonts = new(); // in order of first use; F1, F2, ...
    private readonly Dictionary<TrueTypeFont, Dictionary<int, string>> _glyphs = new(); // what each TrueType font draws
    private readonly List<Image> _images = new(); // images in order of first use; Im1, Im2, ...
    private readonly List<Bookmark> _bookmarks = new();
    private readonly HashSet<string> _fieldNames = new();

    void IPageOwner.ClaimFieldName(string name)
    {
        if (!_fieldNames.Add(name))
        {
            throw new ArgumentException($"the document already has a field named '{name}'");
        }
    }
    private (string User, string? Owner, Permission Permissions)? _encryption;
    private readonly List<(List<CertificateInfo> Certificates, Permission Permissions, bool Oaep)> _recipients = new();
    private readonly Structure.Tags _tags = new();
    private string? _pdfa;
    private bool _pdfua;

    /// <summary>
    /// The PDF/A level the document is written to: "2B", "2U", "3B" or "3U" (ISO 19005-2 and -3),
    /// or for tagged documents with a language "2A" or "3A"; or null for none. Writing then adds the XMP metadata, an sRGB output intent and a file
    /// identifier, and throws InvalidOperationException for what PDF/A does not allow, such as
    /// standard (not embedded) fonts or encryption.
    /// </summary>
    public string? PdfA
    {
        get => _pdfa;
        set => _pdfa = value is null ? null : Pdfa.CheckLevel(value);
    }

    /// <summary>
    /// Whether the document is written as PDF/UA-1 (ISO 14289-1), for people who use assistive
    /// technology. Set it before adding pages: it makes the document tagged. Writing then adds the
    /// XMP metadata, shows the title in the window's title bar, and throws
    /// InvalidOperationException for what does not conform, such as a figure without alternate
    /// text, a skipped heading level or a font that is not embedded.
    /// </summary>
    /// <exception cref="InvalidOperationException">The document is not tagged and has pages already.</exception>
    public bool PdfUa
    {
        get => _pdfua;
        set
        {
            if (value && !_tags.On)
            {
                if (_pages.Count > 0)
                {
                    throw new InvalidOperationException("set PdfUa before adding pages");
                }
                _tags.On = true;
            }
            _pdfua = value;
        }
    }

    /// <summary>The natural language of the text, such as "en-US" (BCP 47; the catalog's Lang, 14.9.2), or null.</summary>
    public string? Language { get; set; }

    private readonly SortedDictionary<int, Navigation.Label> _labels = new(); // by first page
    private readonly List<Navigation.NewFile> _files = new();
    private readonly List<Layer> _layers = new();
    private readonly PdfAction.Acting _actions = new();
    private readonly List<List<Layer>> _radioGroups = new();
    private string? _pageLayout;
    private string? _pageMode;

    /// <summary>
    /// Makes a layer (an optional content group, 8.11): content drawn in it with
    /// <see cref="Page.Layer"/> shows or hides with it. <paramref name="visible"/> is whether it
    /// shows when the document opens; <paramref name="printable"/>, if not null, whether it prints,
    /// whatever is shown (not allowed in PDF/A); <paramref name="locked"/> stops the user from
    /// showing or hiding it; <paramref name="parent"/>, if not null, nests it under another layer
    /// in the viewer's list.
    /// </summary>
    public Layer AddLayer(string name, bool visible = true, bool? printable = null, bool locked = false, Layer? parent = null)
    {
        var layer = new Layer(this, name, visible, printable, locked, parent);
        _layers.Add(layer);
        return layer;
    }

    /// <summary>
    /// Makes showing one of <paramref name="layers"/> hide the others (RBGroups, 8.11.4.3): at most
    /// one of them may be visible to start with.
    /// </summary>
    public void AddLayerRadioGroup(IEnumerable<Layer> layers) => _radioGroups.Add(OptionalContent.CheckRadioGroup(layers, this));

    /// <summary>
    /// Labels the pages from <paramref name="page"/> (a zero-based index) up to the next label's page
    /// (12.4.2): <paramref name="prefix"/>, then a number from <paramref name="start"/> in
    /// <paramref name="style"/>, or the prefix alone if <paramref name="style"/> is null. Pages before
    /// the first label are numbered 1, 2, 3.
    /// </summary>
    public void AddPageLabel(int page, PageLabelStyle? style = PageLabelStyle.Decimal, string prefix = "", int start = 1) =>
        _labels[page] = Navigation.NewLabel(page, style, prefix, start);

    /// <summary>
    /// Embeds a file in the document (7.11.4), listed by <paramref name="name"/> in the viewer's
    /// attachments. <paramref name="relationship"/> ("Source", "Data", "Alternative", "Supplement" or
    /// "Unspecified", or null) says how it relates to the document, as PDF/A-3 needs (it is
    /// "Unspecified" there by default); <paramref name="modified"/>, if given, is recorded as its
    /// modification date.
    /// </summary>
    public void AttachFile(string name, byte[] data, string? mimeType = null, string? description = null,
        string? relationship = null, DateTimeOffset? modified = null)
    {
        if (_files.Any(f => f.Name == name))
        {
            throw new ArgumentException($"the document already has an attachment named '{name}'");
        }
        _files.Add(Navigation.NewAttachment(name, data, mimeType, description, relationship, modified));
    }

    /// <summary>
    /// How a viewer lays out the pages (PageLayout, 7.7.2): "SinglePage", "OneColumn",
    /// "TwoColumnLeft", "TwoColumnRight", "TwoPageLeft" or "TwoPageRight", or null.
    /// </summary>
    public string? PageLayout
    {
        get => _pageLayout;
        set => _pageLayout = ViewerPreferences.Check(nameof(PageLayout), value, Navigation.PageLayouts);
    }

    /// <summary>
    /// What a viewer shows when it opens the document (PageMode): "UseNone", "UseOutlines",
    /// "UseThumbs", "FullScreen", "UseOC" or "UseAttachments"; null (the default) shows the
    /// bookmarks if there are any.
    /// </summary>
    public string? PageMode
    {
        get => _pageMode;
        set => _pageMode = ViewerPreferences.Check(nameof(PageMode), value, Navigation.PageModes);
    }

    /// <summary>How a viewer should show the document (12.2), or null for its defaults.</summary>
    public ViewerPreferences? ViewerPreferences { get; set; }

    /// <summary>
    /// Whether the document is tagged (14.8): each drawing call becomes a structure element, in the
    /// order of the calls; see <see cref="Page.Mark"/> and <see cref="Group"/>.
    /// </summary>
    /// <exception cref="InvalidOperationException">Set after pages were added.</exception>
    public bool Tagged
    {
        get => _tags.On;
        set
        {
            if (_pages.Count > 0)
            {
                throw new InvalidOperationException("set Tagged before adding pages");
            }
            _tags.On = value;
        }
    }

    /// <summary>
    /// In a tagged document, opens a structure element of type <paramref name="tag"/> (such as
    /// "Sect", "L" or "LI") that holds the elements made until the returned group is disposed.
    /// </summary>
    /// <exception cref="InvalidOperationException">The document is not tagged.</exception>
    public StructureGroup Group(string tag, string? alt = null) => _tags.Group(tag, alt);

    /// <summary>
    /// Lets <see cref="Page.Mark"/> and <see cref="Group"/> take <paramref name="name"/>, a structure
    /// type of the document's own (such as "Chapter"), which readers take as the standard type
    /// <paramref name="role"/> (such as "Sect"): the role map (14.7.3).
    /// </summary>
    public void AddRole(string name, string role) => _tags.AddRole(name, role);

    internal Structure.Element CurrentGroup => _tags.Current;

    Structure.Tags IPageOwner.Tags => _tags;

    /// <summary>Makes an empty document of the given PDF version.</summary>
    public Document(string version = "1.7")
    {
        _ = new PdfWriter(version); // validates the version
        Version = version;
    }

    /// <summary>Compresses the page content with FlateDecode; see <see cref="PdfWriter.Compress"/>.</summary>
    public bool Compress { get; set; }

    private bool _objectStreams;

    /// <summary>Uses object streams and a cross-reference stream; see <see cref="PdfWriter.ObjectStreams"/>.</summary>
    /// <exception cref="ArgumentException">Set for a version older than 1.5.</exception>
    public bool ObjectStreams
    {
        get => _objectStreams;
        set
        {
            if (value)
            {
                PdfWriter.CheckObjectStreams(Version);
            }
            _objectStreams = value;
        }
    }

    /// <summary>The PDF version written in the header.</summary>
    public string Version { get; }

    /// <summary>The document information.</summary>
    public DocumentInfo Info { get; } = new();

    /// <summary>The pages, in order.</summary>
    public IReadOnlyList<Page> Pages => _pages;

    /// <summary>The top-level bookmarks, in order.</summary>
    public IReadOnlyList<Bookmark> Bookmarks => _bookmarks;

    /// <summary>
    /// Lays out an HTML document, with its CSS, on new pages, and returns the last page. The README
    /// lists the HTML and CSS it understands: blocks with collapsing margins, inline text in several
    /// fonts, lists, tables, images, links, bookmarks for headings and page breaks. Standard fonts
    /// show only the Windows-1252 characters; others show as <c>?</c>, so add TrueType fonts with
    /// <see cref="HtmlOptions.AddFont"/> for other scripts.
    /// </summary>
    /// <exception cref="ArgumentException">For bad options, or a table whose header rows and one line of a row do not fit on a page.</exception>
    public Page AddHtml(string html, HtmlOptions? options = null) => Html.Render(this, html, options);

    /// <summary>
    /// Adds a top-level bookmark that opens <paramref name="page"/> of this document (with
    /// <paramref name="top"/>, at that height; otherwise the whole page). Add entries under it with
    /// <see cref="Bookmark.Add(string, Page, double?, bool)"/>; <paramref name="open"/> says whether they show at first.
    /// </summary>
    public Bookmark AddBookmark(string title, Page page, double? top = null, bool open = true)
    {
        var bookmark = new Bookmark(this, title, page, top, open);
        _bookmarks.Add(bookmark);
        return bookmark;
    }

    /// <summary>
    /// Adds a top-level bookmark that does <paramref name="action"/>; <paramref name="open"/> says whether the entries
    /// under it show at first.
    /// </summary>
    public Bookmark AddBookmark(string title, PdfAction action, bool open = true)
    {
        var bookmark = new Bookmark(this, title, action, open);
        _bookmarks.Add(bookmark);
        return bookmark;
    }

    /// <summary>What happens when a viewer opens the document, such as going to one of its pages.</summary>
    public PdfAction? OpenAction
    {
        get => _actions.Open;
        set => _actions.Open = PdfAction.Check(value, this);
    }

    /// <summary>
    /// Adds a script that viewers which run scripts run when they open the document (12.6.4.16), before the open
    /// action: for functions that the scripts of links and pages use. They run in the order of their names.
    /// </summary>
    public void AddScript(string name, string code) => _actions.AddScript(name, code);

    /// <summary>The open action, and those of the bookmarks.</summary>
    private List<PdfAction> OwnActions()
    {
        var actions = new List<PdfAction>();
        if (_actions.Open is not null)
        {
            actions.Add(_actions.Open);
        }
        var stack = new Stack<Bookmark>(_bookmarks);
        while (stack.TryPop(out Bookmark? bookmark))
        {
            if (bookmark.Action is not null)
            {
                actions.Add(bookmark.Action);
            }
            foreach (Bookmark child in bookmark.Children)
            {
                stack.Push(child);
            }
        }
        return actions;
    }

    void IPageOwner.CheckPage(Page page) => CheckPage(page);

    internal void CheckPage(Page page)
    {
        if (page is null || page.Owner != this)
        {
            throw new ArgumentException("the page belongs to another document", nameof(page));
        }
    }

    internal static double? CheckTop(double? top)
    {
        if (top is double value && !double.IsFinite(value))
        {
            throw new ArgumentException("top must be a finite number", nameof(top));
        }
        return top;
    }

    /// <summary>An explicit destination (12.3.2.2): the top of the view at <paramref name="top"/>, or the whole page.</summary>
    internal static PdfArray Destination(PdfReference page, double? top) =>
        top is double value
            ? PdfArray.Of(page, new PdfName("XYZ"), null, value, null)
            : PdfArray.Of(page, new PdfName("Fit"));

    /// <summary>Adds a page of the given size (A4 when none is given).</summary>
    public Page AddPage(PageSize? size = null)
    {
        PageSize s = size ?? PageSize.A4;
        return AddPage(s.Width, s.Height);
    }

    /// <summary>
    /// Draws <paramref name="table"/> from <paramref name="top"/> on <paramref name="page"/> (a new
    /// page if null), and goes on on new pages of the same size, starting at
    /// <paramref name="nextTop"/> (<paramref name="top"/> if null), until every row is drawn; header
    /// rows repeat on each page. Returns the last page and the y of the table's bottom edge on it.
    /// A row that does not fit on a page goes to the next one whole, unless it would not fit on a
    /// new page either: then it is split at once, between lines of its cells' text, over as many
    /// pages as it needs. With <paramref name="splitRows"/>, every row that reaches the end of a
    /// page is split there.
    /// </summary>
    /// <exception cref="ArgumentException">The header rows and one line of a row do not fit on a page.</exception>
    public TableResult AddTable(Table table, double x, double top, double width, double bottom = 36, Page? page = null,
        double? nextTop = null, bool splitRows = false)
    {
        ArgumentNullException.ThrowIfNull(table);
        page ??= AddPage();
        CheckPage(page);
        return AddTableOn(table, x, top, width, bottom, page, nextTop, splitRows, null);
    }

    /// <summary>As the public one, on the pages that <paramref name="nextPage"/> gives (new ones if null).</summary>
    internal TableResult AddTableOn(Table table, double x, double top, double width, double bottom, Page page, double? nextTop,
        bool splitRows, Func<Page>? nextPage)
    {
        double rest = nextTop ?? top;
        TableResult result = table.Draw(page, x, top, width, bottom, 0, new(), splitRows, rest);
        while (result.NextRow < table.BodyRows)
        {
            TableResult before = result;
            page = nextPage?.Invoke() ?? AddPage(page.Width, page.Height);
            result = table.Draw(page, x, rest, width, bottom, before.NextRow, before.Cells, splitRows, rest);
            if (result.NextRow == before.NextRow && result.Cells.SequenceEqual(before.Cells))
            {
                throw new ArgumentException($"row {before.NextRow} of the table, with the header rows, "
                    + "does not fit on a page, not even one line of it");
            }
        }
        return result;
    }

    /// <summary>Adds a page <paramref name="width"/> by <paramref name="height"/> points.</summary>
    public Page AddPage(double width, double height)
    {
        var page = new Page(this, width, height);
        _pages.Add(page);
        return page;
    }

    string IPageOwner.FontResource(Font font, string text, IEnumerable<TextLine>? lines) =>
        Font.Use(_fonts, _glyphs, font, text, lines);

    string IPageOwner.ImageResource(Image image) => ImageResource(image);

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
        _recipients.Clear();
    }

    /// <summary>
    /// Encrypts the file when it is written for certificates, with AES-256; see
    /// <see cref="PdfWriter.EncryptFor"/>. Call it again to add certificates with other
    /// permissions. It replaces password encryption (<see cref="Encrypt"/>).
    /// </summary>
    public void EncryptFor(IEnumerable<object> certificates, Permission permissions = Permission.All, bool oaep = false)
    {
        List<CertificateInfo> checkedCertificates = Recipients.RecipientCertificates(certificates);
        if (_recipients.Count == 0)
        {
            _encryption = null;
        }
        _recipients.Add((checkedCertificates, permissions, oaep));
    }

    /// <summary>
    /// Writes the document. The object order is fixed so every language writes the same bytes:
    /// page tree root, the pages, fonts, images (each soft mask before its image), layers, then per
    /// page its content and links, then the outline, catalog and info.
    /// </summary>
    public byte[] ToBytes()
    {
        if (_pages.Count == 0)
        {
            throw new InvalidOperationException("a document needs at least one page");
        }
        _tags.CheckOpen(_pages);
        if (_pages.Exists(p => p.Scopes.Count > 0))
        {
            throw new InvalidOperationException(
                "a scope (opacity, transform, clip or layer) is still open on a page; close it first");
        }
        if (_pdfa is not null)
        {
            if (_pdfa.EndsWith('A') && !(_tags.On && !string.IsNullOrEmpty(Language)))
            {
                throw new InvalidOperationException($"PDF/A-{_pdfa} needs a tagged document and its language");
            }
            Pdfa.Check(_pdfa, Version, _encryption is not null || _recipients.Count > 0, _fonts, _pages, _images);
            Pdfa.CheckActions(_actions.HasScripts, _pages, OwnActions());
            if (_files.Count > 0 && _pdfa.StartsWith('2'))
            {
                throw new InvalidOperationException(
                    "PDF/A-2 allows only PDF/A files as attachments, which this library cannot check; use PDF/A-3");
            }
            foreach (Navigation.NewFile f in _files.Where(f => f.Modified is null))
            {
                throw new InvalidOperationException(
                    $"PDF/A-3 needs each attachment's modification date; give one for '{f.Name}'");
            }
        }
        if (_pdfua)
        {
            var granted = _recipients.Select(r => r.Permissions).ToList();
            if (_encryption is var (_, _, allowed))
            {
                granted.Add(allowed);
            }
            Pdfua.Check(this, _fonts, granted, _layers, _tags.Root);
        }
        var writer = new PdfWriter(Version, Compress, ObjectStreams);
        PdfReference pagesRef = writer.Reserve();
        var pageRefs = new Dictionary<Page, PdfReference>(ReferenceEqualityComparer.Instance); // links may point ahead
        foreach (Page page in _pages)
        {
            pageRefs[page] = writer.Reserve();
        }
        var fontRefs = new Dictionary<Font, PdfReference>(ReferenceEqualityComparer.Instance);
        foreach (Font font in _fonts)
        {
            fontRefs[font] = Font.Write(writer.Add, font, _glyphs);
        }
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
        Dictionary<Layer, PdfReference> layerRefs = new(ReferenceEqualityComparer.Instance);
        PdfDictionary? ocProperties = null;
        if (_layers.Count > 0)
        {
            if (string.CompareOrdinal(Version, "1.5") < 0)
            {
                throw new InvalidOperationException("layers (optional content) need PDF 1.5 or later");
            }
            (layerRefs, ocProperties) = OptionalContent.WriteProperties(o => writer.Add(o), _layers, _radioGroups, _pdfa is not null);
        }
        var kids = new PdfArray();
        Forms.Objects objects = Forms.Objects.Of(writer);
        var fieldFonts = new Forms.FieldFonts(o => writer.Add(o), fontRefs);
        var formFields = new List<PdfReference>();
        // In a tagged document, each page with marked content has a key in the parent tree (14.7.4.4).
        var parentKeys = new Dictionary<Page, int>(ReferenceEqualityComparer.Instance);
        if (_tags.On)
        {
            foreach (Page page in _pages)
            {
                if (page.NextMcid > 0)
                {
                    parentKeys[page] = parentKeys.Count;
                }
            }
        }
        var annotationKeys = new Structure.AnnotationKeys(parentKeys.Count);
        var spaces = new WrittenSpaces(o => writer.Add(o), _pdfa is not null);
        var context = new PdfAction.Context(page => pageRefs[page], layer => layerRefs[layer]);
        foreach (Page page in _pages)
        {
            PdfReference content = writer.Add(new PdfStream(page.Content.Data));
            var annots = new PdfArray();
            foreach (Page.Link link in page.Links)
            {
                double[] r = link.Rect;
                var annot = new PdfDictionary()
                    .Set("Type", new PdfName("Annot"))
                    .Set("Subtype", new PdfName("Link"))
                    .Set("Rect", PdfArray.Of(r[0], r[1], r[2], r[3]))
                    .Set("Border", PdfArray.Of(0, 0, 0));
                if (_pdfa is not null)
                {
                    annot.Set("F", 4); // printed (ISO 19005-2 6.3.2)
                }
                if (link.Action is not null)
                {
                    annot.Set("A", link.Action.ToDictionary(context));
                }
                else
                {
                    annot.Set("Dest", Destination(pageRefs[link.Target!], link.Top));
                }
                // Each link needs a description (ISO 14289-1 7.18.5).
                if ((link.Contents ?? (_pdfua ? link.Action?.Address : null)) is { } contents)
                {
                    annot.Set("Contents", PdfString.Text(contents));
                }
                if (link.Layer is not null)
                {
                    annot.Set("OC", layerRefs[link.Layer]);
                }
                annots.Add(annotationKeys.Write(link.Place, annot, writer.Add));
            }
            foreach (PdfReference reference in Annotation.Write(writer.Add, page.Annotations, layerRefs, fontRefs, annotationKeys))
            {
                annots.Add(reference);
            }
            if (page.Fields.Count > 0)
            {
                var widgets = new List<PdfReference>();
                Forms.WriteFields(objects, page.Fields, pageRefs[page], fieldFonts, layerRefs, formFields, widgets,
                    annotationKeys, context);
                foreach (PdfReference widget in widgets)
                {
                    annots.Add(widget);
                }
            }
            var resources = new PdfDictionary();
            if (page.FontMap.Count > 0)
            {
                var fontDict = new PdfDictionary();
                foreach (var (resource, font) in page.FontMap)
                {
                    fontDict.Set(resource, fontRefs[font]);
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
            if (page.HasExtGStates)
            {
                resources.Set("ExtGState", page.ExtGStateResources(spaces));
            }
            if (page.HasShadings)
            {
                resources.Set("Shading", page.ShadingResources(spaces));
            }
            if (page.HasPatterns)
            {
                resources.Set("Pattern", page.PatternResources(spaces));
            }
            if (page.ColorSpaces.Names.Count > 0)
            {
                resources.Set("ColorSpace", spaces.Resources(page.ColorSpaces));
            }
            if (page.Layers.Count > 0)
            {
                resources.Set("Properties", OptionalContent.PropertiesResources(page.Layers, layerRefs));
            }
            var pageDict = new PdfDictionary()
                .Set("Type", new PdfName("Page"))
                .Set("Parent", pagesRef)
                .Set("MediaBox", PdfArray.Of(0, 0, page.Width, page.Height))
                .Set("Resources", resources)
                .Set("Contents", content);
            page.PutBoxes(pageDict);
            if (PdfAction.Events(page, context) is { } events)
            {
                pageDict.Set("AA", events);
            }
            if (page.Rotation != 0)
            {
                pageDict.Set("Rotate", page.Rotation);
            }
            if (annots.Count > 0)
            {
                pageDict.Set("Annots", annots);
            }
            if (parentKeys.TryGetValue(page, out int key))
            {
                pageDict.Set("StructParents", key);
            }
            if (_tags.On && annots.Count > 0)
            {
                pageDict.Set("Tabs", new PdfName("S")); // tab through the annotations in structure order
            }
            kids.Add(pageRefs[page]);
            writer.Set(pageRefs[page], pageDict);
        }
        writer.Set(pagesRef, new PdfDictionary().Set("Type", new PdfName("Pages")).Set("Kids", kids).Set("Count", kids.Count));
        PdfReference? tree = _tags.On ? Structure.Write(_tags.Root, writer, pageRefs, parentKeys, annotationKeys, _pdfua, _tags.RoleOrder) : null;
        PdfReference? metadata = null;
        PdfReference? profile = null;
        if (_pdfa is not null)
        {
            profile = writer.Add(Pdfa.ProfileStream());
            metadata = writer.Add(Pdfa.MetadataStream(Info, _pdfa, _pdfua));
            writer.Identify = true;
        }
        else if (_pdfua)
        {
            metadata = writer.Add(Pdfa.MetadataStream(Info, null, true));
        }
        (PdfDictionary Tree, List<PdfReference> Specs)? embedded = _files.Count == 0 ? null
            : Navigation.WriteFiles(o => writer.Add(o), _files, _pdfa is not null && _pdfa.StartsWith('3'));
        var catalog = new PdfDictionary().Set("Type", new PdfName("Catalog")).Set("Pages", pagesRef);
        if (_bookmarks.Count > 0)
        {
            catalog.Set("Outlines", WriteOutline<Bookmark>(writer, _bookmarks, b => b.Title, b => b.Open, b => b.Children,
                b => b.Action is null ? Destination(pageRefs[b.Page!], b.Top) : b.Action.ToDictionary(context)));
            catalog.Set("PageMode", new PdfName("UseOutlines"));
        }
        if (_labels.Count > 0)
        {
            int last = _labels.Keys.Last();
            if (last >= _pages.Count)
            {
                throw new InvalidOperationException($"a page label starts at page {last}, past the last page");
            }
            catalog.Set("PageLabels", Navigation.PageLabelsTree(_labels.Values));
        }
        if (_pageLayout is not null)
        {
            catalog.Set("PageLayout", new PdfName(_pageLayout));
        }
        if (_pageMode is not null)
        {
            catalog.Set("PageMode", new PdfName(_pageMode));
        }
        PdfDictionary? preferences = ViewerPreferences?.ToDictionary();
        if (_pdfua)
        {
            preferences ??= new PdfDictionary();
            preferences.Set("DisplayDocTitle", PdfBoolean.True);
        }
        if (preferences is not null)
        {
            catalog.Set("ViewerPreferences", preferences);
        }
        var names = new PdfDictionary();
        if (embedded is var (filesTree, specs))
        {
            catalog.Set("Names", names.Set("EmbeddedFiles", filesTree));
            if (_pdfa is not null)
            {
                catalog.Set("AF", new PdfArray(specs)); // associated files (ISO 19005-3 6.8)
            }
        }
        if (_actions.HasScripts)
        {
            catalog.Set("Names", names.Set("JavaScript", _actions.Tree(Array.Empty<KeyValuePair<PdfString, PdfObject>>())));
        }
        if (_actions.Open is not null)
        {
            catalog.Set("OpenAction", _actions.Open.ToDictionary(context));
        }
        if (formFields.Count > 0)
        {
            catalog.Set("AcroForm", Forms.FormDictionary(formFields, fieldFonts, null, o => o!,
                _pages.SelectMany(page => page.Fields)));
        }
        if (ocProperties is not null)
        {
            catalog.Set("OCProperties", ocProperties);
        }
        if (!string.IsNullOrEmpty(Language))
        {
            catalog.Set("Lang", PdfString.Text(Language));
        }
        if (tree is not null)
        {
            catalog.Set("MarkInfo", new PdfDictionary().Set("Marked", PdfBoolean.True));
            catalog.Set("StructTreeRoot", tree);
        }
        if (metadata is not null)
        {
            catalog.Set("Metadata", metadata);
        }
        if (profile is not null)
        {
            catalog.Set("OutputIntents", PdfArray.Of(Pdfa.OutputIntent(profile)));
        }
        PdfReference root = writer.Add(catalog);
        PdfDictionary? infoDict = Info.ToDictionary();
        PdfReference? info = infoDict is null ? null : writer.Add(infoDict);
        if (_encryption is var (user, owner, permissions))
        {
            writer.Encrypt(user, owner, permissions);
        }
        foreach (var (certificates, recipientPermissions, oaep) in _recipients)
        {
            writer.EncryptFor(certificates, recipientPermissions, oaep);
        }
        return writer.ToBytes(root, info);
    }

    private sealed record Placed<T>(T Item, PdfReference? Ref, PdfReference Parent, IReadOnlyList<T> Siblings, int Index);

    /// <summary>
    /// Writes an outline (12.3.3): its root, then the items in order, each before its children.
    /// <paramref name="destination"/> gives each item's destination, or null for none.
    /// </summary>
    internal static PdfReference WriteOutline<T>(PdfWriter writer, IReadOnlyList<T> items, Func<T, string> title,
        Func<T, bool> open, Func<T, IReadOnlyList<T>> childrenOf, Func<T, PdfObject?> destination) where T : class
    {
        PdfReference root = writer.Reserve();
        var (refs, shown) = WriteOutlineItems(Forms.Objects.Of(writer), items, title, open, childrenOf, destination, root);
        writer.Set(root, new PdfDictionary().Set("Type", new PdfName("Outlines"))
            .Set("First", refs[0]).Set("Last", refs[^1]).Set("Count", shown));
        return root;
    }

    /// <summary>
    /// Writes items at the top of an outline, whose root is <paramref name="root"/>, between two that it has, if they are
    /// given. Returns their references, and how many items they show.
    /// </summary>
    internal static (List<PdfReference> References, int Shown) WriteOutlineItems<T>(Forms.Objects writer, IReadOnlyList<T> items,
        Func<T, string> title, Func<T, bool> open, Func<T, IReadOnlyList<T>> childrenOf, Func<T, PdfObject?> destination,
        PdfReference root, PdfReference? before = null, PdfReference? after = null) where T : class
    {
        var order = new List<Placed<T>>();
        var stack = new Stack<Placed<T>>();
        for (int i = items.Count - 1; i >= 0; i--)
        {
            stack.Push(new Placed<T>(items[i], null, root, items, i));
        }
        var refs = new Dictionary<T, PdfReference>(ReferenceEqualityComparer.Instance);
        while (stack.Count > 0)
        {
            Placed<T> next = stack.Pop();
            PdfReference reference = writer.Reserve();
            order.Add(next with { Ref = reference });
            refs[next.Item] = reference;
            IReadOnlyList<T> children = childrenOf(next.Item);
            for (int i = children.Count - 1; i >= 0; i--)
            {
                stack.Push(new Placed<T>(children[i], null, reference, children, i));
            }
        }
        // Visible descendants of each item: for the Count entries, children before parents.
        var visible = new Dictionary<T, int>(ReferenceEqualityComparer.Instance);
        for (int i = order.Count - 1; i >= 0; i--)
        {
            T item = order[i].Item;
            visible[item] = childrenOf(item).Sum(c => 1 + (open(c) ? visible[c] : 0));
        }
        // A long title that several items have, as a small file can make very many do, is written once.
        var times = new Dictionary<string, int>(ReferenceEqualityComparer.Instance);
        foreach (string text in order.Select(placed => title(placed.Item)).Where(text => text.Length > 100))
        {
            times[text] = times.GetValueOrDefault(text) + 1;
        }
        var titles = new Dictionary<string, PdfReference>(ReferenceEqualityComparer.Instance);
        foreach (Placed<T> placed in order)
        {
            T item = placed.Item;
            string text = title(item);
            if (times.GetValueOrDefault(text) > 1 && !titles.ContainsKey(text))
            {
                titles[text] = writer.Add(PdfString.Text(text));
            }
            PdfObject shown = titles.TryGetValue(text, out PdfReference? shared) ? shared : PdfString.Text(text);
            var entry = new PdfDictionary().Set("Title", shown).Set("Parent", placed.Parent);
            bool top = ReferenceEquals(placed.Siblings, items);
            if ((placed.Index > 0 ? refs[placed.Siblings[placed.Index - 1]] : top ? before : null) is { } previous)
            {
                entry.Set("Prev", previous);
            }
            if ((placed.Index + 1 < placed.Siblings.Count ? refs[placed.Siblings[placed.Index + 1]] : top ? after : null) is { } next)
            {
                entry.Set("Next", next);
            }
            IReadOnlyList<T> children = childrenOf(item);
            if (children.Count > 0)
            {
                entry.Set("First", refs[children[0]]);
                entry.Set("Last", refs[children[^1]]);
                entry.Set("Count", open(item) ? visible[item] : -visible[item]);
            }
            if (destination(item) is { } dest)
            {
                entry.Set(dest is PdfDictionary ? "A" : "Dest", dest);
            }
            writer.Set(placed.Ref!, entry);
        }
        return (items.Select(item => refs[item]).ToList(), items.Sum(b => 1 + (open(b) ? visible[b] : 0)));
    }

    /// <summary>Writes the document to <paramref name="path"/>.</summary>
    public void Save(string path) => File.WriteAllBytes(path, ToBytes());
}
