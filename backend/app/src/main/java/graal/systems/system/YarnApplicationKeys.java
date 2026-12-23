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
 * The keys of ONE distributed YARN application (ADR 0054, phase 2), derived from the bridge key ({@code
 * GRAAL_YARN_TOKEN_KEY}) by HMAC-SHA256 — the {@code yarn-bridge} component does the same computation
 * ({@code YarnKeys}). In the model, so that the Kubernetes scheduler and the bridge adapter share them.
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
            throw new IllegalStateException("HmacSHA256 unavailable", e);
        }
    }

    /** The token of the emulated NodeManagers and the bridge for this application. */
    public static String nmRegistrationToken(byte[] bridgeKey, String applicationId) {
        return hmac(bridgeKey, "nm|" + applicationId);
    }

    /** The key of the NMTokens and container tokens of this application. */
    public static String nmKey(byte[] bridgeKey, String applicationId) {
        return hmac(bridgeKey, "nmkey|" + applicationId);
    }
}
