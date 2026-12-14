package io.github.robertncl.pdflib;

import java.util.List;

/**
 * A field of a document's interactive form (ISO 32000-1:2008, 12.7.3); see
 * {@link PdfReader#getFields()}.
 *
 * @param name the full name, its parts joined by periods
 * @param kind {@code "text"}, {@code "checkbox"}, {@code "radio"}, {@code "button"} (a push
 *     button), {@code "combo"}, {@code "list"}, {@code "signature"}, or {@code ""} if the file does
 *     not say
 * @param value the text, the chosen option, or the name of a button's state ({@code "Off"} when not
 *     checked); null if it has none
 * @param values every chosen option of a list box that allows several; otherwise the value alone
 * @param options a choice field's options (their export values), or the "on" states of check
 *     boxes and radio buttons
 * @param flags the field flags (Ff)
 * @param widgets where the field is shown
 * @param dictionary the field dictionary
 */
public record FormField(String name, String kind, String value, List<String> values, List<String> options,
        int flags, List<FieldWidget> widgets, PdfDictionary dictionary) {

    public boolean isReadOnly() {
        return (flags & 1) != 0;
    }

    public boolean isRequired() {
        return (flags & 2) != 0;
    }
}
