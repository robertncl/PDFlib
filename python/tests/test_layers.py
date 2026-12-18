import hashlib
import io

import pypdf
import pytest

from pdflib import (
    Document,
    Editor,
    LayerInfo,
    PdfArray,
    PdfDictionary,
    PdfName,
    PdfReader,
    PdfReference,
    PdfString,
    PdfWriter,
)


def sample() -> Document:
    """Built the same way in the Java and .NET suites; see SAMPLE_SHA256."""
    doc = Document()
    notes = doc.add_layer("Notes")
    draft = doc.add_layer("Draft", visible=False, printable=True)
    grid = doc.add_layer("Grid", parent=notes, locked=True)
    english = doc.add_layer("English")
    french = doc.add_layer("Français", visible=False)
    doc.add_layer_radio_group([english, french])
    screen = doc.add_layer("Screen only", printable=False)
    page = doc.add_page(300, 300)
    page.draw_text("Always", 20, 270)
    with page.layer(notes):
        page.draw_text("A note", 20, 240)
        with page.layer(grid):
            page.draw_line(0, 150, 300, 150)
    with page.layer(draft), page.opacity(0.4), page.rotated(30, 150, 150):
        page.draw_text("DRAFT", 100, 150, size=40)
    with page.layer(english):
        page.draw_text("Hello", 20, 60)
    with page.layer(french):
        page.draw_text("Bonjour", 20, 60)
    second = doc.add_page(300, 300)
    with second.layer(screen):
        second.draw_text("Not printed", 20, 270)
    with second.layer(notes):
        second.draw_text("Another note", 20, 240)
    return doc


SAMPLE_SHA256 = "04b6d2f548008931dd8ceaac9d970f27fb925d29efe334951f048027e743ae70"

EXPECTED = [
    LayerInfo("Notes", True),
    LayerInfo("Draft", False, printable=True),
    LayerInfo("Grid", True, locked=True, parent=0),
    LayerInfo("English", True),
    LayerInfo("Français", False),
    LayerInfo("Screen only", True, printable=False),
]


def test_sample_is_identical_across_languages():
    assert hashlib.sha256(sample().to_bytes()).hexdigest() == SAMPLE_SHA256


def test_read_back():
    data = sample().to_bytes()
    reader = PdfReader(data)
    assert reader.layers() == EXPECTED
    content = reader.decode_stream(reader.resolve(reader.pages[0]["Contents"]))
    assert b"/OC /OC1 BDC" in content and b"/OC /OC2 BDC" in content
    assert content.count(b"BDC") == content.count(b"EMC") == 5
    properties = reader.resolve(reader.resolve(reader.pages[1]["Resources"])["Properties"])
    assert list(properties) == ["OC1", "OC2"]  # each page names its layers in the order it uses them
    config = reader.resolve(reader.catalog["OCProperties"])["D"]
    assert config["Name"] == PdfString(b"Layers")
    assert len(config["RBGroups"]) == 1 and len(config["AS"]) == 1
    # Text in every layer is extracted, shown or not.
    assert "Bonjour" in reader.extract_text(0) and "DRAFT" in reader.extract_text(0)


def test_pypdf_reads_the_groups():
    reader = pypdf.PdfReader(io.BytesIO(sample().to_bytes()))
    properties = reader.trailer["/Root"]["/OCProperties"]
    names = [group.get_object()["/Name"] for group in properties["/OCGs"]]
    assert names == ["Notes", "Draft", "Grid", "English", "Français", "Screen only"]
    order = properties["/D"]["/Order"]
    assert len(order) == 6 and len(order[1]) == 1  # Notes, [Grid], Draft, English, Français, Screen only


def test_checks():
    doc = Document()
    other = Document().add_layer("Elsewhere")
    page = doc.add_page()
    with pytest.raises(ValueError, match="another document"):
        page.layer(other)
    with pytest.raises(TypeError):
        page.layer("Notes")
    with pytest.raises(ValueError, match="name"):
        doc.add_layer("")
    with pytest.raises(ValueError, match="parent"):
        doc.add_layer("Child", parent=other)
    with pytest.raises(TypeError):
        doc.add_layer("Odd", printable="yes")
    a, b = doc.add_layer("A"), doc.add_layer("B")
    with pytest.raises(ValueError, match="at most one"):
        doc.add_layer_radio_group([a, b])
    with pytest.raises(ValueError, match="at least two"):
        doc.add_layer_radio_group([a])
    with pytest.raises(ValueError, match="twice"):
        doc.add_layer_radio_group([a, a])
    with pytest.raises(ValueError, match="this document"):
        doc.add_layer_radio_group([a, other])
    # Scopes close innermost first; a layer left open stops the document being written.
    outer = page.layer(a)
    inner = page.opacity(0.5)
    with pytest.raises(ValueError):
        outer.close()
    inner.close()
    with pytest.raises(ValueError, match="still open on a page"):
        doc.to_bytes()
    outer.close()
    outer.close()  # closing twice does nothing
    doc.to_bytes()


