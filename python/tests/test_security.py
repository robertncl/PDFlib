import hashlib
from io import BytesIO
from pathlib import Path

import pytest

from pdflib import (
    Assembler,
    Document,
    Editor,
    PdfArray,
    PdfDictionary,
    PdfName,
    PdfPasswordError,
    PdfReader,
    PdfStream,
    PdfString,
    PdfUnsupportedError,
    PdfWriter,
    Permission,
    security,
)
from pdflib import _aes
from pdflib._aes import AES, cbc_decrypt, cbc_encrypt

TESTDATA = Path(__file__).resolve().parents[2] / "testdata"

# (file, user password, permissions for the user). PDFBox wrote the first five
# with copying not allowed; pypdf wrote the last two allowing everything.
FIXTURES = [
    ("rc4-40.pdf", "user", Permission.ALL & ~Permission.COPY),
    ("rc4-128.pdf", "user", Permission.ALL & ~Permission.COPY),
    ("aes-128.pdf", "user", Permission.ALL & ~Permission.COPY),
    ("aes-256.pdf", "user", Permission.ALL & ~Permission.COPY),
    ("aes-256-no-user-password.pdf", "", Permission.ALL & ~Permission.COPY),
    ("rc4-40-r2.pdf", "user", Permission.ALL),
    ("aes-256-r5.pdf", "user", Permission.ALL),
]


@pytest.fixture(params=["backend", "pure"])
def aes_mode(request, monkeypatch):
    """Runs a test with AES from the cryptography package and with the pure-Python AES."""
    if request.param == "backend":
        pytest.importorskip("cryptography")
        monkeypatch.setattr(_aes, "use_backend", True)
    else:
        monkeypatch.setattr(_aes, "use_backend", False)
    return request.param


def content(reader, page=0):
    return reader.decode_stream(reader.resolve(reader.pages[page]["Contents"]))


def expected_content(name):
    return b"BT /F1 12 Tf (Hi) Tj ET" if name.endswith(("r2.pdf", "r5.pdf")) else b"(Secret text) Tj"


def test_fips_197_vectors():
    plain = bytes.fromhex("00112233445566778899aabbccddeeff")
    for key, cipher in [
        ("000102030405060708090a0b0c0d0e0f", "69c4e0d86a7b0430d8cdb78070b4c55a"),
        ("000102030405060708090a0b0c0d0e0f1011121314151617", "dda97ca4864cdfe06eaf70a0ec0d7191"),
        ("000102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f", "8ea2b7ca516745bfeafc49904b496089"),
    ]:
        aes = AES(bytes.fromhex(key))
        assert aes.encrypt_block(plain).hex() == cipher
        assert aes.decrypt_block(bytes.fromhex(cipher)) == plain
    data = bytes(range(64))
    assert cbc_decrypt(bytes(16), bytes(range(16)), cbc_encrypt(bytes(16), bytes(range(16)), data)) == data


@pytest.mark.parametrize("size", [16, 24, 32])
def test_aes_backend_gives_the_same_bytes(size, monkeypatch):
    pytest.importorskip("cryptography")
    key, iv = bytes(range(size)), bytes(range(100, 116))
    data = hashlib.sha512(b"data").digest() * 40
    results = []
    for use in (True, False):
        monkeypatch.setattr(_aes, "use_backend", use)
        encrypted = cbc_encrypt(key, iv, data)
        assert cbc_decrypt(key, iv, encrypted) == data
        results.append(encrypted)
    assert results[0] == results[1]
    with pytest.raises(ValueError):
        cbc_encrypt(key, iv, data[:15])
    with pytest.raises(ValueError):
        cbc_decrypt(bytes(15), iv, data)


@pytest.mark.parametrize("name,password,permissions", [f for f in FIXTURES if "aes" in f[0]])
def test_aes_files_open_with_either_aes(aes_mode, name, password, permissions):
    reader = PdfReader(TESTDATA / name, password=password)
    assert reader.permissions == permissions
    assert expected_content(name) in content(reader)


def test_rc4_vector():
    assert security.rc4(b"Key", b"Plaintext").hex() == "bbf316e8d940af0ad3"


