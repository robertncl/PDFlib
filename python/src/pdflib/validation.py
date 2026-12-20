"""Validation data for long-term validation of signatures (PAdES B-LT): the
document security store, DSS (ISO 32000-2, 12.8.4.3; ETSI EN 319 142-1, 5.4).

The DSS keeps, in the document, what a verifier needs to check its signatures
and time stamps years later, when the certificates have expired and the
responders may be gone: the certificates of the chains, and OCSP responses
(RFC 6960) and certificate revocation lists (RFC 5280) that show they were
not revoked. The application fetches them (see
:meth:`CertificateInfo.ocsp_request`, ``ocsp_urls``, ``crl_urls`` and
``ca_issuers_urls``); this library never opens a connection. It checks that
each is what it claims to be, and adds it to the DSS in an update, keeping
what the DSS already holds.
"""

from __future__ import annotations

from collections.abc import Callable, Sequence
from dataclasses import dataclass
from typing import TYPE_CHECKING

from . import _asn1 as asn1
from ._asn1 import Asn1Error
from .errors import PdfError
from .objects import PdfArray, PdfDictionary, PdfName, PdfObject, PdfReference, PdfStream
from .signatures import CertificateInfo

if TYPE_CHECKING:
    from .reader import PdfReader

#: At most this many items of each kind are read from a DSS.
MAX_ITEMS = 4096
_KINDS = (("Certs", "certificates"), ("OCSPs", "OCSP responses"), ("CRLs", "certificate revocation lists"))


@dataclass(frozen=True)
class ValidationData:
    """What a document's security store (DSS) holds: certificates, OCSP
    responses and CRLs, each as DER, in the order the DSS lists them, without
    repeats. Certificates that cannot be read are left out."""

    certificates: tuple[CertificateInfo, ...] = ()
    ocsp_responses: tuple[bytes, ...] = ()
    crls: tuple[bytes, ...] = ()


def check_ocsp_response(der: bytes) -> bytes:
    """``der`` if it is an OCSP response (RFC 6960, 4.2.1) whose status is
    successful, with the response bytes; otherwise a ValueError."""
    try:
        node = asn1.parse(der)
        enumerated = node.child(0, 0x0A)  # responseStatus
        if not enumerated.content:
            raise Asn1Error("empty status")
        status = int.from_bytes(enumerated.content, "big", signed=True)
        if status != 0:
            raise ValueError(f"the OCSP response is not successful (status {status})")
        node.child(1, 0xA0).child(0, asn1.SEQUENCE).child(0, asn1.OID)  # responseBytes: type and response
    except (Asn1Error, IndexError):
        raise ValueError("not an OCSP response") from None
    return node.raw


def check_crl(der: bytes) -> bytes:
    """``der`` if it is a certificate revocation list (RFC 5280, 5.1); otherwise a ValueError."""
    try:
        node = asn1.parse(der)
        tbs = node.child(0, asn1.SEQUENCE)
        node.child(1, asn1.SEQUENCE)  # signatureAlgorithm
        node.child(2, asn1.BIT_STRING)  # signatureValue
        i = 1 if tbs.child(0).tag == asn1.INTEGER else 0  # version, present in version 2
        tbs.child(i, asn1.SEQUENCE)  # signature
        tbs.child(i + 1, asn1.SEQUENCE)  # issuer
    except (Asn1Error, IndexError):
        raise ValueError("not a certificate revocation list") from None
    return node.raw


def _check_certificate(der: bytes) -> bytes:
    return CertificateInfo.from_der(der).der


def prepare(certificates: Sequence[bytes | CertificateInfo], ocsp_responses: Sequence[bytes],
            crls: Sequence[bytes]) -> list[list[bytes]]:
    """The items to add, checked, in DSS order (certificates, OCSP responses, CRLs), without repeats."""
    out = []
    for items, check in ((certificates, _check_certificate), (ocsp_responses, check_ocsp_response),
                         (crls, check_crl)):
        kept: list[bytes] = []
        for item in items:
            der = item.der if isinstance(item, CertificateInfo) else check(bytes(item))
            if der not in kept:
                kept.append(der)
        out.append(kept)
    return out


def _entries(reader: PdfReader, dss: PdfDictionary, key: str) -> list[tuple[PdfObject, bytes]]:
    """A DSS array's entries, as they are written and as their streams decode."""
    array = reader.resolve(dss.get(key))
    if not isinstance(array, PdfArray):
        return []
    out = []
    decoded: dict[int, bytes] = {}  # by id of the stream: entries may share one
    for entry in list(array)[:MAX_ITEMS]:
        stream = reader.resolve(entry)
        if not isinstance(stream, PdfStream):
            continue
        if id(stream) not in decoded:
            try:
                decoded[id(stream)] = reader.decode_stream(stream)
            except PdfError:
                continue
        out.append((entry, decoded[id(stream)]))
    return out


def read_validation_data(reader: PdfReader) -> ValidationData:
    dss = reader.resolve(reader.catalog.get("DSS"))
    if not isinstance(dss, PdfDictionary):
        return ValidationData()
    found: list[list[bytes]] = []
    for key, _ in _KINDS:
        unique: list[bytes] = []
        seen: set[bytes] = set()
        for _, data in _entries(reader, dss, key):
            if data not in seen:
                seen.add(data)
                unique.append(data)
        found.append(unique)
    certificates = []
    for der in found[0]:
        try:
            certificates.append(CertificateInfo.from_der(der))
        except ValueError:
            pass
    return ValidationData(tuple(certificates), tuple(found[1]), tuple(found[2]))


def write_dss(reader: PdfReader, items: list[list[bytes]], add: Callable[[object], PdfReference],
              current: Callable[[PdfObject | None], PdfObject], catalog_ref: PdfReference,
              replaced: dict[int, tuple[PdfReference, PdfObject]]) -> None:
    """Add ``items`` (from :func:`prepare`) to the document's DSS, after what it
    already holds; items it holds already are not added again."""
    catalog = PdfDictionary(current(catalog_ref))  # type: ignore[arg-type]
    entry = catalog.get("DSS")
    existing = current(entry)
    dss = PdfDictionary(existing) if isinstance(existing, PdfDictionary) else PdfDictionary({"Type": PdfName("DSS")})
    for (key, _), new_items in zip(_KINDS, items):
        array: list[PdfObject] = []
        held: set[bytes] = set()
        if isinstance(existing, PdfDictionary):
            whole = reader.resolve(existing.get(key))
            array = list(whole) if isinstance(whole, PdfArray) else []  # kept whole, even past MAX_ITEMS
            held = {data for _, data in _entries(reader, existing, key)}
        for der in new_items:
            if der not in held:
                held.add(der)
                array.append(add(PdfStream(der, PdfDictionary())))
        if array:
            dss[key] = PdfArray(array)
    if isinstance(entry, PdfReference) and isinstance(existing, PdfDictionary):
        replaced[entry.number] = (entry, dss)
    else:
        catalog["DSS"] = dss
        replaced[catalog_ref.number] = (catalog_ref, catalog)
