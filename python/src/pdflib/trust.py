"""Whether the certificate of a signature deserves trust: its chain to a
certificate that the application trusts (RFC 5280, 6), and whether a
certificate on the way was revoked, by the OCSP responses (RFC 6960) and
certificate revocation lists (RFC 5280, 5) at hand.

Certificates expire, and signatures are looked at years later. What counts is
the time at which the signature existed for certain: that of a time stamp, if
there is one whose authority is trusted too, or else now. A later document
time stamp does the same for what came before it, earlier time stamps included
(ETSI EN 319 102-1, 5.6, in short).

This library never opens a connection: what the signature and the document do
not have, the application fetches.
"""

from __future__ import annotations

import enum
from collections.abc import Iterable, Sequence
from dataclasses import dataclass
from datetime import datetime, timezone
from typing import TYPE_CHECKING

from . import _asn1 as asn1
from . import _ec, _pq
from ._asn1 import Asn1Error, Node
from .signatures import (
    _MAX_CHECK_WORK, _RSA, _RSASSA_PSS, CertificateInfo, SignatureInfo, _certificates, _DIGESTS, _digest_by_oid,
    _hash, _key_work, _optional_revocation, _pss_parameters, _pss_verify, _rsa_verify, certificate_time,
)
from .validation import check_crl, check_ocsp_response

if TYPE_CHECKING:
    from .reader import PdfReader

_MAX_CHAIN = 10  # certificates
_MAX_TRIES = 1000  # issuers tried for all the chains of a check
# Extensions of certificates (RFC 5280, 4.2).
_KEY_USAGE = "2.5.29.15"
_BASIC_CONSTRAINTS = "2.5.29.19"
_NAME_CONSTRAINTS = "2.5.29.30"
_EXTENDED_KEY_USAGE = "2.5.29.37"
# Those that may be critical: the ones above that are checked, and some that limit nothing that is checked here
# (subject key identifier, alternative names, CRL distribution points, policies, authority key identifier).
_UNDERSTOOD = (_KEY_USAGE, _BASIC_CONSTRAINTS, _EXTENDED_KEY_USAGE, "2.5.29.14", "2.5.29.17", "2.5.29.18", "2.5.29.31",
               "2.5.29.32", "2.5.29.35")
_TIME_STAMPING = "1.3.6.1.5.5.7.3.8"
_OCSP_SIGNING = "1.3.6.1.5.5.7.3.9"
_ANY_USAGE = "2.5.29.37.0"
_BASIC_RESPONSE = "1.3.6.1.5.5.7.48.1.1"
_DELTA_CRL = "2.5.29.27"
_ISSUING_DISTRIBUTION_POINT = "2.5.29.28"
_CRL_UNDERSTOOD = ("2.5.29.20", "2.5.29.35", _ISSUING_DISTRIBUTION_POINT)  # with the CRL's number and authority key
_LONG_AGO = datetime(1950, 1, 1, tzinfo=timezone.utc)
# Bits of a key usage, in its first byte.
_DIGITAL_SIGNATURE, _NON_REPUDIATION, _CERT_SIGN, _CRL_SIGN = 0x80, 0x40, 0x04, 0x02


class Revocation(enum.Enum):
    """What the OCSP responses and revocation lists at hand say of a chain of certificates."""

    #: None of them was revoked at the time of the signature.
    GOOD = "good"
    #: One was.
    REVOKED = "revoked"
    #: For one or more there is nothing at hand, or only what is too old.
    UNKNOWN = "unknown"


