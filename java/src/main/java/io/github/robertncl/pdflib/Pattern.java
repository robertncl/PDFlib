package io.github.robertncl.pdflib;

/**
 * What a shape can be stroked or filled with in place of a color (ISO 32000-1, 8.7): a
 * {@link TilingPattern} or a gradient. Its coordinates are those in force where it is used, like
 * the shape's. Use it with {@link ShapeStyle#strokePattern} and {@link ShapeStyle#fillPattern}.
 */
public sealed interface Pattern permits Gradient, TilingPattern {
}
