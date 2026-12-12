package io.github.robertncl.pdflib;

import java.io.ByteArrayOutputStream;

/** A reference to an indirect object (7.3.10), written {@code n g R}. */
public final class PdfReference extends PdfObject {

    private final int number;
    private final int generation;

    public PdfReference(int number) {
        this(number, 0);
    }

    public PdfReference(int number, int generation) {
        if (number < 1) {
            throw new IllegalArgumentException("object numbers start at 1");
        }
        if (generation < 0 || generation > 65535) {
            throw new IllegalArgumentException("generation must be between 0 and 65535");
        }
        this.number = number;
        this.generation = generation;
    }

    public int getNumber() {
        return number;
    }

    public int getGeneration() {
        return generation;
    }

    @Override
    public void writeTo(ByteArrayOutputStream out) {
        writeAscii(out, number + " " + generation + " R");
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof PdfReference
                && ((PdfReference) other).number == number
                && ((PdfReference) other).generation == generation;
    }

    @Override
    public int hashCode() {
        return number * 31 + generation;
    }

    @Override
    public String toString() {
        return number + " " + generation + " R";
    }
}
