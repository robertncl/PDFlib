using System.Globalization;
using System.Numerics;

namespace PdfLib;

/// <summary>
/// Whether the certificate of a signature deserves trust: its chain to a certificate that the application trusts
/// (RFC 5280, 6), and whether a certificate on the way was revoked, by the OCSP responses (RFC 6960) and certificate
/// revocation lists (RFC 5280, 5) at hand.
/// </summary>
/// <remarks>
/// <para>
/// Certificates expire, and signatures are looked at years later. What counts is the time at which the signature existed
/// for certain: that of a time stamp, if there is one whose authority is trusted too, or else now. A later document time
/// stamp does the same for what came before it, earlier time stamps included (ETSI EN 319 102-1, 5.6, in short).
/// </para>
/// <para>This library never opens a connection: what the signature and the document do not have, the application fetches.</para>
/// <para>An object of this class checks chains of certificates. What takes long is done once and has a limit.</para>
/// </remarks>
internal sealed class Trust
{
    private const int MaxChain = 10; // certificates
    private const int MaxTries = 1000; // issuers tried for all the chains of a check

    // Extensions of certificates (RFC 5280, 4.2).
    private const string KeyUsage = "2.5.29.15";
    private const string BasicConstraints = "2.5.29.19";
    private const string NameConstraints = "2.5.29.30";
    private const string ExtendedKeyUsage = "2.5.29.37";
    private const string TimeStamping = "1.3.6.1.5.5.7.3.8";
    private const string OcspSigning = "1.3.6.1.5.5.7.3.9";
    private const string BasicResponse = "1.3.6.1.5.5.7.48.1.1";
    private const string DeltaCrl = "2.5.29.27";
    private const string IssuingDistributionPoint = "2.5.29.28";

    // Bits of a key usage, in its first byte.
    private const int DigitalSignature = 0x80;
    private const int NonRepudiation = 0x40;
    private const int CertSign = 0x04;
    private const int CrlSign = 0x02;

    // Those that may be critical: the ones above that are checked, and some that limit nothing that is checked here
    // (subject key identifier, alternative names, CRL distribution points, policies, authority key identifier).
    private static readonly HashSet<string> Understood = new()
    {
        KeyUsage, BasicConstraints, ExtendedKeyUsage, "2.5.29.14", "2.5.29.17", "2.5.29.18", "2.5.29.31", "2.5.29.32",
        "2.5.29.35",
    };

    // With the list's number and authority key.
    private static readonly HashSet<string> CrlUnderstood = new() { "2.5.29.20", "2.5.29.35", IssuingDistributionPoint };
    private static readonly DateTimeOffset LongAgo = new(1950, 1, 1, 0, 0, 0, TimeSpan.Zero);

    private readonly List<CertificateInfo> _anchors;
    private readonly bool _allowSha1;
    private readonly Dictionary<CertificateInfo, Certificate> _read = new();
    private readonly Dictionary<byte[], Dictionary<CertificateInfo, string?>> _signed = new(Validation.Bytes.Comparer);
    private readonly Dictionary<byte[], List<CertificateInfo>> _bySubject = new(Validation.Bytes.Comparer);
    private readonly List<OcspResponse> _responses = new();
    private readonly List<Crl> _crls = new();
    private long _work;
    private int _tries;

    private Trust(List<CertificateInfo> anchors, IEnumerable<CertificateInfo> certificates,
        IEnumerable<byte[]> ocspResponses, IEnumerable<byte[]> crls, bool allowSha1)
    {
        _anchors = anchors;
        _allowSha1 = allowSha1;
        foreach (CertificateInfo cert in anchors.Concat(certificates).Distinct())
        {
            if (!_bySubject.TryGetValue(cert.SubjectRaw, out List<CertificateInfo>? same))
            {
                _bySubject[cert.SubjectRaw] = same = new List<CertificateInfo>();
            }
            same.Add(cert);
        }
        Add(ocspResponses, _responses, der => new OcspResponse(der));
        Add(crls, _crls, der => new Crl(der));
    }

    private static void Add<T>(IEnumerable<byte[]> items, List<T> output, Func<byte[], T> read)
    {
        foreach (byte[] der in Validation.Unique(items))
        {
            try
            {
                output.Add(read(der));
            }
            catch (Exception e) when (e is ArgumentException or IndexOutOfRangeException)
            {
                // not one that can be read
            }
        }
    }

