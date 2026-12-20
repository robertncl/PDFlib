package io.github.robertncl.pdflib;

import java.io.ByteArrayOutputStream;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collection;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * A small DER encoder and BER decoder (ITU-T X.690), enough for the keys, certificates and CMS
 * messages of PDF signatures.
 */
final class Asn1 {

    static final int SEQUENCE = 0x30;
    static final int SET = 0x31;
    static final int INTEGER = 0x02;
    static final int BIT_STRING = 0x03;
    static final int OCTET_STRING = 0x04;
    static final int OID = 0x06;

    private static final int MAX_DEPTH = 64;

    private Asn1() {
    }

    /** The data is not the ASN.1 structure expected. */
    static final class Asn1Exception extends IllegalArgumentException {
        private static final long serialVersionUID = 1L;

        Asn1Exception(String message) {
            super(message);
        }
    }

    // -- encoding --------------------------------------------------------------------

    /** One element: tag, definite length, content. */
    static byte[] tlv(int tag, byte[] content) {
        ByteArrayOutputStream out = new ByteArrayOutputStream(content.length + 6);
        out.write(tag);
        int n = content.length;
        if (n < 0x80) {
            out.write(n);
        } else {
            byte[] digits = BigInteger.valueOf(n).toByteArray();
            int skip = digits[0] == 0 ? 1 : 0;
            out.write(0x80 | (digits.length - skip));
            out.write(digits, skip, digits.length - skip);
        }
        out.writeBytes(content);
        return out.toByteArray();
    }

