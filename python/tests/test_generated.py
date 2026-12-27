"""The tables that the scripts in tools/ write from the files in third_party/ are what the scripts write now."""

import shutil
import subprocess
import sys
from pathlib import Path

import pytest

ROOT = Path(__file__).resolve().parents[2]
FILES = {
    "gen_standard14.py": ("_standard14.py", "Standard14Data"),
    "gen_encodings.py": ("_encodings.py", "EncodingData"),
    "gen_glyph_names.py": ("_glyph_list.py", "GlyphList"),
}


@pytest.mark.parametrize("script", FILES)
def test_generated_files_are_up_to_date(script, tmp_path):
    python, name = FILES[script]
    files = [f"python/src/pdflib/{python}", f"java/src/main/java/io/github/robertncl/pdflib/{name}.java",
             f"dotnet/src/PdfLib/{name}.cs"]
    # The scripts find their files from where they are themselves, so copies of them write elsewhere.
    for folder in ("tools", "third_party"):
        shutil.copytree(ROOT / folder, tmp_path / folder, ignore=shutil.ignore_patterns("__pycache__"))
    for file in files:
        (tmp_path / file).parent.mkdir(parents=True)
    subprocess.run([sys.executable, str(tmp_path / "tools" / script)], check=True, capture_output=True)
    for file in files:
        assert (tmp_path / file).read_text("utf-8") == (ROOT / file).read_text("utf-8"), f"run tools/{script} again"
