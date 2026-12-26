"""The licenses that go into the package."""

import tarfile
from pathlib import Path

import pytest

PYTHON = Path(__file__).resolve().parents[1]
ROOT = PYTHON.parent


@pytest.mark.parametrize("name", ["LICENSE", "THIRD_PARTY_NOTICES.md"])
def test_the_copies_in_the_package_are_up_to_date(name):
    # A wheel can only take files from the folder of its project, so they are copied there.
    assert (PYTHON / name).read_bytes() == (ROOT / name).read_bytes(), f"copy {name} to the python folder again"


def test_the_notices_have_adobes_terms_and_copyrights():
    def plain(text):
        return " ".join(text.replace(">", " ").split())

    folder = ROOT / "third_party" / "adobe-core14-afm"
    notices = plain((ROOT / "THIRD_PARTY_NOTICES.md").read_text(encoding="utf-8"))
    terms = plain((folder / "MustRead.html").read_text(encoding="latin-1"))
    assert terms[terms.index("This file and the 14"):terms.index(" <font", terms.index("AFM files. "))] in notices
    files = sorted(folder.glob("*.afm"))
    assert len(files) == 14
    for file in files:
        line = next(line for line in file.read_text(encoding="latin-1").splitlines() if line.startswith("Notice "))
        assert plain(line[7:].replace("eserved.", "eserved. ")) in notices, file.name


def test_the_notices_have_the_license_of_the_cmaps():
    notices = (ROOT / "THIRD_PARTY_NOTICES.md").read_text(encoding="utf-8")
    folder = ROOT / "third_party" / "adobe-cmaps"
    assert (folder / "LICENSE.md").read_text(encoding="utf-8").strip() in notices
    with tarfile.open(folder / "cmaps.tar.xz") as archive:
        assert archive.extractfile("cmap-resources/LICENSE.md").read() == (folder / "LICENSE.md").read_bytes()


def test_the_notices_have_the_license_of_the_glyph_lists():
    def plain(text):
        return " ".join(text.replace("#", " ").split())

    notices = plain((ROOT / "THIRD_PARTY_NOTICES.md").read_text(encoding="utf-8"))
    for name in ("glyphlist.txt", "zapfdingbats.txt"):
        text = (ROOT / "third_party" / "adobe-glyph-list" / name).read_text(encoding="utf-8")
        license = plain(text[text.index("Copyright "):text.index("# ----", 100)])
        assert license.endswith("SUCH DAMAGE.") and license in notices
