"""Generates the table of glyph names for Python, Java and .NET.

Fonts say which glyph a code shows by its name, and text extraction needs the
characters that the names stand for. This script writes them as pairs of words,
a name and its UTF-16 code units in hexadecimal digits, from:

- the Adobe Glyph List and the list for ITC Zapf Dingbats, unmodified in
  third_party/adobe-glyph-list/;
- the names that gen_encodings.py knows, which count before those of the list;
- the names in the symbol fonts of TeX that the list does not have, below.

The list gives characters of the Private Use Area to glyphs that Unicode had no
character for in 2002. Here they get the characters that Unicode has now, or
those they only look different from: small capitals get their letters, and
raised, lowered and old style figures the plain ones.

Run from the repository root:  python3 tools/gen_glyph_names.py
"""

import os
import re
import sys
import unicodedata

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import gen_encodings  # noqa: E402

ROOT = gen_encodings.ROOT

# Glyphs in the Private Use Area whose names do not lead to a plain one.
PLAIN = {
    "LL": "LL", "ll": "ll", "rupiah": "Rp", "dotlessj": "\u0237", "onefitted": "1", "threequartersemdash": "\u2014",
}

# TeX's fonts of mathematical symbols: Computer Modern (cmmi, cmsy, cmex), then those of the AMS (msam, msbm).
# Where fonts have different glyphs of one name, Computer Modern's counts.
TEX = """
epsilon1 03F5 pi1 03D6 rho1 03F1 arrowlefttophalf 21BC arrowleftbothalf 21BD arrowrighttophalf 21C0
arrowrightbothalf 21C1 arrowhookleft 21AA arrowhookright 21A9 triangleright 25B7 triangleleft 25C1 star 22C6
flat 266D natural 266E sharp 266F slurbelow 2323 slurabove 2322 lscript 2113 vector 20D7 tie 2040

diamondmath 22C4 circleminus 2296 circledivide 2298 circledot 2299 circlecopyrt 20DD equivasymptotic 224D
precedesequal 2AAF followsequal 2AB0 lessmuch 226A greatermuch 226B precedes 227A follows 227B arrownortheast 2197
arrowsoutheast 2198 arrownorthwest 2196 arrowsouthwest 2199 similarequal 2243 prime 2032 owner 220B triangle 25B3
triangleinv 25BD negationslash 0338 mapsto 21A6 Rfractur 211C Ifractur 2111 latticetop 22A4 unionmulti 228E
turnstileleft 22A2 turnstileright 22A3 floorleft 230A floorright 230B ceilingleft 2308 ceilingright 2309
angbracketleft 27E8 angbracketright 27E9 bardbl 2016 arrowbothv 2195 arrowdblbothv 21D5 wreathproduct 2240
coproduct 2210 nabla 2207 unionsq 2294 intersectionsq 2293 subsetsqequal 2291 supersetsqequal 2292

vextendsingle 007C vextenddouble 2016 contintegral 222E hatwide 0302 hatwider 0302 hatwidest 0302 tildewide 0303
tildewider 0303 tildewidest 0303 arrowvertexdbl 2016 arrowtp 2191 arrowbt 2193 arrowdbltp 21D1 arrowdblbt 21D3
radicalbt 23B7

squaredot 22A1 squareplus 229E squaremultiply 22A0 square 25A1 squaresolid 25A0 squaresmallsolid 25AA
diamondsolid 29EB clockwise 21BB anticlockwise 21BA harpoonleftright 21CC harpoonrightleft 21CB squareminus 229F
forces 22A9 forcesbar 22AA satisfies 22A8 dblarrowheadright 21A0 dblarrowheadleft 219E dblarrowup 21C8
dblarrowdwn 21CA harpoonupright 21BE harpoondownright 21C2 harpoonupleft 21BF harpoondownleft 21C3
arrowtailright 21A3 arrowtailleft 21A2 arrowparrleftright 21C6 arrowparrrightleft 21C4 shiftleft 21B0
shiftright 21B1 squiggleright 21DD squiggleleftright 21AD curlyleft 21AB curlyright 21AC circleequal 2257
followsorequal 227F greaterorsimilar 2273 greaterorapproxeql 2A86 multimap 22B8 equalsdots 2251 defines 225C
precedesorequal 227E lessorsimilar 2272 lessorapproxeql 2A85 equalorless 2A95 equalorgreater 2A96
equalorprecedes 22DE equalorfollows 22DF precedesorcurly 227C lessdblequal 2266 lessorequalslant 2A7D
primereverse 2035 equaldotrightleft 2253 equaldotleftright 2252 followsorcurly 227D greaterdblequal 2267
greaterorequalslant 2A7E squareimage 228F squareoriginal 2290 trianglerightequal 22B5 triangleleftequal 22B4
between 226C triangledownsld 25BC trianglerightsld 25B6 triangleleftsld 25C0 arrowaxisright 21E2
arrowaxisleft 21E0 trianglesolid 25B2 ringinequal 2256 lessequalgreater 22DA greaterlessequal 22DB
lessdbleqlgreater 2A8B greaterdbleqlless 2A8C Yen 00A5 arrowtripleright 21DB arrowtripleleft 21DA check 2713
orunderscore 22BB nand 22BC perpcorrespond 2306 measuredangle 2221 sphericalangle 2222 smile 2323 frown 2322
subsetdbl 22D0 supersetdbl 22D1 uniondbl 22D3 intersectiondbl 22D2 uprise 22CF downfall 22CE multiopenleft 22CB
multiopenright 22CC subsetdblequal 2AC5 supersetdblequal 2AC6 difference 224F geomequivalent 224E
rightanglenw 231C rightanglene 231D rightanglesw 231E rightanglese 231F circleR 00AE circleS 24C8 fork 22D4
dotplus 2214 revsimilar 223D revasymptequal 22CD maltesecross 2720 complement 2201 intercal 22BA circlering 229A
circleasterisk 229B

lessornotequal 2268 greaterornotequal 2269 notlessequal 2270 notgreaterequal 2271 notfollows 2281
lessornotdbleql 2268 greaterornotdbleql 2269 notlessorslnteql 2A7D0338 notgreaterorslnteql 2A7E0338
lessnotequal 2A87 greaternotequal 2A88 notprecedesoreql 2AAF0338 notfollowsoreql 2AB00338
precedeornoteqvlnt 22E8 followornoteqvlnt 22E9 lessornotsimilar 22E6 greaterornotsimilar 22E7
notlessdblequal 22660338 notgreaterdblequal 22670338 precedenotslnteql 2AB5 follownotslnteql 2AB6
precedenotdbleqv 2AB9 follownotdbleqv 2ABA lessnotdblequal 2A89 greaternotdblequal 2A8A notsimilar 2241
notapproxequal 2247 upslope 2571 downslope 2572 notsubsetoreql 228A notsupersetoreql 228B
notsubsetordbleql 2AC50338 notsupersetordbleql 2AC60338 subsetornotdbleql 2ACB supersetornotdbleql 2ACC
subsetornoteql 2ACB supersetornoteql 2ACC subsetnoteql 228A supersetnoteql 228B notsubseteql 2288
notsuperseteql 2289 notbar 2224 notshortbar 2224 notshortparallel 2226 notturnstile 22AC notforces 22AE
notsatisfies 22AD notforcesextra 22AF nottriangeqlright 22ED nottriangeqlleft 22EC nottriangleleft 22EA
nottriangleright 22EB notarrowleft 219A notarrowright 219B notdblarrowleft 21CD notdblarrowright 21CF
notdblarrowboth 21CE notarrowboth 21AE dividemultiply 22C7 notexistential 2204 Finv 2132 Gmir 2141 Omegainv 2127
equalorsimilar 2242 beth 2136 daleth 2138 lessdot 22D6 greaterdot 22D7 multicloseleft 22C9 multicloseright 22CA
barshort 2223 parallelshort 2225 integerdivide 2216 approxorequal 224A archleftdown 21B6 archrightdown 21B7
Digamma 03DC planckover2pi 210F planckover2pi1 210F epsiloninv 03F6

hyphenminus 002D Germandbls 1E9E
"""
# cmex has each delimiter and operator in several sizes.
SIZED = [
    (("big", "Big", "bigg", "Bigg"), """parenleft parenright bracketleft bracketright floorleft floorright
        ceilingleft ceilingright braceleft braceright angbracketleft angbracketright slash backslash radical"""),
    (("text", "display"), """summation product integral union intersection unionmulti logicaland logicalor coproduct
        unionsq contintegral circledot circleplus circlemultiply"""),
]


