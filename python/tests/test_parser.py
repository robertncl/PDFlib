import pytest

from pdflib import (
    FALSE,
    NULL,
    TRUE,
    Parser,
    PdfArray,
    PdfDictionary,
    PdfInteger,
    PdfName,
    PdfReal,
    PdfReference,
    PdfStream,
    PdfString,
    PdfSyntaxError,
)


def parse(data: bytes):
    return Parser(data).parse_object()


def test_keywords():
    assert parse(b"true") is TRUE
    assert parse(b"false") is FALSE
    assert parse(b"null") is NULL


@pytest.mark.parametrize(
    "text, expected",
    [
        (b"0", PdfInteger(0)),
        (b"+17", PdfInteger(17)),
        (b"-98", PdfInteger(-98)),
        (b"34.5", PdfReal(34.5)),
        (b"-3.62", PdfReal(-3.62)),
        (b"+123.6", PdfReal(123.6)),
        (b"4.", PdfReal(4.0)),
        (b"-.002", PdfReal(-0.002)),
        (b"0.0", PdfReal(0.0)),
        (b"9223372036854775807", PdfInteger(9223372036854775807)),
        (b"9223372036854775808", PdfReal(9223372036854775808.0)),
    ],
)
def test_numbers(text, expected):
    # Examples from ISO 32000-1 7.3.3, plus 64-bit limits shared with Java and .NET.
    assert parse(text) == expected


@pytest.mark.parametrize("text", [b"1.2.3", b"--5", b".", b"-", b"12abc", b"obj"])
def test_bad_tokens(text):
    with pytest.raises(PdfSyntaxError):
        parse(text)


def test_literal_strings():
    # Examples from ISO 32000-1 7.3.4.2.
    assert parse(b"(This is a string)") == PdfString(b"This is a string")
    assert parse(b"(Strings may contain balanced parentheses ( ) and\nspecial characters (*!&}^% and so on).)") == PdfString(
        b"Strings may contain balanced parentheses ( ) and\nspecial characters (*!&}^% and so on)."
    )
    assert parse(b"()") == PdfString(b"")
    assert parse(b"(These \\\ntwo strings \\\r\nare the same.)") == PdfString(b"These two strings are the same.")
    assert parse(b"(This string has an end-of-line at the end of it.\n)") == PdfString(
        b"This string has an end-of-line at the end of it.\n"
    )


def test_literal_string_escapes():
    assert parse(b"(\\n\\r\\t\\b\\f\\(\\)\\\\)") == PdfString(b"\n\r\t\b\f()\\")
    assert parse(b"(\\101\\60x\\0053\\377\\777)") == PdfString(b"A0x\x053\xff\xff")
    assert parse(b"(\\q)") == PdfString(b"q")  # unknown escapes drop the backslash


def test_literal_string_end_of_line_normalized():
    assert parse(b"(a\r\nb\rc\nd)") == PdfString(b"a\nb\nc\nd")


def test_hex_strings():
    assert parse(b"<4E6F762073686D6F7A206B6120706F702E>") == PdfString(b"Nov shmoz ka pop.")
    assert parse(b"<90 1f a3>") == PdfString(b"\x90\x1f\xa3")
    assert parse(b"<901FA>") == PdfString(b"\x90\x1f\xa0")  # odd digit count
    assert parse(b"<>") == PdfString(b"")
    assert parse(b"<AB>").hex is True
    with pytest.raises(PdfSyntaxError):
        parse(b"<4G>")


def test_names():
    # Examples from ISO 32000-1 Table 4.
    assert parse(b"/Name1") == PdfName("Name1")
    assert parse(b"/A;Name_With-Various***Characters?") == PdfName("A;Name_With-Various***Characters?")
    assert parse(b"/1.2") == PdfName("1.2")
    assert parse(b"/$$") == PdfName("$$")
    assert parse(b"/@pattern") == PdfName("@pattern")
    assert parse(b"/.notdef") == PdfName(".notdef")
    assert parse(b"/lime#20Green") == PdfName("lime Green")
    assert parse(b"/paired#28#29parentheses") == PdfName("paired()parentheses")
    assert parse(b"/The_Key_of_F#23_Minor") == PdfName("The_Key_of_F#_Minor")
    assert parse(b"/A#42") == PdfName("AB")
    assert parse(b"/") == PdfName("")
    assert parse(b"/Caf#C3#A9") == PdfName("Café")
    assert parse(b"/Caf#E9") == PdfName("Café")  # not UTF-8: bytes kept as Latin-1
    assert parse(b"/A#4") == PdfName("A#4")  # an incomplete escape is kept literally


