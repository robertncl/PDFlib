namespace PdfLib;

/// <summary>What a change to a document after it was signed is about: see <see cref="PdfReader.ChangesSince"/>.</summary>
public enum ChangeKind
{
    /// <summary>Validation data for the signatures (the DSS).</summary>
    ValidationData,

    /// <summary>A document time stamp was added.</summary>
    Timestamp,

    /// <summary>A signature was added, in a new field or an empty one.</summary>
    Signature,

    /// <summary>A form field has another value.</summary>
    FieldValue,

    /// <summary>A form field looks different, with the same value.</summary>
    FieldAppearance,

    /// <summary>A form field was added, removed or changed otherwise; a signed one in any way.</summary>
    Field,

    /// <summary>An annotation was added, changed or removed.</summary>
    Annotation,

    /// <summary>The structure of a tagged document.</summary>
    Structure,

    /// <summary>The title, author and other information on the document, or its version.</summary>
    Metadata,

    /// <summary>What a page shows, or which pages there are.</summary>
    Page,

    /// <summary>Something else of the document, such as its bookmarks, scripts or attachments.</summary>
    Other,
}

/// <summary>Something that changed in a document after it was signed: see <see cref="PdfReader.ChangesSince"/>.</summary>
/// <param name="Kind">What the change is about.</param>
/// <param name="Action"><c>"added"</c>, <c>"changed"</c> or <c>"removed"</c>.</param>
/// <param name="Name">
/// The full name of the field, the type of the annotation, or the entry of the document's catalog or
/// trailer, such as <c>Outlines</c>; "" for a page.
/// </param>
/// <param name="Page">The index of the page it is on, or null.</param>
/// <param name="Allowed">
/// Whether the document's certification and the signature's field lock allow it. Without a certification, as
/// if it allowed the most that one can: <see cref="Certification.Annotations"/>.
/// </param>
public sealed record DocumentChange(ChangeKind Kind, string Action, string Name, int? Page, bool Allowed);