@dataclass(frozen=True)
class TrustInfo:
    """Whether the certificate of a signature deserves trust: what
    :meth:`~pdflib.PdfReader.check_trust` finds."""

    #: The signature is valid, its certificate leads to one that the application trusts, all of them were
    #: in force at :attr:`time`, and none is known to have been revoked. An application that asks for proof of
    #: that looks at :attr:`revocation` too.
    trusted: bool
    #: Why it is not trusted, or None.
    problem: str | None
    #: The time for which the certificates were checked: that of a trusted time stamp, or the present.
    time: datetime
    #: Whether a trusted time stamp shows that the signature existed at :attr:`time`.
    proven: bool
    #: Why a time stamp was not used, or None.
    timestamp_problem: str | None
    #: The certificates from the signer's to the trusted one; empty if it was not reached.
    chain: tuple[CertificateInfo, ...]
    revocation: Revocation
    #: Those certificates of the chain of which it is not known whether they were revoked. Their
    #: ``ocsp_urls`` and ``crl_urls`` say where to ask.
    unchecked: tuple[CertificateInfo, ...]


class _TooMuch(Exception):
    pass


def _name(cert: CertificateInfo) -> str:
    return f"'{cert.common_name or cert.subject}'"


def _day(time: datetime | None) -> str:
    return time.date().isoformat() if time is not None else "?"


def _extensions(node: Node) -> dict[str, tuple[bool, bytes]]:
    """Extensions (RFC 5280, 4.1): whether each is critical, and its value. One that is there twice is an error."""
    out: dict[str, tuple[bool, bytes]] = {}
    for extension in node.children():
        parts = extension.children()
        oid = extension.child(0, asn1.OID).to_oid()
        if oid in out:
            raise Asn1Error("an extension is there twice")
        out[oid] = parts[1].tag == 0x01 and parts[1].content != b"\x00", parts[-1].to_octets()
    return out


class _Certificate:
    """What a certificate says of its use, and its signature."""

    def __init__(self, info: CertificateInfo) -> None:
        self.info = info
        self.problem: str | None = None  # if it cannot be read
        self.ca: bool | None = None  # None if it does not say
        self.path_length: int | None = None
        self.key_usage: int | None = None
        self.purposes: tuple[str, ...] | None = None
        try:
            cert = asn1.parse(info.der)
            self.signed = cert.child(0, asn1.SEQUENCE)
            self.algorithm = cert.child(1, asn1.SEQUENCE)
            self.signature = _bits(cert.child(2, asn1.BIT_STRING))
            fields = self.signed.children()
            extensions = next((_extensions(f.child(0, asn1.SEQUENCE)) for f in fields if f.tag == 0xA3), {})
            at = 2 if fields[0].tag == 0xA0 else 1
            if fields[at].raw != self.algorithm.raw:
                raise Asn1Error("it names two signature algorithms")
            for oid, (critical, value) in extensions.items():
                if oid == _NAME_CONSTRAINTS or critical and oid not in _UNDERSTOOD:
                    self.problem = f"has an extension that is not supported ({oid})"
            if _BASIC_CONSTRAINTS in extensions:
                parts = asn1.parse(extensions[_BASIC_CONSTRAINTS][1]).children()
                self.ca = bool(parts) and parts[0].tag == 0x01 and parts[0].content != b"\x00"
                if self.ca and len(parts) > 1:
                    self.path_length = parts[1].to_int()
            if _KEY_USAGE in extensions:
                bits = _bits(asn1.parse(extensions[_KEY_USAGE][1]), False)
                self.key_usage = bits[0] if bits else 0
            if _EXTENDED_KEY_USAGE in extensions:
                usage = asn1.parse(extensions[_EXTENDED_KEY_USAGE][1])
                self.purposes = tuple(part.to_oid() for part in usage.children())
        except (Asn1Error, IndexError) as e:
            self.problem = f"cannot be read: {e}"

    def may(self, usage: int) -> bool:
        return self.key_usage is None or bool(self.key_usage & usage)

    def valid_at(self, time: datetime) -> bool:
        first, last = self.info.not_before, self.info.not_after
        return first is not None and last is not None and first <= time <= last


def _bits(node: Node, whole: bool = True) -> bytes:
    """The bytes of a BIT STRING, which has a whole number of them if ``whole``."""
    if node.tag != asn1.BIT_STRING or not node.content or whole and node.content[0] != 0:
        raise Asn1Error("bad bit string")
    return node.content[1:]


