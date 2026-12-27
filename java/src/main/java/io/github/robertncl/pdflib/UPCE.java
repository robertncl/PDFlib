package io.github.robertncl.pdflib;

/** A UPC-E barcode, the short form of a UPC-A number with enough zeros. */
public final class UPCE extends RetailBarcode {

    /**
     * Which of the six digits are in number set B with number system 0, by the check digit; with
     * number system 1, A and B change places.
     */
    private static final String[] SETS = {
        "BBBAAA", "BBABAA", "BBAABA", "BBAAAB", "BABBAA", "BAABBA", "BAAABB", "BABABA", "BABAAB", "BAABAB"};

    /**
     * A UPC-E barcode of the 6 digits of the short form (number system 0), 7 with the number system
     * before them, 8 with the check digit as well, or a UPC-A number of 11 or 12 digits that has a
     * short form.
     */
    public UPCE(String data) {
        this(data, null);
    }

    /** The same with an add-on symbol of two or five digits. */
    public UPCE(String data, String addon) {
        super(number(data), addon);
        String digits = getDigits();
        String sets = SETS[digits.charAt(7) - '0'];
        add("111", GUARD);
        for (int i = 1; i < 7; i++) {
            digit(digits.charAt(i), (sets.charAt(i - 1) == 'B') == (digits.charAt(0) == '0') ? 'B' : 'A', NORMAL);
        }
        add("111111", GUARD);
        addPiece(digits.substring(0, 1), -5, 7, false);
        addPiece(digits.substring(1, 7), 24, 42, false);
        addPiece(digits.substring(7), 56, 7, false);
        finish();
    }

    /** The number system, the six digits and the check digit. */
    private static String number(String data) {
        checkDigits(data, "UPC-E");
        int n = data.length();
        if (n == 11 || n == 12) {
            String number = complete(data, 12, "UPC-A");
            String brief = shortened(number.substring(0, 11));
            if (brief == null) {
                throw new IllegalArgumentException("the UPC-A number " + number + " has no UPC-E form");
            }
            return brief + number.charAt(11);
        }
        if (n < 6 || n > 8) {
            throw new IllegalArgumentException("UPC-E needs 6, 7 or 8 digits, or a UPC-A number");
        }
        String brief = n == 6 ? "0" + data : data.substring(0, 7);
        if (brief.charAt(0) > '1') {
            throw new IllegalArgumentException("UPC-E has the number systems 0 and 1 only");
        }
        char check = gs1CheckDigit(expanded(brief));
        if (n == 8 && data.charAt(7) != check) {
            throw new IllegalArgumentException("the check digit of " + data + " should be " + check);
        }
        return brief + check;
    }

    /** The 11 digits of the UPC-A number that a UPC-E number of 7 digits stands for. */
    static String expanded(String brief) {
        String system = brief.substring(0, 1);
        String d = brief.substring(1);
        char last = d.charAt(5);
        if (last <= '2') {
            return system + d.substring(0, 2) + last + "0000" + d.substring(2, 5);
        }
        if (last == '3') {
            return system + d.substring(0, 3) + "00000" + d.substring(3, 5);
        }
        if (last == '4') {
            return system + d.substring(0, 4) + "00000" + d.charAt(4);
        }
        return system + d.substring(0, 5) + "0000" + last;
    }

    /** The UPC-E number of 7 digits that stands for a UPC-A number, or null. */
    private static String shortened(String number) {
        if (number.charAt(0) > '1') {
            return null;
        }
        String n = number.substring(1);
        String[] tries = {
            n.substring(0, 2) + n.substring(7) + n.charAt(2), n.substring(0, 3) + n.substring(8) + "3",
            n.substring(0, 4) + n.substring(9) + "4", n.substring(0, 5) + n.charAt(9)};
        for (String d : tries) {
            if (expanded(number.charAt(0) + d).equals(number)) {
                return number.charAt(0) + d;
            }
        }
        return null;
    }
}
