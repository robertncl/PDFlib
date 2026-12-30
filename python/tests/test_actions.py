"""Actions of links, bookmarks, pages and documents: written, listed, and changed in existing files."""

import hashlib
import time

import pypdf
import pytest

from pdflib import Action, Document, Editor, PdfPermissionError, PdfReader, PdfSyntaxError, Permission
from test_shared_objects import pdf, refs, stream

# Built the same way in the Java and .NET suites.
NEW_SHA256 = "b08a0037355f56b011db27dc0e6b6625d7de7f3938a2d1491bd653ca5d302738"
UPDATE_SHA256 = "b887ac32fad4ea15233adc571cdff9142f8c3843dbcfd4f8f92aaae1c7923f41"


def made() -> bytes:
    doc = Document()
    first, second = doc.add_page(400, 400), doc.add_page(400, 400)
    plan = doc.add_layer("Plan", visible=False)
    notes = doc.add_layer("Notes")
    first.add_link(10, 10, 80, 12, "https://example.com/", "home")
    actions = [
        Action.go_to(second), Action.go_to(second, 300), Action.go_to_file("annex/b.pdf", 2),
        Action.go_to_file("\u00e9.pdf", top=100.5, new_window=True), Action.launch("notes.txt", new_window=False),
        Action.named("Print"), Action.javascript("app.alert('\u20ac');"),
        Action.submit_form("https://example.com/form", "xfdf", ["name", "address.city"], include_empty=True),
        Action.submit_form("https://example.com/form", "html", ["secret"], exclude=True),
        Action.submit_form("https://example.com/form"), Action.reset_form(), Action.reset_form(["a", "b"], exclude=True),
        Action.hide(["name"]), Action.hide(["name", "address.city"], hidden=False),
        Action.set_layers(show=[plan], hide=[notes]).then(Action.named("NextPage"), Action.set_layers(toggle=[plan])),
        Action.uri("https://example.com/a").then(Action.javascript("1;").then(Action.javascript("2;"))),
    ]
    for i, action in enumerate(actions):
        first.add_action_link(10, 30 + 20 * i, 80, 12, action, f"action {i}" if i else None)
    first.on_open = Action.javascript("opened();")
    second.on_open = second.on_close = Action.go_to(first)
    doc.open_action = Action.go_to(second, top=200).then(Action.named("Print"))
    doc.add_script("tools", "function opened() {}")
    doc.add_script("a script", "var x = 1;")
    top = doc.add_bookmark("Second", second)
    top.add("Web", Action.uri("https://example.com/"))
    doc.add_bookmark("Print", Action.named("Print"))
    return doc.to_bytes()


def edited(incremental: bool = True) -> bytes:
    editor = Editor(PdfReader(made()))
    page = editor.page(1)
    page.add_action_link(10, 10, 50, 10, Action.go_to(editor.page(0), 50))
    page.add_action_link(10, 30, 50, 10, Action.set_layers(hide=[editor.add_layer("New")]))
    page.on_close = Action.javascript("closed();")
    editor.open_action = Action.go_to(page)
    editor.add_script("tools", "function opened() { return 1; }")  # in place of the one it has
    editor.add_script("b", "2;")
    return editor.to_bytes(incremental)


def listed(data: bytes) -> list[str]:
    out = []
    for a in PdfReader(data).actions():
        where = a.place + ("" if a.page is None else f" {a.page}") + ("" if a.name is None else f" {a.name}")
        out.append(f"{where}, {a.trigger}: {a.kind}" + ("" if a.value is None else f" {a.value}")
                   + ("" if a.target is None else f" -> {a.target}"))
    return out


NEW = [
    "document, open: GoTo -> 1", "document, open: Named Print", "script a script, open: JavaScript var x = 1;",
    "script tools, open: JavaScript function opened() {}", "page 0, open: JavaScript opened();",
    "annotation 0, click: URI https://example.com/", "annotation 0, click: GoTo -> 1", "annotation 0, click: GoTo -> 1",
    "annotation 0, click: GoToR annex/b.pdf -> 2", "annotation 0, click: GoToR \u00e9.pdf -> 0",
    "annotation 0, click: Launch notes.txt", "annotation 0, click: Named Print",
    "annotation 0, click: JavaScript app.alert('\u20ac');", *["annotation 0, click: SubmitForm https://example.com/form"] * 3,
    *["annotation 0, click: ResetForm"] * 2, *["annotation 0, click: Hide"] * 2, "annotation 0, click: SetOCGState",
    "annotation 0, click: Named NextPage", "annotation 0, click: SetOCGState", "annotation 0, click: URI https://example.com/a",
    "annotation 0, click: JavaScript 1;", "annotation 0, click: JavaScript 2;", "page 1, open: GoTo -> 0",
    "page 1, close: GoTo -> 0", "bookmark Web, click: URI https://example.com/", "bookmark Print, click: Named Print"]


