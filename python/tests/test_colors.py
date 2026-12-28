"""Spot, Lab and ICC colors (ISO 32000-1, 8.6)."""

import hashlib
import io
import math

import pypdf
import pytest

from pdflib import (Document, Editor, IccProfile, LabColors, LinearGradient, PdfReader, PdfStream, Shape, SpotColor,
                    TilingPattern)
from pdflib.pdfa import srgb_profile

# The same documents in the Java and .NET suites.
SHA256 = {
    "sample": "cfa57d30b8f737f8ebb2625c8a641bcd243302385ec1736d043a76c304a82ea2",
    "edited": "1f807b129aa66561d1effdb65710a53db7b796775087b560298a6caf7e98295a",
}


def profile(space: bytes = b"RGB ", version: int = 2, kind: bytes = b"mntr") -> bytes:
    """An ICC profile that is a header (ICC.1:2010, 7.2) and an empty table of tags."""
    data = bytearray(132)
    data[3], data[8] = 132, version
    data[12:16], data[16:20], data[20:24], data[36:40] = kind, space, b"XYZ ", b"acsp"
    return bytes(data)


def sample() -> bytes:
    doc = Document()
    red = SpotColor("PANTONE 185 C", (0, 0.91, 0.76, 0))
    lab = LabColors()
    icc = IccProfile(profile())
    green = SpotColor("Lab ink", lab.color(60, -60, 40))
    blue = SpotColor("Icc ink", icc.color(0.2, 0.4, 1))
    page = doc.add_page()
    page.draw_text("Sale", 72, 700, size=20, color=red.tint())
    page.draw_rect(72, 600, 200, 50, stroke=lab.color(20, 60, -60), fill=green.tint(0.5), line_width=2)
    page.draw_line(72, 590, 272, 590, 1, color=blue.tint(0.25))
    page.draw_rect(72, 500, 200, 50, stroke=None,
                   fill=LinearGradient(72, 0, 272, 0, [(0, red.tint(0)), (1, red.tint(1))]))
    page.fill_gradient(Shape().rect(72, 440, 200, 50),
                       LinearGradient(72, 0, 272, 0, [(0, lab.color(60, 80, 60)), (1, lab.color(60, -80, 60))]))
    tiles = TilingPattern(20, 20).fill(Shape().rect(0, 0, 10, 10), red.tint())
    tiles.stroke(Shape().rect(12, 12, 6, 6), icc.color(0, 0, 1), 2)
    page.draw_rect(72, 380, 200, 50, stroke=None, fill=tiles)
    page = doc.add_page()
    page.draw_rect(72, 600, 200, 50, stroke=red.tint(0.3), fill=icc.color(1, 0.5, 0))
    page.draw_rect(72, 500, 200, 50, stroke=None, fill=SpotColor("Varnish", 0.9).tint())
    return doc.to_bytes()


def edited() -> bytes:
    editor = Editor(PdfReader(sample()))
    red = SpotColor("PANTONE 185 C", (0, 0.91, 0.76, 0))
    for index in range(2):
        editor.page(index).draw_text("Sold", 300, 700, size=20, color=red.tint(0.5))
    editor.page(0).under.draw_rect(290, 690, 80, 30, stroke=None, fill=LabColors().color(90, 0, 20))
    return editor.to_bytes()


@pytest.mark.parametrize("name, build", [("sample", sample), ("edited", edited)])
def test_same_in_every_language(name, build):
    assert hashlib.sha256(build()).hexdigest() == SHA256[name]


def spaces(reader, index):
    resources = reader.resolve(reader.pages[index]["Resources"])
    return {name: ref for name, ref in resources["ColorSpace"].items()}


def test_every_space_is_written_once():
    data = sample()
    reader = PdfReader(data)
    first, second = spaces(reader, 0), spaces(reader, 1)
    assert list(first) == ["CS1", "CS2", "CS3", "CS4"] and list(second) == ["CS1", "CS2", "CS3"]
    red = reader.resolve(first["CS1"])
    assert red.to_bytes() == (b"[/Separation /PANTONE#20185#20C /DeviceCMYK << /FunctionType 2 /Domain [0 1] "
                              b"/C0 [0 0 0 0] /C1 [0 0.91 0.76 0] /N 1 >>]")
    assert first["CS1"] == second["CS1"] and data.count(b"/ICCBased") == 1 and data.count(b"/PANTONE") == 1
    lab = reader.resolve(first["CS2"])
    assert lab.to_bytes() == b"[/Lab << /WhitePoint [0.9642 1 0.8249] /Range [-128 127 -128 127] >>]"
    # The ink that looks like a Lab color fades to the white of that space.
    green = reader.resolve(first["CS3"])
    assert green[2] == first["CS2"] and green[3].to_bytes().endswith(b"/C0 [100 0 0] /C1 [60 -60 40] /N 1 >>")
    stream = reader.resolve(reader.resolve(second["CS2"])[1])
    assert isinstance(stream, PdfStream) and stream.data == profile() and stream.dictionary["N"].value == 3
    content = reader.resolve(reader.pages[0]["Contents"]).data
    assert b"/CS1 cs\n1 scn\n" in content and b"/CS2 CS\n20 60 -60 SCN\n" in content


