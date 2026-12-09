package graal.systems.system;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.regex.Pattern;

/**
 * The keys of a MANAGED KDC (lot KG1): the same derivation as {@code runtime-images/kdc/graal-kdc.sh}, and the MIT keytab
 * of a principal, written by hand. Pure Java: no Kerby, no {@code sun.security.krb5}, no {@code krb5.conf}, no global state
 * of the JDK (the public {@code KerberosKey} goes through {@code sun.security.krb5.Config}, a process-wide singleton that
 * reads {@code krb5.conf} for {@code allow_weak_crypto}; string2key is therefore done here, RFC 3962).
 *
 * <pre>
 * secret(info)  = hex(HMAC-SHA256(key = bytes(hex root), msg = "graal-kdc/v1|" + info)), lower case
 * master key    = secret("master|" + REALM)
 * krbtgt        = secret("principal|krbtgt/REALM@REALM|1")
 * principal     = secret("principal|" + name + "@" + REALM + "|" + kvno)   (the Kerberos PASSWORD of the principal)
 * </pre>
 *
 * <p>The keytab carries two entries at the principal's kvno: aes256-cts-hmac-sha1-96 (18) and aes128-cts-hmac-sha1-96
 * (17), keys = string2key(password, default salt = REALM + components, 4096 iterations). Nothing here is ever logged.</p>
 */
public final class KdcKeys {

    public static final String VERSION_PREFIX = "graal-kdc/v1|";
    public static final int AES256_CTS_HMAC_SHA1_96 = 18;
    public static final int AES128_CTS_HMAC_SHA1_96 = 17;
    /** KRB5_NT_PRINCIPAL, what {@code ktadd} writes. */
    static final int NT_PRINCIPAL = 1;
    static final int DEFAULT_ITERATIONS = 4096;

    private static final Pattern ROOT = Pattern.compile("^[0-9a-f]{64}$");
    private static final Pattern REALM = Pattern.compile("^[A-Z0-9][A-Z0-9.-]{0,62}$");
    /** The same rule as the image (graal-kdc.sh): one or two components, no realm. */
    private static final Pattern NAME = Pattern.compile("^[A-Za-z0-9][A-Za-z0-9._-]*(/[A-Za-z0-9][A-Za-z0-9._-]*)?$");
    private static final byte[] KERBEROS = "kerberos".getBytes(StandardCharsets.US_ASCII);

    private KdcKeys() {
    }

    /** {@code secret(info)} of the image; {@code root} is 64 lower-case hex characters. */
    public static String secret(String root, String info) {
        if (root == null || !ROOT.matcher(root).matches()) {
            throw new IllegalArgumentException("the root key of a managed KDC is 64 lower-case hex characters");
        }
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(HexFormat.of().parseHex(root), "HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal((VERSION_PREFIX + info).getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("HmacSHA256", e);
        }
    }

    /** The Kerberos password of {@code name@realm} at {@code kvno}. */
    public static String password(String root, String realm, String name, int kvno) {
        checkPrincipal(realm, name, kvno);
        return secret(root, "principal|" + name + "@" + realm + "|" + kvno);
    }

    /**
     * The PASSWORD of the cross-realm trust of {@code realm} with {@code partner} at {@code kvno} (lot KG3): the key
     * {@code krbtgt/<realm>@<partner>} the administrator of the partner sets on his side — the same derivation as the image
     * ({@code secret("trust|" + REALM + "|" + PARTNER + "|" + kvno)}, graal-kdc.sh). Never logged, returned once.
     */
    public static String trustPassword(String root, String realm, String partner, int kvno) {
        checkPrincipal(realm, "krbtgt", kvno);
        if (partner == null || !REALM.matcher(partner).matches() || partner.equals(realm)) {
            throw new IllegalArgumentException("invalid partner realm");
        }
        return secret(root, "trust|" + realm + "|" + partner + "|" + kvno);
    }

    /** The default salt of MIT: the realm, then every component of the name, concatenated. */
    public static String salt(String realm, String name) {
        return realm + String.join("", name.split("/"));
    }

    /** The MIT keytab (format 0x0502) of {@code name@realm} at {@code kvno}: aes256 then aes128. */
    public static byte[] keytab(String root, String realm, String name, int kvno) {
        String password = password(root, realm, name, kvno);
        String salt = salt(realm, name);
        byte[] aes256 = stringToKey(password, salt, 32, DEFAULT_ITERATIONS);
        byte[] aes128 = stringToKey(password, salt, 16, DEFAULT_ITERATIONS);
        try {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            DataOutputStream data = new DataOutputStream(out);
            data.writeShort(0x0502);
            writeEntry(data, realm, name, kvno, AES256_CTS_HMAC_SHA1_96, aes256);
            writeEntry(data, realm, name, kvno, AES128_CTS_HMAC_SHA1_96, aes128);
            data.flush();
            return out.toByteArray();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } finally {
            Arrays.fill(aes256, (byte) 0);
            Arrays.fill(aes128, (byte) 0);
        }
    }

    private static void writeEntry(DataOutputStream data, String realm, String name, int kvno, int enctype, byte[] key) throws IOException {
        ByteArrayOutputStream entry = new ByteArrayOutputStream();
        DataOutputStream e = new DataOutputStream(entry);
        List<String> components = List.of(name.split("/"));
        e.writeShort(components.size());
        counted(e, realm.getBytes(StandardCharsets.US_ASCII));
        for (String component : components) {
            counted(e, component.getBytes(StandardCharsets.US_ASCII));
        }
        e.writeInt(NT_PRINCIPAL);
        e.writeInt(0); // timestamp: the keys are derived, not dated
        e.writeByte(kvno & 0xff);
        e.writeShort(enctype);
        counted(e, key);
        e.writeInt(kvno); // the 32-bit kvno, which wins over the 8-bit one
        e.flush();
        data.writeInt(entry.size());
        entry.writeTo(data);
    }

