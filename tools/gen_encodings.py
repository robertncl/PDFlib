"""Generates the text-extraction encoding tables for Python, Java and .NET.

Text extraction turns character codes back into Unicode. For a simple font
without a ToUnicode map, the code gives a glyph name through the font's
encoding (ISO 32000-1, 9.6.6 and Annex D), and the glyph name gives the
character. This script writes the base encodings StandardEncoding, WinAnsiEncoding and MacRomanEncoding, and
the built-in encodings of the Symbol and ZapfDingbats fonts, as code -> Unicode
tables. gen_glyph_names.py takes the names used here into the table of all names.
It also writes the glyph names that font programs give by number: the standard
strings of CFF, and the standard Macintosh order of TrueType.

Sources: glyph names and codes from the Adobe Core 14 AFM files in
third_party/adobe-core14-afm/ (StandardEncoding is the built-in encoding of
the Latin fonts; Symbol's and ZapfDingbats' from their own files), the WinAnsi
glyph names in gen_standard14.py, the names of dingbats from the list in
third_party/adobe-glyph-list/, Python's cp1252 and mac_roman codecs for the code
pages, and Python's unicodedata for checking. Accented Latin letters are derived
from their Unicode names and looked up, so a typo cannot produce a wrong
character. Run from the repository root:  python3 tools/gen_encodings.py
"""

import os
import sys
import unicodedata

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import gen_standard14  # noqa: E402

ROOT = gen_standard14.ROOT
AFM_DIR = gen_standard14.AFM_DIR
LISTS = os.path.join(ROOT, "third_party", "adobe-glyph-list")

# Names that are not "letter + accent" and not in WinAnsi, with their code points.
SYMBOLS = {
    "fi": 0xFB01, "fl": 0xFB02, "dotlessi": 0x0131, "Lslash": 0x0141, "lslash": 0x0142,
    "breve": 0x02D8, "caron": 0x02C7, "dotaccent": 0x02D9, "hungarumlaut": 0x02DD,
    "ogonek": 0x02DB, "ring": 0x02DA, "fraction": 0x2044, "minus": 0x2212,
    "commaaccent": 0x0326, "Dcroat": 0x0110, "dcroat": 0x0111, "Idotaccent": 0x0130,
    "notequal": 0x2260, "infinity": 0x221E, "lessequal": 0x2264, "greaterequal": 0x2265,
    "partialdiff": 0x2202, "summation": 0x2211, "product": 0x220F, "integral": 0x222B,
    "radical": 0x221A, "approxequal": 0x2248, "Delta": 0x2206, "Omega": 0x03A9,
    "lozenge": 0x25CA, "apple": 0xF8FF,
    # Symbol font
    "universal": 0x2200, "existential": 0x2203, "suchthat": 0x220B, "asteriskmath": 0x2217,
    "congruent": 0x2245, "therefore": 0x2234, "perpendicular": 0x22A5, "similar": 0x223C,
    "minute": 0x2032, "second": 0x2033, "club": 0x2663, "diamond": 0x2666, "heart": 0x2665,
    "spade": 0x2660, "arrowboth": 0x2194, "arrowleft": 0x2190, "arrowup": 0x2191,
    "arrowright": 0x2192, "arrowdown": 0x2193, "proportional": 0x221D, "equivalence": 0x2261,
    "aleph": 0x2135, "Ifraktur": 0x2111, "Rfraktur": 0x211C, "weierstrass": 0x2118,
    "circlemultiply": 0x2297, "circleplus": 0x2295, "emptyset": 0x2205, "intersection": 0x2229,
    "union": 0x222A, "propersuperset": 0x2283, "reflexsuperset": 0x2287, "notsubset": 0x2284,
    "propersubset": 0x2282, "reflexsubset": 0x2286, "element": 0x2208, "notelement": 0x2209,
    "angle": 0x2220, "gradient": 0x2207, "dotmath": 0x22C5, "logicaland": 0x2227,
    "logicalor": 0x2228, "arrowdblboth": 0x21D4, "arrowdblleft": 0x21D0, "arrowdblup": 0x21D1,
    "arrowdblright": 0x21D2, "arrowdbldown": 0x21D3, "angleleft": 0x2329, "angleright": 0x232A,
    "carriagereturn": 0x21B5, "theta1": 0x03D1, "phi1": 0x03D5, "sigma1": 0x03C2,
    "omega1": 0x03D6, "Upsilon1": 0x03D2, "registerserif": 0x00AE, "copyrightserif": 0x00A9,
    "trademarkserif": 0x2122, "registersans": 0x00AE, "copyrightsans": 0x00A9,
    "trademarksans": 0x2122, "arrowvertex": 0x23D0, "arrowhorizex": 0x23AF,
    "radicalex": 0x203E,
    # The pieces of tall brackets and integrals.
    "parenlefttp": 0x239B, "parenleftex": 0x239C, "parenleftbt": 0x239D,
    "parenrighttp": 0x239E, "parenrightex": 0x239F, "parenrightbt": 0x23A0,
    "bracketlefttp": 0x23A1, "bracketleftex": 0x23A2, "bracketleftbt": 0x23A3,
    "bracketrighttp": 0x23A4, "bracketrightex": 0x23A5, "bracketrightbt": 0x23A6,
    "bracelefttp": 0x23A7, "braceleftmid": 0x23A8, "braceleftbt": 0x23A9, "braceex": 0x23AA,
    "bracerighttp": 0x23AB, "bracerightmid": 0x23AC, "bracerightbt": 0x23AD,
    "integraltp": 0x2320, "integralex": 0x23AE, "integralbt": 0x2321,
}

