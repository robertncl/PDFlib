package io.github.robertncl.pdflib;

/**
 * What a user who opens a document with the user password may do (ISO 32000-1, Table 22).
 * Combine the flags with {@code |}.
 *
 * <p>Readers are expected, not forced, to respect these: the owner password, or any software
 * that ignores them, gets full access.
 */
public final class Permission {

    public static final int PRINT = 1 << 2;
    public static final int MODIFY = 1 << 3;
    public static final int COPY = 1 << 4;
    public static final int ANNOTATE = 1 << 5;
    public static final int FILL_FORMS = 1 << 8;
    public static final int EXTRACT_FOR_ACCESSIBILITY = 1 << 9;
    public static final int ASSEMBLE = 1 << 10;
    public static final int PRINT_HIGH_QUALITY = 1 << 11;
    public static final int ALL = PRINT | MODIFY | COPY | ANNOTATE | FILL_FORMS
            | EXTRACT_FOR_ACCESSIBILITY | ASSEMBLE | PRINT_HIGH_QUALITY;

    private Permission() {
    }
}