    private static string Name(CertificateInfo cert) =>
        $"'{(cert.CommonName.Length == 0 ? cert.Subject : cert.CommonName)}'";

    private static string Day(DateTimeOffset? time) =>
        time?.ToString("yyyy-MM-dd", CultureInfo.InvariantCulture) ?? "?";

    private static bool Same(byte[]? a, byte[]? b) => a is not null && b is not null && a.AsSpan().SequenceEqual(b);

    private static bool IsFalse(Asn1.Node node) => node.Content is [0];

    /// <summary>Whether a BOOLEAN is true; another element is not.</summary>
    private static bool Yes(Asn1.Node node) => node.Tag == 0x01 && !IsFalse(node);

    /// <summary>Extensions (RFC 5280, 4.1). One that is there twice is an error.</summary>
    private static Dictionary<string, (bool Critical, byte[] Value)> Extensions(IEnumerable<Asn1.Node> parts, int tag)
    {
        var output = new Dictionary<string, (bool, byte[])>();
        if (parts.FirstOrDefault(part => part.Tag == tag) is Asn1.Node node)
        {
            foreach (Asn1.Node extension in node.Child(0, Asn1.Sequence).Children())
            {
                List<Asn1.Node> fields = extension.Children();
                if (!output.TryAdd(extension.Child(0, Asn1.Oid).ToOid(), (Yes(fields[1]), fields[^1].ToOctets())))
                {
                    throw new Asn1.Asn1Exception("an extension is there twice");
                }
            }
        }
        return output;
    }

    /// <summary>The bytes of a BIT STRING, which has a whole number of them if <paramref name="whole"/>.</summary>
    private static byte[] Bits(Asn1.Node node, bool whole)
    {
        byte[] content = node.Content;
        if (node.Tag != Asn1.BitString || content.Length == 0 || (whole && content[0] != 0))
        {
            throw new Asn1.Asn1Exception("bad bit string");
        }
        return content[1..];
    }

    /// <summary>What a certificate says of its use, and its signature.</summary>
    private sealed class Certificate
    {
        private readonly CertificateInfo _info;
        private readonly BigInteger? _pathLength;
        private readonly int? _keyUsage;
        private readonly List<string>? _purposes;

        internal Certificate(CertificateInfo info)
        {
            _info = info;
            Signed = Algorithm = Asn1.Parse(Asn1.Null());
            Signature = Array.Empty<byte>();
            try
            {
                Asn1.Node cert = Asn1.Parse(info.Der);
                Signed = cert.Child(0, Asn1.Sequence);
                Algorithm = cert.Child(1, Asn1.Sequence);
                Signature = Bits(cert.Child(2, Asn1.BitString), true);
                List<Asn1.Node> fields = Signed.Children();
                var extensions = Extensions(fields, 0xA3);
                if (!Same(fields[fields[0].Tag == 0xA0 ? 2 : 1].Raw, Algorithm.Raw))
                {
                    throw new Asn1.Asn1Exception("it names two signature algorithms");
                }
                foreach (var (oid, (critical, _)) in extensions)
                {
                    if (oid == NameConstraints || (critical && !Understood.Contains(oid)))
                    {
                        Problem = $"has an extension that is not supported ({oid})";
                    }
                }
                if (extensions.TryGetValue(BasicConstraints, out var basic))
                {
                    List<Asn1.Node> parts = Asn1.Parse(basic.Value).Children();
                    Ca = parts.Count > 0 && Yes(parts[0]);
                    if (Ca == true && parts.Count > 1)
                    {
                        _pathLength = parts[1].ToBigInteger();
                    }
                }
                if (extensions.TryGetValue(KeyUsage, out var usage))
                {
                    byte[] bits = Bits(Asn1.Parse(usage.Value), false);
                    _keyUsage = bits.Length > 0 ? bits[0] : 0;
                }
                if (extensions.TryGetValue(ExtendedKeyUsage, out var extended))
                {
                    _purposes = Asn1.Parse(extended.Value).Children().Select(part => part.ToOid()).ToList();
                }
            }
            catch (Exception e) when (e is Asn1.Asn1Exception or ArgumentOutOfRangeException)
            {
                Problem = "cannot be read: " + e.Message;
            }
        }

