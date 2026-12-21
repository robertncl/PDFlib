"""Long-term validation data: the document security store (DSS)."""

import hashlib
import io
import shutil
import subprocess
import sys

import pypdf
import pytest
from test_signatures import SIGNING, TIME, contract

from pdflib import (
    CertificateInfo,
    Editor,
    PdfReader,
    Signer,
    TimestampAuthority,
    ValidationData,
    signatures,
    validation,
)
from pdflib.objects import NULL, PdfArray, PdfDictionary, PdfInteger, PdfName, PdfReference

KEY = (SIGNING / "ltv-signer-key.pem").read_text()
SIGNER_PEM = (SIGNING / "ltv-signer.pem").read_text()
CA_PEM = (SIGNING / "ltv-ca.pem").read_text()

def certificate(name: str) -> CertificateInfo:
    [cert] = signatures._certificates((SIGNING / name).read_text())
    return cert


SIGNER = certificate("ltv-signer.pem")
CA = certificate("ltv-ca.pem")
OCSP = (SIGNING / "ltv-ocsp.der").read_bytes()
CRL = (SIGNING / "ltv.crl").read_bytes()

# The same document in the Java and .NET suites.
LTV_SHA256 = "114541331384446c76066ac0f23295a7cf7bb41c6b0020d394b3b2e0723bc96b"


def signed() -> bytes:
    editor = Editor(PdfReader(contract()))
    editor.sign(Signer(KEY, SIGNER_PEM + CA_PEM), reason="I agree", time=TIME)
    return editor.to_bytes(incremental=True)


def with_dss() -> bytes:
    editor = Editor(PdfReader(signed()))
    editor.add_validation_data(certificates=[SIGNER, CA.der], ocsp_responses=[OCSP], crls=[CRL])
    return editor.to_bytes(incremental=True)


def test_identical_across_languages():
    assert hashlib.sha256(with_dss()).hexdigest() == LTV_SHA256


def test_certificate_urls_and_ocsp_requests():
    assert SIGNER.ocsp_urls == ("http://ocsp.pdflib.test/",)
    assert SIGNER.ca_issuers_urls == ("http://ca.pdflib.test/ltv-ca.cer",)
    assert SIGNER.crl_urls == ("http://crl.pdflib.test/ltv.crl",)
    assert CA.ocsp_urls == CA.crl_urls == CA.ca_issuers_urls == ()
    assert SIGNER.is_issued_by(CA) and not CA.is_issued_by(SIGNER) and CA.is_issued_by(CA)
    # The same request as OpenSSL's ("openssl ocsp -issuer ... -cert ... -no_nonce").
    assert SIGNER.ocsp_request(CA) == (SIGNING / "ltv-ocsp-request.der").read_bytes()
    assert SIGNER.ocsp_request(CA, "SHA-256") != SIGNER.ocsp_request(CA)
    with pytest.raises(ValueError, match="did not issue"):
        SIGNER.ocsp_request(SIGNER)
    with pytest.raises(ValueError, match="SHA-1"):
        SIGNER.ocsp_request(CA, "MD5")


def test_add_and_read():
    before = signed()
    data = with_dss()
    assert data.startswith(before)
    reader = PdfReader(data)
    found = reader.validation_data()
    assert [c.common_name for c in found.certificates] == ["Dan Example", "PDFlib Test LTV CA"]
    assert found.ocsp_responses == (OCSP,) and found.crls == (CRL,)
    [sig] = reader.signatures()
    assert sig.valid and not sig.covers_document  # the DSS came after the signature
    dss = reader.resolve(reader.catalog["DSS"])
    assert dss["Type"].value == "DSS" and len(dss["Certs"]) == 2
    assert PdfReader(before).validation_data() == ValidationData()
    pypdf.PdfReader(io.BytesIO(data), strict=True)


def test_merge_keeps_what_is_there():
    first = with_dss()
    editor = Editor(PdfReader(first))
    editor.add_validation_data(certificates=[CA.der, certificate("tsa.pem")], ocsp_responses=[OCSP],
                               crls=[CRL, CRL])
    second = editor.to_bytes(incremental=True)
    reader = PdfReader(second)
    found = reader.validation_data()
    assert [c.common_name for c in found.certificates] == ["Dan Example", "PDFlib Test LTV CA", "PDFlib Test TSA"]
    assert len(found.ocsp_responses) == 1 and len(found.crls) == 1
    old = PdfReader(first).resolve(PdfReader(first).catalog["DSS"])
    new = reader.resolve(reader.catalog["DSS"])
    assert list(new["Certs"])[:2] == list(old["Certs"]) and list(new["OCSPs"]) == list(old["OCSPs"])
    # Nothing new: no new streams, the DSS is written as it was.
    editor = Editor(PdfReader(second))
    editor.add_validation_data(certificates=[SIGNER])
    third = editor.to_bytes(incremental=True)
    assert PdfReader(third).validation_data() == found
    # A whole save keeps it too.
    assert PdfReader(Editor(PdfReader(third)).to_bytes()).validation_data() == found


