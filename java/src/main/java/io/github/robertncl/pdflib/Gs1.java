package io.github.robertncl.pdflib;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** GS1 element strings: application identifiers and their values. */
final class Gs1 {

    /** An identifier with its value, and whether nothing need separate it from the next. */
    record Element(String text, boolean last) {
    }

    private static final Pattern IDENTIFIER = Pattern.compile("\\(([0-9]{2,4})\\)");
    private static final String CHARACTERS =
            "!\"%&'()*+,-./0123456789:;<=>?ABCDEFGHIJKLMNOPQRSTUVWXYZ_abcdefghijklmnopqrstuvwxyz";

    private Gs1() {
    }

    /**
     * The length of application identifier and value together where it is fixed, by the first two
     * digits (GS1 General Specifications, "Element strings with predefined length"), or 0. The
     * others end with FNC1.
     */
    private static int length(String identifier) {
        int first = Integer.parseInt(identifier.substring(0, 2));
        if (first >= 11 && first <= 19) {
            return 8;
        }
        if (first >= 31 && first <= 36) {
            return 10;
        }
        return switch (first) {
            case 0 -> 20;
            case 1, 2, 3, 41 -> 16;
            case 4 -> 18;
            case 20 -> 4;
            default -> 0;
        };
    }

    /** The element strings of GS1 data, without the parentheses. */
    static List<Element> elements(String data) {
        if (data == null) {
            throw new IllegalArgumentException("GS1 data is a string");
        }
        if (data.length() > 10000) {
            throw new IllegalArgumentException("GS1 data is limited to 10,000 characters");
        }
        Matcher m = IDENTIFIER.matcher(data);
        if (!m.find() || m.start() != 0) {
            throw new IllegalArgumentException(
                    "GS1 data starts with an application identifier in parentheses, such as \"(01)\"");
        }
        List<Element> elements = new ArrayList<>();
        boolean more = true;
        while (more) {
            String identifier = m.group(1);
            int start = m.end();
            more = m.find();
            String value = data.substring(start, more ? m.start() : data.length());
            elements.add(element(identifier, value, !more));
        }
        return elements;
    }

    private static Element element(String identifier, String value, boolean last) {
        if (value.isEmpty()) {
            throw new IllegalArgumentException("the application identifier (" + identifier + ") has no value");
        }
        for (int i = 0; i < value.length(); i++) {
            if (CHARACTERS.indexOf(value.charAt(i)) < 0) {
                throw new IllegalArgumentException(
                        "the value of (" + identifier + ") has a character that GS1 does not allow");
            }
        }
        int length = length(identifier);
        if (length > 0) {
            if (identifier.length() + value.length() != length || !LinearBarcode.isDigits(value)) {
                throw new IllegalArgumentException(
                        "the value of (" + identifier + ") needs " + (length - identifier.length()) + " digits");
            }
            if (identifier.equals("00") || identifier.equals("01") || identifier.equals("02")) {
                char check = LinearBarcode.gs1CheckDigit(value.substring(0, value.length() - 1));
                if (value.charAt(value.length() - 1) != check) {
                    throw new IllegalArgumentException("the check digit of (" + identifier + ") should be " + check);
                }
            }
        }
        return new Element(identifier + value, length > 0 || last);
    }
}