        /// <summary>Why it cannot be used, or null.</summary>
        internal string? Problem { get; }

        internal Asn1.Node Signed { get; }

        internal Asn1.Node Algorithm { get; }

        internal byte[] Signature { get; }

        /// <summary>Whether it is a certificate authority's; null if it does not say.</summary>
        internal bool? Ca { get; }

        internal bool May(int usage) => _keyUsage is not int allowed || (allowed & usage) != 0;

        internal bool IsFor(string purpose) => _purposes?.Contains(purpose) == true;

        internal bool AllowsBetween(int certificates) => _pathLength is not BigInteger most || certificates <= most;

        internal bool ValidAt(DateTimeOffset time) => _info.NotBefore <= time && time <= _info.NotAfter;
    }

    /// <summary>What an OCSP response says of a certificate; Revoked is null if it was not.</summary>
    private sealed record Answer(string Digest, byte[] NameHash, byte[] KeyHash, BigInteger Serial,
        DateTimeOffset? Revoked, bool Good, DateTimeOffset Since, DateTimeOffset? Until);

    private sealed class OcspResponse
    {
        private readonly byte[]? _responder; // its name, or null
        private readonly byte[]? _responderKey; // or the SHA-1 of its key

        internal OcspResponse(byte[] der)
        {
            Validation.CheckOcspResponse(der);
            Asn1.Node body = Asn1.Parse(der).Child(1, 0xA0).Child(0, Asn1.Sequence);
            if (body.Child(0, Asn1.Oid).ToOid() != BasicResponse)
            {
                throw new Asn1.Asn1Exception("not a basic OCSP response");
            }
            Asn1.Node basic = Asn1.Parse(body.Child(1).ToOctets());
            Signed = basic.Child(0, Asn1.Sequence);
            Algorithm = basic.Child(1, Asn1.Sequence);
            Signature = Bits(basic.Child(2, Asn1.BitString), true);
            foreach (Asn1.Node part in basic.Children().Skip(3).Where(part => part.Tag == 0xA0))
            {
                foreach (Asn1.Node item in part.Child(0, Asn1.Sequence).Children())
                {
                    try
                    {
                        Certificates.Add(CertificateInfo.FromDer(item.Raw));
                    }
                    catch (ArgumentException)
                    {
                        // one that cannot be read
                    }
                }
            }
            List<Asn1.Node> parts = Signed.Children().Where(part => part.Tag != 0xA0).ToList(); // not the version
            Asn1.Node who = parts[0]; // [1] its name, or [2] the SHA-1 of its key
            _responder = who.Tag == 0xA1 ? who.Child(0).Raw : null;
            _responderKey = who.Tag == 0xA2 ? who.Child(0).ToOctets() : null;
            Produced = Signatures.CertificateTime(parts[1]) ?? throw new Asn1.Asn1Exception("bad time");
            foreach (Asn1.Node item in parts[2].Children())
            {
                List<Asn1.Node> fields = item.Children();
                Asn1.Node identifier = fields[0];
                Asn1.Node status = fields[1];
                string? digest = Signatures.DigestByOid(identifier.Child(0, Asn1.Sequence).Child(0, Asn1.Oid).ToOid());
                DateTimeOffset? since = Signatures.CertificateTime(fields[2]);
                Asn1.Node? next = fields.Skip(3).FirstOrDefault(field => field.Tag == 0xA0);
                DateTimeOffset? until = next is null ? null : Signatures.CertificateTime(next.Child(0));
                DateTimeOffset? revoked = status.Tag == 0xA1 ? Signatures.CertificateTime(status.Child(0)) : null;
                if (digest is null || since is not DateTimeOffset start || (status.Tag == 0xA1 && revoked is null))
                {
                    continue;
                }
                Answers.Add(new Answer(digest, identifier.Child(1).ToOctets(), identifier.Child(2).ToOctets(),
                    identifier.Child(3, Asn1.Integer).ToBigInteger(), revoked, status.Tag == 0x80, start, until));
            }
        }

        internal Asn1.Node Signed { get; }

        internal Asn1.Node Algorithm { get; }

