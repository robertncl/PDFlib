package io.github.robertncl.pdflib;

import java.time.OffsetDateTime;

/**
 * How {@link Editor#sign(Signer, SignatureOptions)} signs: the field, where a new one goes, and
 * what is recorded with the signature. Setters return this options object, so calls can be chained.
 */
public final class SignatureOptions {

    String field;
    int page;
    double[] rect;
    String reason;
    String location;
    String contactInfo;
    OffsetDateTime time;
    TimestampAuthority timestamp;
    Certification certify;
    FieldLock lock;

    /**
     * An empty signature field of the document to sign, or the new field to make; by default a new
     * field named Signature1, Signature2...
     */
    public SignatureOptions field(String name) {
        this.field = name;
        return this;
    }

    /** The page (from zero) of a new field; the first by default. */
    public SignatureOptions page(int index) {
        this.page = index;
        return this;
    }

    /** Makes a new field visible, showing who signed and when; it is invisible by default. */
    public SignatureOptions rect(double x, double y, double width, double height) {
        this.rect = Annotation.box(x, y, width, height);
        return this;
    }

    public SignatureOptions reason(String reason) {
        this.reason = reason;
        return this;
    }

    public SignatureOptions location(String location) {
        this.location = location;
        return this;
    }

    public SignatureOptions contactInfo(String contactInfo) {
        this.contactInfo = contactInfo;
        return this;
    }

    /** The signing time; now by default. */
    public SignatureOptions time(OffsetDateTime time) {
        this.time = time;
        return this;
    }

    /**
     * Has the authority stamp the signature as it is made (PAdES B-T): the token proves the
     * signature existed at that time.
     */
    public SignatureOptions timestamp(TimestampAuthority authority) {
        this.timestamp = authority;
        return this;
    }

    /**
     * Makes it a certification signature (12.8.2.2), which says what others may change afterwards:
     * the author's, and so the document's first signature.
     */
    public SignatureOptions certify(Certification changes) {
        this.certify = changes;
        return this;
    }

    /**
     * Names the form fields that must keep their values from then on (12.8.2.4). An empty signature
     * field of the document can name them itself; they are then locked without it.
     */
    public SignatureOptions lock(FieldLock fields) {
        this.lock = fields;
        return this;
    }
}