GREEK = ["Alpha", "Beta", "Gamma", "Epsilon", "Zeta", "Eta", "Theta", "Iota", "Kappa", "Lambda",
         "Mu", "Nu", "Xi", "Omicron", "Pi", "Rho", "Sigma", "Tau", "Upsilon", "Phi", "Chi", "Psi"]
GREEK_LOWER = [g.lower() for g in GREEK] + ["alpha", "delta", "omega"]

ACCENTS = {
    "acute": "ACUTE", "grave": "GRAVE", "circumflex": "CIRCUMFLEX", "tilde": "TILDE",
    "dieresis": "DIAERESIS", "ring": "RING ABOVE", "cedilla": "CEDILLA", "caron": "CARON",
    "macron": "MACRON", "breve": "BREVE", "ogonek": "OGONEK", "dotaccent": "DOT ABOVE",
    "hungarumlaut": "DOUBLE ACUTE", "slash": "STROKE",
}


# The standard strings of CFF (Adobe Technical Note 5176, appendix A) after those that StandardEncoding has:
# the other glyphs of the ISOAdobe charset, those of expert fonts, and words that are no glyph names.
CFF_STRINGS = """onesuperior logicalnot mu trademark Eth onehalf plusminus Thorn onequarter divide brokenbar degree
thorn threequarters twosuperior registered minus eth multiply threesuperior copyright
Aacute Acircumflex Adieresis Agrave Aring Atilde Ccedilla Eacute Ecircumflex Edieresis Egrave
Iacute Icircumflex Idieresis Igrave Ntilde Oacute Ocircumflex Odieresis Ograve Otilde Scaron
Uacute Ucircumflex Udieresis Ugrave Yacute Ydieresis Zcaron
aacute acircumflex adieresis agrave aring atilde ccedilla eacute ecircumflex edieresis egrave
iacute icircumflex idieresis igrave ntilde oacute ocircumflex odieresis ograve otilde scaron
uacute ucircumflex udieresis ugrave yacute ydieresis zcaron
exclamsmall Hungarumlautsmall dollaroldstyle dollarsuperior ampersandsmall Acutesmall
parenleftsuperior parenrightsuperior twodotenleader onedotenleader
zerooldstyle oneoldstyle twooldstyle threeoldstyle fouroldstyle fiveoldstyle sixoldstyle sevenoldstyle
eightoldstyle nineoldstyle commasuperior threequartersemdash periodsuperior questionsmall
asuperior bsuperior centsuperior dsuperior esuperior isuperior lsuperior msuperior nsuperior osuperior
rsuperior ssuperior tsuperior ff ffi ffl parenleftinferior parenrightinferior Circumflexsmall hyphensuperior
Gravesmall Asmall Bsmall Csmall Dsmall Esmall Fsmall Gsmall Hsmall Ismall Jsmall Ksmall Lsmall Msmall Nsmall
Osmall Psmall Qsmall Rsmall Ssmall Tsmall Usmall Vsmall Wsmall Xsmall Ysmall Zsmall
colonmonetary onefitted rupiah Tildesmall exclamdownsmall centoldstyle Lslashsmall Scaronsmall Zcaronsmall
Dieresissmall Brevesmall Caronsmall Dotaccentsmall Macronsmall figuredash hypheninferior Ogoneksmall Ringsmall
Cedillasmall questiondownsmall oneeighth threeeighths fiveeighths seveneighths onethird twothirds
zerosuperior foursuperior fivesuperior sixsuperior sevensuperior eightsuperior ninesuperior
zeroinferior oneinferior twoinferior threeinferior fourinferior fiveinferior sixinferior seveninferior
eightinferior nineinferior centinferior dollarinferior periodinferior commainferior
Agravesmall Aacutesmall Acircumflexsmall Atildesmall Adieresissmall Aringsmall AEsmall Ccedillasmall
Egravesmall Eacutesmall Ecircumflexsmall Edieresissmall Igravesmall Iacutesmall Icircumflexsmall Idieresissmall
Ethsmall Ntildesmall Ogravesmall Oacutesmall Ocircumflexsmall Otildesmall Odieresissmall OEsmall Oslashsmall
Ugravesmall Uacutesmall Ucircumflexsmall Udieresissmall Yacutesmall Thornsmall Ydieresissmall
001.000 001.001 001.002 001.003 Black Bold Book Light Medium Regular Roman Semibold""".split()

