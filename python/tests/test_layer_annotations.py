"""Annotations, links and form fields in layers, and changing an existing file's layers."""

import hashlib

import pytest

from pdflib import Document, Editor, LayerInfo, PdfArray, PdfName, PdfReader, PdfString, PdfWriter

from test_layers import sample as layers_sample


def sample() -> Document:
    """Built the same way in the Java and .NET suites; see SAMPLE_SHA256."""
    doc = Document()
    notes = doc.add_layer("Notes")
    form = doc.add_layer("Form", visible=False)
    page = doc.add_page(300, 300)
    other = doc.add_page(300, 300)
    page.add_note(20, 260, "Outside")
    with page.layer(notes):
        page.add_note(60, 260, "Inside", author="A")
        page.add_link(20, 200, 100, 20, "https://example.com")
        page.add_page_link(20, 170, 100, 20, other)
        page.add_highlight(20, 140, 100, 20)
        with page.layer(form):
            page.add_text_field("name", 20, 100, 120, 20, "Ada")
            page.add_checkbox("agree", 150, 100)
            page.add_radio_group("size", [("S", 20, 60), ("L", 50, 60)], selected="L")
            page.add_combo_box("color", 150, 60, 100, 20, ["Red", "Green"], "Green")
        page.add_stamp(150, 20, 120, 30, "Approved")
    page.add_link(20, 20, 100, 20, "https://example.org")
    return doc


SAMPLE_SHA256 = "249827f668a13506600198d76feccbeebb79682587f4534d9720d712deacdb71"

# layers_sample() changed by changes(); its bytes, saved whole.
CHANGED_SHA256 = "d553c41d040ae0eacf0dc95617deee7b625442b10e39f309085e8edc51ea230e"


def changes(editor: Editor) -> None:
    editor.set_layer_visible(1, True)  # Draft
    editor.set_layer_visible(4, True)  # Français, which hides English
    editor.set_layer_locked(2, False)  # Grid
    editor.set_layer_locked(0, True)  # Notes
    editor.set_layer_visible(0, False)


def _oc(reader: PdfReader, d) -> str | None:
    ref = d.get("OC")
    if ref is None:
        return None
    return reader.resolve(ref)["Name"].to_text()


def test_sample_is_identical_across_languages():
    assert hashlib.sha256(sample().to_bytes()).hexdigest() == SAMPLE_SHA256


def test_annotations_and_fields_go_in_the_open_layer():
    reader = PdfReader(sample().to_bytes())
    found = [(a.subtype, a.contents, _oc(reader, a.dictionary)) for a in reader.annotations(0)]
    assert found == [
        ("Link", None, "Notes"), ("Link", None, "Notes"), ("Link", None, None),
        ("Text", "Outside", None), ("Text", "Inside", "Notes"), ("Highlight", None, "Notes"),
        ("Stamp", "Approved", "Notes"),
        ("Widget", None, "Form"), ("Widget", None, "Form"), ("Widget", None, "Form"), ("Widget", None, "Form"),
        ("Widget", None, "Form"),
    ]
    # Each radio button is a widget in the layer; the field (their parent) is not an annotation.
    radio = [reader.resolve(a.dictionary["Parent"]) for a in reader.annotations(0) if "Parent" in a.dictionary]
    assert len(radio) == 2 and "OC" not in radio[0]
    assert [f.name for f in reader.fields()] == ["name", "agree", "size", "color"]


def test_editor_annotations_go_in_the_layer_open_where_they_are_added():
    doc = Document()
    doc.add_page()
    for incremental in (False, True):
        editor = Editor(PdfReader(doc.to_bytes()))
        over, under = editor.add_layer("Over"), editor.add_layer("Under", visible=False)
        page = editor.page(0)
        with page.layer(over):
            page.add_note(10, 10, "over")
            with page.under.layer(under):
                page.under.add_link(10, 50, 20, 20, "https://example.com")
                page.under.add_text_field("f", 10, 100, 50, 20)
            page.under.add_note(10, 150, "under, no layer")
        reader = PdfReader(editor.to_bytes(incremental))
        assert [(a.subtype, _oc(reader, a.dictionary)) for a in reader.annotations(0)] == [
            ("Link", "Under"), ("Text", "Over"), ("Text", None), ("Widget", "Under")]


def test_editor_changes_existing_layers():
    data = layers_sample().to_bytes()
    for incremental in (False, True):
        editor = Editor(PdfReader(data))
        changes(editor)
        out = editor.to_bytes(incremental)
        if not incremental:
            assert hashlib.sha256(out).hexdigest() == CHANGED_SHA256
        layers = PdfReader(out).layers()
        assert [(layer.name, layer.visible, layer.locked) for layer in layers] == [
            ("Notes", False, True), ("Draft", True, False), ("Grid", True, False),
            ("English", False, False), ("Français", True, False), ("Screen only", True, False)]
        assert layers[2].parent == 0 and layers[1].printable


