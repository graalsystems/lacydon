// SPDX-License-Identifier: Apache-2.0
package graal.systems.yarn;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.Base64;

/**
 * Les clés dérivées du mode réparti (ADR 0054, phase 2), toutes de {@code GRAAL_YARN_TOKEN_KEY} par
 * HMAC-SHA256 et une étiquette — graal-api fait le même calcul ({@code YarnBridgeTokens}) :
 * <ul>
 *   <li>{@code nm|<application>} : le jeton d'enregistrement des NodeManagers émulés d'UNE application (Secret
 *       du run, lu par {@code GRAAL_YARN_NM_TOKEN}) ;</li>
 *   <li>{@code nmkey|<application>} : la clé des NMTokens et des jetons de conteneur de cette application
 *       (Secret du run, {@code GRAAL_YARN_NM_KEY}) — une fuite ne vaut que pour elle ;</li>
 *   <li>{@code amrm} : la clé des AMRMTokens (ApplicationMaster → ordonnanceur émulé), qui ne quitte pas le pont.</li>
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

    /** Comparaison à temps constant de deux jetons texte. */
    public static boolean same(String a, String b) {
        if (a == null || b == null) {
            return false;
        }
        return MessageDigest.isEqual(a.getBytes(StandardCharsets.UTF_8), b.getBytes(StandardCharsets.UTF_8));
    }
}
