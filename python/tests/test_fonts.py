import pytest

from pdflib import STANDARD_FONTS, standard_font


def test_all_fourteen():
    assert len(STANDARD_FONTS) == 14
    for name in STANDARD_FONTS:
        assert standard_font(name).name == name
    with pytest.raises(ValueError):
        standard_font("Arial")


def test_metrics_from_afm():
    helvetica = standard_font("Helvetica")
    assert (helvetica.ascent, helvetica.descent, helvetica.cap_height) == (718, -207, 718)
    assert helvetica.bbox == (-166, -225, 1000, 931)
    assert helvetica.code_width(b"A") == 667
    assert helvetica.code_width(b" ") == 278
    assert standard_font("Times-Roman").code_width(b"W") == 944
    assert all(standard_font("Courier").code_width(bytes([c])) == 600 for c in range(0x21, 0x7F))


def test_width():
    helvetica = standard_font("Helvetica")
    assert helvetica.width("Hello", 12) == pytest.approx((722 + 556 + 222 + 222 + 556) * 12 / 1000)
    assert helvetica.width("", 12) == 0


def test_win_ansi_encoding():
    f = standard_font("Helvetica")
    assert f.encode("AZaz09 ~") == b"AZaz09 ~"
    assert f.encode("é€“”‘’–—•…") == bytes([0xE9, 0x80, 0x93, 0x94, 0x91, 0x92, 0x96, 0x97, 0x95, 0x85])
    assert f.encode(" ­") == b"\xa0\xad"  # no-break space and soft hyphen
    with pytest.raises(ValueError, match="U\\+03B1"):
        f.encode("α")
    with pytest.raises(ValueError):
        f.encode("\n")
    assert not f.can_encode("日本")


def test_symbolic_fonts_take_raw_codes():
    symbol = standard_font("Symbol")
    assert symbol.encode("abc") == b"abc"  # alpha, beta, chi in Symbol's own encoding
    assert symbol.code_width(b"a") == 631
    with pytest.raises(ValueError):
        symbol.encode("Ā")
    assert "Encoding" not in symbol.to_dictionary()
    assert standard_font("Times-Roman").to_dictionary()["Encoding"].value == "WinAnsiEncoding"
