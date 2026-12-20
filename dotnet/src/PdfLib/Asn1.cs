using System.Numerics;
using System.Text;
using System.Text.RegularExpressions;

namespace PdfLib;

/// <summary>
/// A small DER encoder and BER decoder (ITU-T X.690), enough for the keys, certificates and CMS
/// messages of PDF signatures.
/// </summary>
internal static class Asn1
{
    internal const int Sequence = 0x30;
    internal const int Set = 0x31;
    internal const int Integer = 0x02;
    internal const int BitString = 0x03;
    internal const int OctetString = 0x04;
    internal const int Oid = 0x06;

    private const int MaxDepth = 64;

    /// <summary>The data is not the ASN.1 structure expected.</summary>
    internal sealed class Asn1Exception : ArgumentException
    {
        internal Asn1Exception(string message)
            : base(message)
        {
        }
    }

    // -- encoding --------------------------------------------------------------------

    /// <summary>One element: tag, definite length, content.</summary>
    internal static byte[] Tlv(int tag, byte[] content)
    {
        var output = new List<byte>(content.Length + 6) { (byte)tag };
        int n = content.Length;
        if (n < 0x80)
        {
            output.Add((byte)n);
        }
        else
        {
            byte[] digits = new BigInteger(n).ToByteArray(isUnsigned: true, isBigEndian: true);
            output.Add((byte)(0x80 | digits.Length));
            output.AddRange(digits);
        }
        output.AddRange(content);
        return output.ToArray();
    }

    internal static byte[] Concat(params byte[][] parts)
    {
        var output = new List<byte>();
        foreach (byte[] part in parts)
        {
            output.AddRange(part);
        }
        return output.ToArray();
    }

    internal static byte[] Seq(params byte[][] items) => Tlv(Sequence, Concat(items));

    internal static byte[] SetOf(params byte[][] items) => Tlv(Set, SortedContent(items));

    /// <summary>The elements of a SET OF in DER order: ascending as octet strings (11.6).</summary>
    internal static byte[] SortedContent(IEnumerable<byte[]> items)
    {
        var sorted = items.ToList();
        sorted.Sort((a, b) => a.AsSpan().SequenceCompareTo(b));
        var unique = new List<byte[]>();
        foreach (byte[] item in sorted)
        {
            if (unique.Count == 0 || !unique[^1].AsSpan().SequenceEqual(item))
            {
                unique.Add(item);
            }
        }
        return Concat(unique.ToArray());
    }

    internal static byte[] Int(long value) => Tlv(Integer, new BigInteger(value).ToByteArray(isBigEndian: true));

    internal static byte[] Int(BigInteger value) => Tlv(Integer, value.ToByteArray(isBigEndian: true));

    internal static byte[] Octets(byte[] value) => Tlv(OctetString, value);

    internal static byte[] Null() => new byte[] { 0x05, 0x00 };

    internal static byte[] ObjectId(string dotted)
    {
        long[] parts = dotted.Split('.').Select(long.Parse).ToArray();
        var arcs = new List<long> { parts[0] * 40 + parts[1] };
        arcs.AddRange(parts.Skip(2));
        var output = new List<byte>();
        foreach (long arc in arcs)
        {
            int shift = 0;
            while ((arc >> (shift + 7)) != 0)
            {
                shift += 7;
            }
            for (; shift > 0; shift -= 7)
            {
                output.Add((byte)(0x80 | ((arc >> shift) & 0x7F)));
            }
            output.Add((byte)(arc & 0x7F));
        }
        return Tlv(Oid, output.ToArray());
    }

    // -- decoding --------------------------------------------------------------------

    /// <summary>One decoded element. Raw is its whole encoding, Content what is inside.</summary>
    internal sealed class Node
    {
        private List<Node>? _children;

        internal Node(int tag, byte[] raw, byte[] content, List<Node>? children)
        {
            Tag = tag;
            Raw = raw;
            Content = content;
            _children = children;
        }

        internal int Tag { get; }

        internal byte[] Raw { get; }

        internal byte[] Content { get; }

        internal bool Constructed => (Tag & 0x20) != 0;

        internal List<Node> Children()
        {
            if (_children is null)
            {
                if (!Constructed)
                {
                    throw new Asn1Exception("a primitive element has no parts");
                }
                _children = ParseAll(Content, 1);
            }
            return _children;
        }

        internal Node Child(int index, int? expected = null)
        {
            List<Node> kids = Children();
            if (index >= kids.Count)
            {
                throw new Asn1Exception("an element is missing");
            }
            Node kid = kids[index];
            if (expected is int tag && kid.Tag != tag)
            {
                throw new Asn1Exception($"expected tag 0x{tag:X2}, found 0x{kid.Tag:X2}");
            }
            return kid;
        }