@dataclass(frozen=True)
class _Answer:
    """What an OCSP response says of a certificate."""

    digest: str
    name_hash: bytes
    key_hash: bytes
    serial: int
    revoked: datetime | None
    good: bool
    since: datetime
    until: datetime | None


class _OcspResponse:
    def __init__(self, der: bytes) -> None:
        check_ocsp_response(der)
        body = asn1.parse(der).child(1, 0xA0).child(0, asn1.SEQUENCE)
        if body.child(0, asn1.OID).to_oid() != _BASIC_RESPONSE:
            raise Asn1Error("not a basic OCSP response")
        basic = asn1.parse(body.child(1).to_octets())
        self.signed = basic.child(0, asn1.SEQUENCE)
        self.algorithm = basic.child(1, asn1.SEQUENCE)
        self.signature = _bits(basic.child(2, asn1.BIT_STRING))
        self.certificates: list[CertificateInfo] = []
        for part in basic.children()[3:]:
            if part.tag == 0xA0:
                for item in part.child(0, asn1.SEQUENCE).children():
                    try:
                        self.certificates.append(CertificateInfo.from_der(item.raw))
                    except ValueError:
                        pass
        parts = [part for part in self.signed.children() if part.tag != 0xA0]  # without the version
        who = parts[0]  # [1] its name, or [2] the SHA-1 of its key
        self.responder = who.child(0).raw if who.tag == 0xA1 else None
        self.responder_key = who.child(0).to_octets() if who.tag == 0xA2 else None
        self.produced = certificate_time(parts[1])
        if self.produced is None:
            raise Asn1Error("bad time")
        self.answers = []
        for item in parts[2].children():
            fields = item.children()
            identifier, status = fields[0], fields[1]
            digest = _digest_by_oid(identifier.child(0, asn1.SEQUENCE).child(0, asn1.OID).to_oid())
            since = certificate_time(fields[2])
            until = next((certificate_time(f.child(0)) for f in fields[3:] if f.tag == 0xA0), None)
            revoked = certificate_time(status.child(0)) if status.tag == 0xA1 else None
            if digest is None or since is None or status.tag == 0xA1 and revoked is None:
                continue
            self.answers.append(_Answer(digest, identifier.child(1).to_octets(), identifier.child(2).to_octets(),
                                        identifier.child(3, asn1.INTEGER).to_int(), revoked, status.tag == 0x80, since,
                                        until))

    def is_by(self, cert: CertificateInfo) -> bool:
        if self.responder is not None:
            return self.responder == cert._subject_raw
        return self.responder_key == _hash("SHA-1", cert._key_bits)


class _Crl:
    def __init__(self, der: bytes) -> None:
        check_crl(der)
        crl = asn1.parse(der)
        self.signed = crl.child(0, asn1.SEQUENCE)
        self.algorithm = crl.child(1, asn1.SEQUENCE)
        self.signature = _bits(crl.child(2, asn1.BIT_STRING))
        parts = [part for part in self.signed.children() if part.tag != asn1.INTEGER]  # without the version
        self.issuer = parts[1].raw
        since = certificate_time(parts[2])
        if since is None:
            raise Asn1Error("bad time")
        self.since = since
        self.until = certificate_time(parts[3]) if len(parts) > 3 else None
        self._revoked = next((part.content for part in parts[3:] if part.tag == asn1.SEQUENCE), b"")
        extensions = next((_extensions(part.child(0, asn1.SEQUENCE)) for part in parts[3:] if part.tag == 0xA0), {})
        # Whether it lists all that were revoked, of certificate authorities and of others.
        self.whole = all(oid in _CRL_UNDERSTOOD or not critical for oid, (critical, _) in extensions.items()) \
            and _DELTA_CRL not in extensions
        self.for_users = self.for_authorities = True
        self.names: list[bytes] | None = None  # of the distribution point that it is for
        if _ISSUING_DISTRIBUTION_POINT in extensions:
            for part in asn1.parse(extensions[_ISSUING_DISTRIBUTION_POINT][1]).children():
                yes = part.content != b"\x00"
                if part.tag == 0xA0:
                    self.names = _addresses(part)
                elif part.tag == 0x81 and yes:
                    self.for_authorities = False
                elif part.tag == 0x82 and yes:
                    self.for_users = False
                elif yes:  # only some reasons, or of other issuers, or of attribute certificates
                    self.whole = False

    def revoked(self, serial: bytes) -> datetime | None:
        """When the certificate with this serial number, as its DER has it, was revoked."""
        data = self._revoked
        at = 0
        while at < len(data):  # without a node for each: a list can have a million
            length = data[at + 1] if at + 1 < len(data) else 0xFF
            start = at + 2
            if length & 0x80:
                size = length & 0x7F
                if not 1 <= size <= 4:
                    raise Asn1Error("bad revocation list")
                length = int.from_bytes(data[start:start + size], "big")
                start += size
            if data[at] != asn1.SEQUENCE or start + length > len(data):
                raise Asn1Error("bad revocation list")
            if data.startswith(serial, start) and len(serial) < length:
                return certificate_time(asn1.parse(data[at:start + length]).child(1)) or _LONG_AGO
            at = start + length
        return None


