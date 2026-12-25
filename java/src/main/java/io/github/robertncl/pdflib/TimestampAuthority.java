package io.github.robertncl.pdflib;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;

/**
 * A time stamp authority (RFC 3161), reached by {@code send}: a function that takes a time stamp
 * request (DER, {@code application/timestamp-query}), sends it to the authority (usually an HTTP
 * POST) and returns its answer (DER, {@code application/timestamp-reply}). This library never
 * opens a connection itself.
 *
 * <p>{@code digest} hashes what is stamped. {@code size} is the room, in bytes, kept in the file
 * for the token: tokens that carry a long certificate chain may need more. {@code policy}, a
 * dotted object identifier, asks for that policy. Requests carry no nonce, so they are the same for
 * the same data: the answer is matched to its request by the hash, and checked (its status, its
 * hash and its signature) before it is used.
 */
public final class TimestampAuthority {

    private final Function<byte[], byte[]> send;
    private final String digest;
    private final int size;
    private final String policy;

    public TimestampAuthority(Function<byte[], byte[]> send) {
        this(send, "SHA-256", 8192, null);
    }

    public TimestampAuthority(Function<byte[], byte[]> send, String digest) {
        this(send, digest, 8192, null);
    }

    public TimestampAuthority(Function<byte[], byte[]> send, String digest, int size, String policy) {
        if (send == null) {
            throw new NullPointerException("send");
        }
        if (size < 256) {
            throw new IllegalArgumentException("size is the room for the token, in bytes: at least 256");
        }
        this.send = send;
        this.digest = Signer.digestName(digest);
        this.size = size;
        this.policy = policy;
        if (policy != null) {
            Asn1.oid(policy); // checks it
        }
    }

    public String digest() {
        return digest;
    }

    /** The room kept in the file for the token, in bytes. */
    public int size() {
        return size;
    }

    public String policy() {
        return policy;
    }

    /** The time stamp request (TimeStampReq, RFC 3161, 2.4.1) for {@code data}. */
    public byte[] request(byte[] data) {
        byte[] imprint = Asn1.sequence(Asn1.sequence(Asn1.oid(Signer.DIGESTS.get(digest)[0])),
                Asn1.octets(Signer.hash(digest, data)));
        byte[] requested = policy != null ? Asn1.oid(policy) : new byte[0];
        return Asn1.sequence(Asn1.integer(1), imprint, requested, new byte[] {0x01, 0x01, (byte) 0xFF}); // certReq
    }

    /** The time stamp token (a CMS ContentInfo) of {@code data}, from the authority. */
    public byte[] stamp(byte[] data) {
        byte[] answer = send.apply(request(data));
        byte[] token;
        try {
            Asn1.Node response = Asn1.parse(answer == null ? new byte[0] : answer);
            Asn1.Node status = response.child(0, Asn1.SEQUENCE);
            long code = status.child(0, Asn1.INTEGER).toBigInteger().longValue();
            if (code != 0 && code != 1) { // granted, granted with modifications
                List<String> texts = new ArrayList<>();
                if (status.children().size() > 1 && status.child(1).tag == Asn1.SEQUENCE) {
                    for (Asn1.Node text : status.child(1).children()) {
                        texts.add(CertificateInfo.text(text));
                    }
                }
                throw new IllegalArgumentException("the time stamp authority refused the request (status " + code
                        + (texts.isEmpty() ? "" : ": " + String.join("; ", texts)) + ")");
            }
            token = response.child(1, Asn1.SEQUENCE).raw();
        } catch (Asn1.Asn1Exception | IndexOutOfBoundsException e) {
            throw new IllegalArgumentException("the time stamp authority's answer cannot be read");
        }
        TimestampInfo checked = new Signatures.Token(token).check(Signatures.Signed.all(data));
        if (!checked.valid()) {
            throw new IllegalArgumentException("the time stamp authority's answer cannot be used: " + checked.problem());
        }
        return token;
    }
}
