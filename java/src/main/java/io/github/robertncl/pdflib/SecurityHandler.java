package io.github.robertncl.pdflib;

import java.io.ByteArrayOutputStream;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.IntFunction;
import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * The standard security handler: password-based encryption (ISO 32000-1:2008, 7.6.3;
 * ISO 32000-2:2020, 7.6.4).
 *
 * <p>Reading supports revisions 2-6: RC4 with 40 to 128-bit keys, AES-128 and AES-256. Writing
 * uses revision 6 (AES-256), the only one ISO 32000-2 does not deprecate.
 *
 * <p>Passwords for revisions 2-4 are encoded as PDFDocEncoding; for revisions 5 and 6 they are
 * normalized as SASLprep (RFC 4013) does, and encoded as UTF-8. Programs differ in this, so a
 * document is also opened by a password that fits when it is encoded as Latin-1, or as UTF-8 just
 * as it is given. Passwords are cut to the lengths the spec allows.
 */
final class SecurityHandler {

    // Bits 7-8 and 13-32 are set; bits 1-2 are clear (Table 22).
    private static final long P_FIXED = 0xFFFFF0C0L;

    private static final byte[] PADDING = hex("28BF4E5E4E758A4164004E56FFFA01082E2E00B6D0683E802F0CA9FE6453697A");

    private static final SecureRandom SECURE_RANDOM = new SecureRandom();

    /** Where random bytes come from when writing; tests replace it to get repeatable files. */
    static IntFunction<byte[]> randomBytes = n -> {
        byte[] out = new byte[n];
        SECURE_RANDOM.nextBytes(out);
        return out;
    };

    final byte[] key; // null if only attachments are encrypted, and there was no password
    final int revision;
    final String stringMethod; // "None", "V2" (RC4), "AESV2" or "AESV3"
    final String streamMethod;
    String attachmentMethod;
    final Map<String, String> cryptFilters;
    final int permissions;
    final boolean encryptMetadata;
    /** The encryption dictionary, when this handler was made for writing. */
    PdfDictionary dictionary;
    /** The first file identifier, when this handler was made for writing. */
    byte[] fileId = new byte[0];

    private SecurityHandler(byte[] key, int revision, String stringMethod, String streamMethod,
            Map<String, String> cryptFilters, int permissions, boolean encryptMetadata) {
        this.key = key;
        this.revision = revision;
        this.stringMethod = stringMethod;
        this.streamMethod = streamMethod;
        this.attachmentMethod = streamMethod;
        this.cryptFilters = cryptFilters;
        this.permissions = permissions;
        this.encryptMetadata = encryptMetadata;
    }

    // -- primitives ----------------------------------------------------------

    static byte[] hex(String text) {
        byte[] out = new byte[text.length() / 2];
        for (int i = 0; i < out.length; i++) {
            out[i] = (byte) Integer.parseInt(text.substring(2 * i, 2 * i + 2), 16);
        }
        return out;
    }

    static byte[] concat(byte[]... parts) {
        int length = 0;
        for (byte[] part : parts) {
            length += part.length;
        }
        byte[] out = new byte[length];
        int pos = 0;
        for (byte[] part : parts) {
            System.arraycopy(part, 0, out, pos, part.length);
            pos += part.length;
        }
        return out;
    }

