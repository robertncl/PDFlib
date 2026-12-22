import hashlib
import io
import struct
import xml.etree.ElementTree as ET
from pathlib import Path

import pypdf
import pytest

from pdflib import Document, Image, PdfReader, Table, TrueTypeFont
from pdflib.pdfa import srgb_profile

DATA = Path(__file__).resolve().parents[2] / "testdata"

# Built the same way in the Java and .NET suites.
PDFA_SHA256 = "13e17fc26127cac785408d923ecb7b73bfad6a556b7cb1582d83082e0b64ea01"
LEVEL_A_SHA256 = "0dd6543b391cde6baf8a03b3ee4fb828e740e3f1318392ee6286b7a93355c348"
ICC_SHA256 = "bed0acb8cd91666ba651e6a0b1e3f5c8c5e85d4c06d74d65628effbfe57a57eb"

RDF = "{http://www.w3.org/1999/02/22-rdf-syntax-ns#}"


def sample(object_streams: bool = False) -> bytes:
    font = TrueTypeFont.open(DATA / "font.ttf")
    doc = Document(object_streams=object_streams)
    doc.pdfa = "2u"
    doc.tagged = True
    doc.language = "en"
    doc.info.title = "Hello & <world>"
    doc.info.author = "Ann Example"
    doc.info.subject = "Привет"
    page = doc.add_page()
    with page.mark("H1"):
        page.draw_text("Hello, world!", 72, 760, font=font, size=24)
    page.draw_text_box("Привет 中文 ÄZ", 72, 720, 300, font=font)
    page.draw_rect(72, 600, 100, 50, stroke=(0, 0, 1), fill=(0.9, 0.9, 1))
    with page.mark("Figure", alt="A photo"):
        page.draw_image(Image.open(DATA / "rgb.jpg"), 300, 600, width=100)
    page.add_note(72, 560, "Hello")
    page.add_link(72, 500, 100, 20, "https://example.com")
    table = Table([1, 1], font=font, header_font=font)
    table.add_header_row(["Hello", "Привет"])
    table.add_row(["中文", "ÄZ"])
    page.draw_table(table, 72, 480, 300)
    return doc.to_bytes()


def test_identical_across_languages():
    assert hashlib.sha256(srgb_profile()).hexdigest() == ICC_SHA256
    assert hashlib.sha256(sample()).hexdigest() == PDFA_SHA256


def test_level_a():
    font = TrueTypeFont.open(DATA / "font.ttf")
    doc = Document()
    doc.pdfa = "3a"
    with pytest.raises(ValueError, match="tagged document and its language"):
        doc.add_page()
        doc.to_bytes()
    doc = Document()
    doc.pdfa = "2A"
    doc.tagged = True
    doc.add_page().draw_text("Hello", 72, 700, font=font)
    with pytest.raises(ValueError, match="tagged document and its language"):
        doc.to_bytes()
    doc.language = "en"
    assert hashlib.sha256(doc.to_bytes()).hexdigest() == LEVEL_A_SHA256
    assert b"<pdfaid:conformance>A</pdfaid:conformance>" in (
        pypdf.PdfReader(io.BytesIO(doc.to_bytes())).trailer["/Root"]["/Metadata"].get_data())


def test_icc_profile():
    p = srgb_profile()
    assert struct.unpack(">I", p[:4])[0] == len(p) and p[36:40] == b"acsp"
    assert p[8:12] == b"\x02\x10\x00\x00" and p[12:24] == b"mntrRGB XYZ "
    count = struct.unpack(">I", p[128:132])[0]
    tags = {}
    for i in range(count):
        sig, offset, size = struct.unpack(">4sII", p[132 + 12 * i:144 + 12 * i])
        assert offset % 4 == 0 and offset + size <= len(p)
        tags[sig] = p[offset:offset + size]
    assert set(tags) == {b"desc", b"cprt", b"wtpt", b"rXYZ", b"gXYZ", b"bXYZ", b"rTRC", b"gTRC", b"bTRC"}
    curve = tags[b"rTRC"]
    assert curve[:4] == b"curv" and tags[b"gTRC"] == curve == tags[b"bTRC"]
    values = struct.unpack(">1024H", curve[12:])
    assert values[0] == 0 and values[-1] == 65535 and list(values) == sorted(values)
    # The red, green and blue colorants add up to the D50 white.
    sums = [sum(struct.unpack(">3i", tags[t][8:20])[k] for t in (b"rXYZ", b"gXYZ", b"bXYZ")) / 65536 for k in range(3)]
    assert sums == pytest.approx([0.9642, 1.0, 0.8249], abs=0.001)


