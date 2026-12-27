package io.github.robertncl.pdflib;

/** A Code 39 barcode (ISO/IEC 16388): digits, capital letters, spaces and {@code - . $ / + %}. */
public final class Code39 extends LinearBarcode {

    private static final String CHARACTERS = "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZ-. $/+%";
    /** The nine elements of each character, bar first: 1 is wide (ISO/IEC 16388, table 1). */
    private static final String[] PATTERNS = {
        "000110100", "100100001", "001100001", "101100000", "000110001", "100110000", "001110000", "000100101",
        "100100100", "001100100", "100001001", "001001001", "101001000", "000011001", "100011000", "001011000",
        "000001101", "100001100", "001001100", "000011100", "100000011", "001000011", "101000010", "000010011",
        "100010010", "001010010", "000000111", "100000110", "001000110", "000010110", "110000001", "011000001",
        "111000000", "010010001", "110010000", "011010000", "010000101", "110000100", "011000100", "010101000",
        "010100010", "010001010", "000101010",
    };
    private static final String STAR = "010010100"; // the start and stop character

    private final String text;

    /** A Code 39 barcode without a check character, its wide elements 3 modules wide. */
    public Code39(String data) {
        this(data, false, false, 3);
    }

    /**
     * A Code 39 barcode.
     *
     * @param fullAscii allow any ASCII character: the others are encoded as two characters, and the
     *     reader must be set to expect that
     * @param checkCharacter add a check character (modulo 43)
     * @param wide the width of the wide elements in modules, 2 or 3
     */
    public Code39(String data, boolean fullAscii, boolean checkCharacter, int wide) {
        checkText(data, "Code 39");
        checkWide(wide);
        StringBuilder encoded = new StringBuilder();
        for (int i = 0; i < data.length(); i++) {
            char c = data.charAt(i);
            if (!fullAscii && CHARACTERS.indexOf(c) < 0) {
                throw new IllegalArgumentException(
                        "Code 39 encodes digits, capital letters, spaces and - . $ / + % only");
            }
            if (c > 127) {
                throw new IllegalArgumentException("full ASCII Code 39 encodes ASCII characters only");
            }
            encoded.append(fullAscii ? fullAscii(c) : String.valueOf(c));
        }
        text = data;
        addElements(STAR, wide);
        int sum = 0;
        for (int i = 0; i < encoded.length(); i++) {
            int value = CHARACTERS.indexOf(encoded.charAt(i));
            sum += value;
            add("1", NORMAL);
            addElements(PATTERNS[value], wide);
        }
        if (checkCharacter) {
            add("1", NORMAL);
            addElements(PATTERNS[sum % 43], wide);
        }
        add("1", NORMAL);
        addElements(STAR, wide);
        caption(text);
    }

    @Override
    public String getText() {
        return text;
    }

    /** The one or two characters that stand for an ASCII character in full ASCII Code 39 (ISO/IEC 16388, annex A). */
    private static String fullAscii(char c) {
        if (CHARACTERS.indexOf(c) >= 0 && "$%/+".indexOf(c) < 0) {
            return String.valueOf(c);
        }
        if (c >= 'a' && c <= 'z') {
            return "+" + (char) (c - 32);
        }
        if (c >= 1 && c <= 26) {
            return "$" + (char) (c + 64);
        }
        if (c >= 33 && c <= 47) {
            return "/" + (char) (c + 32);
        }
        return switch (c) {
            case ':' -> "/Z";
            case 0 -> "%U";
            case '@' -> "%V";
            case '`' -> "%W";
            default -> "%" + (char) (c <= 31 ? c - 27 + 'A' : c <= 63 ? c - 59 + 'F' : c <= 95 ? c - 91 + 'K' : c - 123 + 'P');
        };
    }
}
