package io.github.robertncl.pdflib;

import java.util.List;

/** A POSTNET barcode of a ZIP Code (5 digits), ZIP+4 (9) or delivery point (11). */
public final class POSTNET extends PostalBarcode {

    /** A barcode of {@code data}, to which the check digit is added, or checked if it is given. */
    public POSTNET(String data) {
        super(data, "POSTNET", List.of(5, 9, 11), '1');
    }
}
