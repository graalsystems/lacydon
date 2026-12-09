package graal.systems.system;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.Base64;

/**
 * Les clés d'UNE application YARN répartie (ADR 0054, phase 2), dérivées de la clé du pont
 * ({@code GRAAL_YARN_TOKEN_KEY}) par HMAC-SHA256 — le composant {@code yarn-bridge} fait le même calcul
 * ({@code YarnKeys}). Dans le modèle, pour que l'ordonnanceur Kubernetes et l'adaptateur du pont les partagent.
 */
public final class YarnApplicationKeys {

    private YarnApplicationKeys() {
    }

    private static String hmac(byte[] key, String label) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            return Base64.getUrlEncoder().withoutPadding().encodeToString(mac.doFinal(label.getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("HmacSHA256 indisponible", e);
        }
    }

    /** Le jeton des NodeManagers émulés et du pont pour cette application. */
    public static String nmRegistrationToken(byte[] bridgeKey, String applicationId) {
        return hmac(bridgeKey, "nm|" + applicationId);
    }

    /** La clé des NMTokens et jetons de conteneur de cette application. */
    public static String nmKey(byte[] bridgeKey, String applicationId) {
        return hmac(bridgeKey, "nmkey|" + applicationId);
    }
}