def test_arrays():
    assert parse(b"[549 3.14 false (Ralph) /SomeName]") == PdfArray(
        [549, 3.14, FALSE, PdfString(b"Ralph"), PdfName("SomeName")]
    )
    assert parse(b"[]") == PdfArray()
    assert parse(b"[[1][2]]") == PdfArray([[1], [2]])
    assert parse(b"[1 2 3]") == PdfArray([1, 2, 3])


def test_references():
    assert parse(b"12 0 R") == PdfReference(12, 0)
    assert parse(b"[1 0 R 2 3 R 4 5]") == PdfArray([PdfReference(1), PdfReference(2, 3), 4, 5])
    # Object number 0 is never a reference target, so "0 0 R" is not a reference.
    with pytest.raises(PdfSyntaxError):
        parse(b"[0 0 R]")


def test_dictionaries():
    d = parse(b"<< /Type /Example /Subtype /DictionaryExample /Version 0.01 /IntegerItem 12 "
              b"/StringItem (a string) /Subdictionary << /Item1 0.4 /Item2 true /LastItem (not!) "
              b"/VeryLastItem (OK) >> >>")
    assert d["Type"] == PdfName("Example")
    assert d["Version"] == PdfReal(0.01)
    assert d["Subdictionary"]["VeryLastItem"] == PdfString(b"OK")
    assert parse(b"<<>>") == PdfDictionary()
    assert parse(b"<</A/B/C[1]>>") == PdfDictionary({"A": PdfName("B"), "C": [1]})
    assert "Gone" not in parse(b"<< /Gone null >>")


def test_dictionary_key_must_be_name():
    with pytest.raises(PdfSyntaxError):
        parse(b"<< (key) 1 >>")


def test_comments_are_whitespace():
    assert parse(b"% comment\n[1 % inside\n 2]") == PdfArray([1, 2])
    assert parse(b"(100% literal)") == PdfString(b"100% literal")


@pytest.mark.parametrize("text", [b"(unterminated", b"<414", b"[1 2", b"<< /A 1", b""])
def test_unterminated(text):
    with pytest.raises(PdfSyntaxError):
        parse(text)


def test_indirect_object():
    number, generation, obj = Parser(b"12 0 obj\n(Brillig)\nendobj").parse_indirect()
    assert (number, generation, obj) == (12, 0, PdfString(b"Brillig"))


def test_stream_with_correct_length():
    data = b"1 0 obj\n<< /Length 5 >>\nstream\r\nhello\r\nendstream\nendobj"
    _, _, obj = Parser(data).parse_indirect()
    assert isinstance(obj, PdfStream) and obj.data == b"hello"


def test_stream_with_wrong_length_uses_endstream():
    data = b"1 0 obj\n<< /Length 99 >>\nstream\nhello world\nendstream\nendobj"
    _, _, obj = Parser(data).parse_indirect()
    assert obj.data == b"hello world"


def test_stream_with_indirect_length():
    data = b"1 0 obj\n<< /Length 2 0 R >>\nstream\nab\nendstream\nendobj"
    _, _, obj = Parser(data, resolve=lambda ref: PdfInteger(2)).parse_indirect()
    assert obj.data == b"ab"
    _, _, obj = Parser(data).parse_indirect()  # no resolver: falls back to endstream
    assert obj.data == b"ab"


def test_missing_endobj_is_tolerated():
    parser = Parser(b"1 0 obj 42 2 0 obj 43 endobj")
    assert parser.parse_indirect() == (1, 0, PdfInteger(42))
    assert parser.parse_indirect() == (2, 0, PdfInteger(43))