        internal byte[] Signature { get; }

        internal List<CertificateInfo> Certificates { get; } = new();

        internal DateTimeOffset Produced { get; }

        internal List<Answer> Answers { get; } = new();

        internal bool IsBy(CertificateInfo cert) => _responder is not null
            ? Same(_responder, cert.SubjectRaw) : Same(_responderKey, Signer.Hash("SHA-1", cert.KeyBits));
    }

    private sealed class Crl
    {
        private readonly byte[] _revoked;
        private readonly bool _whole; // whether it lists all that were revoked, of authorities and of others
        private readonly bool _forUsers = true;
        private readonly bool _forAuthorities = true;
        private readonly List<string>? _names; // of the distribution point that it is for

        internal Crl(byte[] der)
        {
            Validation.CheckCrl(der);
            Asn1.Node crl = Asn1.Parse(der);
            Signed = crl.Child(0, Asn1.Sequence);
            Algorithm = crl.Child(1, Asn1.Sequence);
            Signature = Bits(crl.Child(2, Asn1.BitString), true);
            List<Asn1.Node> parts = Signed.Children().Where(part => part.Tag != Asn1.Integer).ToList(); // not the version
            Issuer = parts[1].Raw;
            Since = Signatures.CertificateTime(parts[2]) ?? throw new Asn1.Asn1Exception("bad time");
            Until = parts.Count > 3 ? Signatures.CertificateTime(parts[3]) : null;
            _revoked = parts.Skip(3).FirstOrDefault(part => part.Tag == Asn1.Sequence)?.Content ?? Array.Empty<byte>();
            var extensions = Extensions(parts.Skip(3), 0xA0);
            _whole = !extensions.ContainsKey(DeltaCrl)
                && extensions.All(entry => CrlUnderstood.Contains(entry.Key) || !entry.Value.Critical);
            if (extensions.TryGetValue(IssuingDistributionPoint, out var scope))
            {
                foreach (Asn1.Node part in Asn1.Parse(scope.Value).Children())
                {
                    if (part.Tag == 0xA0)
                    {
                        CertificateInfo.Uris(part, _names = new List<string>());
                    }
                    else if (IsFalse(part))
                    {
                        continue;
                    }
                    else if (part.Tag == 0x81)
                    {
                        _forAuthorities = false;
                    }
                    else if (part.Tag == 0x82)
                    {
                        _forUsers = false;
                    }
                    else // only some reasons, or of other issuers, or of attribute certificates
                    {
                        _whole = false;
                    }
                }
            }
        }

        internal Asn1.Node Signed { get; }

        internal Asn1.Node Algorithm { get; }

        internal byte[] Signature { get; }

        internal byte[] Issuer { get; }

        internal DateTimeOffset Since { get; }

        internal DateTimeOffset? Until { get; }

        internal int Length => _revoked.Length;

        /// <summary>Whether a certificate that it does not list was not revoked.</summary>
        internal bool IsAbout(CertificateInfo cert, bool authority) => _whole
            && (authority ? _forAuthorities : _forUsers) && (_names is null || _names.Any(cert.CrlUrls.Contains));

        /// <summary>When the certificate with this serial number, as its DER has it, was revoked; or null.</summary>
        internal DateTimeOffset? Revoked(byte[] serial)
        {
            byte[] data = _revoked;
            int at = 0;
            while (at < data.Length) // without a node for each: a list can have a million
            {
                long length = at + 1 < data.Length ? data[at + 1] : 0xFF;
                int start = at + 2;
                if ((length & 0x80) != 0)
                {
                    int size = (int)length & 0x7F;
                    if (size is < 1 or > 4 || start + size > data.Length)
                    {
                        throw new Asn1.Asn1Exception("bad revocation list");
                    }
                    length = 0;
                    for (int i = 0; i < size; i++)
                    {
                        length = (length << 8) | data[start + i];
                    }
                    start += size;
                }
                if (data[at] != Asn1.Sequence || start + length > data.Length)
                {
                    throw new Asn1.Asn1Exception("bad revocation list");
                }
                int end = (int)(start + length);
                if (serial.Length < length && data.AsSpan(start, serial.Length).SequenceEqual(serial))
                {
                    return Signatures.CertificateTime(Asn1.Parse(data[at..end]).Child(1)) ?? LongAgo;
                }
                at = end;
            }
            return null;
        }
    }

