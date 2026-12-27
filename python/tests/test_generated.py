"""The tables that the scripts in tools/ write from the files in third_party/ are what the scripts write now."""

import importlib.util
import shutil
import subprocess
import sys
from pathlib import Path

import pytest

from pdflib import _cjk

ROOT = Path(__file__).resolve().parents[2]
FILES = {
    "gen_standard14.py": ("_standard14.py", "Standard14Data"),
    "gen_encodings.py": ("_encodings.py", "EncodingData"),
    "gen_glyph_names.py": ("_glyph_list.py", "GlyphList"),
}


def generate(script, files, folder):
    """Runs a copy of ``script`` in ``folder``: the scripts find their files from where they are themselves."""
    for part in ("tools", "third_party"):
        shutil.copytree(ROOT / part, folder / part, ignore=shutil.ignore_patterns("__pycache__"))
    for file in files:
        (folder / file).parent.mkdir(parents=True)
    subprocess.run([sys.executable, str(folder / "tools" / script)], check=True, capture_output=True)


@pytest.mark.parametrize("script", FILES)
def test_generated_files_are_up_to_date(script, tmp_path):
    python, name = FILES[script]
    files = [f"python/src/pdflib/{python}", f"java/src/main/java/io/github/robertncl/pdflib/{name}.java",
             f"dotnet/src/PdfLib/{name}.cs"]
    generate(script, files, tmp_path)
    for file in files:
        assert (tmp_path / file).read_text("utf-8") == (ROOT / file).read_text("utf-8"), f"run tools/{script} again"


def test_the_cjk_tables_are_up_to_date(tmp_path):
    spec = importlib.util.spec_from_file_location("gen_cjk", ROOT / "tools" / "gen_cjk.py")
    gen_cjk = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(gen_cjk)
    generate("gen_cjk.py", [*gen_cjk.FILES, gen_cjk.CHECKS], tmp_path)
    assert (tmp_path / gen_cjk.CHECKS).read_text("utf-8") == (ROOT / gen_cjk.CHECKS).read_text("utf-8")
    # Another version of zlib may compress differently, so what is in the files is compared.
    data = (ROOT / gen_cjk.FILES[0]).read_bytes()
    assert gen_cjk.unpack(data) == gen_cjk.unpack((tmp_path / gen_cjk.FILES[0]).read_bytes()), "run tools/gen_cjk.py again"
    assert all((ROOT / file).read_bytes() == data for file in gen_cjk.FILES)
    assert Path(_cjk.__file__).with_name("cjk.bin").read_bytes() == data