    private static void counted(DataOutputStream out, byte[] bytes) throws IOException {
        out.writeShort(bytes.length);
        out.write(bytes);
    }

    static void checkPrincipal(String realm, String name, int kvno) {
        if (realm == null || !REALM.matcher(realm).matches()) {
            throw new IllegalArgumentException("invalid realm");
        }
        if (name == null || !NAME.matcher(name).matches()) {
            throw new IllegalArgumentException("invalid principal name");
        }
        if (kvno < 1 || kvno > 999_999) {
            throw new IllegalArgumentException("invalid kvno");
        }
    }

    // --- RFC 3962: AES string-to-key -----------------------------------------------------------------------------------

    /**
     * {@code string-to-key} of aes128/aes256-cts-hmac-sha1-96 (RFC 3962 §4): tkey = PBKDF2-HMAC-SHA1(password, salt,
     * iterations, keyLength), key = DK(tkey, "kerberos") (RFC 3961 §5.1), random-to-key being the identity for AES.
     */
    public static byte[] stringToKey(String password, String salt, int keyLength, int iterations) {
        if (keyLength != 16 && keyLength != 32) {
            throw new IllegalArgumentException("AES keys are 16 or 32 bytes");
        }
        byte[] tkey = pbkdf2HmacSha1(password.getBytes(StandardCharsets.UTF_8), salt.getBytes(StandardCharsets.UTF_8), iterations, keyLength);
        try {
            return dk(tkey, KERBEROS, keyLength);
        } finally {
            Arrays.fill(tkey, (byte) 0);
        }
    }

    /** PBKDF2 (RFC 2898) with HMAC-SHA1, written out: no {@code PBEKeySpec}, whose char-to-byte encoding is the provider's. */
    static byte[] pbkdf2HmacSha1(byte[] password, byte[] salt, int iterations, int length) {
        try {
            if (password.length == 0) {
                throw new IllegalArgumentException("empty password");
            }
            Mac mac = Mac.getInstance("HmacSHA1");
            mac.init(new SecretKeySpec(password, "HmacSHA1"));
            int hashLength = mac.getMacLength();
            int blocks = (length + hashLength - 1) / hashLength;
            byte[] out = new byte[length];
            for (int i = 1; i <= blocks; i++) {
                mac.update(salt);
                mac.update(new byte[]{(byte) (i >>> 24), (byte) (i >>> 16), (byte) (i >>> 8), (byte) i});
                byte[] u = mac.doFinal();
                byte[] t = u.clone();
                for (int j = 1; j < iterations; j++) {
                    u = mac.doFinal(u);
                    for (int k = 0; k < t.length; k++) {
                        t[k] ^= u[k];
                    }
                }
                int offset = (i - 1) * hashLength;
                System.arraycopy(t, 0, out, offset, Math.min(hashLength, length - offset));
            }
            return out;
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("HmacSHA1", e);
        }
    }

    /**
     * DK(key, constant) of RFC 3961 §5.1 for AES: DR = E(key, n-fold(constant, 128)), then E(key, previous block) until
     * {@code length} bytes. One block in CBC-CTS with a zero IV is one block of AES-ECB.
     */
    static byte[] dk(byte[] key, byte[] constant, int length) {
        try {
            Cipher aes = Cipher.getInstance("AES/ECB/NoPadding");
            aes.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"));
            byte[] block = nfold(constant, 16);
            byte[] out = new byte[length];
            int filled = 0;
            while (filled < length) {
                block = aes.doFinal(block);
                int n = Math.min(block.length, length - filled);
                System.arraycopy(block, 0, out, filled, n);
                filled += n;
            }
            return out;
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("AES", e);
        }
    }

    /** n-fold of RFC 3961 §5.1 (the algorithm of MIT's {@code krb5int_nfold}), {@code outBytes} bytes. */
    static byte[] nfold(byte[] in, int outBytes) {
        int inBytes = in.length;
        int lcm = lcm(inBytes, outBytes);
        byte[] out = new byte[outBytes];
        int byteSum = 0;
        for (int i = lcm - 1; i >= 0; i--) {
            int msbit = ((inBytes << 3) - 1
                    + (((inBytes << 3) + 13) * (i / inBytes))
                    + ((inBytes - (i % inBytes)) << 3)) % (inBytes << 3);
            byteSum += (((((in[((inBytes - 1) - (msbit >>> 3)) % inBytes] & 0xff) << 8)
                    | (in[(inBytes - (msbit >>> 3)) % inBytes] & 0xff))
                    >>> ((msbit & 7) + 1)) & 0xff);
            byteSum += out[i % outBytes] & 0xff;
            out[i % outBytes] = (byte) (byteSum & 0xff);
            byteSum >>>= 8;
        }
        if (byteSum != 0) {
            for (int i = outBytes - 1; i >= 0; i--) {
                byteSum += out[i] & 0xff;
                out[i] = (byte) (byteSum & 0xff);
                byteSum >>>= 8;
            }
        }
        return out;
    }

    private static int lcm(int a, int b) {
        int x = a;
        int y = b;
        while (y != 0) {
            int t = x % y;
            x = y;
            y = t;
        }
        return a * b / x;
    }
}