def _addresses(node: Node) -> list[bytes]:
    if node.tag == 0x86:
        return [node.content]
    return [found for child in node.children() for found in _addresses(child)] if node.tag & 0x20 else []


def _problem_of_signature(issuer: CertificateInfo, algorithm: Node, message: bytes, signature: bytes,
                          allow_sha1: bool) -> str | None:
    """Why ``signature`` is not one of ``message`` with the key of ``issuer``, or None if it is."""
    oid = algorithm.child(0, asn1.OID).to_oid()
    pss = None
    if oid == _RSASSA_PSS:
        pss = _pss_parameters(algorithm.child(1)) if len(algorithm.children()) > 1 else None
        digest = pss[0] if pss is not None else None
    else:
        digest = next((name for name, (_, _, rsa) in _DIGESTS.items() if rsa == oid), None)
    ec_digest = next((name for name, known in _ec.ECDSA_WITH.items() if known == oid), None)
    pq = _pq.SETS.get(oid)
    if digest is None and ec_digest is None and pq is None:
        return f"is signed in a way that is not supported ({oid})"
    if (digest or ec_digest) == "SHA-1" and not allow_sha1:
        return "is signed with SHA-1, which is not safe"
    if ec_digest is not None:
        good = issuer._ec is not None and _ec.verify(issuer._ec[0], issuer._ec[1:], ec_digest, message, signature)
    elif pq is not None:
        good = issuer._pq is not None and issuer._pq[0] is pq and _pq.verify(issuer._pq, message, signature)
    elif issuer._rsa is None:
        good = False
    elif pss is not None:
        good = issuer._allows_pss(pss) and _pss_verify(issuer._rsa, pss, message, signature)
    else:
        assert digest is not None and oid != _RSA
        good = not issuer._pss_only and _rsa_verify(issuer._rsa, digest, message, signature)
    return None if good else f"has a signature that is not by {_name(issuer)}"


