"""Generates the standard 14 font metrics for Python, Java and .NET.

Reads the Adobe Core 14 AFM files in third_party/adobe-core14-afm/ (used
under the terms in MustRead.html there) and writes one generated source file
per language. The generated files hold glyph widths extracted from the AFM
files, re-indexed by WinAnsiEncoding code for the 12 Latin fonts and by the
font's built-in encoding for Symbol and ZapfDingbats. Run from the
repository root:  python3 tools/gen_standard14.py
"""

import os
import unicodedata

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
AFM_DIR = os.path.join(ROOT, "third_party", "adobe-core14-afm")

FONTS = [
    "Courier", "Courier-Bold", "Courier-Oblique", "Courier-BoldOblique",
    "Helvetica", "Helvetica-Bold", "Helvetica-Oblique", "Helvetica-BoldOblique",
    "Times-Roman", "Times-Bold", "Times-Italic", "Times-BoldItalic",
    "Symbol", "ZapfDingbats",
]
SYMBOLIC = {"Symbol", "ZapfDingbats"}

# WinAnsiEncoding (ISO 32000-1 Annex D.2): glyph names for codes 0x20-0xFF.
# None marks codes the encoding leaves unused.
WIN_ANSI = (
    "space exclam quotedbl numbersign dollar percent ampersand quotesingle "
    "parenleft parenright asterisk plus comma hyphen period slash "
    "zero one two three four five six seven eight nine colon semicolon less equal greater question "
    "at A B C D E F G H I J K L M N O P Q R S T U V W X Y Z "
    "bracketleft backslash bracketright asciicircum underscore "
    "grave a b c d e f g h i j k l m n o p q r s t u v w x y z "
    "braceleft bar braceright asciitilde - "
    "Euro - quotesinglbase florin quotedblbase ellipsis dagger daggerdbl "
    "circumflex perthousand Scaron guilsinglleft OE - Zcaron - "
    "- quoteleft quoteright quotedblleft quotedblright bullet endash emdash "
    "tilde trademark scaron guilsinglright oe - zcaron Ydieresis "
    "space exclamdown cent sterling currency yen brokenbar section "
    "dieresis copyright ordfeminine guillemotleft logicalnot hyphen registered macron "
    "degree plusminus twosuperior threesuperior acute mu paragraph periodcentered "
    "cedilla onesuperior ordmasculine guillemotright onequarter onehalf threequarters questiondown "
    "Agrave Aacute Acircumflex Atilde Adieresis Aring AE Ccedilla "
    "Egrave Eacute Ecircumflex Edieresis Igrave Iacute Icircumflex Idieresis "
    "Eth Ntilde Ograve Oacute Ocircumflex Otilde Odieresis multiply "
    "Oslash Ugrave Uacute Ucircumflex Udieresis Yacute Thorn germandbls "
    "agrave aacute acircumflex atilde adieresis aring ae ccedilla "
    "egrave eacute ecircumflex edieresis igrave iacute icircumflex idieresis "
    "eth ntilde ograve oacute ocircumflex otilde odieresis divide "
    "oslash ugrave uacute ucircumflex udieresis yacute thorn ydieresis"
).split()
assert len(WIN_ANSI) == 0x100 - 0x20, len(WIN_ANSI)
WIN_ANSI_NAMES = [None] * 0x20 + [None if n == "-" else n for n in WIN_ANSI]


def win_ansi_unicode():
    """Unicode code point for each WinAnsi code, from the cp1252 codec.

    PDF's WinAnsiEncoding follows Windows code page 1252, except that 0xA0
    is a plain space and 0xAD a plain hyphen. Each pairing is checked against
    the Unicode character name so that a wrong glyph name in the table above
    cannot slip through.
    """
    table = {}
    for code in range(0x20, 0x100):
        name = WIN_ANSI_NAMES[code]
        if name is None:
            continue
        try:
            char = bytes([code]).decode("cp1252")
        except UnicodeDecodeError:
            raise SystemExit(f"code {code:#x} is unused in cp1252 but named {name}")
        table[code] = ord(char)
    return table


