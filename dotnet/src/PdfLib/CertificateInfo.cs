using System.Numerics;
using System.Text;

namespace PdfLib;

/// <summary>An X.509 certificate (RFC 5280), as far as signatures need it.</summary>
public sealed class CertificateInfo : IEquatable<CertificateInfo>
{
    private static readonly Dictionary<string, string> Names = new()
    {
        ["2.5.4.3"] = "CN", ["2.5.4.6"] = "C", ["2.5.4.7"] = "L", ["2.5.4.8"] = "ST", ["2.5.4.10"] = "O",
        ["2.5.4.11"] = "OU", ["2.5.4.5"] = "SERIALNUMBER", ["1.2.840.113549.1.9.1"] = "E",
    };

    internal const string Rsa = "1.2.840.113549.1.1.1";
    internal const string RsassaPss = "1.2.840.113549.1.1.10";
    private const string SubjectKeyId = "2.5.29.14";
    private const string AuthorityInfoAccess = "1.3.6.1.5.5.7.1.1";
    private const string CrlDistributionPoints = "2.5.29.31";
    private const string OcspMethod = "1.3.6.1.5.5.7.48.1";
    private const string CaIssuersMethod = "1.3.6.1.5.5.7.48.2";

    private readonly byte[] _der;

    private CertificateInfo(byte[] der, string subject, string issuer, string commonName, BigInteger serialNumber,
        byte[] issuerRaw, byte[] serialRaw, BigInteger? modulus, BigInteger? exponent, Ec.Curve? ecCurve,
        Ec.Point? ecPoint, byte[]? keyId, byte[] subjectRaw, byte[] keyBits, List<string> ocspUrls,
        List<string> crlUrls, List<string> caIssuersUrls)
    {
        SubjectRaw = subjectRaw;
        KeyBits = keyBits;
        OcspUrls = ocspUrls.AsReadOnly();
        CrlUrls = crlUrls.AsReadOnly();
        CaIssuersUrls = caIssuersUrls.AsReadOnly();
        _der = der;
        Subject = subject;
        Issuer = issuer;
        CommonName = commonName;
        SerialNumber = serialNumber;
        IssuerRaw = issuerRaw;
        SerialRaw = serialRaw;
        RsaModulus = modulus;
        RsaExponent = exponent;
        EcCurve = ecCurve;
        EcPoint = ecPoint;
        KeyId = keyId;
    }

    /// <summary>The subject's distinguished name, as RFC 4514 writes it: <c>CN=Ann Example, O=Example</c>.</summary>
    public string Subject { get; }

    /// <summary>The issuer's distinguished name, the same way.</summary>
    public string Issuer { get; }

    /// <summary>The subject's common name (CN), or "" if it has none.</summary>
    public string CommonName { get; }

    /// <summary>The certificate's serial number.</summary>
    public BigInteger SerialNumber { get; }

    /// <summary>The time from which it is in force, in UTC; null if it does not say so readably.</summary>
    public DateTimeOffset? NotBefore { get; private init; }

    /// <summary>The time until which it is in force, in UTC; null if it does not say so readably.</summary>
    public DateTimeOffset? NotAfter { get; private init; }

    internal byte[] IssuerRaw { get; }

    internal byte[] SerialRaw { get; }

    internal BigInteger? RsaModulus { get; }

    /// <summary>An RSA key for RSA-PSS only (RFC 4055, 1.2).</summary>
    internal bool PssOnly { get; private init; }

    /// <summary>Whether such a key names no parameters.</summary>
    internal bool PssAny { get; private init; }

    /// <summary>The parameters it names; null if they are not supported.</summary>
    internal Pss.Parameters? PssParameters { get; private init; }

    internal BigInteger? RsaExponent { get; }

    /// <summary>The curve of the key, if it is an EC key on P-256, P-384 or P-521.</summary>
    internal Ec.Curve? EcCurve { get; }

    internal Ec.Point? EcPoint { get; }

    /// <summary>The key, if it is an ML-DSA or SLH-DSA key.</summary>
    internal PostQuantum.PublicKey? PqKey { get; private init; }

    internal byte[]? KeyId { get; }

    internal byte[] SubjectRaw { get; }

    /// <summary>The public key, as its BIT STRING holds it.</summary>
    internal byte[] KeyBits { get; }

