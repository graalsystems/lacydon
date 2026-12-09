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
 * De quoi joindre le coffre externe d'un locataire (ADR 0095) : les paramètres non secrets et les identifiants
 * OUVERTS, en mémoire le temps d'un appel. {@link #toString()} ne les nomme jamais ; {@link #fingerprint()} sert de
 * clé aux caches de clients sans les porter.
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

    /** Une empreinte SHA-256 de toute la connexion, identifiants compris : change dès qu'un identifiant tourne. */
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