def private(text):
    return any("\uE000" <= c <= "\uF8FF" for c in text)


def plain(glyph, names):
    """The characters of a glyph that looks different from a plain one, by the parts of its name."""
    if glyph in PLAIN:
        return PLAIN[glyph]
    thai = re.fullmatch(r"(\w+?)(upper|low)?(left|right)(thai)", glyph)
    small = re.fullmatch(r"(\w+)(small|oldstyle|superior|inferior)", glyph)
    # And accents for capitals, such as Acute.
    base = thai[1] + thai[4] if thai else small[1].lower() if small else glyph.lower()
    found = names.get(base)
    return None if found is None or private(found) else found


def build():
    adobe = gen_encodings.read_list("glyphlist.txt")
    names = {}
    for glyph, text in adobe.items():
        text = plain(glyph, adobe) or text if private(text) else text
        if text >= " " and text != "\x7F":
            names[glyph] = text
    for glyph, point in gen_encodings.build()[0].items():
        names[glyph] = chr(point)
    words = TEX.split()
    for glyph, digits in zip(words[::2], words[1::2]):
        names.setdefault(glyph, bytes.fromhex(digits).decode("utf-16-be"))
    for sizes, bases in SIZED:
        for base in bases.split():
            for size in sizes:
                names.setdefault(base + size, names[base])
    dingbats = gen_encodings.read_list("zapfdingbats.txt")
    for text in [*names.values(), *dingbats.values()]:
        assert all(unicodedata.category(c) != "Cn" for c in text)
    return names, dingbats