class _Trust:
    """Checks chains of certificates. What takes long is done once and has a limit."""

    def __init__(self, anchors: Sequence[CertificateInfo], certificates: Iterable[CertificateInfo],
                 ocsp_responses: Iterable[bytes], crls: Iterable[bytes], allow_sha1: bool) -> None:
        self._anchors = list(anchors)
        self._allow_sha1 = allow_sha1
        self._work = 0
        self._tries = 0
        self._read: dict[bytes, _Certificate] = {}
        self._signed: dict[tuple[bytes, bytes, bytes, bytes], str | None] = {}  # signatures, and the issuer's DER
        self._by_subject: dict[bytes, list[CertificateInfo]] = {}
        known: set[bytes] = set()
        for cert in [*self._anchors, *certificates]:
            if cert.der not in known:
                known.add(cert.der)
                self._by_subject.setdefault(cert._subject_raw, []).append(cert)
        self._responses: list[_OcspResponse] = []
        self._crls: list[_Crl] = []
        for der in dict.fromkeys(ocsp_responses):
            try:
                self._responses.append(_OcspResponse(der))
            except (ValueError, IndexError):
                pass  # not one that can be read
        for der in dict.fromkeys(crls):
            try:
                self._crls.append(_Crl(der))
            except (ValueError, IndexError):
                pass

    def _count(self, work: int) -> None:
        """Counts about that many microseconds."""
        self._work += work
        if self._work > _MAX_CHECK_WORK:
            raise _TooMuch

    def _certificate(self, info: CertificateInfo) -> _Certificate:
        found = self._read.get(info.der)
        if found is None:
            found = self._read[info.der] = _Certificate(info)
        return found

    def _signature(self, issuer: CertificateInfo, signed: Node, algorithm: Node, signature: bytes) -> str | None:
        key = signed.raw, algorithm.raw, signature, issuer.der
        self._count(1 + len(key[0]) // 200)
        if key not in self._signed:
            self._count(_key_work(issuer))
            try:
                self._signed[key] = _problem_of_signature(issuer, algorithm, key[0], signature, self._allow_sha1)
            except Asn1Error as e:
                self._signed[key] = f"cannot be read: {e}"
        return self._signed[key]

    def _anchor(self, cert: CertificateInfo) -> CertificateInfo | None:
        """The trusted certificate that ``cert`` is, or that has the same name and key."""
        return next((a for a in self._anchors
                     if a._subject_raw == cert._subject_raw and a._key_bits == cert._key_bits), None)

    def chain(self, cert: CertificateInfo, time: datetime, stamps: bool) -> tuple[list[CertificateInfo], str | None]:
        """The certificates from ``cert``, a signer's or (``stamps``) a time stamp authority's, to one
        that is trusted, as they are at ``time``; or why there is no such chain."""
        own = self._certificate(cert)
        if own.problem is not None:
            return [], f"the certificate of {_name(cert)} {own.problem}"
        if not own.valid_at(time):
            return [], self._expired(cert, time)
        if not own.may(_DIGITAL_SIGNATURE | _NON_REPUDIATION):
            return [], f"the certificate of {_name(cert)} is not for signing"
        if stamps and (own.purposes is None or _TIME_STAMPING not in own.purposes):
            return [], f"the certificate of {_name(cert)} is not for time stamps"
        # The longest way that was tried says best what is wrong.
        problems: list[tuple[int, str]] = []
        found = self._extend([cert], time, problems)
        if found is not None:
            return found, None
        return [], max(problems, key=lambda p: p[0])[1]

    def _expired(self, cert: CertificateInfo, time: datetime) -> str:
        return (f"the certificate of {_name(cert)} is for {_day(cert.not_before)} to {_day(cert.not_after)}, "
                f"not for {_day(time)}")

    def _extend(self, path: list[CertificateInfo], time: datetime,
                problems: list[tuple[int, str]]) -> list[CertificateInfo] | None:
        cert = path[-1]
        anchor = self._anchor(cert)
        if anchor is not None:
            return [*path[:-1], anchor]
        if cert._subject_raw == cert._issuer_raw:
            problems.append((len(path), f"the certificate of {_name(cert)} is its own issuer and not one to trust"))
            return None
        if len(path) == _MAX_CHAIN:
            problems.append((len(path), "the chain of certificates is too long"))
            return None
        issuers = self._by_subject.get(cert._issuer_raw, [])
        if not issuers:
            problems.append((len(path), f"the certificate of {_name(cert)} is by '{cert.issuer}', whose "
                                        "certificate is not at hand"))
        for issuer in issuers:
            if any(c.der == issuer.der for c in path):
                continue
            self._tries += 1
            if self._tries > _MAX_TRIES:
                raise _TooMuch
            problem = self._not_issued(cert, issuer, path, time)
            if problem is not None:
                problems.append((len(path), problem))
                continue
            found = self._extend([*path, issuer], time, problems)
            if found is not None:
                return found
        if not problems:
            problems.append((len(path), "the certificates only lead back to each other"))
        return None

    def _not_issued(self, cert: CertificateInfo, issuer: CertificateInfo, path: list[CertificateInfo],
                    time: datetime) -> str | None:
        """Why ``issuer`` cannot have issued ``cert``, the last of ``path``, or None if it did."""
        by = self._certificate(issuer)
        name = f"the certificate of {_name(issuer)}"
        trusted = self._anchor(issuer) is not None  # trusted as it is (RFC 5280, 6.1.1)
        if by.problem is not None and not trusted:
            return f"{name} {by.problem}"
        if not by.ca and not (trusted and by.ca is None):
            return f"{name} is not one of a certificate authority"
        if not trusted:
            if not by.may(_CERT_SIGN):
                return f"{name} is not for signing certificates"
            if not by.valid_at(time):
                return self._expired(issuer, time)
            between = sum(c._subject_raw != c._issuer_raw for c in path[1:])
            if by.path_length is not None and between > by.path_length:
                return f"{name} does not allow so long a chain"
        own = self._certificate(cert)
        problem = self._signature(issuer, own.signed, own.algorithm, own.signature)
        return None if problem is None else f"the certificate of {_name(cert)} {problem}"

    # -- revocation ------------------------------------------------------------------

    def revoked(self, cert: CertificateInfo, issuer: CertificateInfo,
                time: datetime) -> tuple[Revocation, datetime | None]:
        """Whether ``cert`` was revoked at ``time``, and when."""
        good = False
        for when, since, until in [*self._answers(cert, issuer), *self._listed(cert, issuer)]:
            if when is not None and when <= time:
                return Revocation.REVOKED, when
            # What is said of the time after a certificate expired need not hold.
            expired = cert.not_after is not None and since > cert.not_after
            if when is not None or not expired and (since >= time or until is not None and until >= time):
                good = True
        return (Revocation.GOOD if good else Revocation.UNKNOWN), None

    def _answers(self, cert: CertificateInfo, issuer: CertificateInfo) -> list[tuple[datetime | None, datetime,
                                                                                    datetime | None]]:
        """What OCSP responses say: when ``cert`` was revoked (None: it is good), since when and until when."""
        out = []
        for response in self._responses:
            self._count(1 + len(response.answers) // 4)
            about = [a for a in response.answers if a.serial == cert.serial_number
                     and a.name_hash == _hash(a.digest, cert._issuer_raw)
                     and a.key_hash == _hash(a.digest, issuer._key_bits) and (a.good or a.revoked is not None)]
            if about and self._is_answer_of(response, issuer):
                out += [(a.revoked, a.since, a.until) for a in about]
        return out

    def _is_answer_of(self, response: _OcspResponse, issuer: CertificateInfo) -> bool:
        """Whether a response is signed by ``issuer``, or one that it has given that task (RFC 6960, 4.2.2.2)."""
        for responder in (issuer, *response.certificates):
            if not response.is_by(responder):
                continue
            if responder.der != issuer.der and responder._key_bits != issuer._key_bits:
                own = self._certificate(responder)
                if (own.problem is not None or own.purposes is None or _OCSP_SIGNING not in own.purposes
                        or responder._issuer_raw != issuer._subject_raw or not own.valid_at(response.produced)
                        or not own.may(_DIGITAL_SIGNATURE)
                        or self._signature(issuer, own.signed, own.algorithm, own.signature) is not None):
                    continue
            if self._signature(responder, response.signed, response.algorithm, response.signature) is None:
                return True
        return False

    def _listed(self, cert: CertificateInfo, issuer: CertificateInfo) -> list[tuple[datetime | None, datetime,
                                                                                   datetime | None]]:
        """What revocation lists say, as :meth:`_answers`."""
        out = []
        authority = bool(self._certificate(cert).ca)
        for crl in self._crls:
            self._count(1)
            if crl.issuer != cert._issuer_raw or not self._certificate(issuer).may(_CRL_SIGN):
                continue
            if self._signature(issuer, crl.signed, crl.algorithm, crl.signature) is not None:
                continue
            self._count(len(crl._revoked) // 50)
            try:
                when = crl.revoked(cert._serial_raw)
            except Asn1Error:
                continue
            about = crl.for_authorities if authority else crl.for_users
            if crl.names is not None and not any(name.decode("latin-1") in cert.crl_urls for name in crl.names):
                about = False  # the list of another distribution point
            if when is not None or crl.whole and about:
                out.append((when, crl.since, crl.until))
        return out


def check_trust(reader: "PdfReader", signature: SignatureInfo, anchors: "bytes | str | Sequence[bytes]",
                certificates: "Sequence[bytes | CertificateInfo]", ocsp_responses: Sequence[bytes],
                crls: Sequence[bytes], time: datetime | None, allow_sha1: bool) -> TrustInfo:
    if time is None:
        time = datetime.now(timezone.utc).replace(microsecond=0)
    elif time.tzinfo is None:
        time = time.replace(tzinfo=timezone.utc)
    time = time.astimezone(timezone.utc)
    trusted_ones = _certificates(anchors)
    given = [c if isinstance(c, CertificateInfo) else CertificateInfo.from_der(c) for c in certificates]
    held = reader.validation_data()
    inside = _optional_revocation(reader, signature)
    stamp = signature.sub_filter == "ETSI.RFC3161"
    later = []
    if signature.valid:
        later = [s for s in reader.signatures() if s.sub_filter == "ETSI.RFC3161" and s.valid
                 and s.signed_length > signature.signed_length]
        later.sort(key=lambda s: -s.signed_length)
    own = signature.timestamp if not stamp else None
    from_stamps = [c for s in later for c in s.certificates] + (list(own.certificates) if own is not None else [])
    trust = _Trust(trusted_ones, [*signature.certificates, *from_stamps, *held.certificates, *given],
                   [*ocsp_responses, *inside[0], *held.ocsp_responses], [*crls, *inside[1], *held.crls], allow_sha1)
    proven = False
    timestamp_problem = None
    try:
        # Each time stamp is checked as of the time that the ones after it show.
        stamps = [s.timestamp for s in later] + [own]
        for info in stamps:
            if info is None:
                continue
            problem = info.problem
            if info.valid and info.certificate is not None and info.time is not None:
                if info.digest == "SHA-1" and not allow_sha1:
                    problem = "the time stamp is made with SHA-1, which is not safe"
                elif info.time > time:
                    problem = "the time stamp is of a later time"
                else:
                    chain, problem = trust.chain(info.certificate, time, True)
                    for cert, issuer in zip(chain, chain[1:]):
                        if problem is None and trust.revoked(cert, issuer, time)[0] is Revocation.REVOKED:
                            problem = f"the certificate of {_name(cert)} was revoked"
                if problem is None:
                    time, proven = info.time, True
            timestamp_problem = timestamp_problem or problem  # the last time stamp's says most
        problem = signature.problem
        chain = []
        if problem is None and signature.digest == "SHA-1" and not allow_sha1:
            problem = "the signature is made with SHA-1, which is not safe"
        elif signature.valid and signature.signer_certificate is not None:
            chain, problem = trust.chain(signature.signer_certificate, time, stamp)
        status = Revocation.UNKNOWN
        unchecked = []
        if chain:
            status = Revocation.GOOD
            for cert, issuer in zip(chain, chain[1:]):
                state, when = trust.revoked(cert, issuer, time)
                if state is Revocation.REVOKED and status is not Revocation.REVOKED:
                    status = state
                    problem = f"the certificate of {_name(cert)} was revoked on {_day(when)}"
                elif state is Revocation.UNKNOWN:
                    unchecked.append(cert)
            if unchecked and status is Revocation.GOOD:
                status = Revocation.UNKNOWN
    except _TooMuch:
        return TrustInfo(False, "the certificates take too long to check", time, False, None, (),
                         Revocation.UNKNOWN, ())
    return TrustInfo(problem is None, problem, time, proven, timestamp_problem, tuple(chain), status, tuple(unchecked))