    /// <summary>
    /// Where to ask whether the certificate is revoked (OCSP, RFC 6960), from its authority
    /// information access extension (RFC 5280, 4.2.2.1).
    /// </summary>
    public IReadOnlyList<string> OcspUrls { get; }

    /// <summary>Where its issuer's certificate revocation lists are (RFC 5280, 4.2.1.13).</summary>
    public IReadOnlyList<string> CrlUrls { get; }

    /// <summary>Where its issuer's certificate is (RFC 5280, 4.2.2.1).</summary>
    public IReadOnlyList<string> CaIssuersUrls { get; }

    /// <summary>
    /// Whether <paramref name="issuer"/>'s subject is this certificate's issuer (by name only: the
    /// signature on this certificate is not checked).
    /// </summary>
    public bool IsIssuedBy(CertificateInfo issuer) => issuer.SubjectRaw.AsSpan().SequenceEqual(IssuerRaw);

    /// <summary>
    /// An OCSP request (RFC 6960, 4.1.1) asking whether this certificate is revoked, for its
    /// <paramref name="issuer"/>'s responder at one of <see cref="OcspUrls"/>. It has no nonce, so
    /// it is the same each time. <paramref name="digest"/> identifies the certificate (CertID):
    /// SHA-1, which every responder knows, SHA-256, SHA-384 or SHA-512.
    /// </summary>
    public byte[] OcspRequest(CertificateInfo issuer, string digest = "SHA-1")
    {
        ArgumentNullException.ThrowIfNull(issuer);
        string key = digest.ToUpperInvariant().Replace('_', '-');
        if (!key.StartsWith("SHA-", StringComparison.Ordinal))
        {
            int at = key.IndexOf("SHA", StringComparison.Ordinal);
            key = at < 0 ? key : key[..at] + "SHA-" + key[(at + 3)..];
        }
        if (key is not ("SHA-1" or "SHA-256" or "SHA-384" or "SHA-512"))
        {
            throw new ArgumentException($"the digest is SHA-1, SHA-256, SHA-384 or SHA-512, not '{digest}'");
        }
        if (!IsIssuedBy(issuer))
        {
            throw new ArgumentException($"'{issuer.Subject}' did not issue this certificate (its issuer is '{Issuer}')");
        }
        byte[] certId = Asn1.Seq(Asn1.Seq(Asn1.ObjectId(Signer.Digests[key].Oid), Asn1.Null()),
            Asn1.Octets(Signer.Hash(key, IssuerRaw)), Asn1.Octets(Signer.Hash(key, issuer.KeyBits)), SerialRaw);
        return Asn1.Seq(Asn1.Seq(Asn1.Seq(Asn1.Seq(certId))));
    }

    /// <summary>The URIs (GeneralName uniformResourceIdentifier, [6]) anywhere in <paramref name="node"/>.</summary>
    internal static void Uris(Asn1.Node node, List<string> output)
    {
        if (node.Tag == 0x86)
        {
            output.Add(System.Text.Encoding.Latin1.GetString(node.Content));
        }
        else if ((node.Tag & 0x20) != 0)
        {
            foreach (Asn1.Node child in node.Children())
            {
                Uris(child, output);
            }
        }
    }

    internal byte[] Der => _der;

    /// <summary>The certificate's DER encoding.</summary>
    public byte[] GetEncoded() => (byte[])_der.Clone();

