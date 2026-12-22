package io.github.robertncl.pdflib;

/** What a {@link StructureElement} holds: an element, marked content or an object such as an annotation. */
public sealed interface StructureKid permits StructureElement, StructureContent, StructureObject {
}
