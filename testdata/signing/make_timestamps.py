"""Records the time stamp authority's answers that the time stamp tests replay:
tsa-signature.tsr (for the signature of the test contract, PAdES B-T) and
tsa-document.tsr (for the document time stamp added after it). OpenSSL's
"ts -reply" is the authority, with the key from make_tsa.sh. Signing is
deterministic, so the requests are the same in every language, and replaying
these answers gives byte-identical files. Needs pdflib (python/src) and the
openssl command. Run from this directory: python3 make_timestamps.py

Rerun it when the test contract or the way signatures are written changes:
the answers stamp the exact bytes of the signature and of the file.
"""

import subprocess
import sys
import tempfile
from datetime import datetime, timezone
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[2] / "python" / "src"))

from pdflib import Document, Editor, PdfReader, Signer, TimestampAuthority  # noqa: E402

HERE = Path(__file__).resolve().parent
TIME = datetime(2026, 12, 14, 12, 0, 0, tzinfo=timezone.utc)


def openssl_tsa(request: bytes) -> bytes:
    """OpenSSL as the test time stamp authority."""
    with tempfile.TemporaryDirectory() as tmp:
        t = Path(tmp)
        (t / "tsa.cnf").write_text(f"""[tsa]
default_tsa = test_tsa
[test_tsa]
serial = {t / "serial"}
signer_cert = {HERE / "tsa.pem"}
signer_key = {HERE / "tsa-key.pem"}
signer_digest = sha256
default_policy = 1.2.3.4.1
other_policies = 1.2.3.4.5
digests = sha256, sha384, sha512
accuracy = secs:1
ess_cert_id_alg = sha256
""")
        (t / "serial").write_text("01\n")
        (t / "request").write_bytes(request)
        subprocess.run(["openssl", "ts", "-reply", "-queryfile", t / "request", "-config", t / "tsa.cnf",
                        "-out", t / "answer"], check=True, capture_output=True)
        return (t / "answer").read_bytes()


def recorder(name: str):
    def send(request: bytes) -> bytes:
        answer = openssl_tsa(request)
        (HERE / name).write_bytes(answer)
        return answer
    return send


def contract() -> bytes:
    """The test contract, as the signature tests of every language make it."""
    doc = Document()
    page = doc.add_page()
    page.draw_text("Contract", 72, 720)
    page.add_text_field("name", 72, 650, 200, 20, "Ann")
    return doc.to_bytes()


if __name__ == "__main__":
    signer = Signer((HERE / "signer-key.pem").read_text(), (HERE / "signer.pem").read_text() + (HERE / "ca.pem").read_text())
    editor = Editor(PdfReader(contract()))
    editor.sign(signer, rect=(72, 560, 220, 60), reason="I agree", time=TIME,
                timestamp=TimestampAuthority(recorder("tsa-signature.tsr")))
    signed = editor.to_bytes(incremental=True)
    editor = Editor(PdfReader(signed))
    editor.timestamp(TimestampAuthority(recorder("tsa-document.tsr"), "SHA-384"))
    editor.to_bytes(incremental=True)