    /// <summary>Reads a DER-encoded certificate.</summary>
    public static CertificateInfo FromDer(byte[] der)
    {
        try
        {
            Asn1.Node cert = Asn1.Parse(der);
            Asn1.Node tbs = cert.Child(0, Asn1.Sequence);
            List<Asn1.Node> fields = tbs.Children();
            int i = fields.Count > 0 && fields[0].Tag == 0xA0 ? 1 : 0; // [0] version, absent in version 1
            Asn1.Node serial = tbs.Child(i, Asn1.Integer);
            Asn1.Node issuer = tbs.Child(i + 2, Asn1.Sequence);
            List<Asn1.Node> validity = tbs.Child(i + 3, Asn1.Sequence).Children();
            Asn1.Node subject = tbs.Child(i + 4, Asn1.Sequence);
            Asn1.Node spki = tbs.Child(i + 5, Asn1.Sequence);
            BigInteger? modulus = null;
            BigInteger? exponent = null;
            Ec.Curve? curve = null;
            Ec.Point? point = null;
            string keyAlgorithm = spki.Child(0, Asn1.Sequence).Child(0, Asn1.Oid).ToOid();
            if (keyAlgorithm == Ec.EcPublicKey)
            {
                try
                {
                    Ec.Curve named = Ec.CurveOf(spki.Child(0, Asn1.Sequence).Child(1));
                    byte[] bits = spki.Child(1, Asn1.BitString).Content;
                    if (bits.Length == 0 || bits[0] != 0)
                    {
                        throw new Asn1.Asn1Exception("bad public key");
                    }
                    point = Ec.DecodePoint(named, bits[1..]);
                    curve = named;
                }
                catch (ArgumentException e) when (e is not ArgumentOutOfRangeException)
                {
                    point = null; // another curve, or a bad point: the certificate is still readable
                }
            }
            if (keyAlgorithm is Rsa or RsassaPss)
            {
                byte[] bits = spki.Child(1, Asn1.BitString).Content;
                if (bits.Length == 0 || bits[0] != 0)
                {
                    throw new Asn1.Asn1Exception("bad public key");
                }
                Asn1.Node key = Asn1.Parse(bits[1..]);
                modulus = key.Child(0, Asn1.Integer).ToBigInteger();
                exponent = key.Child(1, Asn1.Integer).ToBigInteger();
            }
            byte[]? keyId = null;
            var ocsp = new List<string>();
            var crls = new List<string>();
            var issuers = new List<string>();
            foreach (Asn1.Node extra in fields.Skip(i + 6))
            {
                if (extra.Tag != 0xA3) // [3] extensions
                {
                    continue;
                }
                foreach (Asn1.Node extension in extra.Child(0, Asn1.Sequence).Children())
                {
                    string kind = extension.Child(0, Asn1.Oid).ToOid();
                    Asn1.Node value = extension.Children()[^1];
                    if (kind == SubjectKeyId)
                    {
                        keyId = Asn1.Parse(value.ToOctets()).ToOctets();
                    }
                    else if (kind == AuthorityInfoAccess)
                    {
                        foreach (Asn1.Node access in Asn1.Parse(value.ToOctets()).Children())
                        {
                            string method = access.Child(0, Asn1.Oid).ToOid();
                            Uris(access.Child(1), method == OcspMethod ? ocsp : method == CaIssuersMethod ? issuers : new List<string>());
                        }
                    }
                    else if (kind == CrlDistributionPoints)
                    {
                        Uris(Asn1.Parse(value.ToOctets()), crls);
                    }
                }
            }
            byte[] keyBits = spki.Child(1, Asn1.BitString).Content;
            keyBits = keyBits[Math.Min(1, keyBits.Length)..];
            var (subjectText, common) = Name(subject);
            var (issuerText, _) = Name(issuer);
            List<Asn1.Node> given = spki.Child(0, Asn1.Sequence).Children().ToList();
            bool pssOnly = keyAlgorithm == RsassaPss;
            return new CertificateInfo(cert.Raw, subjectText, issuerText, common, serial.ToBigInteger(), issuer.Raw,
                serial.Raw, modulus, exponent, curve, point, keyId, subject.Raw, keyBits, ocsp, crls, issuers)
            {
                NotBefore = Signatures.CertificateTime(validity[0]),
                NotAfter = Signatures.CertificateTime(validity[1]),
                PqKey = PostQuantum.PublicKey.Of(spki),
                PssOnly = pssOnly,
                PssAny = pssOnly && given.Count == 1,
                PssParameters = pssOnly && given.Count > 1 ? Pss.Read(given[1]) : null,
            };
        }
        catch (Exception e) when (e is Asn1.Asn1Exception or ArgumentOutOfRangeException or IndexOutOfRangeException)
        {
            throw new ArgumentException("not an X.509 certificate: " + e.Message);
        }
    }

    /// <summary>The text of a directory string (X.520).</summary>
    internal static string Text(Asn1.Node node)
    {
        Encoding? codec = node.Tag switch
        {
            0x0C => Encoding.UTF8,
            0x13 or 0x14 or 0x16 or 0x1A => Encoding.Latin1,
            0x1E => Encoding.BigEndianUnicode,
            0x1C => new UTF32Encoding(bigEndian: true, byteOrderMark: false),
            _ => null,
        };
        return codec is null ? "#" + Convert.ToHexString(node.Raw).ToLowerInvariant() : codec.GetString(node.Content);
    }

