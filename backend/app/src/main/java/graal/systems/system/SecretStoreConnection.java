package graal.systems.system;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Map;
import java.util.TreeMap;

/**
 * What is needed to reach a tenant's external vault (ADR 0095): the non-secret parameters and the OPENED
 * credentials, in memory for the duration of one call. {@link #toString()} never names them; {@link
 * #fingerprint()} serves
 * as the key of client caches without carrying them.
 */
public record SecretStoreConnection(String provider, String tenantId, Map<String, String> parameters,
                                    Map<String, String> credentials) {

    public SecretStoreConnection {
        parameters = parameters == null ? Map.of() : Map.copyOf(parameters);
        credentials = credentials == null ? Map.of() : Map.copyOf(credentials);
    }

    public String parameter(String key, String fallback) {
        String value = this.parameters.get(key);
        return value == null || value.isBlank() ? fallback : value.strip();
    }

    public String parameter(String key) {
        return parameter(key, null);
    }

    public String credential(String key) {
        String value = this.credentials.get(key);
        return value == null || value.isBlank() ? null : value;
    }

    /** A SHA-256 fingerprint of the whole connection, credentials included: changes as soon as a credential rotates. */
    public String fingerprint() {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            digest.update((this.provider + "\0" + this.tenantId + "\0").getBytes(StandardCharsets.UTF_8));
            for (Map.Entry<String, String> e : new TreeMap<>(this.parameters).entrySet()) {
                digest.update(("p\0" + e.getKey() + "\0" + e.getValue() + "\0").getBytes(StandardCharsets.UTF_8));
            }
            for (Map.Entry<String, String> e : new TreeMap<>(this.credentials).entrySet()) {
                digest.update(("c\0" + e.getKey() + "\0" + e.getValue() + "\0").getBytes(StandardCharsets.UTF_8));
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    @Override
    public String toString() {
        return "SecretStoreConnection[provider=" + this.provider + ", tenantId=" + this.tenantId + ", parameters="
                + this.parameters + ", credentials=" + new TreeMap<>(this.credentials).keySet() + "]";
    }
}
