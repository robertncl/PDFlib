namespace PdfLib;

/// <summary>
/// An entry in the document outline, the bookmarks a viewer shows beside the pages (ISO 32000-1,
/// 12.3.3). Make one with <see cref="Document.AddBookmark(string, Page, double?, bool)"/> and add entries under it with
/// <see cref="Add(string, Page, double?, bool)"/>.
/// </summary>
public sealed class Bookmark
{
    private readonly Document _document;
    private readonly List<Bookmark> _children = new();

    internal Bookmark(Document document, string title, Page page, double? top, bool open)
    {
        ArgumentNullException.ThrowIfNull(title);
        document.CheckPage(page);
        _document = document;
        Title = title;
        Page = page;
        Top = Document.CheckTop(top);
        Open = open;
    }

    internal Bookmark(Document document, string title, PdfAction action, bool open)
    {
        ArgumentNullException.ThrowIfNull(title);
        ArgumentNullException.ThrowIfNull(action);
        _document = document;
        Title = title;
        Action = PdfAction.Check(action, document);
        Open = open;
    }

    /// <summary>The title.</summary>
    public string Title { get; }

    /// <summary>The page it opens, or null if it has an action.</summary>
    public Page? Page { get; }

    /// <summary>The action it does, or null if it opens a page.</summary>
    public PdfAction? Action { get; }

    /// <summary>The height at the top of the view on the page, or null to show the whole page.</summary>
    public double? Top { get; }

    /// <summary>Whether the entries under it show at first.</summary>
    public bool Open { get; }

    /// <summary>The entries under it, in order.</summary>
    public IReadOnlyList<Bookmark> Children => _children;

    /// <summary>
    /// Adds an entry under this one, opening <paramref name="page"/> (with <paramref name="top"/>,
    /// at that height); <paramref name="open"/> says whether its own entries show at first.
    /// </summary>
    public Bookmark Add(string title, Page page, double? top = null, bool open = true)
    {
        var child = new Bookmark(_document, title, page, top, open);
        _children.Add(child);
        return child;
    }

    /// <summary>
    /// Adds an entry under this one that does <paramref name="action"/>; <paramref name="open"/> says whether its own
    /// entries show at first.
    /// </summary>
    public Bookmark Add(string title, PdfAction action, bool open = true)
    {
        var child = new Bookmark(_document, title, action, open);
        _children.Add(child);
        return child;
    }
}