    /// <summary>A name's attribute value, escaped as RFC 4514 asks.</summary>
    private static string Escape(string value)
    {
        var output = new StringBuilder();
        foreach (char c in value)
        {
            if (",+\"\\<>;".Contains(c))
            {
                output.Append('\\');
            }
            output.Append(c);
        }
        string s = output.ToString();
        if (s.StartsWith('#') || s.StartsWith(' '))
        {
            s = "\\" + s;
        }
        if (s.EndsWith(' ') && s.Length > 1)
        {
            s = s[..^1] + "\\ ";
        }
        return s;
    }

    /// <summary>A distinguished name as text (RFC 4514: last part first), and its common name.</summary>
    private static (string Text, string Common) Name(Asn1.Node node)
    {
        var parts = new List<string>();
        string common = "";
        foreach (Asn1.Node rdn in node.Children())
        {
            var values = new List<string>();
            foreach (Asn1.Node attribute in rdn.Children())
            {
                string kind = attribute.Child(0, Asn1.Oid).ToOid();
                string value = Text(attribute.Child(1));
                if (kind == "2.5.4.3" && common.Length == 0)
                {
                    common = value;
                }
                values.Add((Names.TryGetValue(kind, out string? shortName) ? shortName : kind) + "=" + Escape(value));
            }
            parts.Add(string.Join("+", values));
        }
        parts.Reverse();
        return (string.Join(", ", parts), common);
    }

    /// <inheritdoc/>
    public bool Equals(CertificateInfo? other) => other is not null && _der.AsSpan().SequenceEqual(other._der);

    /// <inheritdoc/>
    public override bool Equals(object? obj) => Equals(obj as CertificateInfo);

    /// <inheritdoc/>
    public override int GetHashCode()
    {
        var hash = new HashCode();
        hash.AddBytes(_der);
        return hash.ToHashCode();
    }

    /// <inheritdoc/>
    public override string ToString() => $"CertificateInfo {{ Subject = {Subject}, Issuer = {Issuer}, SerialNumber = {SerialNumber} }}";
}

/// <summary>
/// What a certification signature lets others change in the document (the DocMDP transform, ISO
/// 32000-1, 12.8.2.2, Table 254).
/// </summary>
public enum Certification
{
    /// <summary>Nothing; validation data and document time stamps can still be added.</summary>
    NoChanges = 1,

    /// <summary>Forms can be filled in, and the document signed.</summary>
    FormFilling = 2,

    /// <summary>That, and annotations added, changed and deleted.</summary>
    Annotations = 3,
}

/// <summary>
/// A signature of a document, and what checking it found. <see cref="Valid"/> means the signed
/// bytes are unchanged (<see cref="Intact"/>) and the signature was made with the key of
/// <see cref="SignerCertificate"/>; it says nothing about whether that certificate deserves trust.
/// <see cref="CoversDocument"/> is false when the file was changed after signing, by an incremental
/// update: the signature then covers an earlier version, <see cref="SignedLength"/> bytes long.
/// </summary>
/// <param name="Name">The signature field's full name.</param>
/// <param name="Signer">The signer's common name, or "" if the signer's certificate is not in the signature.</param>
/// <param name="SigningTime">The time in the signature dictionary's M entry, or null.</param>
/// <param name="Reason">Why the document was signed, if the signature says.</param>
/// <param name="Location">Where it was signed, if the signature says.</param>
/// <param name="ContactInfo">How to reach the signer, if the signature says.</param>
/// <param name="SubFilter">The kind of signature, such as ETSI.CAdES.detached.</param>
/// <param name="ByteRange">The signature dictionary's ByteRange.</param>
/// <param name="SignedLength">The length of the version of the file that was signed.</param>
/// <param name="CoversDocument">Whether nothing was added to the file after signing.</param>
/// <param name="Intact">Whether the signed bytes are unchanged.</param>
/// <param name="Valid">Whether the bytes are intact and the signature matches the signer's certificate.</param>
/// <param name="Problem">Why the signature is not valid, or null if it is.</param>
/// <param name="Certificates">The certificates the signature carries.</param>
/// <param name="SignerCertificate">The signer's certificate, or null if it is not among them.</param>
/// <param name="Timestamp">
/// The time stamp of the signature (PAdES B-T), or, for a document time stamp (SubFilter
/// ETSI.RFC3161), the time stamp itself; null if there is none.
/// </param>
/// <param name="Certification">
/// What the signature lets others change, if it is the document's certification signature; or null.
/// </param>
/// <param name="Digest">
/// What hashed the signed bytes: <c>"SHA-256"</c>, <c>"SHA-1"</c> (not safe any more)...; null if it is not
/// supported or the signature cannot be read.
/// </param>
/// <param name="Lock">The fields that the signature locks, or null if it locks none.</param>
public sealed record SignatureInfo(string Name, string Signer, DateTimeOffset? SigningTime, string? Reason,
    string? Location, string? ContactInfo, string SubFilter, IReadOnlyList<long> ByteRange, long SignedLength,
    bool CoversDocument, bool Intact, bool Valid, string? Problem, IReadOnlyList<CertificateInfo> Certificates,
    CertificateInfo? SignerCertificate, TimestampInfo? Timestamp = null,
    Certification? Certification = null, string? Digest = null, FieldLock? Lock = null);