def test_showing_a_layer_of_a_radio_group_hides_the_others():
    editor = Editor(PdfReader(layers_sample().to_bytes()))
    editor.set_layer_visible(4, True)
    editor.set_layer_visible(3, True)  # English again: Français hides
    reader = PdfReader(editor.to_bytes())
    assert [layer.visible for layer in reader.layers()][3:5] == [True, False]
    config = reader.resolve(reader.resolve(reader.catalog["OCProperties"])["D"])
    off = [reader.resolve(ref)["Name"].to_text() for ref in reader.resolve(config["OFF"])]
    assert off == ["Draft", "Français"]


def _with_layers(base_state: str) -> bytes:
    writer = PdfWriter(version="1.5")
    pages = writer.reserve()
    page = writer.add({"Type": PdfName("Page"), "Parent": pages, "MediaBox": [0, 0, 100, 100]})
    writer.set(pages, {"Type": PdfName("Pages"), "Kids": [page], "Count": 1})
    a = writer.add({"Type": PdfName("OCG"), "Name": PdfString(b"A")})
    b = writer.add({"Type": PdfName("OCG"), "Name": PdfString(b"B")})
    on = writer.add(PdfArray([a]))  # an indirect array
    config = writer.add({"BaseState": PdfName(base_state), "ON": on, "Locked": [b], "Order": [a, b]})
    properties = writer.add({"OCGs": [a, b, {"Type": PdfName("OCG"), "Name": PdfString(b"Direct")}], "D": config})
    return writer.to_bytes(writer.add({"Type": PdfName("Catalog"), "Pages": pages, "OCProperties": properties}))


def test_base_state_off():
    data = _with_layers("OFF")
    assert [layer.visible for layer in PdfReader(data).layers()] == [True, False, False]
    editor = Editor(PdfReader(data))
    editor.set_layer_visible(0, False)
    editor.set_layer_visible(1, True)
    editor.set_layer_locked(1, False)
    reader = PdfReader(editor.to_bytes())
    assert reader.layers() == [LayerInfo("A", False), LayerInfo("B", True), LayerInfo("Direct", False)]
    config = reader.resolve(reader.resolve(reader.catalog["OCProperties"])["D"])
    assert "OFF" not in config and "Locked" not in config  # hidden by the base state; emptied


def test_changes_are_idempotent_and_layers_can_also_be_added():
    editor = Editor(PdfReader(_with_layers("ON")))
    for _ in range(2):
        editor.set_layer_visible(0, False)
        editor.set_layer_locked(0, True)
    added = editor.add_layer("Added", visible=False)
    with editor.page(0).layer(added):
        editor.page(0).add_note(10, 10, "in Added")
    reader = PdfReader(editor.to_bytes())
    assert reader.layers() == [LayerInfo("A", False, locked=True), LayerInfo("B", True, locked=True),
                               LayerInfo("Direct", True), LayerInfo("Added", False)]
    config = reader.resolve(reader.resolve(reader.catalog["OCProperties"])["D"])
    groups = reader.resolve(reader.catalog["OCProperties"])["OCGs"]
    assert [ref.number for ref in config["OFF"]] == [groups[0].number, groups[3].number]
    assert [ref.number for ref in config["Locked"]] == [groups[1].number, groups[0].number]


def test_checks():
    editor = Editor(PdfReader(_with_layers("ON")))
    with pytest.raises(IndexError, match="3 layers"):
        editor.set_layer_visible(3, True)
    with pytest.raises(IndexError):
        editor.set_layer_locked(-1, True)
    with pytest.raises(TypeError):
        editor.set_layer_visible(True, True)  # type: ignore[arg-type]
    with pytest.raises(ValueError, match="direct object"):
        editor.set_layer_visible(2, False)
    doc = Document()
    doc.add_page()
    with pytest.raises(IndexError, match="0 layers"):
        Editor(PdfReader(doc.to_bytes())).set_layer_visible(0, True)


def test_permissions():
    from pdflib import Permission, PdfPermissionError
    doc = Document()
    doc.add_layer("A")
    doc.add_page()
    doc.encrypt("", "owner", permissions=Permission.PRINT)
    editor = Editor(PdfReader(doc.to_bytes()))
    editor.set_layer_visible(0, False)
    with pytest.raises(PdfPermissionError):
        editor.to_bytes()