def test_gradients_and_patterns_use_the_space():
    reader = PdfReader(sample())
    resources = reader.resolve(reader.pages[0]["Resources"])
    used = spaces(reader, 0)
    fade = resources["Pattern"]["P1"]["Shading"]
    assert fade["ColorSpace"] == used["CS1"] and fade["Function"].to_bytes().endswith(b"/C0 [0] /C1 [1] /N 1 >>")
    assert resources["Shading"]["Sh1"]["ColorSpace"] == used["CS2"]
    cell = reader.resolve(resources["Pattern"]["P2"])
    assert list(cell.dictionary["Resources"]["ColorSpace"]) == ["CS1", "CS2"] and b"/CS2 CS\n0 0 1 SCN\n" in cell.data


def test_other_readers_find_the_colors():
    page = pypdf.PdfReader(io.BytesIO(sample()), strict=True).pages[0]
    assert page["/Resources"]["/ColorSpace"]["/CS1"][1] == "/PANTONE 185 C" and page.extract_text().strip() == "Sale"


def test_edited_pages():
    reader = PdfReader(edited())
    forms = [reader.resolve(reader.resolve(page["Resources"])["XObject"]["Over1"]) for page in reader.pages]
    one, two = (form.dictionary["Resources"]["ColorSpace"]["CS1"] for form in forms)
    assert one == two and b"/CS1 cs\n0.5 scn\n" in forms[0].data


def test_pdfa():
    def with_fill(*colors):
        doc = Document()
        doc.pdfa = "2B"
        page = doc.add_page()
        for i, color in enumerate(colors):
            page.draw_rect(72, 600 - 60 * i, 50, 50, stroke=None, fill=color)
        return doc.to_bytes()

    # Lab and ICC colors, CMYK ones too, need no output intent of their own.
    with_fill(LabColors().color(50, 10, 10), IccProfile(profile(b"CMYK", 4, b"prtr")).color(0, 1, 1, 0), 0.5)
    with_fill(SpotColor("Red", (1, 0, 0)).tint(), SpotColor("Red", (1, 0, 0)).tint(0.5))
    with pytest.raises(ValueError, match="CMYK"):
        with_fill(SpotColor("Red", (0, 1, 1, 0)).tint())
    with pytest.raises(ValueError, match="CMYK"):
        with_fill(TilingPattern(9, 9).fill(Shape().rect(0, 0, 5, 5), SpotColor("Red", (0, 1, 1, 0)).tint()))
    with pytest.raises(ValueError, match="one look for the spot color 'Red'"):
        with_fill(SpotColor("Red", (1, 0, 0)).tint(), SpotColor("Red", (0.9, 0, 0)).tint())


def test_the_whole_profile_is_kept():
    data = srgb_profile()
    icc = IccProfile(data + b"\0\0\0")  # what follows it is not part of it
    assert icc.data == data and icc.components == 3
    assert IccProfile(profile(b"GRAY")).color(0.5).components == (0.5,)


@pytest.mark.parametrize("make, message", [
    (lambda: SpotColor("", 0), "name of its ink"),
    (lambda: SpotColor("a\0b", 0), "name of its ink"),
    (lambda: SpotColor("None", 0), "never shows"),
    (lambda: SpotColor("Red", (1, 0)), "a color is"),
    (lambda: SpotColor("Red", SpotColor("Blue", 0).tint()), "another spot color"),
    (lambda: SpotColor("Red", 0).tint(1.1), "from 0 to 1"),
    (lambda: SpotColor("Red", 0).tint(math.nan), "from 0 to 1"),
    (lambda: LabColors((0, 1, 1)), "white point"),
    (lambda: LabColors((1, 1, math.inf)), "white point"),
    (lambda: LabColors().color(101, 0, 0), "lightness"),
    (lambda: LabColors().color(50, 0, -129), "lightness"),
    (lambda: IccProfile(b""), "not an ICC profile"),
    (lambda: IccProfile(bytes(200)), "not an ICC profile"),
    (lambda: IccProfile(profile()[:-1]), "cut short"),
    (lambda: IccProfile(profile(version=5)), "up to version 4"),
    (lambda: IccProfile(profile(kind=b"link")), "not for a device"),
    (lambda: IccProfile(profile(b"Lab ")), "not for gray, RGB or CMYK"),
    (lambda: IccProfile(profile()).color(1, 1), "3 numbers"),
    (lambda: IccProfile(profile()).color(1, 1, 2), "3 numbers"),
    (lambda: LinearGradient(0, 0, 9, 9, [(0, SpotColor("Red", 0).tint()), (1, 0.5)]), "one color space"),
    (lambda: LinearGradient(0, 0, 9, 9, [(0, SpotColor("Red", 0).tint()), (1, SpotColor("Red", 0).tint())]), "one color space"),
])
def test_what_is_refused(make, message):
    with pytest.raises(ValueError, match=message):
        make()


def test_a_soft_mask_is_plain_gray():
    ink = SpotColor("Red", 0)
    page = Document().add_page()
    with pytest.raises(ValueError, match="gray"):
        page.soft_mask(LinearGradient(0, 0, 9, 9, [(0, ink.tint()), (1, ink.tint(0))]))