def test_identical_across_languages():
    assert hashlib.sha256(made()).hexdigest() == NEW_SHA256
    assert hashlib.sha256(edited()).hexdigest() == UPDATE_SHA256


def test_written_and_listed():
    data = made()
    assert listed(data) == NEW
    reader = PdfReader(data)
    actions = [a["A"].to_bytes().decode("latin-1") for a in map(reader.resolve, reader.pages[0]["Annots"])][1:]
    assert actions[1].endswith("/XYZ null 300 null] >>")
    assert actions[2] == "<< /S /GoToR /F << /Type /Filespec /F (annex/b.pdf) /UF (annex/b.pdf) >> /D [2 /Fit] >>"
    assert actions[3].endswith("/D [0 /XYZ null 100.5 null] /NewWindow true >>")
    assert actions[7] == ("<< /S /SubmitForm /F << /Type /Filespec /FS /URL /F (https://example.com/form) >> "
                          "/Fields [(name) (address.city)] /Flags 34 >>")
    assert actions[8].endswith("/Fields [(secret)] /Flags 5 >>") and "Flags" not in actions[9]
    assert actions[10:14] == ["<< /S /ResetForm >>", "<< /S /ResetForm /Fields [(a) (b)] /Flags 1 >>",
                              "<< /S /Hide /T [(name)] /H true >>", "<< /S /Hide /T [(name) (address.city)] /H false >>"]
    groups = reader.catalog["OCProperties"]["OCGs"].to_bytes().decode()[1:-1].split(" 0 R")
    plan, notes = (number.strip() + " 0 R" for number in groups[:2])
    assert actions[14] == (f"<< /S /SetOCGState /State [/ON {plan} /OFF {notes}] /Next [<< /S /Named /N /NextPage >> "
                           f"<< /S /SetOCGState /State [/Toggle {plan}] >>] >>")


def test_other_readers():
    reader = pypdf.PdfReader(__import__("io").BytesIO(made()))
    assert reader.trailer["/Root"]["/OpenAction"]["/S"] == "/GoTo"
    assert list(reader.trailer["/Root"]["/Names"]["/JavaScript"]["/Names"])[::2] == ["a script", "tools"]


@pytest.mark.parametrize("incremental", [False, True])
def test_editing(incremental):
    got = listed(edited(incremental))
    assert got[:5] == ["document, open: GoTo -> 1", "script a script, open: JavaScript var x = 1;", "script b, open: JavaScript 2;",
                       "script tools, open: JavaScript function opened() { return 1; }", "page 0, open: JavaScript opened();"]
    assert got[5:-6] == NEW[5:-4]
    assert got[-6:] == ["page 1, open: GoTo -> 0", "page 1, close: JavaScript closed();", "annotation 1, click: GoTo -> 0",
                        "annotation 1, click: SetOCGState", *NEW[-2:]]


def test_a_deleted_page():
    editor = Editor(PdfReader(made()))
    editor.open_action = Action.go_to(editor.page(1))
    editor.delete_page(1)
    with pytest.raises(ValueError):
        editor.to_bytes()
    editor.open_action = None
    assert listed(editor.to_bytes())[0] == "script a script, open: JavaScript var x = 1;"  # that of the file is gone