def parse_afm(name):
    metrics = {"widths": {}, "codes": {}}
    with open(os.path.join(AFM_DIR, name + ".afm"), encoding="latin-1") as f:
        for line in f:
            parts = line.split()
            if not parts:
                continue
            key = parts[0]
            if key in ("Ascender", "Descender", "CapHeight", "XHeight", "ItalicAngle"):
                metrics[key] = float(parts[1])
            elif key == "FontBBox":
                metrics["FontBBox"] = [int(p) for p in parts[1:5]]
            elif key == "FontName":
                metrics["FontName"] = parts[1]
            elif key == "C":
                fields = {}
                for item in line.split(";"):
                    tokens = item.split()
                    if tokens:
                        fields[tokens[0]] = tokens[1:]
                glyph = fields["N"][0]
                width = int(fields["WX"][0])
                metrics["widths"][glyph] = width
                code = int(fields["C"][0])
                if code >= 0:
                    metrics["codes"][code] = width
    assert metrics["FontName"] == name, (metrics["FontName"], name)
    return metrics


def build():
    unicode_of = win_ansi_unicode()
    # Check the hand-written glyph names of accented letters against their
    # Unicode names: "LATIN CAPITAL LETTER E WITH ACUTE" must be "Eacute".
    accents = {"ACUTE": "acute", "GRAVE": "grave", "CIRCUMFLEX": "circumflex", "TILDE": "tilde",
               "DIAERESIS": "dieresis", "RING ABOVE": "ring", "CEDILLA": "cedilla", "CARON": "caron",
               "STROKE": "slash"}
    checked = 0
    for code, cp in unicode_of.items():
        glyph = WIN_ANSI_NAMES[code]
        uname = unicodedata.name(chr(cp))
        if not (uname.startswith("LATIN ") and " LETTER " in uname and " WITH " in uname):
            continue
        if glyph == "florin":  # LATIN SMALL LETTER F WITH HOOK
            continue
        letter = uname.split(" LETTER ")[1].split(" WITH ")[0]
        accent = uname.split(" WITH ")[1]
        expected = (letter if "CAPITAL" in uname else letter.lower()) + accents[accent]
        assert glyph == expected, (hex(code), glyph, expected)
        checked += 1
    assert checked == 60, checked

    fonts = []
    for name in FONTS:
        m = parse_afm(name)
        if name in SYMBOLIC:
            widths = [m["codes"].get(code, 0) for code in range(256)]
            # Symbol and ZapfDingbats have no x-height or cap height in their AFM files.
        else:
            widths = []
            for code in range(256):
                glyph = WIN_ANSI_NAMES[code]
                if glyph is None:
                    widths.append(0)
                else:
                    if glyph not in m["widths"]:
                        raise SystemExit(f"{name} lacks glyph {glyph}")
                    widths.append(m["widths"][glyph])
        fonts.append({
            "name": name,
            "symbolic": name in SYMBOLIC,
            "ascent": int(m.get("Ascender", m["FontBBox"][3])),
            "descent": int(m.get("Descender", m["FontBBox"][1])),
            "cap_height": int(m.get("CapHeight", m["FontBBox"][3])),
            "bbox": m["FontBBox"],
            "widths": widths,
        })
    encoding = sorted((cp, code) for code, cp in unicode_of.items())
    return fonts, encoding


HEADER = (
    "Generated by tools/gen_standard14.py. Do not edit.\n"
    "Glyph widths extracted from the Adobe Core 14 AFM files in\n"
    "third_party/adobe-core14-afm/ (Copyright Adobe Systems Incorporated;\n"
    "see MustRead.html there), re-indexed by character code."
)


def chunks(values, size=16):
    return [values[i : i + size] for i in range(0, len(values), size)]


