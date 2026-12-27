"""Object streams that hold far more than their file, and damaged objects that many others name."""

import random

import pytest
from test_shared_objects import pdf, stream

from pdflib import PdfReader, PdfSyntaxError, PdfUnsupportedError
from pdflib.parser import Parser
from pdflib.reader import _read_header


def packed(*parts):
    """What RunLengthDecode makes ``parts`` of: texts, and characters with how many times 128 of them there are."""
    return "".join((chr(129) + part[0]) * part[1] if isinstance(part, tuple)
                   else "".join(chr(len(part[i : i + 128]) - 1) + part[i : i + 128] for i in range(0, len(part), 128))
                   for part in parts)


def object_stream(count, first, *parts):
    return stream(f"/Type/ObjStm/N {count}/First {first}/Filter/RunLengthDecode", packed(*parts))


@pytest.mark.parametrize("parts, readable", [
    (["[", ("/", 1600), "]"], 4),  # an array of 204,800 names, 217,601 with one for each 16 bytes
    (["(" * 128, ("(", 799), (")", 800)], 4),  # parentheses in a string
    (["(", ("a", 24_576), ")"], 6),  # a string of 3 MB
])
def test_what_object_streams_hold_is_limited(parts, readable):
    # As much as 1,048,576 objects, and 4 for each byte of the file.
    header = "".join(f"{100 + i} 0 " for i in range(8))
    reader = PdfReader(pdf({4: object_stream(8, len(header), header, *parts)}, compressed={100 + i: (4, i) for i in range(8)}))
    first = reader.get(100)
    assert all(reader.get(100 + i) == first for i in range(readable))
    for i in range(readable, 8):
        with pytest.raises(PdfSyntaxError, match="the object streams hold too much for the size of the file"):
            reader.get(100 + i)
    assert reader.get(100 + readable - 1) == first  # what was read stays


def test_object_streams_that_do_not_fit_in_memory_together():
    # Each is 33 MB, and 64 MB are kept. So all of the first is read when it is needed again, and it is not decoded 500 times.
    header = ["".join(f"{1000 + 2 * i + k} {2 * i} " for i in range(500)) for k in range(2)]
    values = [" ".join(str((i + k) % 10) for i in range(500)) for k in range(2)]
    reader = PdfReader(pdf({4 + k: object_stream(500, len(header[k]), header[k] + values[k], (" ", 270_000)) for k in range(2)},
                           compressed={1000 + i: (4 + i % 2, i // 2) for i in range(1000)}))
    assert [reader.get(1000 + i).value for i in range(1000)] == [(i // 2 + i % 2) % 10 for i in range(1000)]


def test_a_damaged_object_is_read_once():
    reader = PdfReader(pdf({5000: "[" + "1 " * 100_000 + "(", **{
        6000 + i: "<</Length 5000 0 R>>stream\nabc\nendstream" for i in range(2000)}}))
    assert all(reader.get(6000 + i).data == b"abc" for i in range(2000))
    errors = set()
    for _ in range(1000):
        with pytest.raises(PdfSyntaxError, match=r"^unterminated string \(at byte \d+\)$") as error:
            reader.get(5000)
        errors.add((str(error.value), error.value.offset))
    assert len(errors) == 1
    assert reader.repaired  # in case its offset was wrong


def test_a_damaged_object_stream_is_decoded_once():
    header = "".join(f"{1000 + i} 0 " for i in range(999))
    reader = PdfReader(pdf({4: object_stream(1000, len(header), header, ("a", 200_000))},
                           compressed={1000 + i: (4, i) for i in range(1000)}))
    for i in range(1000):
        with pytest.raises(PdfSyntaxError, match="expected an integer, found b?'aaaaaaaaaaaaaaaaaaaa'"):
            reader.get(1000 + i)


def test_an_object_that_could_not_be_read_yet():
    # The length of the object stream is in it. So the length cannot be read while the stream is, but it can be later.
    objects = {4: "<</Type/ObjStm/N 1/First 5/Length 100 0 R>>stream\n100 0 8\nendstream"}
    for order in ([4, 100], [100, 4]):
        reader = PdfReader(pdf(objects, compressed={100: (4, 0)}))
        values = {number: reader.get(number) for number in order}
        assert values[100].value == 8
        assert values[4].data == b"100 0 8"


def test_reading_the_header_of_an_object_stream():
    def slowly(data, count, first):
        parser = Parser(data)
        return [(parser.read_int(), first + parser.read_int()) for _ in range(count)]

    def outcome(read, *args):
        try:
            return read(*args)
        except PdfSyntaxError as error:
            return str(error)

    rng = random.Random(7)
    pieces = [b"1", b"23", b"456", b"0" * 30 + b"7", b"9" * 19, b"+5", b"-6", b" ", b" ", b" ", b"\n", b"\r\n", b"\t", b"\x00", b"%c\n", b"[", b"x"]
    weights = [9, 9, 9, 1, 1, 1, 1, 9, 9, 9, 3, 3, 3, 1, 1, 1, 1]
    for _ in range(3000):
        data = b"".join(rng.choices(pieces, weights, k=rng.randrange(20)))
        args = data, rng.randrange(-1, 6), rng.randrange(100)
        assert outcome(_read_header, *args) == outcome(slowly, *args), args


def test_an_object_stream_with_a_filter_that_does_not_exist():
    objects = {4: stream("/Type/ObjStm/N 2/First 8/Filter/Nope", "7 0 8 2 1 2")}
    reader = PdfReader(pdf(objects, compressed={7: (4, 0), 8: (4, 1)}))
    for number in (7, 7, 8):
        with pytest.raises(PdfUnsupportedError, match="Nope"):
            reader.get(number)