def test_catalog_metadata_and_output_intent():
    data = sample()
    pdf = pypdf.PdfReader(io.BytesIO(data), strict=True)
    root = pdf.trailer["/Root"]
    metadata = root["/Metadata"].get_object()
    assert metadata["/Type"] == "/Metadata" and metadata["/Subtype"] == "/XML" and "/Filter" not in metadata
    packet = metadata.get_data()
    assert packet.startswith(b'<?xpacket begin="\xef\xbb\xbf" id="W5M0MpCehiHzreSzNTczkc9d"?>')
    assert packet.rstrip().endswith(b'<?xpacket end="w"?>')
    xml = ET.fromstring(packet.split(b"?>", 1)[1].rsplit(b"<?xpacket", 1)[0])
    description = xml.find(f"{RDF}RDF/{RDF}Description")
    assert description.findtext("{http://www.aiim.org/pdfa/ns/id/}part") == "2"
    assert description.findtext("{http://www.aiim.org/pdfa/ns/id/}conformance") == "U"
    dc = "{http://purl.org/dc/elements/1.1/}"
    # The metadata matches the Info dictionary.
    assert description.find(f"{dc}title/{RDF}Alt/{RDF}li").text == pdf.metadata["/Title"] == "Hello & <world>"
    assert description.find(f"{dc}creator/{RDF}Seq/{RDF}li").text == pdf.metadata["/Author"] == "Ann Example"
    assert description.find(f"{dc}description/{RDF}Alt/{RDF}li").text == pdf.metadata["/Subject"] == "Привет"
    assert pdf.xmp_metadata.dc_title == {"x-default": "Hello & <world>"}
    [intent] = root["/OutputIntents"]
    assert intent["/S"] == "/GTS_PDFA1" and intent["/OutputConditionIdentifier"] == "sRGB IEC61966-2.1"
    profile = intent["/DestOutputProfile"].get_object()
    assert profile["/N"] == 3 and profile.get_data() == srgb_profile()


@pytest.mark.parametrize("object_streams", [False, True])
def test_file_identifier(object_streams):
    data = sample(object_streams)
    pdf = pypdf.PdfReader(io.BytesIO(data), strict=True)
    first, second = pdf.trailer["/ID"]
    end = data.rindex(b"trailer") if not object_streams else data.rindex(b"obj", 0, data.rindex(b"/XRef"))
    if object_streams:
        end = data.rindex(b"\n", 0, end) + 1
    assert first.original_bytes == second.original_bytes == hashlib.md5(data[:end]).digest()
    assert data.startswith(b"%PDF-1.7\n%") and all(b > 127 for b in data[10:14])


def test_annotations_fonts_and_text():
    data = sample()
    pdf = pypdf.PdfReader(io.BytesIO(data), strict=True)
    for annot in pdf.pages[0]["/Annots"]:
        annot = annot.get_object()
        assert annot["/F"] == 4  # printed, never hidden
        if annot["/Subtype"] != "/Link":
            assert list(annot["/AP"].keys()) == ["/N"]
    for font in pdf.pages[0]["/Resources"]["/Font"].values():
        font = font.get_object()
        descendant = font["/DescendantFonts"][0].get_object()
        assert "/FontFile2" in descendant["/FontDescriptor"] and "/ToUnicode" in font
    assert "Привет 中文 ÄZ" in PdfReader(data).extract_text(0)
    plain = Document()
    plain.add_page().add_link(0, 0, 10, 10, "https://example.com")
    assert b"/F 4" not in plain.to_bytes()  # only PDF/A links get the flag


def test_refuses_what_pdfa_does_not_allow():
    def doc(**kwargs):
        d = Document(**kwargs)
        d.pdfa = "2B"
        return d

    d = doc()
    d.add_page().draw_text("Hello", 72, 700)
    with pytest.raises(ValueError, match="every font embedded; use a TrueTypeFont instead of Helvetica"):
        d.to_bytes()
    d = doc()
    d.add_page()
    d.encrypt("secret")
    with pytest.raises(ValueError, match="encryption"):
        d.to_bytes()
    d = doc()
    d.add_page().add_text_field("name", 72, 700, 100, 20)
    with pytest.raises(ValueError, match="form fields"):
        d.to_bytes()
    d = doc()
    d.add_page().add_free_text(72, 700, 100, 20, "Hi")
    with pytest.raises(ValueError, match="free text"):
        d.to_bytes()
    d = doc()
    d.add_page(20000, 100)
    with pytest.raises(ValueError, match="14400"):
        d.to_bytes()
    d = doc(version="2.0")
    d.add_page()
    with pytest.raises(ValueError, match="PDF 1.7"):
        d.to_bytes()
    # A CMYK JPEG: only its frame header matters here.
    jpeg = (b"\xff\xd8\xff\xc0\x00\x14\x08\x00\x01\x00\x01\x04" + b"\x01\x11\x00\x02\x11\x00\x03\x11\x00\x04\x11\x00"
            + b"\xff\xd9")
    d = doc()
    d.add_page().draw_image(Image.from_bytes(jpeg), 0, 0)
    with pytest.raises(ValueError, match="CMYK"):
        d.to_bytes()
    with pytest.raises(ValueError, match="2A, 2B, 2U, 3A, 3B, 3U"):
        Document().pdfa = "1b"
    d = Document()
    d.pdfa = "3b"
    assert d.pdfa == "3B"
    d.pdfa = None