def test_what_is_refused():
    doc, other = Document(), Document()
    page, foreign = doc.add_page(), other.add_page()
    for wrong in (
        lambda: Action.uri("a b\n"), lambda: Action.named("Quit"), lambda: Action.javascript(""), lambda: Action.launch(""),
        lambda: Action.go_to_file("a.pdf", -1), lambda: Action.go_to(page, float("nan")), lambda: Action.submit_form("x", "doc"),
        lambda: Action.submit_form("\u00e9"), lambda: Action.reset_form([]), lambda: Action.reset_form(exclude=True),
        lambda: Action.hide([]), lambda: Action.set_layers(),
        lambda: page.add_action_link(0, 0, 1, 1, Action.uri("a").then(Action.go_to(foreign))),
        lambda: page.add_action_link(0, 0, 1, 1, Action.set_layers(show=[other.add_layer("x")])),
        lambda: setattr(doc, "open_action", Action.go_to(foreign)), lambda: setattr(page, "on_open", Action.go_to(foreign)),
        lambda: doc.add_bookmark("x", Action.uri("a"), top=3), lambda: doc.add_script("", "1"), lambda: doc.add_script("a", ""),
        lambda: (doc.add_script("a", "1"), doc.add_script("a", "2")),
    ):
        with pytest.raises(ValueError):
            wrong()


def test_permissions():
    doc = Document()
    doc.add_page()
    doc.encrypt("", "owner", Permission.ANNOTATE)
    data = doc.to_bytes()
    editor = Editor(PdfReader(data))
    editor.page(0).add_action_link(0, 0, 9, 9, Action.named("Print"))
    assert listed(editor.to_bytes()) == ["annotation 0, click: Named Print"]
    for change in (lambda e: setattr(e, "open_action", Action.named("Print")), lambda e: e.add_script("a", "1"),
                   lambda e: setattr(e.page(0), "on_open", Action.named("Print"))):
        editor = Editor(PdfReader(data))
        change(editor)
        with pytest.raises(PdfPermissionError):
            editor.to_bytes()


def test_pdfa_and_pdfua():
    changes = {
        "scripts": lambda d: d.add_script("a", "1"),
        "opening and closing": lambda d: setattr(d.pages[0], "on_close", Action.uri("a")),
        "Launch": lambda d: setattr(d, "open_action", Action.named("NextPage").then(Action.launch("a"))),
        "Print": lambda d: d.add_bookmark("a", Action.uri("a")).add("b", Action.named("Print")),
        "JavaScript": lambda d: d.pages[0].add_action_link(0, 0, 1, 1, Action.javascript("1")),
        None: lambda d: d.pages[0].add_action_link(0, 0, 1, 1, Action.go_to_file("a.pdf").then(Action.submit_form("b"))),
    }
    for message, change in changes.items():
        doc = Document()
        doc.pdfa = "2b"
        doc.add_page()
        change(doc)
        if message is None:
            assert len(listed(doc.to_bytes())) == 2
        else:
            with pytest.raises(ValueError, match=message):
                doc.to_bytes()
    doc = Document()
    doc.pdfua = True
    doc.language, doc.info.title = "en", "Title"
    page = doc.add_page()
    page.add_action_link(0, 0, 1, 1, Action.go_to_file("annex.pdf"))  # its path describes it
    assert PdfReader(doc.to_bytes()).annotations(0)[0].contents == "annex.pdf"
    page.add_action_link(0, 0, 1, 1, Action.named("Print"))
    with pytest.raises(ValueError, match="description, for each link"):
        doc.to_bytes()