@pytest.mark.parametrize("name,user,permissions", FIXTURES)
def test_fixtures_open_with_either_password(name, user, permissions):
    data = (TESTDATA / name).read_bytes()
    for password, expected in ((user, permissions), ("owner", Permission.ALL)):
        reader = PdfReader(data, password)
        assert reader.is_encrypted
        assert not reader.repaired
        assert reader.info["Title"] == PdfString(b"Secret title")
        assert expected_content(name) in content(reader)
        assert reader.permissions == expected
        for number in reader.object_numbers:  # object streams and the xref stream included
            reader.get(number)
    with pytest.raises(PdfPasswordError):
        PdfReader(data, "wrong")
    if user:
        with pytest.raises(PdfPasswordError):
            PdfReader(data)


def test_copying_pages_of_an_encrypted_document():
    out = Assembler()
    out.add_pages(PdfReader((TESTDATA / "aes-128.pdf").read_bytes(), "user"))
    reader = PdfReader(out.to_bytes())
    assert not reader.is_encrypted
    assert b"(Secret text) Tj" in content(reader)


def secret_document(**options):
    doc = Document()
    doc.add_page(300, 200).draw_text("Top secret", 20, 150)
    doc.encrypt(**options)
    return doc


def test_encrypted_document_round_trip():
    data = secret_document(user_password="user", owner_password="owner",
                           permissions=Permission.PRINT | Permission.COPY).to_bytes()
    assert b"Top secret" not in data
    assert b"/Filter /Standard" in data and b"/R 6" in data
    user = PdfReader(data, "user")
    assert b"(Top secret) Tj" in content(user)
    assert user.permissions == Permission.PRINT | Permission.COPY
    assert PdfReader(data, "owner").permissions == Permission.ALL
    with pytest.raises(PdfPasswordError):
        PdfReader(data)
    # PDF 1.7 marks AES-256 with Adobe's extension level 8.
    assert user.catalog["Extensions"]["ADBE"]["ExtensionLevel"].value == 8


def test_no_user_password_and_random_owner_password():
    data = secret_document().to_bytes()
    reader = PdfReader(data)
    assert b"(Top secret) Tj" in content(reader)
    assert reader.permissions == Permission.ALL  # what the user may do; nobody knows the owner password
    with pytest.raises(PdfPasswordError):
        PdfReader(data, "owner")


def test_unicode_password():
    data = secret_document(user_password="pässwörd ✓").to_bytes()
    assert b"(Top secret) Tj" in content(PdfReader(data, "pässwörd ✓"))
    with pytest.raises(PdfPasswordError):
        PdfReader(data, "passwort")


def test_pypdf_opens_our_files():
    pypdf = pytest.importorskip("pypdf")
    pytest.importorskip("cryptography")  # pypdf needs it for AES
    data = secret_document(user_password="user", owner_password="owner", permissions=Permission.PRINT).to_bytes()
    reader = pypdf.PdfReader(BytesIO(data), strict=True)
    assert reader.decrypt("user") == pypdf.PasswordType.USER_PASSWORD
    assert reader.pages[0].extract_text() == "Top secret"
    assert pypdf.PdfReader(BytesIO(data)).decrypt("owner") == pypdf.PasswordType.OWNER_PASSWORD
    assert pypdf.PdfReader(BytesIO(data)).decrypt("wrong") == pypdf.PasswordType.NOT_DECRYPTED


def test_signature_contents_and_identity_crypt_filter_stay_plain():
    writer = PdfWriter()
    pages = writer.reserve()
    signature = writer.add({"Type": PdfName("Sig"), "ByteRange": [0, 1, 2, 3],
                            "Contents": PdfString(b"SIGNATURE-BYTES"), "Name": PdfString(b"SIGNER-NAME")})
    plain = writer.add(PdfStream(b"PLAIN-STREAM", {"Filter": [PdfName("Crypt")],
                                                   "DecodeParms": [{"Name": PdfName("Identity")}]}))
    page = writer.add({"Type": PdfName("Page"), "Parent": pages, "MediaBox": [0, 0, 10, 10],
                       "Sig": signature, "Plain": plain})
    writer.set(pages, {"Type": PdfName("Pages"), "Kids": [page], "Count": 1})
    root = writer.add({"Type": PdfName("Catalog"), "Pages": pages})
    writer.encrypt()
    data = writer.to_bytes(root)
    assert b"SIGNATURE-BYTES" in data and b"PLAIN-STREAM" in data
    assert b"SIGNER-NAME" not in data
    reader = PdfReader(data)
    sig = reader.get(signature)
    assert sig["Contents"] == PdfString(b"SIGNATURE-BYTES") and sig["Name"] == PdfString(b"SIGNER-NAME")
    assert reader.decode_stream(reader.get(plain)) == b"PLAIN-STREAM"