    /// <summary>
    /// Why <paramref name="signature"/> is not one of <paramref name="message"/> with the key of
    /// <paramref name="issuer"/>, or null if it is.
    /// </summary>
    private string? ProblemOfSignature(CertificateInfo issuer, Asn1.Node algorithm, byte[] message, byte[] signature)
    {
        string oid = algorithm.Child(0, Asn1.Oid).ToOid();
        bool isPss = oid == CertificateInfo.RsassaPss;
        Pss.Parameters? pss = isPss && algorithm.Children().Count > 1 ? Pss.Read(algorithm.Child(1)) : null;
        string? digest = isPss ? pss?.Digest : Signer.Digests.FirstOrDefault(entry => entry.Value.RsaOid == oid).Key;
        string? ecDigest = Ec.EcdsaWith.FirstOrDefault(entry => entry.Value == oid).Key;
        PostQuantum.IScheme? pq = PostQuantum.Schemes.GetValueOrDefault(oid);
        if (digest is null && ecDigest is null && pq is null)
        {
            return $"is signed in a way that is not supported ({oid})";
        }
        if ((digest ?? ecDigest) == "SHA-1" && !_allowSha1)
        {
            return "is signed with SHA-1, which is not safe";
        }
        bool good;
        if (ecDigest is not null)
        {
            good = issuer.EcCurve is Ec.Curve curve && issuer.EcPoint is Ec.Point point
                && Ec.Verify(curve, point, ecDigest, message, signature);
        }
        else if (pq is not null)
        {
            good = issuer.PqKey is not null && issuer.PqKey.Scheme == pq && issuer.PqKey.Verify(message, signature);
        }
        else if (issuer.RsaModulus is not BigInteger n || issuer.RsaExponent is not BigInteger e)
        {
            good = false;
        }
        else if (pss is not null)
        {
            good = Signatures.RsaSupported(n, e) && Pss.Allowed(issuer, pss) && Pss.Verify(n, e, pss, message, signature);
        }
        else
        {
            good = !issuer.PssOnly && Signatures.RsaVerify(n, e, digest!, message, signature);
        }
        return good ? null : $"has a signature that is not by {Name(issuer)}";
    }

    private sealed class TooMuchException : Exception
    {
    }

    /// <summary>Counts about that many microseconds, as Python takes.</summary>
    private void Count(long work)
    {
        _work += work;
        if (_work > Signatures.MaxCheckWork)
        {
            throw new TooMuchException();
        }
    }

    private Certificate Read(CertificateInfo info)
    {
        if (!_read.TryGetValue(info, out Certificate? found))
        {
            _read[info] = found = new Certificate(info);
        }
        return found;
    }

    private string? CheckSignature(CertificateInfo issuer, Asn1.Node signed, Asn1.Node algorithm, byte[] signature)
    {
        byte[] message = signed.Raw;
        Count(1 + message.Length / 200);
        byte[] key = Asn1.Seq(message, algorithm.Raw, Asn1.Octets(signature));
        if (!_signed.TryGetValue(key, out Dictionary<CertificateInfo, string?>? byIssuer))
        {
            _signed[key] = byIssuer = new Dictionary<CertificateInfo, string?>();
        }
        if (!byIssuer.TryGetValue(issuer, out string? problem))
        {
            Count(Signatures.KeyWork(issuer));
            try
            {
                problem = ProblemOfSignature(issuer, algorithm, message, signature);
            }
            catch (Asn1.Asn1Exception e)
            {
                problem = "cannot be read: " + e.Message;
            }
            byIssuer[issuer] = problem;
        }
        return problem;
    }

    /// <summary>The trusted certificate that <paramref name="cert"/> is, or that has the same name and key.</summary>
    private CertificateInfo? Anchor(CertificateInfo cert) => _anchors.FirstOrDefault(
        anchor => Same(anchor.SubjectRaw, cert.SubjectRaw) && Same(anchor.KeyBits, cert.KeyBits));

