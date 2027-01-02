namespace PdfLib;

/// <summary>What the OCSP responses and revocation lists at hand say of a chain of certificates: see <see cref="TrustInfo"/>.</summary>
public enum Revocation
{
    /// <summary>None of them was revoked at the time of the signature.</summary>
    Good,

    /// <summary>One was.</summary>
    Revoked,

    /// <summary>For one or more there is nothing at hand, or only what is too old.</summary>
    Unknown,
}

/// <summary>Whether the certificate of a signature deserves trust: what <see cref="PdfReader.CheckTrust"/> finds.</summary>
/// <param name="Trusted">
/// The signature is valid, its certificate leads to one that the application trusts, all of them were in force at
/// <paramref name="Time"/>, and none is known to have been revoked. An application that asks for proof of that looks at
/// <paramref name="Revocation"/> too.
/// </param>
/// <param name="Problem">Why it is not trusted, or null.</param>
/// <param name="Time">
/// The time for which the certificates were checked, in UTC: that of a trusted time stamp, or the present.
/// </param>
/// <param name="Proven">Whether a trusted time stamp shows that the signature existed at <paramref name="Time"/>.</param>
/// <param name="TimestampProblem">Why a time stamp was not used, or null.</param>
/// <param name="Chain">The certificates from the signer's to the trusted one; empty if it was not reached.</param>
/// <param name="Revocation">Whether one of the chain was revoked.</param>
/// <param name="Unchecked">
/// Those certificates of the chain of which it is not known whether they were revoked:
/// <see cref="CertificateInfo.OcspUrls"/> and <see cref="CertificateInfo.CrlUrls"/> say where to ask.
/// </param>
public sealed record TrustInfo(bool Trusted, string? Problem, DateTimeOffset Time, bool Proven,
    string? TimestampProblem, IReadOnlyList<CertificateInfo> Chain, Revocation Revocation,
    IReadOnlyList<CertificateInfo> Unchecked);

/// <summary>
/// What <see cref="PdfReader.CheckTrust"/> checks certificates with: those that the application trusts, and what it
/// has fetched.
/// </summary>
public sealed class TrustOptions
{
    private readonly List<CertificateInfo> _certificates = new();

    /// <summary>Trusts these certificates, each DER.</summary>
    public TrustOptions(IEnumerable<byte[]> anchors)
    {
        ArgumentNullException.ThrowIfNull(anchors);
        Anchors = anchors.Select(CertificateInfo.FromDer).ToList();
        if (Anchors.Count == 0)
        {
            throw new ArgumentException("no certificate given");
        }
    }

    /// <summary>Trusts the certificates in PEM text.</summary>
    public static TrustOptions FromPem(string anchors) =>
        new(Asn1.PemBlocks(anchors).Where(block => block.Label == "CERTIFICATE").Select(block => block.Der));

    internal List<CertificateInfo> Anchors { get; }

    internal IReadOnlyList<CertificateInfo> Given => _certificates;

    /// <summary>
    /// Certificates that can be on the way to a trusted one, each DER, besides those that the document has.
    /// </summary>
    public IEnumerable<byte[]> Certificates
    {
        get => _certificates.Select(cert => cert.GetEncoded());
        init => _certificates = value.Select(CertificateInfo.FromDer).ToList();
    }

    /// <summary>OCSP responses (RFC 6960), each DER, besides those that the document has.</summary>
    public IEnumerable<byte[]> OcspResponses { get; init; } = Array.Empty<byte[]>();

    /// <summary>Certificate revocation lists (RFC 5280), each DER, besides those that the document has.</summary>
    public IEnumerable<byte[]> Crls { get; init; } = Array.Empty<byte[]>();

    /// <summary>
    /// The time for which to check, if no time stamp shows that the signature is older; the present by default.
    /// </summary>
    public DateTimeOffset? Time { get; init; }

    /// <summary>
    /// Lets certificates, answers and signatures made with SHA-1 count, for old documents; they do not by default.
    /// </summary>
    public bool AllowSha1 { get; init; }
}
