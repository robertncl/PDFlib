package io.github.robertncl.pdflib;

import java.util.List;

/** A PLANET barcode of 11 or 13 digits, for tracking mail. */
public final class PLANET extends PostalBarcode {

    /** A barcode of {@code data}, to which the check digit is added, or checked if it is given. */
    public PLANET(String data) {
        super(data, "PLANET", List.of(11, 13), '0');
    }
}