    /// <summary>
    /// The certificates from <paramref name="cert"/>, a signer's or (<paramref name="stamps"/>) a time stamp
    /// authority's, to one that is trusted, as they are at <paramref name="time"/>; or why there is no such chain.
    /// </summary>
    private (List<CertificateInfo> Chain, string? Problem) ChainOf(CertificateInfo cert, DateTimeOffset time, bool stamps)
    {
        Certificate own = Read(cert);
        string? problem = own.Problem is string bad ? $"the certificate of {Name(cert)} {bad}"
            : !own.ValidAt(time) ? Expired(cert, time)
            : !own.May(DigitalSignature | NonRepudiation) ? $"the certificate of {Name(cert)} is not for signing"
            : stamps && !own.IsFor(TimeStamping) ? $"the certificate of {Name(cert)} is not for time stamps" : null;
        if (problem is not null)
        {
            return (new List<CertificateInfo>(), problem);
        }
        // The longest way that was tried says best what is wrong.
        var problems = new List<(int Length, string Text)>();
        return Extend(new List<CertificateInfo> { cert }, time, problems) is List<CertificateInfo> found
            ? (found, null) : (new List<CertificateInfo>(), problems.MaxBy(p => p.Length).Text);
    }

    private static string Expired(CertificateInfo cert, DateTimeOffset time) =>
        $"the certificate of {Name(cert)} is for {Day(cert.NotBefore)} to {Day(cert.NotAfter)}, not for {Day(time)}";

    private List<CertificateInfo>? Extend(List<CertificateInfo> path, DateTimeOffset time,
        List<(int Length, string Text)> problems)
    {
        CertificateInfo cert = path[^1];
        if (Anchor(cert) is CertificateInfo anchor)
        {
            return path.Take(path.Count - 1).Append(anchor).ToList();
        }
        if (Same(cert.SubjectRaw, cert.IssuerRaw))
        {
            problems.Add((path.Count, $"the certificate of {Name(cert)} is its own issuer and not one to trust"));
            return null;
        }
        if (path.Count == MaxChain)
        {
            problems.Add((path.Count, "the chain of certificates is too long"));
            return null;
        }
        if (!_bySubject.TryGetValue(cert.IssuerRaw, out List<CertificateInfo>? issuers))
        {
            problems.Add((path.Count,
                $"the certificate of {Name(cert)} is by '{cert.Issuer}', whose certificate is not at hand"));
            return null;
        }
        foreach (CertificateInfo issuer in issuers)
        {
            if (path.Contains(issuer))
            {
                continue;
            }
            _tries++;
            if (_tries > MaxTries)
            {
                throw new TooMuchException();
            }
            if (NotIssued(cert, issuer, path, time) is string problem)
            {
                problems.Add((path.Count, problem));
                continue;
            }
            if (Extend(path.Append(issuer).ToList(), time, problems) is List<CertificateInfo> found)
            {
                return found;
            }
        }
        if (problems.Count == 0)
        {
            problems.Add((path.Count, "the certificates only lead back to each other"));
        }
        return null;
    }

    /// <summary>
    /// Why <paramref name="issuer"/> cannot have issued <paramref name="cert"/>, the last of <paramref name="path"/>, or
    /// null if it did.
    /// </summary>
    private string? NotIssued(CertificateInfo cert, CertificateInfo issuer, List<CertificateInfo> path, DateTimeOffset time)
    {
        Certificate by = Read(issuer);
        string name = $"the certificate of {Name(issuer)}";
        bool trusted = Anchor(issuer) is not null; // trusted as it is (RFC 5280, 6.1.1)
        if (by.Problem is not null && !trusted)
        {
            return $"{name} {by.Problem}";
        }
        if (!(by.Ca ?? trusted))
        {
            return $"{name} is not one of a certificate authority";
        }
        if (!trusted)
        {
            if (!by.May(CertSign))
            {
                return $"{name} is not for signing certificates";
            }
            if (!by.ValidAt(time))
            {
                return Expired(issuer, time);
            }
            if (!by.AllowsBetween(path.Skip(1).Count(c => !Same(c.SubjectRaw, c.IssuerRaw))))
            {
                return $"{name} does not allow so long a chain";
            }
        }
        Certificate own = Read(cert);
        string? problem = CheckSignature(issuer, own.Signed, own.Algorithm, own.Signature);
        return problem is null ? null : $"the certificate of {Name(cert)} {problem}";
    }