def test_bad_items_are_refused():
    editor = Editor(PdfReader(contract()))
    with pytest.raises(ValueError, match="not an OCSP response"):
        editor.add_validation_data(ocsp_responses=[CRL])
    with pytest.raises(ValueError, match=r"not successful \(status 1\)"):
        editor.add_validation_data(ocsp_responses=[bytes.fromhex("30030a0101")])
    with pytest.raises(ValueError, match="not a certificate revocation list"):
        editor.add_validation_data(crls=[OCSP])
    with pytest.raises(ValueError, match="X.509"):
        editor.add_validation_data(certificates=[OCSP])
    # Nothing was kept from the calls that failed.
    assert PdfReader(editor.to_bytes()).validation_data() == ValidationData()


def test_indirect_dss_and_hostile_ones():
    data = with_dss()
    reader = PdfReader(data)
    # A DSS that is an indirect object is changed where it is.
    editor = Editor(reader)
    editor.add_validation_data(certificates=[CA])
    out = PdfReader(editor.to_bytes(incremental=True))
    assert isinstance(out.catalog.get("DSS"), (PdfDictionary, PdfReference))
    # One stream listed many times is read once; at most MAX_ITEMS entries are read.
    dss = reader.resolve(reader.catalog["DSS"])
    one = dss["OCSPs"][0]
    hostile = PdfReader(data)
    hostile_dss = hostile.resolve(hostile.catalog["DSS"])
    hostile_dss["OCSPs"] = PdfArray([one] * (validation.MAX_ITEMS + 10))
    hostile_dss["CRLs"] = PdfArray([PdfInteger(1), PdfName("x"), NULL])
    found = hostile.validation_data()
    assert found.ocsp_responses == (OCSP,) and found.crls == ()


def test_encrypted_documents():
    from test_encrypted_editing import secret_form

    from pdflib import PdfPermissionError, Permission

    # The DSS streams are encrypted like every other new object, and read back.
    editor = Editor(PdfReader(secret_form(Permission.PRINT | Permission.FILL_FORMS), "user"))
    editor.add_validation_data(certificates=[CA], crls=[CRL])
    data = editor.to_bytes(incremental=True)
    assert CRL not in data
    found = PdfReader(data, "user").validation_data()
    assert found.crls == (CRL,) and found.certificates == (CA,)
    # Without "fill forms" or "annotate", adding validation data is refused, as signing is.
    editor = Editor(PdfReader(secret_form(Permission.PRINT), "user"))
    editor.add_validation_data(crls=[CRL])
    with pytest.raises(PdfPermissionError, match="add validation data"):
        editor.to_bytes()


@pytest.mark.skipif(shutil.which("openssl") is None, reason="needs openssl")
def test_lta_with_openssl(tmp_path):
    """B-LTA in one edit: the DSS and a document time stamp over it, from OpenSSL's TSA,
    and OpenSSL's responder checked against the DSS's own items."""
    sys.path.insert(0, str(SIGNING))
    from make_timestamps import openssl_tsa

    reader = PdfReader(signed())
    [signature] = reader.signatures()
    signer = signature.signer_certificate
    issuer = next(c for c in signature.certificates if signer.is_issued_by(c))
    editor = Editor(reader)
    editor.add_validation_data(certificates=signature.certificates, ocsp_responses=[OCSP], crls=[CRL])
    editor.timestamp(TimestampAuthority(openssl_tsa))
    data = editor.to_bytes(incremental=True)
    reader = PdfReader(data)
    first, stamp = reader.signatures()
    assert first.valid and stamp.valid and stamp.covers_document and stamp.sub_filter == "ETSI.RFC3161"
    found = reader.validation_data()
    # The OCSP response in the DSS answers pdflib's own request for the signer, says
    # "good", and is signed by the CA kept in the DSS.
    (tmp_path / "ca.pem").write_text(CA_PEM)
    (tmp_path / "request.der").write_bytes(signer.ocsp_request(issuer))
    (tmp_path / "response.der").write_bytes(found.ocsp_responses[0])
    out = subprocess.run(["openssl", "ocsp", "-reqin", tmp_path / "request.der", "-respin", tmp_path / "response.der",
                          "-CAfile", tmp_path / "ca.pem", "-issuer", tmp_path / "ca.pem", "-serial", "4663"],
                         capture_output=True, text=True, check=False)
    assert "Response verify OK" in out.stderr + out.stdout, out.stderr
    assert "4663: good" in out.stdout
    (tmp_path / "crl.der").write_bytes(found.crls[0])
    out = subprocess.run(["openssl", "crl", "-inform", "DER", "-in", tmp_path / "crl.der", "-CAfile",
                          tmp_path / "ca.pem", "-noout"], capture_output=True, text=True, check=False)
    assert "verify OK" in out.stderr + out.stdout
