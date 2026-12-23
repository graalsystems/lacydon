package graal.systems.core;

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
import java.security.MessageDigest;
import java.util.Base64;

/**
 * The DERIVED credentials of a serving endpoint (F7.4, ADR 0063), never stored:
 * {@code HMAC-SHA256(GRAAL_SECRETS_SALT_KEY, "graal:endpoint:v1:<usage>:<tenant>:<endpoint>")}, in
 * unpadded base64url. Two uses, two values:
 * <ul>
 *   <li>{@link Purpose#SERVE}: the {@code Authorization: Bearer …} header that the pod's Envoy guard requires,
 *       and that only graal-api (the relay) presents;</li>
 *   <li>{@link Purpose#MODEL}: what the {@code fetch-model} init presents to download THE model of
 *       THIS endpoint through {@code /serving/<tenant>/<endpoint>/model.zip}.</li>
 * </ul>
 *
 * <p>Like the tool credential of a workspace (ADR 0028), the value is readable in the spec of the
 * Deployment (reserved to the graal-api SA); it is only useful with network access to the pod, which the
 * endpoint's NetworkPolicy closes. The salt is mandatory at startup (tenant vaults): the feature has no
 * "missing key" case.</p>
 */
public class EndpointKeys {

    public enum Purpose { SERVE, MODEL }

    private final byte[] secret;

    public EndpointKeys(String secret) {
        this.secret = (secret == null ? "" : secret).getBytes(StandardCharsets.UTF_8);
    }

    public boolean enabled() {
        return this.secret.length >= 16;
    }

    public String derive(Purpose purpose, String tenantId, String endpointId) {
        if (!enabled()) {
            throw new IllegalStateException("graal.secrets.salt-key missing: no endpoint identifier can be derived");
        }
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(this.secret, "HmacSHA256"));
            byte[] digest = mac.doFinal(("graal:endpoint:v1:" + purpose.name().toLowerCase(java.util.Locale.ROOT)
                    + ":" + tenantId + ":" + endpointId).getBytes(StandardCharsets.UTF_8));
            return Base64.getUrlEncoder().withoutPadding().encodeToString(digest);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Constant-time comparison; an absent value never matches. */
    public boolean matches(Purpose purpose, String tenantId, String endpointId, String presented) {
        if (presented == null || presented.isEmpty() || !enabled()) {
            return false;
        }
        return MessageDigest.isEqual(derive(purpose, tenantId, endpointId).getBytes(StandardCharsets.UTF_8),
                presented.getBytes(StandardCharsets.UTF_8));
    }
}