# The standard Macintosh glyph order (OpenType specification, 'post' table), without the letters and digits.
MAC_GLYPHS = """.notdef .null nonmarkingreturn space exclam quotedbl numbersign dollar percent ampersand quotesingle
parenleft parenright asterisk plus comma hyphen period slash zero one two three four five six seven eight nine
colon semicolon less equal greater question at A-Z bracketleft backslash bracketright asciicircum underscore grave
a-z braceleft bar braceright asciitilde Adieresis Aring Ccedilla Eacute Ntilde Odieresis Udieresis aacute agrave
acircumflex adieresis atilde aring ccedilla eacute egrave ecircumflex edieresis iacute igrave icircumflex idieresis
ntilde oacute ograve ocircumflex odieresis otilde uacute ugrave ucircumflex udieresis dagger degree cent sterling
section bullet paragraph germandbls registered copyright trademark acute dieresis notequal AE Oslash infinity
plusminus lessequal greaterequal yen mu partialdiff summation product pi integral ordfeminine ordmasculine Omega ae
oslash questiondown exclamdown logicalnot radical florin approxequal Delta guillemotleft guillemotright ellipsis
nonbreakingspace Agrave Atilde Otilde OE oe endash emdash quotedblleft quotedblright quoteleft quoteright divide
lozenge ydieresis Ydieresis fraction currency guilsinglleft guilsinglright fi fl daggerdbl periodcentered
quotesinglbase quotedblbase perthousand Acircumflex Ecircumflex Aacute Edieresis Egrave Iacute Icircumflex Idieresis
Igrave Oacute Ocircumflex apple Ograve Uacute Ucircumflex Ugrave dotlessi circumflex tilde macron breve dotaccent
ring cedilla hungarumlaut ogonek caron Lslash lslash Scaron scaron Zcaron zcaron brokenbar Eth eth Yacute yacute
Thorn thorn minus multiply onesuperior twosuperior threesuperior onehalf onequarter threequarters franc Gbreve
gbreve Idotaccent Scedilla scedilla Cacute cacute Ccaron ccaron dcroat""".split()


def afm_glyphs(name):
    """(code, glyph name) for every glyph in an AFM file; code -1 if unencoded."""
    glyphs = []
    with open(os.path.join(AFM_DIR, name + ".afm"), encoding="latin-1") as f:
        for line in f:
            if line.startswith("C "):
                fields = {t.split()[0]: t.split()[1:] for t in line.split(";") if t.split()}
                glyphs.append((int(fields["C"][0]), fields["N"][0]))
    return glyphs


def read_list(name):
    """Glyph name -> its characters, from one of Adobe's lists."""
    found = {}
    with open(os.path.join(LISTS, name), encoding="ascii") as f:
        for line in f:
            if not line.startswith("#"):
                glyph, points = line.strip().split(";")
                found[glyph] = "".join(chr(int(p, 16)) for p in points.split())
    return found


def accented(name):
    """'Abreve' -> U+0102, by looking up 'LATIN CAPITAL LETTER A WITH BREVE'."""
    if len(name) < 2:
        return None
    letter, accent = name[0], name[1:]
    if accent == "commaaccent":
        # Adobe's name for both the cedilla and the comma below (AGL).
        phrase = "COMMA BELOW" if letter in "Ss" else "CEDILLA"
    elif accent in ACCENTS:
        phrase = ACCENTS[accent]
    else:
        return None
    case = "CAPITAL" if letter.isupper() else "SMALL"
    try:
        return ord(unicodedata.lookup(f"LATIN {case} LETTER {letter.upper()} WITH {phrase}"))
    except KeyError:
        return None