def test_what_files_have():
    script = "app.alert(1);"
    reader = PdfReader(pdf({
        3: "<</S/JavaScript/JS 4 0 R/Next 5 0 R>>", 4: stream("", script), 5: "<</S/Launch/Win<</F(cmd.exe)>>/Next[3 0 R 6 0 R]>>",
        6: "<</S/GoTo/D(there)/Next<</S/ImportData/F(\\\\\\\\host\\\\a.fdf)>>>>", 7: "<</Names[(there)[10 0 R/Fit]]>>",
        20: "<</T(a)/Kids[21 0 R]>>", 21: "<</Parent 20 0 R/T(b)/FT/Tx/Subtype/Widget/AA<</K 3 0 R/E<</S/URI/URI(x)>>>>/A<</S/ResetForm>>>>",
        22: "<</T(c)/FT/Tx/Kids[23 0 R]/AA<</C<</S/JavaScript/JS(sum)>>>>>>", 23: "<</Parent 22 0 R/Subtype/Widget>>",
        26: "<</T(d)/FT/Tx/Subtype/Widget/AA<</F<</S/JavaScript/JS(no)>>>>>>",  # on no page
        24: "<</Title(t)/A<</S/Rendition/JS(r)>>/First 25 0 R>>", 25: "<</Title(u)/Dest[10 0 R/Fit]/Next 24 0 R>>",
    }, "/OpenAction[10 0 R/Fit]/AA<</WP<</S/JavaScript/JS(p)>>>>/Names<</Dests 7 0 R/JavaScript<</Kids[<</Names[(s)3 0 R]>>]>>>>"
       "/AcroForm<</Fields[20 0 R 22 0 R 26 0 R]>>/Outlines<</First 24 0 R>>",
        page="/Annots[21 0 R 23 0 R<</Subtype/Link/A<</S/GoToR/F<</F(o.pdf)>>/D(n)>>>>]/AA<</C<</S/URI/URI(y)>>>>"))
    from_three = ["JavaScript " + script, "Launch cmd.exe", "GoTo -> 0", "ImportData \\\\host\\a.fdf"]
    data = [f"{a.place} {a.name}, {a.trigger}: {a.kind}" + (f" {a.value}" if a.value else "") + ("" if a.target is None else f" -> {a.target}")
            for a in reader.actions()]
    assert data == ["document None, open: GoTo -> 0", "document None, will_print: JavaScript p", *[f"script s, open: {x}" for x in from_three],
                    "page None, close: URI y", "field a.b, click: ResetForm",
                    "field a.b, enter: URI x", *[f"field a.b, keystroke: {x}" for x in from_three],
                    "annotation None, click: GoToR o.pdf", "field c, calculate: JavaScript sum", "field d, format: JavaScript no",
                    "bookmark t, click: Rendition r"]


def test_a_script_that_cannot_be_read():
    reader = PdfReader(pdf({3: "<</S/JavaScript/JS 4 0 R>>", 4: stream("/Filter/Unknown", "x")}, "/OpenAction 3 0 R"))
    assert [(a.kind, a.value) for a in reader.actions()] == [("JavaScript", None)]


def test_scripts_of_the_same_name():
    data = pdf({3: "<</Names[(a)4 0 R(a)5 0 R(c)5 0 R]>>", 4: "<</S/JavaScript/JS(4)>>", 5: "<</S/JavaScript/JS(5)>>"},
               "/Names<</JavaScript<</Kids[3 0 R 3 0 R<</Names[(b)5 0 R]>>]>>>>")
    editor = Editor(PdfReader(data))
    editor.add_script("bb", "6")
    assert [(a.name, a.value) for a in PdfReader(editor.to_bytes()).actions()] == [("a", "4"), ("b", "5"), ("bb", "6"), ("c", "5")]


def test_hostile_actions_are_quick():
    many = 20_000
    start = time.perf_counter()
    links = {100 + i: "<</Subtype/Link/A 3 0 R>>" for i in range(many)}
    page = "/Annots 6 0 R/AA<</O 3 0 R/C 3 0 R>>"
    shared = {3: "<</S/JavaScript/JS 4 0 R/Next 5 0 R>>", 4: stream("", "x" * 100_000), 5: "[3 0 R 1]",
              6: "[" + "7 0 R " * many + "]", 7: "<</Subtype/Link/A 3 0 R/AA<</E 3 0 R/X 3 0 R>>>>", 8: f"[{refs(100, 100 + many)}]"}
    actions = PdfReader(pdf({**shared, **links, 11: "<</Type/Page/Parent 2 0 R/Annots 8 0 R>>"}, "/OpenAction 3 0 R",
                            pages=500, page=page)).actions()
    assert len(actions) > many and len({id(a.value) for a in actions}) == 1  # one copy of the script
    # Not cut short, which could hide a script: refused.
    long = {**shared, **links, 5: "[" + "3 0 R 1 " * many + "]", 11: "<</Type/Page/Parent 2 0 R/Annots 8 0 R>>"}
    chain = {i: f"<</S/URI/URI(a)/Next {i + 1} 0 R>>" for i in range(5000, 5000 + many)}
    chain[5000 + many] = "<</S/Named/N/Print/Next 5000 0 R>>"
    for data in (pdf(long, "/OpenAction 3 0 R", pages=500, page=page),
                 pdf(chain, "/OpenAction 5000 0 R", page="/Annots[" + "<</A 5000 0 R>>" * 100 + "]")):
        with pytest.raises(PdfSyntaxError, match="more than 500000 actions"):
            PdfReader(data).actions()
    assert time.perf_counter() - start < 10