    // -- revocation ------------------------------------------------------------------

    /// <summary>Whether <paramref name="cert"/> was revoked at <paramref name="time"/>, and when.</summary>
    private (Revocation Status, DateTimeOffset? When) Revoked(CertificateInfo cert, CertificateInfo issuer, DateTimeOffset time)
    {
        bool good = false;
        foreach (var (when, since, until) in Answers(cert, issuer).Concat(Listed(cert, issuer)).ToList())
        {
            if (when <= time)
            {
                return (Revocation.Revoked, when);
            }
            // What is said of the time after a certificate expired need not hold.
            if (when is not null || (!(since > cert.NotAfter) && (since >= time || until >= time)))
            {
                good = true;
            }
        }
        return (good ? Revocation.Good : Revocation.Unknown, null);
    }

    /// <summary>
    /// What OCSP responses say: when <paramref name="cert"/> was revoked (null: it is good), since when and until when.
    /// </summary>
    private List<(DateTimeOffset? When, DateTimeOffset Since, DateTimeOffset? Until)> Answers(CertificateInfo cert,
        CertificateInfo issuer)
    {
        var output = new List<(DateTimeOffset?, DateTimeOffset, DateTimeOffset?)>();
        foreach (OcspResponse response in _responses)
        {
            Count(1 + response.Answers.Count / 4);
            List<Answer> about = response.Answers.Where(a => a.Serial == cert.SerialNumber
                && Same(a.NameHash, Signer.Hash(a.Digest, cert.IssuerRaw))
                && Same(a.KeyHash, Signer.Hash(a.Digest, issuer.KeyBits)) && (a.Good || a.Revoked is not null)).ToList();
            if (about.Count > 0 && IsAnswerOf(response, issuer))
            {
                output.AddRange(about.Select(a => (a.Revoked, a.Since, a.Until)));
            }
        }
        return output;
    }

    /// <summary>
    /// Whether a response is signed by <paramref name="issuer"/>, or one that it has given that task (RFC 6960, 4.2.2.2).
    /// </summary>
    private bool IsAnswerOf(OcspResponse response, CertificateInfo issuer)
    {
        foreach (CertificateInfo responder in response.Certificates.Prepend(issuer).Where(response.IsBy))
        {
            if (!responder.Equals(issuer) && !Same(responder.KeyBits, issuer.KeyBits))
            {
                Certificate own = Read(responder);
                if (own.Problem is not null || !own.IsFor(OcspSigning) || !Same(responder.IssuerRaw, issuer.SubjectRaw)
                    || !own.ValidAt(response.Produced) || !own.May(DigitalSignature)
                    || CheckSignature(issuer, own.Signed, own.Algorithm, own.Signature) is not null)
                {
                    continue;
                }
            }
            if (CheckSignature(responder, response.Signed, response.Algorithm, response.Signature) is null)
            {
                return true;
            }
        }
        return false;
    }

    /// <summary>What revocation lists say, as <see cref="Answers"/>.</summary>
    private List<(DateTimeOffset? When, DateTimeOffset Since, DateTimeOffset? Until)> Listed(CertificateInfo cert,
        CertificateInfo issuer)
    {
        var output = new List<(DateTimeOffset?, DateTimeOffset, DateTimeOffset?)>();
        bool authority = Read(cert).Ca == true;
        foreach (Crl crl in _crls)
        {
            Count(1);
            if (!Same(crl.Issuer, cert.IssuerRaw) || !Read(issuer).May(CrlSign)
                || CheckSignature(issuer, crl.Signed, crl.Algorithm, crl.Signature) is not null)
            {
                continue;
            }
            Count(crl.Length / 50);
            DateTimeOffset? when;
            try
            {
                when = crl.Revoked(cert.SerialRaw);
            }
            catch (Asn1.Asn1Exception)
            {
                continue;
            }
            if (when is not null || crl.IsAbout(cert, authority))
            {
                output.Add((when, crl.Since, crl.Until));
            }
        }
        return output;
    }

