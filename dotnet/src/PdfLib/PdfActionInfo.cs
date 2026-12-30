namespace PdfLib;

/// <summary>An action of a file, as <see cref="PdfReader.GetActions"/> lists it.</summary>
/// <param name="Place">What has it: <c>"document"</c>, <c>"script"</c> (a script of the document, run when it
/// opens), <c>"page"</c>, <c>"annotation"</c> (such as a link), <c>"field"</c> or <c>"bookmark"</c>.</param>
/// <param name="Trigger">What makes it happen: <c>"open"</c>, <c>"click"</c>, or another event, such as
/// <c>"close"</c>, <c>"keystroke"</c> or <c>"will_print"</c>.</param>
/// <param name="Kind">Its type, as the file has it: <c>"URI"</c>, <c>"GoTo"</c>, <c>"JavaScript"</c>,
/// <c>"Launch"</c>...</param>
/// <param name="Page">The index of the page that it is on, or null.</param>
/// <param name="Name">The full name of the field, the title of the bookmark or the name of the script; else null.</param>
/// <param name="Value">The address, the path of the file, the code of the script or the command that it is about, if
/// any; null for a script whose stream cannot be read.</param>
/// <param name="Target">The index of the page that it goes to, or null: of this document, or for <c>"GoToR"</c> of
/// the other file.</param>
/// <param name="Dictionary">Its dictionary in the file.</param>
public sealed record PdfActionInfo(string Place, string Trigger, string Kind, int? Page, string? Name, string? Value, int? Target,
    PdfDictionary Dictionary);
