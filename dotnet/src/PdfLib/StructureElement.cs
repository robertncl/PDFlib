namespace PdfLib;

/// <summary>What a <see cref="StructureElement"/> holds: an element, marked content or an object such as an annotation.</summary>
public abstract record StructureKid
{
    private protected StructureKid()
    {
    }
}

/// <summary>Marked content of a <see cref="StructureElement"/>.</summary>
/// <param name="Page">The page (a zero-based index), or null if it is no page of the document.</param>
/// <param name="Mcid">The content's MCID there.</param>
/// <param name="Form">The object number of the form XObject it is in; 0 for the page itself.</param>
public sealed record StructureContent(int? Page, long Mcid, int Form = 0) : StructureKid;

/// <summary>An object in a <see cref="StructureElement"/>, such as an annotation.</summary>
/// <param name="Page">The page it is on (a zero-based index), or null.</param>
/// <param name="Dictionary">Its dictionary.</param>
public sealed record StructureObject(int? Page, PdfDictionary Dictionary) : StructureKid;

/// <summary>
/// An element of a tagged document's structure tree (ISO 32000-1 14.7.2); see
/// <see cref="PdfReader.GetStructure"/>.
/// </summary>
/// <param name="Type">Its type as the file names it.</param>
/// <param name="Role">The standard type the role map gives for that; the same if it is standard.</param>
/// <param name="Title">Its title, or null.</param>
/// <param name="Alt">Its alternate text, or null.</param>
/// <param name="ActualText">The text it stands for, or null.</param>
/// <param name="Language">Its own language or that of what it is in, or null.</param>
/// <param name="Id">Its ID, or null.</param>
/// <param name="Attributes">Its attribute dictionaries (14.7.5), such as a table header's Scope.</param>
/// <param name="Kids">Its elements, content and objects, in reading order.</param>
public sealed record StructureElement(string Type, string Role, string? Title, string? Alt, string? ActualText,
    string? Language, string? Id, IReadOnlyList<PdfDictionary> Attributes, IReadOnlyList<StructureKid> Kids) : StructureKid
{
    /// <summary>The elements among its kids.</summary>
    public IEnumerable<StructureElement> Children => Kids.OfType<StructureElement>();
}
