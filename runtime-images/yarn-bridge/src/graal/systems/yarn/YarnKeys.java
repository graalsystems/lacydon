// SPDX-License-Identifier: Apache-2.0
package graal.systems.yarn;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.Base64;

/**
 * The derived keys of distributed mode (ADR 0054, phase 2), all from {@code GRAAL_YARN_TOKEN_KEY} by
 * HMAC-SHA256 and a label — graal-api does the same computation ({@code YarnBridgeTokens}):
 * <ul>
 *   <li>{@code nm|<application>}: the registration token of the emulated NodeManagers of ONE application (run
 *       Secret, read through {@code GRAAL_YARN_NM_TOKEN});</li>
 *   <li>{@code nmkey|<application>}: the key of the NMTokens and container tokens of this application
 *       (run Secret, {@code GRAAL_YARN_NM_KEY}) — a leak is only worth that application;</li>
 *   <li>{@code amrm}: the key of the AMRMTokens (ApplicationMaster → emulated scheduler), which never leaves the bridge.</li>
 * </ul>
 */
public final class YarnKeys {

    private YarnKeys() {
    }

    public static byte[] hmac(byte[] key, String label) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            return mac.doFinal(label.getBytes(StandardCharsets.UTF_8));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    public static byte[] hmac(byte[] key, byte[] data) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            return mac.doFinal(data);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    static String b64(byte[] b) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(b);
    }

    public static String nmRegistrationToken(byte[] bridgeKey, String applicationId) {
        return b64(hmac(bridgeKey, "nm|" + applicationId));
    }

    public static String nmKey(byte[] bridgeKey, String applicationId) {
        return b64(hmac(bridgeKey, "nmkey|" + applicationId));
    }

    public static byte[] amrmKey(byte[] bridgeKey) {
        return hmac(bridgeKey, "amrm");
    }

    /** Constant-time comparison of two text tokens. */
    public static boolean same(String a, String b) {
        if (a == null || b == null) {
            return false;
        }
        return MessageDigest.isEqual(a.getBytes(StandardCharsets.UTF_8), b.getBytes(StandardCharsets.UTF_8));
    }
}