    /// <summary>What <see cref="PdfReader.CheckTrust"/> finds.</summary>
    internal static TrustInfo Check(PdfReader reader, SignatureInfo signature, TrustOptions options)
    {
        DateTimeOffset now = DateTimeOffset.UtcNow;
        DateTimeOffset time = options.Time?.ToUniversalTime() ?? now.AddTicks(-(now.Ticks % TimeSpan.TicksPerSecond));
        ValidationData held = reader.GetValidationData();
        var (responses, crls) = Signatures.OptionalRevocation(reader, signature);
        bool stamp = signature.SubFilter == "ETSI.RFC3161";
        var later = new List<SignatureInfo>();
        if (signature.Valid)
        {
            later = reader.GetSignatures().Where(s => s.SubFilter == "ETSI.RFC3161" && s.Valid
                && s.SignedLength > signature.SignedLength).OrderByDescending(s => s.SignedLength).ToList();
        }
        List<TimestampInfo> stamps = later.Select(s => s.Timestamp).Append(stamp ? null : signature.Timestamp)
            .OfType<TimestampInfo>().ToList();
        var trust = new Trust(options.Anchors,
            signature.Certificates.Concat(later.SelectMany(s => s.Certificates)).Concat(stamps.SelectMany(s => s.Certificates))
                .Concat(held.Certificates).Concat(options.Given),
            options.OcspResponses.Concat(responses).Concat(held.OcspResponses),
            options.Crls.Concat(crls).Concat(held.Crls), options.AllowSha1);
        try
        {
            return trust.Check(signature, stamps, time, stamp);
        }
        catch (TooMuchException)
        {
            return new TrustInfo(false, "the certificates take too long to check", time, false, null,
                Array.Empty<CertificateInfo>(), Revocation.Unknown, Array.Empty<CertificateInfo>());
        }
    }

    private TrustInfo Check(SignatureInfo signature, List<TimestampInfo> stamps, DateTimeOffset time, bool stamp)
    {
        bool proven = false;
        string? timestampProblem = null;
        foreach (TimestampInfo info in stamps) // each as of the time that the ones after it show
        {
            string? bad = info.Problem;
            if (info.Valid && info.Certificate is CertificateInfo authority && info.Time is DateTimeOffset stamped)
            {
                bad = info.Digest == "SHA-1" && !_allowSha1 ? "the time stamp is made with SHA-1, which is not safe"
                    : stamped > time ? "the time stamp is of a later time" : ProblemOfAuthority(authority, time);
                if (bad is null)
                {
                    time = stamped;
                    proven = true;
                }
            }
            timestampProblem ??= bad; // the last one's says most
        }
        string? problem = signature.Problem;
        var chain = new List<CertificateInfo>();
        if (problem is null && signature.Digest == "SHA-1" && !_allowSha1)
        {
            problem = "the signature is made with SHA-1, which is not safe";
        }
        else if (signature.Valid && signature.SignerCertificate is CertificateInfo signer)
        {
            (chain, problem) = ChainOf(signer, time, stamp);
        }
        Revocation status = chain.Count == 0 ? Revocation.Unknown : Revocation.Good;
        var notKnown = new List<CertificateInfo>();
        for (int i = 0; i + 1 < chain.Count; i++)
        {
            var (state, when) = Revoked(chain[i], chain[i + 1], time);
            if (state == Revocation.Revoked && status != Revocation.Revoked)
            {
                status = Revocation.Revoked;
                problem = $"the certificate of {Name(chain[i])} was revoked on {Day(when)}";
            }
            else if (state == Revocation.Unknown)
            {
                notKnown.Add(chain[i]);
            }
        }
        if (notKnown.Count > 0 && status == Revocation.Good)
        {
            status = Revocation.Unknown;
        }
        return new TrustInfo(problem is null, problem, time, proven, timestampProblem, chain.AsReadOnly(), status,
            notKnown.AsReadOnly());
    }

    /// <summary>Why the authority of a time stamp is not to be trusted at <paramref name="time"/>, or null.</summary>
    private string? ProblemOfAuthority(CertificateInfo authority, DateTimeOffset time)
    {
        var (chain, problem) = ChainOf(authority, time, true);
        for (int i = 0; i + 1 < chain.Count && problem is null; i++)
        {
            if (Revoked(chain[i], chain[i + 1], time).Status == Revocation.Revoked)
            {
                problem = $"the certificate of {Name(chain[i])} was revoked";
            }
        }
        return problem;
    }
}
