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
    private const int MaxParts = 100_000; // of one element
    private const int MaxOid = 128; // bytes; a number made from a UUID takes 19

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

    /// <summary>
    /// One decoded element. Raw is its whole encoding, Content what is inside. Its parts are decoded when
    /// they are asked for.
    /// </summary>
    internal sealed class Node
    {
        private readonly byte[] _data;
        private readonly int _start; // in the data, as the other two: of the element,
        private readonly int _inside; // of its content,
        private readonly int _outside; // and where that ends
        private readonly int _depth;
        private List<Node>? _children;

        internal Node(int tag, byte[] data, int start, int inside, int outside, int end, int depth, List<Node>? children)
        {
            Tag = tag;
            _data = data;
            _start = start;
            _inside = inside;
            _outside = outside;
            End = end;
            _depth = depth;
            _children = children;
        }

        internal int Tag { get; }

        /// <summary>Where the element ends in the data.</summary>
        internal int End { get; }

        internal byte[] Raw => _data[_start..End];

        internal byte[] Content => _data[_inside.._outside];

        internal bool Constructed => (Tag & 0x20) != 0;

        internal List<Node> Children()
        {
            if (_children is null)
            {
                if (!Constructed)
                {
                    throw new Asn1Exception("a primitive element has no parts");
                }
                var parts = new List<Node>();
                int pos = _inside;
                while (pos < _outside)
                {
                    pos = AddPart(parts, _data, pos, _outside, _depth + 1);
                }
                _children = parts;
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
            byte[] content = Content;
            if (Tag != Integer || content.Length == 0)
            {
                throw new Asn1Exception("not an integer");
            }
            return new BigInteger(content, isUnsigned: false, isBigEndian: true);
        }

        internal string ToOid()
        {
            byte[] content = Content;
            if (Tag != Oid || content.Length == 0 || (content[^1] & 0x80) != 0 || content.Length > MaxOid)
            {
                throw new Asn1Exception("not an object identifier");
            }
            var arcs = new List<BigInteger>();
            BigInteger value = BigInteger.Zero;
            foreach (byte b in content)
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
    internal static Node Parse(byte[] data) => ParseOne(data, 0, data.Length, 0);

    /// <summary>Adds the element at <paramref name="pos"/> to <paramref name="parts"/>, and returns where it ends.</summary>
    private static int AddPart(List<Node> parts, byte[] data, int pos, int limit, int depth)
    {
        if (parts.Count == MaxParts)
        {
            throw new Asn1Exception("an element has too many parts");
        }
        Node part = ParseOne(data, pos, limit, depth);
        parts.Add(part);
        return part.End;
    }

    /// <summary>The element at <paramref name="start"/>, which ends before <paramref name="limit"/>.</summary>
    private static Node ParseOne(byte[] data, int start, int limit, int depth)
    {
        if (depth > MaxDepth)
        {
            throw new Asn1Exception("elements are nested too deeply");
        }
        if (start + 2 > limit)
        {
            throw new Asn1Exception("the data ends inside an element");
        }
        int tag = data[start];
        if ((tag & 0x1F) == 0x1F)
        {
            throw new Asn1Exception("high tag numbers are not used here");
        }
        long length = data[start + 1];
        int pos = start + 2;
        if (length == 0x80) // indefinite length (BER): parts up to an end-of-contents marker
        {
            if ((tag & 0x20) == 0)
            {
                throw new Asn1Exception("a primitive element cannot have an indefinite length");
            }
            var children = new List<Node>();
            while (true)
            {
                if (pos + 2 > limit)
                {
                    throw new Asn1Exception("the data ends inside an element");
                }
                if (data[pos] == 0 && data[pos + 1] == 0)
                {
                    return new Node(tag, data, start, start + 2, pos, pos + 2, depth, children);
                }
                pos = AddPart(children, data, pos, limit, depth + 1);
            }
        }
        if ((length & 0x80) != 0)
        {
            int count = (int)length & 0x7F;
            if (count > 4 || pos + count > limit)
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
        if (pos + length > limit)
        {
            throw new Asn1Exception("the data ends inside an element");
        }
        int end = (int)(pos + length);
        return new Node(tag, data, start, pos, end, end, depth, null);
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