/// <summary>
/// An RFC 3161 time stamp token, and what checking it found. <see cref="Intact"/> means the token
/// is for the data it stamps (its message imprint matches); <see cref="Valid"/> that it is intact
/// and signed with the key of <see cref="Certificate"/>, the time stamp authority's. As for
/// signatures, whether that authority deserves trust is for <see cref="PdfReader.CheckTrust"/>.
/// </summary>
/// <param name="Time">The time the authority stamped, in UTC, or null if the token cannot be read.</param>
/// <param name="Authority">The common name of the authority's certificate (or its subject), "" if unknown.</param>
/// <param name="Policy">The authority's policy, a dotted object identifier.</param>
/// <param name="SerialNumber">The token's serial number.</param>
/// <param name="Digest">The digest of the message imprint, or null if it is not supported.</param>
/// <param name="Intact">Whether the token is for the data.</param>
/// <param name="Valid">Whether the token is intact and its signature matches its certificate.</param>
/// <param name="Problem">Why the time stamp is not valid, or null if it is.</param>
/// <param name="Certificates">The certificates the token carries.</param>
/// <param name="Certificate">The authority's certificate, if the token carries it.</param>
public sealed record TimestampInfo(DateTimeOffset? Time, string Authority, string Policy, BigInteger SerialNumber,
    string? Digest, bool Intact, bool Valid, string? Problem, IReadOnlyList<CertificateInfo> Certificates,
    CertificateInfo? Certificate);

/// <summary>
/// How <see cref="Editor.Sign(PdfLib.Signer, SignatureOptions?)"/> signs: the field, where a new
/// one goes, and what is recorded with the signature.
/// </summary>
public sealed class SignatureOptions
{
    private (double X, double Y, double Width, double Height)? _rect;

    /// <summary>
    /// An empty signature field of the document to sign, or the new field to make; by default a new
    /// field named Signature1, Signature2...
    /// </summary>
    public string? Field { get; init; }

    /// <summary>The page (from zero) of a new field; the first by default.</summary>
    public int Page { get; init; }

    /// <summary>Makes a new field visible, showing who signed and when; it is invisible by default.</summary>
    public (double X, double Y, double Width, double Height)? Rect
    {
        get => _rect;
        init
        {
            if (value is var (x, y, w, h))
            {
                Annotation.Box(x, y, w, h);
            }
            _rect = value;
        }
    }

    /// <summary>Why the document is signed.</summary>
    public string? Reason { get; init; }

    /// <summary>Where it is signed.</summary>
    public string? Location { get; init; }

    /// <summary>How to reach the signer.</summary>
    public string? ContactInfo { get; init; }

    /// <summary>The signing time; now by default.</summary>
    public DateTimeOffset? Time { get; init; }

    /// <summary>
    /// Has the authority stamp the signature as it is made (PAdES B-T): the token proves the
    /// signature existed at that time.
    /// </summary>
    public TimestampAuthority? Timestamp { get; init; }

    /// <summary>
    /// Makes it a certification signature (12.8.2.2), which says what others may change afterwards:
    /// the author's, and so the document's first signature.
    /// </summary>
    public Certification? Certify { get; init; }

    /// <summary>
    /// The form fields that must keep their values from then on (12.8.2.4). An empty signature field of
    /// the document can name them itself; they are then locked without it.
    /// </summary>
    public FieldLock? Lock { get; init; }
}