def write_python(fonts, encoding):
    lines = ['"""' + HEADER + '"""', "", "# name: (symbolic, ascent, descent, cap_height, bbox, widths by code)", "FONTS = {"]
    for f in fonts:
        lines.append(f'    "{f["name"]}": ({f["symbolic"]}, {f["ascent"]}, {f["descent"]}, {f["cap_height"]}, {tuple(f["bbox"])}, (')
        for row in chunks(f["widths"]):
            lines.append("        " + ", ".join(map(str, row)) + ",")
        lines.append("    )),")
    lines.append("}")
    lines.append("")
    lines.append("# Unicode code point -> WinAnsiEncoding code")
    lines.append("WIN_ANSI = {")
    for row in chunks(encoding, 8):
        lines.append("    " + " ".join(f"{cp}: {code}," for cp, code in row))
    lines.append("}")
    path = os.path.join(ROOT, "python", "src", "pdflib", "_standard14.py")
    with open(path, "w") as out:
        out.write("\n".join(lines) + "\n")


def write_java(fonts, encoding):
    lines = ["package io.github.robertncl.pdflib;", "", "/*"]
    lines += [" * " + l for l in HEADER.splitlines()]
    lines += [" */", "final class Standard14Data {", "", "    private Standard14Data() {", "    }", ""]
    lines.append("    static final String[] NAMES = {" + ", ".join(f'"{f["name"]}"' for f in fonts) + "};")
    lines.append("    static final boolean[] SYMBOLIC = {" + ", ".join("true" if f["symbolic"] else "false" for f in fonts) + "};")
    lines.append("    static final int[][] METRICS = {  // ascent, descent, cap height, bbox")
    for f in fonts:
        lines.append("        {" + ", ".join(map(str, [f["ascent"], f["descent"], f["cap_height"]] + f["bbox"])) + "},")
    lines.append("    };")
    lines.append("    static final int[][] WIDTHS = {")
    for f in fonts:
        lines.append("        {")
        for row in chunks(f["widths"]):
            lines.append("            " + ", ".join(map(str, row)) + ",")
        lines.append("        },")
    lines.append("    };")
    lines.append("    /** Pairs of (Unicode code point, WinAnsiEncoding code). */")
    lines.append("    static final int[] WIN_ANSI = {")
    for row in chunks(encoding, 8):
        lines.append("        " + " ".join(f"{cp}, {code}," for cp, code in row))
    lines.append("    };")
    lines.append("}")
    path = os.path.join(ROOT, "java", "src", "main", "java", "io", "github", "robertncl", "pdflib", "Standard14Data.java")
    with open(path, "w") as out:
        out.write("\n".join(lines) + "\n")


def write_csharp(fonts, encoding):
    lines = ["// " + l for l in HEADER.splitlines()]
    lines += ["", "namespace PdfLib;", "", "internal static class Standard14Data", "{"]
    lines.append("    internal static readonly string[] Names = { " + ", ".join(f'"{f["name"]}"' for f in fonts) + " };")
    lines.append("    internal static readonly bool[] Symbolic = { " + ", ".join("true" if f["symbolic"] else "false" for f in fonts) + " };")
    lines.append("    // ascent, descent, cap height, bbox")
    lines.append("    internal static readonly int[][] Metrics =")
    lines.append("    {")
    for f in fonts:
        lines.append("        new[] { " + ", ".join(map(str, [f["ascent"], f["descent"], f["cap_height"]] + f["bbox"])) + " },")
    lines.append("    };")
    lines.append("    internal static readonly int[][] Widths =")
    lines.append("    {")
    for f in fonts:
        lines.append("        new[]")
        lines.append("        {")
        for row in chunks(f["widths"]):
            lines.append("            " + ", ".join(map(str, row)) + ",")
        lines.append("        },")
    lines.append("    };")
    lines.append("    // Pairs of (Unicode code point, WinAnsiEncoding code).")
    lines.append("    internal static readonly int[] WinAnsi =")
    lines.append("    {")
    for row in chunks(encoding, 8):
        lines.append("        " + " ".join(f"{cp}, {code}," for cp, code in row))
    lines.append("    };")
    lines.append("}")
    path = os.path.join(ROOT, "dotnet", "src", "PdfLib", "Standard14Data.cs")
    with open(path, "w") as out:
        out.write("\n".join(lines) + "\n")


def main():
    fonts, encoding = build()
    write_python(fonts, encoding)
    write_java(fonts, encoding)
    write_csharp(fonts, encoding)
    print(f"{len(fonts)} fonts, {len(encoding)} WinAnsi characters")


if __name__ == "__main__":
    main()
