package io.github.robertncl.pdflib;

/**
 * A file embedded in a document (ISO 32000-1, 7.11.4).
 *
 * @param name the file's name
 * @param data its contents
 * @param mimeType its MIME type, such as {@code text/csv}, or null if the file gives none
 * @param description its description, or null
 * @param relationship how it relates to the document ({@code AFRelationship}), or null
 */
public record Attachment(String name, byte[] data, String mimeType, String description, String relationship) {
}
