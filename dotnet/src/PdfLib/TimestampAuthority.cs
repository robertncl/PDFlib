namespace PdfLib;

/// <summary>
/// A time stamp authority (RFC 3161), reached by <c>send</c>: a function that takes a time stamp
/// request (DER, <c>application/timestamp-query</c>), sends it to the authority (usually an HTTP
/// POST) and returns its answer (DER, <c>application/timestamp-reply</c>). This library never opens
/// a connection itself.
/// </summary>
/// <remarks>
/// <c>digest</c> hashes what is stamped. <c>size</c> is the room, in bytes, kept in the file for the
/// token: tokens that carry a long certificate chain may need more. <c>policy</c>, a dotted object
/// identifier, asks for that policy. Requests carry no nonce, so they are the same for the same
/// data: the answer is matched to its request by the hash, and checked (its status, its hash and its
/// signature) before it is used.
/// </remarks>
public sealed class TimestampAuthority
{
    private readonly Func<byte[], byte[]> _send;

    /// <summary>An authority reached by <paramref name="send"/>; see the class.</summary>
    public TimestampAuthority(Func<byte[], byte[]> send, string digest = "SHA-256", int size = 8192, string? policy = null)
    {
        _send = send ?? throw new ArgumentNullException(nameof(send));
        if (size < 256)
        {
            throw new ArgumentException("size is the room for the token, in bytes: at least 256");
        }
        Digest = Signer.DigestName(digest);
        Size = size;
        Policy = policy;
        if (policy is not null)
        {
            Asn1.ObjectId(policy); // checks it
        }
    }

    /// <summary>The digest of what is stamped.</summary>
    public string Digest { get; }

    /// <summary>The room kept in the file for the token, in bytes.</summary>
    public int Size { get; }

    /// <summary>The policy asked for, or null.</summary>
    public string? Policy { get; }

    /// <summary>The time stamp request (TimeStampReq, RFC 3161, 2.4.1) for <paramref name="data"/>.</summary>
    public byte[] Request(byte[] data)
    {
        byte[] imprint = Asn1.Seq(Asn1.Seq(Asn1.ObjectId(Signer.Digests[Digest].Oid)), Asn1.Octets(Signer.Hash(Digest, data)));
        byte[] policy = Policy is not null ? Asn1.ObjectId(Policy) : Array.Empty<byte>();
        return Asn1.Seq(Asn1.Int(1), imprint, policy, new byte[] { 0x01, 0x01, 0xFF }); // certReq TRUE
    }

    /// <summary>The time stamp token (a CMS ContentInfo) of <paramref name="data"/>, from the authority.</summary>
    public byte[] Stamp(byte[] data)
    {
        byte[] answer = _send(Request(data));
        byte[] token;
        try
        {
            Asn1.Node response = Asn1.Parse(answer ?? Array.Empty<byte>());
            Asn1.Node status = response.Child(0, Asn1.Sequence);
            var code = status.Child(0, Asn1.Integer).ToBigInteger();
            if (code != 0 && code != 1) // granted, granted with modifications
            {
                var texts = new List<string>();
                if (status.Children().Count > 1 && status.Child(1).Tag == Asn1.Sequence)
                {
                    texts.AddRange(status.Child(1).Children().Select(CertificateInfo.Text));
                }
                throw new InvalidOperationException($"the time stamp authority refused the request (status {code}"
                    + (texts.Count > 0 ? ": " + string.Join("; ", texts) : "") + ")");
            }
            token = response.Child(1, Asn1.Sequence).Raw;
        }
        catch (Exception e) when (e is Asn1.Asn1Exception or ArgumentOutOfRangeException or IndexOutOfRangeException)
        {
            throw new InvalidOperationException("the time stamp authority's answer cannot be read");
        }
        TimestampInfo checkedToken = new Signatures.Token(token).Check(Signatures.Signed.All(data));
        if (!checkedToken.Valid)
        {
            throw new InvalidOperationException("the time stamp authority's answer cannot be used: " + checkedToken.Problem);
        }
        return token;
    }
}
