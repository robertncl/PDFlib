package io.github.robertncl.pdflib;

/**
 * An action of a file, as {@link PdfReader#getActions()} lists it.
 *
 * @param place what has it: {@code "document"}, {@code "script"} (a script of the document, run when it opens),
 *     {@code "page"}, {@code "annotation"} (such as a link), {@code "field"} or {@code "bookmark"}
 * @param trigger what makes it happen: {@code "open"}, {@code "click"}, or another event, such as {@code "close"},
 *     {@code "keystroke"} or {@code "will_print"}
 * @param kind its type, as the file has it: {@code "URI"}, {@code "GoTo"}, {@code "JavaScript"}, {@code "Launch"}...
 * @param page the index of the page that it is on, or null
 * @param name the full name of the field, the title of the bookmark or the name of the script; else null
 * @param value the address, the path of the file, the code of the script or the command that it is about, if any;
 *     null for a script whose stream cannot be read
 * @param target the index of the page that it goes to, or null: of this document, or for {@code "GoToR"} of the
 *     other file
 * @param dictionary its dictionary in the file
 */
public record ActionInfo(String place, String trigger, String kind, Integer page, String name, String value, Integer target,
        PdfDictionary dictionary) {
}