def build():
    names = {}
    win = gen_standard14.win_ansi_unicode()
    for code, cp in win.items():
        names.setdefault(gen_standard14.WIN_ANSI_NAMES[code], cp)
    for name, cp in SYMBOLS.items():
        names.setdefault(name, cp)
    for g in GREEK:
        names.setdefault(g, ord(unicodedata.lookup("GREEK CAPITAL LETTER " + g.upper().replace("LAMBDA", "LAMDA"))))
    for g in GREEK_LOWER:
        names.setdefault(g, ord(unicodedata.lookup("GREEK SMALL LETTER " + g.upper().replace("LAMBDA", "LAMDA"))))
    names["mu"] = 0x00B5  # WinAnsi's micro sign; Greek mu is mu1 in some fonts
    names.setdefault("mu1", 0x03BC)

    all_glyphs = set()
    for font in gen_standard14.FONTS:
        if font not in gen_standard14.SYMBOLIC:
            all_glyphs.update(n for _, n in afm_glyphs(font))
    for glyph in sorted(all_glyphs):
        if glyph not in names:
            cp = accented(glyph)
            if cp is None:
                raise SystemExit(f"no Unicode value for glyph {glyph}")
            names[glyph] = cp

    standard = [0] * 256
    for code, glyph in afm_glyphs("Times-Roman"):
        if code >= 0:
            standard[code] = names[glyph]
    win_ansi = [0] * 256
    for code, cp in win.items():
        win_ansi[code] = cp
    win_ansi[0xA0] = 0x0020  # 'space' at 0xA0 and 'hyphen' at 0xAD (Annex D note)
    win_ansi[0xAD] = 0x002D
    mac_roman = [0] * 256
    by_unicode = set(names.values())
    for code in range(0x20, 0x100):
        if code == 0x7F:
            continue
        cp = ord(bytes([code]).decode("mac_roman"))
        if cp == 0x00A0:  # Annex D names it 'space', as WinAnsi's 0xA0
            cp = 0x0020
        if cp not in by_unicode:
            raise SystemExit(f"MacRoman {code:#x} (U+{cp:04X}) has no glyph name")
        mac_roman[code] = cp
    symbol = [0] * 256
    for code, glyph in afm_glyphs("Symbol"):
        if code >= 0:
            symbol[code] = names[glyph]
    dingbats = read_list("zapfdingbats.txt")
    zapf_dingbats = [0] * 256
    for code, glyph in afm_glyphs("ZapfDingbats"):
        if code >= 0:
            zapf_dingbats[code] = names[glyph] if glyph == "space" else ord(dingbats[glyph])
    return names, {"Standard": standard, "WinAnsi": win_ansi, "MacRoman": mac_roman, "Symbol": symbol,
                   "ZapfDingbats": zapf_dingbats}


def glyph_names():
    """The names that font programs give by number: of CFF, and in the Macintosh order."""
    standard = [name for code, name in sorted(afm_glyphs("Times-Roman")) if code >= 0]
    letters = "".join(chr(c) for c in range(ord("a"), ord("z") + 1))
    mac = [name for word in MAC_GLYPHS for name in {"A-Z": letters.upper(), "a-z": letters}.get(word, [word])]
    cff = [".notdef", *standard, *CFF_STRINGS]
    if len(cff) != 391 or len(mac) != 258:
        raise SystemExit("a list of glyph names has the wrong length")
    return {"CFF": cff, "Mac": mac}


NAMES = {"CFF": ("CFF_NAMES", "CffNames", "The standard strings of CFF fonts, by their numbers."),
         "Mac": ("MAC_NAMES", "MacNames", "The names in the standard Macintosh glyph order.")}


def wrapped(names, width):
    """The names with a space between them, in lines."""
    lines = [""]
    for name in names:
        if len(lines[-1]) + len(name) >= width:
            lines.append("")
        lines[-1] += name + " "
    return lines[:-1] + [lines[-1].rstrip()]