def test_writer_checks():
    with pytest.raises(ValueError):
        PdfWriter("1.6").encrypt("user")
    writer = PdfWriter("2.0")
    pages = writer.reserve()
    writer.set(pages, {"Type": PdfName("Pages"), "Kids": [], "Count": 0})
    root = writer.add({"Type": PdfName("Catalog"), "Pages": pages})
    writer.encrypt()
    assert "Extensions" not in PdfReader(writer.to_bytes(root)).catalog  # needed only before PDF 2.0


def test_unsupported_handlers():
    data = secret_document().to_bytes()
    with pytest.raises(PdfUnsupportedError):
        PdfReader(data.replace(b"/Filter /Standard", b"/Filter /Adobe.PK"))
    with pytest.raises(PdfUnsupportedError):
        PdfReader(data.replace(b"/R 6", b"/R 7"))


def deterministic_random():
    """Repeatable "random" bytes: SHA-256 of a counter. The Java and .NET suites use the same."""
    counter = 0

    def take(n):
        nonlocal counter
        out = b""
        while len(out) < n:
            out += hashlib.sha256(b"pdflib test random " + counter.to_bytes(4, "big")).digest()
            counter += 1
        return out[:n]

    return take


ENCRYPTED_SAMPLE_SHA256 = "62aea2cd93801c193412c0b5253dba417ab95628501e46d3ada04bd5a4001ac4"


def test_encrypted_sample_is_identical_across_languages(monkeypatch):
    monkeypatch.setattr(security, "random_bytes", deterministic_random())
    data = secret_document(user_password="user", owner_password="owner",
                           permissions=Permission.PRINT).to_bytes()
    assert hashlib.sha256(data).hexdigest() == ENCRYPTED_SAMPLE_SHA256


@pytest.mark.parametrize("name, passwords", [
    ("saslprep.pdf", ["\u2168 \u00aa\u00a0b\u00adc", "IX a bc", "owner"]),
    ("indirect-entries.pdf", ["", "owner"]),
    ("attachments-only.pdf", ["user", "owner"]),
    ("rc4-short-key.pdf", ["", "owner"]),
    ("pdfdoc-password.pdf", ["\u20ac5 \u201cx\u201d", "\xa05 \x8dx\x8e", "owner"]),
])
def test_unusual_encryption(name, passwords):
    # testdata/make_encrypted_variants.py says what each of them is.
    data = (TESTDATA / "encrypted" / name).read_bytes()
    for password in passwords:
        reader = PdfReader(data, password)
        assert (reader.extract_text(0), reader.info["Title"].to_text(), reader.repaired) == ("Secret", "Secret title", False)
        editor = Editor(reader)
        editor.page(0).add_note(9, 9, "More")
        saved = PdfReader(editor.to_bytes(incremental=True), password)
        assert (saved.extract_text(0), saved.annotations(0)[0].contents) == ("Secret", "More")
    with pytest.raises(PdfPasswordError, match="the password does not open this document"):
        PdfReader(data, "wrong")


def test_encrypted_attachments():
    data = (TESTDATA / "encrypted" / "attachments-only.pdf").read_bytes()
    for password in ("user", "owner"):
        assert [(file.name, file.data) for file in PdfReader(data, password).attachments()] == [
            ("0.txt", b"its own filter"), ("1.txt", b"the filter of EFF"), ("2.txt", b"not encrypted")]
    reader = PdfReader(data)
    for refused in (reader.attachments, reader.attachments, Editor(reader).to_bytes):
        with pytest.raises(PdfPasswordError, match="this attachment is encrypted: open the document with its password"):
            refused()
    assert (reader.extract_text(0), reader.info["Title"].to_text(), reader.repaired) == ("Secret", "Secret title", False)


def test_a_password_is_written_as_saslprep_makes_it():
    # So that programs that prepare it open the file, and those that do not, with the plain characters.
    data = secret_document(user_password="\u2168\u00ad\u3000\u00aa").to_bytes()
    for password in ("\u2168\u00ad\u3000\u00aa", "IX a", "\u2168 a"):
        assert PdfReader(data, password).is_encrypted
    with pytest.raises(PdfPasswordError):
        PdfReader(data, "IX  a")