    static byte[] digest(String algorithm, byte[] data) {
        try {
            return MessageDigest.getInstance(algorithm).digest(data);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    static byte[] rc4(byte[] key, byte[] data) {
        int[] state = new int[256];
        for (int i = 0; i < 256; i++) {
            state[i] = i;
        }
        int j = 0;
        for (int i = 0; i < 256; i++) {
            j = (j + state[i] + (key[i % key.length] & 0xFF)) & 255;
            int t = state[i];
            state[i] = state[j];
            state[j] = t;
        }
        byte[] out = new byte[data.length];
        int i = 0;
        j = 0;
        for (int n = 0; n < data.length; n++) {
            i = (i + 1) & 255;
            j = (j + state[i]) & 255;
            int t = state[i];
            state[i] = state[j];
            state[j] = t;
            out[n] = (byte) (data[n] ^ state[(state[i] + state[j]) & 255]);
        }
        return out;
    }

    private static byte[] aes(int mode, String transformation, byte[] key, byte[] iv, byte[] data) {
        try {
            Cipher cipher = Cipher.getInstance(transformation);
            if (iv == null) {
                cipher.init(mode, new SecretKeySpec(key, "AES"));
            } else {
                cipher.init(mode, new SecretKeySpec(key, "AES"), new IvParameterSpec(iv));
            }
            return cipher.doFinal(data);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    static byte[] cbcEncrypt(byte[] key, byte[] iv, byte[] data) {
        return aes(Cipher.ENCRYPT_MODE, "AES/CBC/NoPadding", key, iv, data);
    }

    static byte[] cbcDecrypt(byte[] key, byte[] iv, byte[] data) {
        return aes(Cipher.DECRYPT_MODE, "AES/CBC/NoPadding", key, iv, data);
    }

    /**
     * Decrypts a string or stream: a 16-byte IV, then CBC data with PKCS#7 padding. Lenient: data
     * too short for an IV decrypts to nothing, a partial last block is dropped, and bad padding is
     * left in place.
     */
    private static byte[] aesDecrypt(byte[] key, byte[] data) {
        int bodyLength = data.length < 16 ? 0 : (data.length - 16) / 16 * 16;
        if (bodyLength == 0) {
            return new byte[0];
        }
        byte[] plain = cbcDecrypt(key, Arrays.copyOf(data, 16), Arrays.copyOfRange(data, 16, 16 + bodyLength));
        int pad = plain[plain.length - 1] & 0xFF;
        if (pad >= 1 && pad <= 16) {
            boolean valid = true;
            for (int i = plain.length - pad; i < plain.length; i++) {
                valid &= (plain[i] & 0xFF) == pad;
            }
            if (valid) {
                return Arrays.copyOf(plain, plain.length - pad);
            }
        }
        return plain;
    }

    private static byte[] aesEncrypt(byte[] key, byte[] data) {
        byte[] iv = randomBytes.apply(16);
        int pad = 16 - data.length % 16;
        byte[] padded = Arrays.copyOf(data, data.length + pad);
        Arrays.fill(padded, data.length, padded.length, (byte) pad);
        return concat(iv, cbcEncrypt(key, iv, padded));
    }

    /** The bytes that {@code password} can stand for; the first are those the spec wants. */
    static List<byte[]> passwordForms(String password, int revision) {
        List<byte[]> forms = new ArrayList<>();
        int length = revision >= 5 ? 127 : 32;
        if (revision >= 5) {
            addForm(forms, saslprep(password).getBytes(StandardCharsets.UTF_8), length);
        } else {
            addForm(forms, PdfString.pdfDoc(password), length);
            if (password.chars().allMatch(c -> c <= 0xFF)) {
                addForm(forms, password.getBytes(StandardCharsets.ISO_8859_1), length);
            }
        }
        addForm(forms, password.getBytes(StandardCharsets.UTF_8), length);
        return forms;
    }

    private static void addForm(List<byte[]> forms, byte[] bytes, int length) {
        if (bytes != null) {
            byte[] form = Arrays.copyOf(bytes, Math.min(bytes.length, length));
            if (forms.stream().noneMatch(other -> Arrays.equals(other, form))) {
                forms.add(form);
            }
        }
    }

    /**
     * What SASLprep does to {@code password}: some spaces become a plain one, some characters are
     * left out (RFC 3454, C.1.2 and B.1), and the rest is normalized (NFKC).
     */
    private static String saslprep(String password) {
        StringBuilder out = new StringBuilder();
        for (char c : password.toCharArray()) {
            if (c == 0xA0 || c == 0x1680 || c >= 0x2000 && c <= 0x200B || c == 0x202F || c == 0x205F || c == 0x3000) {
                out.append(' ');
            } else if (!(c == 0xAD || c == 0x34F || c == 0x1806 || c >= 0x180B && c <= 0x180D || c == 0x200C
                    || c == 0x200D || c == 0x2060 || c >= 0xFE00 && c <= 0xFE0F || c == 0xFEFF)) {
                out.append(c);
            }
        }
        return Normalizer.normalize(out, Normalizer.Form.NFKC);
    }

    /** Algorithm 2.B (ISO 32000-2), or plain SHA-256 for revision 5. */
    static byte[] hashR6(byte[] password, byte[] salt, byte[] userKey, int revision) {
        byte[] k = digest("SHA-256", concat(password, salt, userKey));
        if (revision == 5) {
            return k;
        }
        int round = 0;
        while (true) {
            byte[] once = concat(password, k, userKey);
            byte[] k1 = new byte[once.length * 64];
            for (int i = 0; i < 64; i++) {
                System.arraycopy(once, 0, k1, i * once.length, once.length);
            }
            byte[] e = cbcEncrypt(Arrays.copyOf(k, 16), Arrays.copyOfRange(k, 16, 32), k1);
            int choice = new BigInteger(1, Arrays.copyOf(e, 16)).mod(BigInteger.valueOf(3)).intValue();
            k = digest(choice == 0 ? "SHA-256" : choice == 1 ? "SHA-384" : "SHA-512", e);
            round++;
            if (round >= 64 && (e[e.length - 1] & 0xFF) <= round - 32) {
                return Arrays.copyOf(k, 32);
            }
        }
    }

    private static byte[] stringBytes(PdfDictionary d, String key, int minimum) {
        if (!(d.get(key) instanceof PdfString s) || s.getValue().length < minimum) {
            throw new PdfSyntaxException("the encryption dictionary's " + key + " entry is missing or too short");
        }
        return Arrays.copyOf(s.getValue(), minimum);
    }

    private static long integer(PdfDictionary d, String key, Long fallback) {
        PdfObject value = d.get(key);
        if (value instanceof PdfInteger i) {
            return i.getValue();
        }
        if (value == null && fallback != null) {
            return fallback;
        }
        throw new PdfSyntaxException("the encryption dictionary's " + key + " entry is missing or not an integer");
    }

    // -- opening ---------------------------------------------------------------

    /**
     * Checks {@code password} against the encryption dictionary and returns the handler.
     *
     * @throws PdfPasswordException if the password is neither the user nor the owner password,
     *     unless it is empty and only attachments are encrypted: then they cannot be read
     */
    static SecurityHandler open(PdfDictionary encrypt, byte[] fileId, Object credential) {
        PdfObject handlerName = encrypt.get("Filter");
        if (new PdfName("Adobe.PubSec").equals(handlerName)) {
            return openPublicKey(encrypt, credential);
        }
        if (!(credential instanceof String password)) {
            throw new PdfPasswordException("the document is encrypted with a password, not for a certificate");
        }
        if (!new PdfName("Standard").equals(handlerName)) {
            throw new PdfUnsupportedException("security handler " + handlerName + " is not supported");
        }
        long version = integer(encrypt, "V", 0L);
        int revision = (int) Math.max(Integer.MIN_VALUE, Math.min(Integer.MAX_VALUE, integer(encrypt, "R", null)));
        long p = integer(encrypt, "P", null) & 0xFFFFFFFFL;
        boolean encryptMetadata = !(encrypt.get("EncryptMetadata") instanceof PdfBoolean b && !b.getValue());
        int n;
        String[] methods;
        Map<String, String> filters;
        if ((version == 1 || version == 2) && (revision == 2 || revision == 3)) {
            long length = version == 2 ? integer(encrypt, "Length", 40L) : 40;
            if (length % 8 != 0 || length < 40 || length > 128) {
                throw new PdfSyntaxException("bad key length " + length);
            }
            n = revision == 2 ? 5 : (int) (length / 8);
            methods = new String[] {"V2", "V2"};
            filters = new LinkedHashMap<>();
        } else if (version == 4 && revision == 4) {
            filters = cryptFilters(encrypt, "V2", "AESV2");
            methods = chosen(encrypt, filters);
            // AES-128 needs a 16-byte key; for RC4 the Length entry gives it.
            n = filters.containsValue("AESV2") ? 16
                    : (int) Math.max(5, Math.min(16, integer(encrypt, "Length", 128L) / 8));
        } else if (version == 5 && (revision == 5 || revision == 6)) {
            n = 32;
            filters = cryptFilters(encrypt, "AESV3");
            methods = chosen(encrypt, filters);
        } else {
            throw new PdfUnsupportedException("standard security handler version " + version + " revision "
                    + revision + " is not supported");
        }

        Opened opened = null;
        for (byte[] pw : passwordForms(password, revision)) {
            opened = openWith(pw, encrypt, p, fileId, revision, n, encryptMetadata);
            if (opened != null) {
                break;
            }
        }
        if (opened == null && !(password.isEmpty() && methods[0].equals("None") && methods[1].equals("None"))) {
            throw new PdfPasswordException("the password does not open this document");
        }
        byte[] key = opened == null ? null : opened.key;
        if (key != null && version == 4 && key.length < 16) { // Adobe's programs fill up a shorter key with zeros
            key = Arrays.copyOf(key, 16);
        }
        int granted = opened != null && opened.owner ? Permission.ALL : (int) (p & Permission.ALL);
        SecurityHandler handler = new SecurityHandler(key, revision, methods[0], methods[1], filters, granted, encryptMetadata);
        if (version >= 4 && encrypt.get("EFF") instanceof PdfName attachments) {
            handler.attachmentMethod = filters.getOrDefault(attachments.getValue(), methods[1]);
        }
        return handler;
    }

    /** The file key, and whether it was found with the owner's password. */
    private record Opened(byte[] key, boolean owner) {
    }

    /** What {@code pw} opens the document with, or null if it is no password of it. */
    private static Opened openWith(byte[] pw, PdfDictionary encrypt, long p, byte[] fileId, int revision, int n,
            boolean encryptMetadata) {
        if (revision <= 4) {
            byte[] o = stringBytes(encrypt, "O", 32);
            byte[] u = stringBytes(encrypt, "U", 32);
            byte[] key = ownerKey(pw, o, u, p, fileId, revision, n, encryptMetadata);
            if (key != null) {
                return new Opened(key, true);
            }
            key = userKey(pw, o, u, p, fileId, revision, n, encryptMetadata);
            return key == null ? null : new Opened(key, false);
        } else {
            boolean owner;
            byte[] o = stringBytes(encrypt, "O", 48);
            byte[] u = stringBytes(encrypt, "U", 48);
            byte[] intermediate;
            byte[] wrapped;
            if (MessageDigest.isEqual(hashR6(pw, Arrays.copyOfRange(o, 32, 40), u, revision), Arrays.copyOf(o, 32))) {
                owner = true;
                intermediate = hashR6(pw, Arrays.copyOfRange(o, 40, 48), u, revision);
                wrapped = stringBytes(encrypt, "OE", 32);
            } else if (MessageDigest.isEqual(hashR6(pw, Arrays.copyOfRange(u, 32, 40), new byte[0], revision), Arrays.copyOf(u, 32))) {
                owner = false;
                intermediate = hashR6(pw, Arrays.copyOfRange(u, 40, 48), new byte[0], revision);
                wrapped = stringBytes(encrypt, "UE", 32);
            } else {
                return null;
            }
            return new Opened(cbcDecrypt(intermediate, new byte[16], wrapped), owner);
        }
    }

    /**
     * The public-key security handler (7.6.5): the file key comes from the seed in the envelope
     * made for {@code credential}'s certificate.
     */
    private static SecurityHandler openPublicKey(PdfDictionary encrypt, Object credential) {
        if (!(credential instanceof CertificateKey key)) {
            throw new PdfPasswordException("the document is encrypted for certificates: open it with a CertificateKey");
        }
        PdfObject subFilter = encrypt.get("SubFilter");
        long version = integer(encrypt, "V", 0L);
        boolean known = new PdfName("adbe.pkcs7.s3").equals(subFilter) || new PdfName("adbe.pkcs7.s4").equals(subFilter)
                || new PdfName("adbe.pkcs7.s5").equals(subFilter);
        boolean inFilters = !encrypt.containsKey("Recipients") && encrypt.get("CF") instanceof PdfDictionary;
        PdfDictionary filterDict = encrypt;
        String[] methods;
        Map<String, String> filters;
        String digest;
        int n;
        if (known && (version == 1 || version == 2 || version == 4 || version == 5) && inFilters) {
            filters = cryptFilters(encrypt, "V2", "AESV2", "AESV3");
            methods = chosen(encrypt, filters);
            PdfObject chosenFilter = encrypt.get("StmF") instanceof PdfName name
                    ? ((PdfDictionary) encrypt.get("CF")).get(name.getValue()) : null;
            if (!(chosenFilter instanceof PdfDictionary d)) {
                throw new PdfSyntaxException("the crypt filter with the recipients is missing");
            }
            filterDict = d;
            java.util.Set<String> used = new java.util.HashSet<>(Arrays.asList(methods));
            used.remove("None");
            if (used.equals(java.util.Set.of("AESV3"))) {
                digest = "SHA-256";
                n = 32;
            } else if (used.contains("AESV3")) {
                throw new PdfUnsupportedException("AES-256 mixed with other crypt filters is not supported");
            } else {
                digest = "SHA-1";
                long length = integer(filterDict, "Length", integer(encrypt, "Length", version >= 4 ? 128L : 40L));
                n = used.contains("AESV2") ? 16
                        : (int) Math.max(5, Math.min(16, length > 16 ? length / 8 : length));
            }
        } else if (known && (version == 1 || version == 2)) { // the recipients are in the encryption dictionary
            long length = version == 2 ? integer(encrypt, "Length", 40L) : 40;
            if (length % 8 != 0 || length < 40 || length > 128) {
                throw new PdfSyntaxException("bad key length " + length);
            }
            methods = new String[] {"V2", "V2"};
            filters = new LinkedHashMap<>();
            digest = "SHA-1";
            n = (int) (length / 8);
        } else {
            throw new PdfUnsupportedException("public-key security handler " + subFilter + " version " + version
                    + " is not supported");
        }
        List<byte[]> items = new ArrayList<>();
        if (!(filterDict.get("Recipients") instanceof PdfArray recipients)) {
            throw new PdfSyntaxException("the recipients of the public-key security handler are missing");
        }
        for (PdfObject item : recipients.items()) {
            if (!(item instanceof PdfString string)) {
                throw new PdfSyntaxException("the recipients of the public-key security handler are missing");
            }
            if (items.size() < 4096) {
                items.add(string.getValue());
            }
        }
        byte[] content = key.openEnvelopes(items);
        if (content == null) {
            throw new PdfPasswordException("the document is not encrypted for this certificate");
        }
        byte[] seed = Arrays.copyOf(content, 20);
        long p = new java.math.BigInteger(1, Arrays.copyOfRange(content, 20, 24)).longValue();
        PdfObject flag = filterDict.containsKey("EncryptMetadata") ? filterDict.get("EncryptMetadata")
                : encrypt.get("EncryptMetadata");
        boolean encryptMetadata = !(flag instanceof PdfBoolean b && !b.getValue());
        ByteArrayOutputStream all = new ByteArrayOutputStream();
        all.writeBytes(seed);
        items.forEach(all::writeBytes);
        if (!encryptMetadata) {
            all.writeBytes(new byte[] {-1, -1, -1, -1});
        }
        byte[] fileKey = Arrays.copyOf(digest(digest, all.toByteArray()), n);
        return new SecurityHandler(fileKey, n == 32 ? 6 : 4, methods[0], methods[1], filters,
                (int) (p & Permission.ALL), encryptMetadata);
    }

    private static Map<String, String> cryptFilters(PdfDictionary encrypt, String... allowed) {
        Map<String, String> filters = new LinkedHashMap<>();
        filters.put("Identity", "None");
        if (encrypt.get("CF") instanceof PdfDictionary cf) {
            for (Map.Entry<String, PdfObject> entry : cf.entries().entrySet()) {
                if (entry.getKey().equals("Identity") || !(entry.getValue() instanceof PdfDictionary value)) {
                    continue;
                }
                String method = value.get("CFM") instanceof PdfName name ? name.getValue() : "None";
                if (!method.equals("None") && !Arrays.asList(allowed).contains(method)) {
                    throw new PdfUnsupportedException("crypt filter method " + method + " is not supported here");
                }
                filters.put(entry.getKey(), method);
            }
        }
        return filters;
    }

    private static String[] chosen(PdfDictionary encrypt, Map<String, String> filters) {
        String[] result = new String[2];
        String[] keys = {"StrF", "StmF"};
        for (int i = 0; i < 2; i++) {
            String name = encrypt.get(keys[i]) instanceof PdfName n ? n.getValue() : "Identity";
            if (!filters.containsKey(name)) {
                throw new PdfSyntaxException("crypt filter " + name + " is not defined");
            }
            result[i] = filters.get(name);
        }
        return result;
    }

    private static byte[] le(long value, int bytes) {
        byte[] out = new byte[bytes];
        for (int i = 0; i < bytes; i++) {
            out[i] = (byte) (value >>> (8 * i));
        }
        return out;
    }

    private static byte[] padded(byte[] password) {
        return Arrays.copyOf(concat(password, PADDING), 32);
    }

    /** Algorithm 2: the file key from a (user) password. */
    private static byte[] fileKey(byte[] pw, byte[] o, long p, byte[] fileId, int revision, int n, boolean encryptMetadata) {
        byte[] data = concat(padded(pw), o, le(p, 4), fileId);
        if (revision >= 4 && !encryptMetadata) {
            data = concat(data, new byte[] {-1, -1, -1, -1});
        }
        byte[] digest = digest("MD5", data);
        if (revision >= 3) {
            for (int i = 0; i < 50; i++) {
                digest = digest("MD5", Arrays.copyOf(digest, n));
            }
        }
        return Arrays.copyOf(digest, n);
    }

    private static byte[] xor(byte[] key, int value) {
        byte[] out = new byte[key.length];
        for (int i = 0; i < key.length; i++) {
            out[i] = (byte) (key[i] ^ value);
        }
        return out;
    }

    /** Algorithms 4 and 5: the U entry for a file key (only the first 16 bytes count for R3+). */
    private static byte[] uValue(byte[] key, byte[] fileId, int revision) {
        if (revision == 2) {
            return rc4(key, PADDING);
        }
        byte[] value = rc4(key, digest("MD5", concat(PADDING, fileId)));
        for (int i = 1; i < 20; i++) {
            value = rc4(xor(key, i), value);
        }
        return value;
    }

    /** Algorithm 6: the file key if {@code pw} is the user password, else null. */
    private static byte[] userKey(byte[] pw, byte[] o, byte[] u, long p, byte[] fileId, int revision, int n,
            boolean encryptMetadata) {
        byte[] key = fileKey(pw, o, p, fileId, revision, n, encryptMetadata);
        byte[] computed = uValue(key, fileId, revision);
        boolean matches = revision == 2 ? MessageDigest.isEqual(computed, u)
                : MessageDigest.isEqual(Arrays.copyOf(computed, 16), Arrays.copyOf(u, 16));
        return matches ? key : null;
    }

    /**
     * Algorithm 7: the file key if {@code pw} is the owner password, else null. For revision 3 or
     * later the spec rehashes the whole MD5 digest 50 times; some writers (PDFBox, for one)
     * rehash only its first n bytes, which differs for keys shorter than 128 bits. Both are tried.
     */
    private static byte[] ownerKey(byte[] pw, byte[] o, byte[] u, long p, byte[] fileId, int revision, int n,
            boolean encryptMetadata) {
        boolean[] variants = revision >= 3 && n < 16 ? new boolean[] {true, false} : new boolean[] {true};
        for (boolean whole : variants) {
            byte[] digest = digest("MD5", padded(pw));
            if (revision >= 3) {
                for (int i = 0; i < 50; i++) {
                    digest = digest("MD5", whole ? digest : Arrays.copyOf(digest, n));
                }
            }
            byte[] rc4Key = Arrays.copyOf(digest, n);
            byte[] userPw;
            if (revision == 2) {
                userPw = rc4(rc4Key, o);
            } else {
                userPw = o;
                for (int i = 19; i >= 0; i--) {
                    userPw = rc4(xor(rc4Key, i), userPw);
                }
            }
            byte[] key = userKey(userPw, o, u, p, fileId, revision, n, encryptMetadata);
            if (key != null) {
                return key;
            }
        }
        return null;
    }

    // -- creating ----------------------------------------------------------------

    /** A group of certificates that get the same permissions. */
    record Group(List<CertificateInfo> certificates, int permissions, boolean oaep) {
    }

    /**
     * Makes keys for a new document encrypted for certificates (7.6.5): AES-256, SubFilter
     * adbe.pkcs7.s5. Each group of certificates gets its permissions.
     */
    static SecurityHandler createFor(List<Group> groups) {
        byte[] seed = randomBytes.apply(20);
        List<PdfObject> recipients = new ArrayList<>();
        ByteArrayOutputStream all = new ByteArrayOutputStream();
        all.writeBytes(seed);
        for (Group group : groups) {
            long p = (P_FIXED | (group.permissions() & Permission.ALL)) & 0xFFFFFFFFL;
            byte[] envelope = Recipients.envelope(group.certificates(), concat(seed,
                    new byte[] {(byte) (p >>> 24), (byte) (p >>> 16), (byte) (p >>> 8), (byte) p}), group.oaep());
            all.writeBytes(envelope);
            recipients.add(new PdfString(envelope, true));
        }
        byte[] key = digest("SHA-256", all.toByteArray());
        Map<String, String> filters = new LinkedHashMap<>();
        filters.put("DefaultCryptFilter", "AESV3");
        filters.put("Identity", "None");
        SecurityHandler handler = new SecurityHandler(key, 6, "AESV3", "AESV3", filters, Permission.ALL, true);
        handler.dictionary = new PdfDictionary()
                .put("Filter", new PdfName("Adobe.PubSec"))
                .put("SubFilter", new PdfName("adbe.pkcs7.s5"))
                .put("V", 5)
                .put("Length", 256)
                .put("CF", new PdfDictionary().put("DefaultCryptFilter", new PdfDictionary()
                        .put("CFM", new PdfName("AESV3"))
                        .put("AuthEvent", new PdfName("DocOpen"))
                        .put("Length", 32)
                        .put("Recipients", new PdfArray(recipients))))
                .put("StmF", new PdfName("DefaultCryptFilter"))
                .put("StrF", new PdfName("DefaultCryptFilter"));
        handler.fileId = randomBytes.apply(16);
        return handler;
    }

    /**
     * Makes keys for a new document: revision 6, AES-256. Without an owner password (null), a
     * random one is used, so nobody can open the document as its owner.
     */
    static SecurityHandler create(String userPassword, String ownerPassword, int permissions) {
        byte[] ownerPw = ownerPassword == null ? randomBytes.apply(32) : passwordForms(ownerPassword, 6).get(0);
        byte[] userPw = passwordForms(userPassword == null ? "" : userPassword, 6).get(0);
        byte[] key = randomBytes.apply(32);
        byte[] uSalts = randomBytes.apply(16);
        byte[] u = concat(hashR6(userPw, Arrays.copyOf(uSalts, 8), new byte[0], 6), uSalts);
        byte[] ue = cbcEncrypt(hashR6(userPw, Arrays.copyOfRange(uSalts, 8, 16), new byte[0], 6), new byte[16], key);
        byte[] oSalts = randomBytes.apply(16);
        byte[] o = concat(hashR6(ownerPw, Arrays.copyOf(oSalts, 8), u, 6), oSalts);
        byte[] oe = cbcEncrypt(hashR6(ownerPw, Arrays.copyOfRange(oSalts, 8, 16), u, 6), new byte[16], key);
        long p = (P_FIXED | (permissions & Permission.ALL)) & 0xFFFFFFFFL;
        byte[] perms = aes(Cipher.ENCRYPT_MODE, "AES/ECB/NoPadding", key, null,
                concat(le(p, 4), new byte[] {-1, -1, -1, -1, 'T', 'a', 'd', 'b'}, randomBytes.apply(4)));
        Map<String, String> filters = new LinkedHashMap<>();
        filters.put("StdCF", "AESV3");
        filters.put("Identity", "None");
        SecurityHandler handler = new SecurityHandler(key, 6, "AESV3", "AESV3", filters, Permission.ALL, true);
        handler.dictionary = new PdfDictionary()
                .put("Filter", new PdfName("Standard"))
                .put("V", 5)
                .put("R", 6)
                .put("Length", 256)
                .put("CF", new PdfDictionary().put("StdCF", new PdfDictionary()
                        .put("CFM", new PdfName("AESV3"))
                        .put("AuthEvent", new PdfName("DocOpen"))
                        .put("Length", 32)))
                .put("StmF", new PdfName("StdCF"))
                .put("StrF", new PdfName("StdCF"))
                .put("O", new PdfString(o, true))
                .put("U", new PdfString(u, true))
                .put("OE", new PdfString(oe, true))
                .put("UE", new PdfString(ue, true))
                .put("Perms", new PdfString(perms, true))
                .put("P", (int) p);
        handler.fileId = randomBytes.apply(16);
        return handler;
    }

    // -- strings and streams -------------------------------------------------------

    /** Algorithm 1: the key for one object's strings and streams. */
    private byte[] objectKey(String method, int number, int generation) {
        if (key == null) {
            throw new PdfPasswordException("this attachment is encrypted: open the document with its password");
        }
        if (method.equals("AESV3")) {
            return key;
        }
        byte[] data = concat(key, le(number, 3), le(generation, 2));
        if (method.equals("AESV2")) {
            data = concat(data, "sAlT".getBytes(StandardCharsets.US_ASCII));
        }
        return Arrays.copyOf(digest("MD5", data), Math.min(key.length + 5, 16));
    }

    private byte[] crypt(String method, byte[] data, int number, int generation, boolean encrypt) {
        if (method.equals("None")) {
            return data;
        }
        byte[] objectKey = objectKey(method, number, generation);
        if (method.equals("V2")) {
            return rc4(objectKey, data);
        }
        return encrypt ? aesEncrypt(objectKey, data) : aesDecrypt(objectKey, data);
    }

    /** Returns {@code obj} (an indirect object as read) with its strings and stream data decrypted. */
    PdfObject decryptObject(PdfObject obj, int number, int generation) {
        return transform(obj, number, generation, false);
    }

    /** Returns a copy of {@code obj} with its strings and stream data encrypted, for writing. */
    PdfObject encryptObject(PdfObject obj, int number) {
        return transform(obj, number, 0, true);
    }

    /** Returns a copy of {@code obj} with its strings and stream data encrypted, as object {@code number} {@code generation}. */
    PdfObject encryptObject(PdfObject obj, int number, int generation) {
        return transform(obj, number, generation, true);
    }

    private PdfObject strings(PdfObject item, int number, int generation, boolean encrypt) {
        if (item instanceof PdfString s) {
            return new PdfString(crypt(stringMethod, s.getValue(), number, generation, encrypt), s.isHex());
        }
        if (item instanceof PdfDictionary dict) {
            // A signature's Contents is not encrypted (it is signed as it stands in the file).
            boolean signature = dict.containsKey("ByteRange");
            PdfDictionary copy = new PdfDictionary();
            for (Map.Entry<String, PdfObject> entry : dict.entries().entrySet()) {
                boolean keep = signature && entry.getKey().equals("Contents");
                copy.put(entry.getKey(), keep ? entry.getValue() : strings(entry.getValue(), number, generation, encrypt));
            }
            return copy;
        }
        if (item instanceof PdfArray array) {
            PdfArray copy = new PdfArray();
            for (PdfObject x : array.items()) {
                copy.add(strings(x, number, generation, encrypt));
            }
            return copy;
        }
        return item;
    }

    private PdfObject transform(PdfObject obj, int number, int generation, boolean encrypt) {
        if (!(obj instanceof PdfStream stream)) {
            return strings(obj, number, generation, encrypt);
        }
        PdfDictionary d = stream.getDictionary();
        PdfDictionary dictionary = (PdfDictionary) strings(d, number, generation, encrypt);
        PdfObject kind = d.get("Type");
        if (new PdfName("XRef").equals(kind) || (new PdfName("Metadata").equals(kind) && !encryptMetadata)) {
            return new PdfStream(stream.getData(), dictionary);
        }
        String method = new PdfName("EmbeddedFile").equals(kind) ? attachmentMethod : streamMethod;
        PdfObject filter = d.get("Filter");
        PdfObject first = filter instanceof PdfArray a ? (a.items().isEmpty() ? null : a.items().get(0)) : filter;
        if (new PdfName("Crypt").equals(first)) { // the stream names its own crypt filter (7.4.10)
            PdfObject parms = d.get("DecodeParms");
            if (parms instanceof PdfArray a) {
                parms = a.items().isEmpty() ? null : a.items().get(0);
            }
            String name = parms instanceof PdfDictionary pd && pd.get("Name") instanceof PdfName nm ? nm.getValue() : "Identity";
            if (!cryptFilters.containsKey(name)) {
                throw new PdfSyntaxException("crypt filter " + name + " is not defined");
            }
            method = cryptFilters.get(name);
        }
        return new PdfStream(crypt(method, stream.getData(), number, generation, encrypt), dictionary);
    }
}