def test_nesting_limit():
    assert parse(b"[" * 256 + b"]" * 256) is not None
    with pytest.raises(PdfSyntaxError):
        parse(b"[" * 257 + b"]" * 257)
    with pytest.raises(PdfSyntaxError):
        parse(b"<</A " * 300)


def test_read_int():
    assert Parser(b" +5 ").read_int() == 5
    for text in (b"+-5", b"5.0", b"x", b"99999999999999999999"):
        with pytest.raises(PdfSyntaxError):
            Parser(text).read_int()


def test_null_byte_in_name_is_a_syntax_error():
    with pytest.raises(PdfSyntaxError):
        parse(b"/A#00B")


@pytest.mark.parametrize("text", [b"9" * 400, b"-" + b"9" * 400, b"9" * 400 + b".5", b"9" * 5000])
def test_numbers_too_large_for_a_double(text):
    with pytest.raises(PdfSyntaxError):
        parse(text)


def test_long_integer_is_read_as_a_real():
    assert parse(b"1" + b"0" * 30) == PdfReal(1e30)
    assert parse(b"0" * 40 + b"7") == PdfInteger(7)  # leading zeros do not count
    assert parse(b"0" * 5000 + b"7") == PdfInteger(7)  # more digits than Python's int() takes
    assert parse(b"-" + b"0" * 5000 + b"7") == PdfInteger(-7)
    assert Parser(b"0" * 5000 + b"12 ").read_int() == 12
    assert Parser(b"-" + b"0" * 5000 + b"12 ").read_int() == -12


def test_limit_ends_the_data():
    data = b"(abc) (def)"
    assert Parser(data, limit=5).parse_object() == PdfString(b"abc")
    with pytest.raises(PdfSyntaxError):
        Parser(data, 6, limit=9).parse_object()  # "(de" is unterminated within the limit
    with pytest.raises(PdfSyntaxError):
        Parser(b"<< /A 1 >>", limit=9).parse_object()  # ">>" is cut in half


def test_stream_endstream_search_stops_at_limit():
    data = b"1 0 obj << >> stream\nab\n2 0 obj 5 endobj endstream"
    with pytest.raises(PdfSyntaxError):
        Parser(data, limit=data.index(b"2 0 obj")).parse_indirect()
    assert Parser(data).parse_indirect()[2].data.startswith(b"ab")


def test_parse_indirect_checks_the_number_first():
    with pytest.raises(PdfSyntaxError, match="expected object 2"):
        Parser(b"1 0 obj (never read").parse_indirect(expected=2)


def test_lexer_edges():
    # The lexer passes over runs of bytes at once; these are the places a run ends.
    assert parse(b"/A#") == PdfName("A#")
    assert parse(b"/A##41") == PdfName("A#A")
    assert parse(b"/A#4G") == PdfName("A#4G")
    assert Parser(b"/A#41", limit=4).parse_object() == PdfName("A#4")  # the limit cuts the escape
    assert Parser(b"/AB/C", limit=3).parse_object() == PdfName("AB")
    assert parse(b"<\x00 4\t1\r\n4\x0c2 >") == PdfString(b"AB")
    with pytest.raises(PdfSyntaxError, match="'G'") as info:
        parse(b"<41 4G>")
    assert info.value.offset == 5
    with pytest.raises(PdfSyntaxError, match="unterminated hex"):
        Parser(b"<4142>", limit=5).parse_object()
    assert parse(b"(a\\)b(c)d\re\r\nf)") == PdfString(b"a)b(c)d\ne\nf")
    with pytest.raises(PdfSyntaxError, match="unterminated string"):
        Parser(b"(abc)", limit=4).parse_object()
    p = Parser(b"  % comment\r\n%\n  1 % no end of line")
    assert p.read_token() == b"1" and p.at_end()
    p = Parser(b"abc", 5)  # a position past the end stays where it is
    p.skip_whitespace()
    assert p.pos == 5 and p.read_token() == b""