        internal BigInteger ToBigInteger()
        {
            if (Tag != Integer || Content.Length == 0)
            {
                throw new Asn1Exception("not an integer");
            }
            return new BigInteger(Content, isUnsigned: false, isBigEndian: true);
        }

        internal string ToOid()
        {
            if (Tag != Oid || Content.Length == 0 || (Content[^1] & 0x80) != 0)
            {
                throw new Asn1Exception("not an object identifier");
            }
            var arcs = new List<BigInteger>();
            BigInteger value = BigInteger.Zero;
            foreach (byte b in Content)
            {
                value = (value << 7) | (b & 0x7F);
                if ((b & 0x80) == 0)
                {
                    arcs.Add(value);
                    value = BigInteger.Zero;
                }
            }
            BigInteger first = BigInteger.Min(arcs[0] / 40, 2);
            var output = new StringBuilder().Append(first).Append('.').Append(arcs[0] - first * 40);
            foreach (BigInteger arc in arcs.Skip(1))
            {
                output.Append('.').Append(arc);
            }
            return output.ToString();
        }

        /// <summary>An OCTET STRING's value; a constructed (BER) one is joined from its parts.</summary>
        internal byte[] ToOctets()
        {
            if (Tag == OctetString)
            {
                return Content;
            }
            if (Tag == (OctetString | 0x20))
            {
                return Children().SelectMany(kid => kid.ToOctets()).ToArray();
            }
            throw new Asn1Exception("not an octet string");
        }
    }

    /// <summary>
    /// The first element of <paramref name="data"/>; anything after it is ignored (PDF pads a
    /// signature's Contents with zeros).
    /// </summary>
    internal static Node Parse(byte[] data)
    {
        int pos = 0;
        return ParseOne(data, ref pos, 0);
    }

    private static List<Node> ParseAll(byte[] data, int depth)
    {
        var output = new List<Node>();
        int pos = 0;
        while (pos < data.Length)
        {
            output.Add(ParseOne(data, ref pos, depth));
        }
        return output;
    }

    private static Node ParseOne(byte[] data, ref int at, int depth)
    {
        if (depth > MaxDepth)
        {
            throw new Asn1Exception("elements are nested too deeply");
        }
        int start = at;
        int pos = start;
        if (pos + 2 > data.Length)
        {
            throw new Asn1Exception("the data ends inside an element");
        }
        int tag = data[pos];
        if ((tag & 0x1F) == 0x1F)
        {
            throw new Asn1Exception("high tag numbers are not used here");
        }
        int first = data[pos + 1];
        pos += 2;
        if (first == 0x80) // indefinite length (BER): parts up to an end-of-contents marker
        {
            if ((tag & 0x20) == 0)
            {
                throw new Asn1Exception("a primitive element cannot have an indefinite length");
            }
            var children = new List<Node>();
            int contentStart = pos;
            while (true)
            {
                if (pos + 2 > data.Length)
                {
                    throw new Asn1Exception("the data ends inside an element");
                }
                if (data[pos] == 0 && data[pos + 1] == 0)
                {
                    byte[] content = data[contentStart..pos];
                    pos += 2;
                    at = pos;
                    return new Node(tag, data[start..pos], content, children);
                }
                children.Add(ParseOne(data, ref pos, depth + 1));
            }
        }
        long length;
        if ((first & 0x80) != 0)
        {
            int count = first & 0x7F;
            if (count > 4 || pos + count > data.Length)
            {
                throw new Asn1Exception("bad length");
            }
            length = 0;
            for (int i = 0; i < count; i++)
            {
                length = (length << 8) | data[pos + i];
            }
            pos += count;
        }
        else
        {
            length = first;
        }
        if (pos + length > data.Length)
        {
            throw new Asn1Exception("the data ends inside an element");
        }
        int end = (int)(pos + length);
        byte[] body = data[pos..end];
        List<Node>? kids = (tag & 0x20) != 0 ? ParseAll(body, depth + 1) : null;
        at = end;
        return new Node(tag, data[start..end], body, kids);
    }

    // -- PEM -----------------------------------------------------------------------------

    private static readonly Regex Pem = new("-----BEGIN ([A-Z0-9 ]+)-----(.*?)-----END \\1-----", RegexOptions.Singleline);

    /// <summary>The (label, DER) blocks of PEM text (RFC 7468), in order.</summary>
    internal static List<(string Label, byte[] Der)> PemBlocks(string text)
    {
        var output = new List<(string, byte[])>();
        foreach (Match m in Pem.Matches(text))
        {
            string body = Regex.Replace(m.Groups[2].Value, "\\s+", "");
            try
            {
                output.Add((m.Groups[1].Value, Convert.FromBase64String(body)));
            }
            catch (FormatException e)
            {
                throw new Asn1Exception("bad base64 in a PEM block: " + e.Message);
            }
        }
        return output;
    }
}