HEADER = ("Generated by tools/gen_glyph_names.py from the lists in third_party/adobe-glyph-list/\n"
          "(Copyright 2002-2019 Adobe; see THIRD_PARTY_NOTICES.md) and the names in the script. Do not edit.")


def lines(table):
    """The pairs of words, in lines."""
    out = [""]
    for glyph in sorted(table):
        pair = f"{glyph} {table[glyph].encode('utf-16-be').hex().upper()}"
        if len(out[-1]) + len(pair) > 100:
            out.append("")
        out[-1] += (" " if out[-1] else "") + pair
    return out


def write(path, text):
    with open(os.path.join(ROOT, *path.split("/")), "w", newline="\n") as f:
        f.write("\n".join(text) + "\n")


def main():
    names, dingbats = build()
    tables = [("NAMES", "Names", "Glyph names and their UTF-16 code units, in turn.", lines(names)),
              ("DINGBATS", "Dingbats", "Those of the glyphs of ITC Zapf Dingbats.", lines(dingbats))]
    python = ['"""' + HEADER + '"""']
    java = ["package io.github.robertncl.pdflib;", "", "/*", *(" * " + h for h in HEADER.split("\n")), " */",
            "final class GlyphList {", "", "    private GlyphList() {", "    }"]
    dotnet = ["// " + h for h in HEADER.split("\n")] + ["", "namespace PdfLib;", "", "internal static class GlyphList", "{"]
    for constant, name, comment, rows in tables:
        python += ["", f"# {comment}", f"{constant} = ("] + [f'    "{row}",' for row in rows] + [")"]
        java += ["", f"    /** {comment} */", f"    static final String[] {constant} = {{"]
        java += [f'        "{row}",' for row in rows] + ["    };"]
        dotnet += [] if name == "Names" else [""]
        dotnet += [f"    /// <summary>{comment}</summary>", f"    internal static readonly string[] {name} =", "    ["]
        dotnet += [f'        "{row}",' for row in rows] + ["    ];"]
    write("python/src/pdflib/_glyph_list.py", python)
    write("java/src/main/java/io/github/robertncl/pdflib/GlyphList.java", java + ["}"])
    write("dotnet/src/PdfLib/GlyphList.cs", dotnet + ["}"])
    print(f"{len(names)} glyph names, {len(dingbats)} of dingbats")


if __name__ == "__main__":
    main()