    static byte[] concat(byte[]... parts) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (byte[] part : parts) {
            out.writeBytes(part);
        }
        return out.toByteArray();
    }

    static byte[] sequence(byte[]... items) {
        return tlv(SEQUENCE, concat(items));
    }

    static byte[] setOf(byte[]... items) {
        return tlv(SET, sortedContent(Arrays.asList(items)));
    }

    /** The elements of a SET OF in DER order: ascending as octet strings (11.6). */
    static byte[] sortedContent(Collection<byte[]> items) {
        List<byte[]> sorted = new ArrayList<>(items);
        sorted.sort(Arrays::compareUnsigned);
        List<byte[]> unique = new ArrayList<>();
        for (byte[] item : sorted) {
            if (unique.isEmpty() || !Arrays.equals(unique.get(unique.size() - 1), item)) {
                unique.add(item);
            }
        }
        return concat(unique.toArray(new byte[0][]));
    }

    static byte[] integer(long value) {
        return tlv(INTEGER, BigInteger.valueOf(value).toByteArray());
    }

    static byte[] integer(BigInteger value) {
        return tlv(INTEGER, value.toByteArray());
    }

    static byte[] octets(byte[] value) {
        return tlv(OCTET_STRING, value);
    }

    static byte[] nul() {
        return new byte[] {0x05, 0x00};
    }

    static byte[] oid(String dotted) {
        String[] parts = dotted.split("\\.");
        long[] arcs = new long[parts.length - 1];
        arcs[0] = Long.parseLong(parts[0]) * 40 + Long.parseLong(parts[1]);
        for (int i = 2; i < parts.length; i++) {
            arcs[i - 1] = Long.parseLong(parts[i]);
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (long arc : arcs) {
            int shift = 0;
            while ((arc >>> (shift + 7)) != 0) {
                shift += 7;
            }
            for (; shift > 0; shift -= 7) {
                out.write((int) (0x80 | ((arc >>> shift) & 0x7F)));
            }
            out.write((int) (arc & 0x7F));
        }
        return tlv(OID, out.toByteArray());
    }

    // -- decoding --------------------------------------------------------------------

    /** One decoded element. {@code raw} is its whole encoding, {@code content} what is inside. */
    static final class Node {
        final int tag;
        final byte[] raw;
        final byte[] content;
        private List<Node> children;

        Node(int tag, byte[] raw, byte[] content, List<Node> children) {
            this.tag = tag;
            this.raw = raw;
            this.content = content;
            this.children = children;
        }

        boolean constructed() {
            return (tag & 0x20) != 0;
        }

        List<Node> children() {
            if (children == null) {
                if (!constructed()) {
                    throw new Asn1Exception("a primitive element has no parts");
                }
                children = parseAll(content, 1);
            }
            return children;
        }

        Node child(int index) {
            List<Node> kids = children();
            if (index >= kids.size()) {
                throw new Asn1Exception("an element is missing");
            }
            return kids.get(index);
        }

        Node child(int index, int expected) {
            Node kid = child(index);
            if (kid.tag != expected) {
                throw new Asn1Exception(String.format("expected tag 0x%02X, found 0x%02X", expected, kid.tag));
            }
            return kid;
        }

        BigInteger toBigInteger() {
            if (tag != INTEGER || content.length == 0) {
                throw new Asn1Exception("not an integer");
            }
            return new BigInteger(content);
        }

        String toOid() {
            if (tag != OID || content.length == 0 || (content[content.length - 1] & 0x80) != 0) {
                throw new Asn1Exception("not an object identifier");
            }
            List<BigInteger> arcs = new ArrayList<>();
            BigInteger value = BigInteger.ZERO;
            for (byte b : content) {
                value = value.shiftLeft(7).or(BigInteger.valueOf(b & 0x7F));
                if ((b & 0x80) == 0) {
                    arcs.add(value);
                    value = BigInteger.ZERO;
                }
            }
            BigInteger forty = BigInteger.valueOf(40);
            BigInteger first = arcs.get(0).divide(forty).min(BigInteger.TWO);
            StringBuilder out = new StringBuilder().append(first).append('.')
                    .append(arcs.get(0).subtract(first.multiply(forty)));
            for (int i = 1; i < arcs.size(); i++) {
                out.append('.').append(arcs.get(i));
            }
            return out.toString();
        }

        /** An OCTET STRING's value; a constructed (BER) one is joined from its parts. */
        byte[] toOctets() {
            if (tag == OCTET_STRING) {
                return content;
            }
            if (tag == (OCTET_STRING | 0x20)) {
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                for (Node kid : children()) {
                    out.writeBytes(kid.toOctets());
                }
                return out.toByteArray();
            }
            throw new Asn1Exception("not an octet string");
        }
    }

    /**
     * The first element of {@code data}; anything after it is ignored (PDF pads a signature's
     * Contents with zeros).
     */
    static Node parse(byte[] data) {
        int[] pos = {0};
        return parseOne(data, pos, 0);
    }

    private static List<Node> parseAll(byte[] data, int depth) {
        List<Node> out = new ArrayList<>();
        int[] pos = {0};
        while (pos[0] < data.length) {
            out.add(parseOne(data, pos, depth));
        }
        return out;
    }

    private static Node parseOne(byte[] data, int[] at, int depth) {
        if (depth > MAX_DEPTH) {
            throw new Asn1Exception("elements are nested too deeply");
        }
        int start = at[0];
        int pos = start;
        if (pos + 2 > data.length) {
            throw new Asn1Exception("the data ends inside an element");
        }
        int tag = data[pos] & 0xFF;
        if ((tag & 0x1F) == 0x1F) {
            throw new Asn1Exception("high tag numbers are not used here");
        }
        int first = data[pos + 1] & 0xFF;
        pos += 2;
        if (first == 0x80) { // indefinite length (BER): parts up to an end-of-contents marker
            if ((tag & 0x20) == 0) {
                throw new Asn1Exception("a primitive element cannot have an indefinite length");
            }
            List<Node> children = new ArrayList<>();
            int contentStart = pos;
            while (true) {
                if (pos + 2 > data.length) {
                    throw new Asn1Exception("the data ends inside an element");
                }
                if (data[pos] == 0 && data[pos + 1] == 0) {
                    byte[] content = Arrays.copyOfRange(data, contentStart, pos);
                    pos += 2;
                    at[0] = pos;
                    return new Node(tag, Arrays.copyOfRange(data, start, pos), content, children);
                }
                int[] child = {pos};
                children.add(parseOne(data, child, depth + 1));
                pos = child[0];
            }
        }
        long length;
        if ((first & 0x80) != 0) {
            int count = first & 0x7F;
            if (count > 4 || pos + count > data.length) {
                throw new Asn1Exception("bad length");
            }
            length = 0;
            for (int i = 0; i < count; i++) {
                length = (length << 8) | (data[pos + i] & 0xFF);
            }
            pos += count;
        } else {
            length = first;
        }
        if (pos + length > data.length) {
            throw new Asn1Exception("the data ends inside an element");
        }
        int end = (int) (pos + length);
        byte[] content = Arrays.copyOfRange(data, pos, end);
        List<Node> children = (tag & 0x20) != 0 ? parseAll(content, depth + 1) : null;
        at[0] = end;
        return new Node(tag, Arrays.copyOfRange(data, start, end), content, children);
    }

    // -- PEM -----------------------------------------------------------------------------

    private static final Pattern PEM = Pattern.compile("-----BEGIN ([A-Z0-9 ]+)-----(.*?)-----END \\1-----",
            Pattern.DOTALL);

    record PemBlock(String label, byte[] der) {
    }

    /** The (label, DER) blocks of PEM text (RFC 7468), in order. */
    static List<PemBlock> pemBlocks(String text) {
        List<PemBlock> out = new ArrayList<>();
        Matcher m = PEM.matcher(text);
        while (m.find()) {
            String body = m.group(2).replaceAll("\\s+", "");
            try {
                out.add(new PemBlock(m.group(1), Base64.getDecoder().decode(body)));
            } catch (IllegalArgumentException e) {
                throw new Asn1Exception("bad base64 in a PEM block: " + e.getMessage());
            }
        }
        return out;
    }

    static boolean isPem(byte[] data) {
        return new String(data, StandardCharsets.ISO_8859_1).contains("-----BEGIN");
    }
}