HEADER = ("Generated by tools/gen_encodings.py from the AFM files in third_party/adobe-core14-afm/\n"
          "(Copyright Adobe Systems Incorporated; see MustRead.html there), the list of dingbats in\n"
          "third_party/adobe-glyph-list/ (Copyright 2002-2019 Adobe) and the code pages in ISO 32000-1\n"
          "Annex D. Do not edit.")


def table_string(values):
    """A string literal with one character per code (\\u0000 where unused), for Java and C#.

    Java turns \\u escapes into characters before it reads the source, so the
    quote, the backslash and line breaks are written as ordinary escapes.
    """
    plain = {0x22: '\\"', 0x5C: "\\\\", 0x0A: "\\n", 0x0D: "\\r"}
    return '"' + "".join(plain.get(v, f"\\u{v:04X}") for v in values) + '"'


def write_python(encodings, names):
    lines = ['"""' + HEADER + '"""', ""]
    lines.append("# Base encodings: code -> Unicode code point (0 where unused).")
    lines.append("ENCODINGS = {")
    for key, table in encodings.items():
        lines.append(f"    {key!r}: (")
        for i in range(0, 256, 16):
            lines.append("        " + ", ".join(f"0x{v:04X}" for v in table[i:i + 16]) + ",")
        lines.append("    ),")
    lines.append("}")
    for key, values in names.items():
        lines += ["", f"# {NAMES[key][2]}", f"{NAMES[key][0]} = ("]
        lines += [f'    "{line}"' for line in wrapped(values, 108)]
        lines.append(").split(\" \")")
    path = os.path.join(ROOT, "python", "src", "pdflib", "_encodings.py")
    with open(path, "w", newline="\n") as f:
        f.write("\n".join(lines) + "\n")


def write_java(encodings, names):
    lines = ["package io.github.robertncl.pdflib;", "", "/*", *(" * " + h for h in HEADER.split("\n")), " */",
             "final class EncodingData {", "", "    private EncodingData() {", "    }"]
    for key, table in encodings.items():
        lines.append("")
        lines.append(f"    /** {key}: one character per code, U+0000 where unused. */")
        const = {"Standard": "STANDARD", "WinAnsi": "WIN_ANSI", "MacRoman": "MAC_ROMAN", "Symbol": "SYMBOL",
                 "ZapfDingbats": "ZAPF_DINGBATS"}[key]
        lines.append(f"    static final String {const} =")
        for i in range(0, 256, 16):
            end = ";" if i == 240 else " +"
            lines.append("            " + table_string(table[i:i + 16]) + end)
    for key, values in names.items():
        text = wrapped(values, 98)
        lines += ["", f"    /** {NAMES[key][2]} */", f"    static final String[] {NAMES[key][0]} = ("]
        lines += [f'            {"  " if i == 0 else "+ "}"{line}"' for i, line in enumerate(text)]
        lines[-1] += ").split(\" \");"
    lines.append("}")
    path = os.path.join(ROOT, "java", "src", "main", "java", "io", "github", "robertncl", "pdflib", "EncodingData.java")
    with open(path, "w", newline="\n") as f:
        f.write("\n".join(lines) + "\n")


def write_dotnet(encodings, names):
    lines = ["// " + h for h in HEADER.split("\n")]
    lines += ["", "namespace PdfLib;", "", "internal static class EncodingData", "{"]
    for key, table in encodings.items():
        if lines[-1] != "{":
            lines.append("")
        lines.append(f"    /// <summary>{key}: one character per code, U+0000 where unused.</summary>")
        lines.append(f"    internal const string {key} =")
        for i in range(0, 256, 16):
            end = ";" if i == 240 else " +"
            lines.append("        " + table_string(table[i:i + 16]) + end)
    for key, values in names.items():
        text = wrapped(values, 102)
        lines += ["", f"    /// <summary>{NAMES[key][2]}</summary>",
                  f"    internal static readonly string[] {NAMES[key][1]} = ("]
        lines += [f'        {"  " if i == 0 else "+ "}"{line}"' for i, line in enumerate(text)]
        lines[-1] += ").Split(' ');"
    lines.append("}")
    path = os.path.join(ROOT, "dotnet", "src", "PdfLib", "EncodingData.cs")
    with open(path, "w", newline="\n") as f:
        f.write("\n".join(lines) + "\n")


def main():
    _, encodings = build()
    names = glyph_names()
    write_python(encodings, names)
    write_java(encodings, names)
    write_dotnet(encodings, names)
    print(f"{len(encodings)} encodings")


if __name__ == "__main__":
    main()
