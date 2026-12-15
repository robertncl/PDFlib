package io.github.robertncl.pdflib;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CodingErrorAction;
import java.util.Map;

/**
 * Predefined CJK CMaps (ISO 32000-1 9.7.5.2, Table 118) for text extraction. A composite font may
 * name a predefined CMap as its Encoding instead of embedding one. The codes in its strings are
 * then text in a known character encoding: Unicode (UTF-16, UTF-8, UTF-32), Shift-JIS, EUC-JP,
 * GBK, GB 18030, Big Five or Korean (UHC). Without a ToUnicode map, extraction splits the codes by
 * that encoding's byte structure and decodes them with Java's charsets, so no CMap data has to
 * ship with the library. CMaps whose codes are the 7-bit forms of JIS X 0208, GB 2312 or KS X 1001
 * (such as {@code H}, {@code GB-H} and {@code KSC-H}) are read as their EUC forms. What this does
 * not give is the CID of each code: glyph widths then fall back to the font's default width.
 */
final class Cjk {

    private static final Map<String, String> CHARSETS = Map.ofEntries(
            Map.entry("utf16", "UTF-16BE"), Map.entry("utf8", "UTF-8"), Map.entry("utf32", "UTF-32BE"),
            Map.entry("sjis", "windows-31j"), Map.entry("eucjp", "EUC-JP"), Map.entry("gbk", "GBK"),
            Map.entry("gb18030", "GB18030"), Map.entry("big5", "Big5"), Map.entry("big5hkscs", "Big5-HKSCS"),
            Map.entry("uhc", "x-windows-949"), Map.entry("jis", "EUC-JP"), Map.entry("gb", "GBK"),
            Map.entry("ksc", "x-windows-949"));

    private Cjk() {
    }

    /** The encoding of the codes of the predefined CMap {@code name}, or null if unknown. */
    static String kind(String name) {
        String base;
        if (name.endsWith("-H") || name.endsWith("-V")) {
            base = name.substring(0, name.length() - 2);
        } else if (name.equals("H") || name.equals("V")) {
            base = "";
        } else {
            return null;
        }
        if (base.startsWith("Uni")) {
            if (base.contains("UTF16") || base.contains("UCS2")) {
                return "utf16";
            }
            if (base.contains("UTF8")) {
                return "utf8";
            }
            return base.contains("UTF32") ? "utf32" : null;
        }
        if (base.contains("RKSJ")) {
            return "sjis";
        }
        if (base.equals("EUC")) {
            return "eucjp";
        }
        if (base.isEmpty() || base.equals("Ext") || base.equals("Add") || base.equals("NWP")) {
            return "jis";
        }
        if (base.startsWith("GBK2K")) {
            return "gb18030";
        }
        if (base.startsWith("GBK") || base.startsWith("GBpc-EUC") || base.startsWith("GB-EUC")) {
            return "gbk";
        }
        if (base.equals("GB")) {
            return "gb";
        }
        if (base.startsWith("HKscs")) {
            return "big5hkscs";
        }
        if (base.startsWith("B5") || base.startsWith("ETen") || base.startsWith("ETHK")) {
            return "big5";
        }
        if (base.equals("KSC-EUC") || base.equals("KSCpc-EUC") || base.equals("KSCms-UHC")
                || base.equals("KSCms-UHC-HW")) {
            return "uhc";
        }
        return base.equals("KSC") ? "ksc" : null;
    }

    /** The length of the code at {@code pos}, by the byte structure of encoding {@code kind}. */
    static int codeLength(String kind, byte[] data, int pos) {
        int b = data[pos] & 0xFF;
        switch (kind) {
            case "jis", "gb", "ksc":
                return 2;
            case "utf16":
                return b >= 0xD8 && b <= 0xDB ? 4 : 2;
            case "utf32":
                return 4;
            case "utf8":
                return b < 0xC0 ? 1 : b < 0xE0 ? 2 : b < 0xF0 ? 3 : 4;
            case "sjis":
                return (b >= 0x81 && b <= 0x9F) || (b >= 0xE0 && b <= 0xFC) ? 2 : 1;
            case "eucjp":
                return b == 0x8F ? 3 : b == 0x8E || (b >= 0xA1 && b <= 0xFE) ? 2 : 1;
            case "gb18030":
                if (b >= 0x81 && b <= 0xFE) {
                    return pos + 1 < data.length && (data[pos + 1] & 0xFF) >= 0x30 && (data[pos + 1] & 0xFF) <= 0x39
                            ? 4 : 2;
                }
                return 1;
            default: // gbk, big5, uhc
                return b >= 0x81 && b <= 0xFE ? 2 : 1;
        }
    }

    /** The text of one code; U+FFFD if the charset cannot decode it. */
    static String decode(String kind, byte[] code) {
        byte[] bytes = code.clone();
        if (kind.equals("jis") || kind.equals("gb") || kind.equals("ksc")) {
            for (int i = 0; i < bytes.length; i++) {
                bytes[i] |= (byte) 0x80; // the 7-bit form to EUC
            }
        }
        try {
            return Charset.forName(CHARSETS.get(kind)).newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes)).toString();
        } catch (CharacterCodingException | IllegalArgumentException e) {
            return "�";
        }
    }
}