def test_version_and_pdfa():
    doc = Document(version="1.4")
    with doc.add_page().layer(doc.add_layer("A")):
        pass
    with pytest.raises(ValueError, match="1.5"):
        doc.to_bytes()
    doc = Document()
    doc.pdfa = "2b"
    doc.add_layer("Print only", visible=False, printable=True)
    doc.add_page()
    with pytest.raises(ValueError, match="PDF/A"):
        doc.to_bytes()
    doc = Document()
    doc.pdfa = "2b"
    doc.add_layer("Plain", visible=False)
    doc.add_page()
    config = PdfReader(doc.to_bytes()).catalog["OCProperties"]["D"]
    assert config["Name"] == PdfString(b"Layers") and "AS" not in config


def test_layers_and_tagged_content():
    doc = Document()
    doc.tagged = True
    layer = doc.add_layer("Notes")
    page = doc.add_page()
    with page.layer(layer):
        page.draw_text("Tagged", 72, 700)  # its own marked content, inside the layer's
        mark = page.mark("P")
        with pytest.raises(ValueError, match="marked content"):
            page.layer(layer)
        with pytest.raises(ValueError, match="marked content"):
            page._scopes[-1].close()
        mark.close()
    with page.mark("P"):
        with pytest.raises(ValueError, match="inside marked content"):
            page.layer(layer)
    reader = PdfReader(doc.to_bytes())
    content = reader.decode_stream(reader.resolve(reader.pages[0]["Contents"]))
    assert content.startswith(b"/OC /OC1 BDC\n/P <</MCID 0>> BDC")
    assert content.count(b"BDC") == content.count(b"EMC")


def _existing(**catalog_entries) -> bytes:
    writer = PdfWriter(version="1.4")
    pages = writer.reserve()
    page = writer.add({"Type": PdfName("Page"), "Parent": pages, "MediaBox": [0, 0, 100, 100]})
    writer.set(pages, {"Type": PdfName("Pages"), "Kids": [page], "Count": 1})
    catalog = {"Type": PdfName("Catalog"), "Pages": pages}
    for key, build in catalog_entries.items():
        catalog[key] = build(writer)
    return writer.to_bytes(writer.add(catalog))


def test_editor_adds_layers():
    for incremental in (False, True):
        editor = Editor(PdfReader(_existing()))
        watermark = editor.add_layer("Watermark", visible=False, printable=True)
        page = editor.page(0)
        with page.layer(watermark):
            page.draw_text("Copy", 10, 10)
        with page.under.layer(watermark):
            page.under.draw_text("Under", 10, 50)
        reader = PdfReader(editor.to_bytes(incremental))
        assert reader.layers() == [LayerInfo("Watermark", False, printable=True)]
        assert reader.version == "1.5"  # optional content needs PDF 1.5
        assert reader.extract_text(0) == "Under\nCopy"


def test_editor_keeps_existing_layers():
    def ocproperties(writer):
        old = writer.add({"Type": PdfName("OCG"), "Name": PdfString(b"Old")})
        hidden = writer.add(PdfArray([old]))
        config = writer.add({"BaseState": PdfName("OFF"), "ON": [old], "OFF": hidden, "Order": [old]})
        return writer.add({"OCGs": [old], "D": config})

    data = _existing(OCProperties=ocproperties)
    assert PdfReader(data).layers() == [LayerInfo("Old", False)]
    editor = Editor(PdfReader(data))
    parent = editor.add_layer("New")
    editor.add_layer("Child", visible=False, parent=parent)
    for incremental in (False, True):
        reader = PdfReader(editor.to_bytes(incremental))
        assert reader.layers() == [LayerInfo("Old", False), LayerInfo("New", True),
                                   LayerInfo("Child", False, parent=1)]


def test_hostile_configurations():
    def ocproperties(writer):
        a = writer.add({"Type": PdfName("OCG"), "Name": PdfString(b"A")})
        b = writer.add({"Type": PdfName("OCG"), "Name": PdfString(b"B")})
        loop = writer.reserve()
        # A loop in Order, each layer nested under the other, a group listed twice, a non-group.
        writer.set(loop, PdfArray([a, PdfArray([b, PdfArray([a]), loop]), loop]))
        return {"OCGs": [a, b, a, 5, PdfReference(999)],
                "D": {"Order": loop, "OFF": [b, 7, PdfReference(999)], "Locked": PdfString(b"no")}}

    layers = PdfReader(_existing(OCProperties=ocproperties)).layers()
    assert layers == [LayerInfo("A", True), LayerInfo("B", False, parent=0)]
    assert PdfReader(_existing(OCProperties=lambda w: 5)).layers() == []
    assert PdfReader(_existing(OCProperties=lambda w: {"OCGs": 5})).layers() == []


def test_order_is_read_within_a_budget(monkeypatch):
    # A direct array repeated in Order is looked at each time: the items looked at in all are
    # bounded, not the arrays and the items of each separately.
    from pdflib import layers as layers_module

    def ocproperties(writer):
        groups = [writer.add({"Type": PdfName("OCG"), "Name": PdfString(b"G%d" % i)}) for i in range(4)]
        nested = PdfArray([groups[2], PdfArray([groups[3]])])
        return {"OCGs": groups, "D": {"Order": [groups[0], PdfArray([groups[1], nested])]}}

    data = _existing(OCProperties=ocproperties)
    assert [layer.parent for layer in PdfReader(data).layers()] == [None, 0, 1, 2]
    monkeypatch.setattr(layers_module, "MAX_ORDER_ITEMS", 6)  # the outer array and its two items, the inner and its two
    assert [layer.parent for layer in PdfReader(data).layers()] == [None, 0, None, None]
