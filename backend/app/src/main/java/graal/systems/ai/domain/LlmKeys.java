package graal.systems.ai.domain;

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
import java.security.SecureRandom;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * Le format d'une clé de projet : {@code gk1.<locataire>.<id>.<secret>}. Le locataire est dans la clé
 * parce qu'un client OpenAI ne sait poser qu'un en-tête ({@code Authorization}) : c'est par lui que la
 * chaîne de sécurité choisit le realm, comme pour un jeton de run (ADR 0029). Le secret (32 octets
 * aléatoires) n'est gardé qu'en empreinte SHA-256.
 */
public final class LlmKeys {

    public static final String PREFIX = "gk1.";

    /** L'émetteur du jeton synthétique d'une clé : jamais celui d'un realm, donc jamais un jeton de plateforme. */
    public static final String ISSUER = "http://graal-api.internal/llm-key";

    /** Revendication qui porte l'identifiant de la clé. */
    public static final String KEY_CLAIM = "graal_llm_key";

    /** Revendication qui porte le projet de la clé. */
    public static final String PROJECT_CLAIM = "graal_project";

    private static final Pattern PART = Pattern.compile("[A-Za-z0-9_-]+");
    private static final SecureRandom RANDOM = new SecureRandom();

    /** Une clé lue : le locataire, l'identifiant, le secret. */
    public record Parsed(String tenantId, String keyId, String secret) {
    }

    /** Une clé neuve : son texte complet (rendu UNE fois), son empreinte, ses quatre derniers caractères. */
    public record Generated(String keyId, String token, String secretHash, String lastFour) {
    }

    private LlmKeys() {
    }

    public static Generated generate(String tenantId) {
        String keyId = randomPart(9);
        String secret = randomPart(32);
        String token = PREFIX + tenantId + "." + keyId + "." + secret;
        return new Generated(keyId, token, sha256(secret), secret.substring(secret.length() - 4));
    }

    public static Optional<Parsed> parse(String token) {
        if (token == null || !token.startsWith(PREFIX)) {
            return Optional.empty();
        }
        String[] parts = token.substring(PREFIX.length()).split("\\.", -1);
        if (parts.length != 3) {
            return Optional.empty();
        }
        for (String part : parts) {
            if (part.isEmpty() || part.length() > 128 || !PART.matcher(part).matches()) {
                return Optional.empty();
            }
        }
        return Optional.of(new Parsed(parts[0], parts[1], parts[2]));
    }

    /** Le locataire d'une clé, sans rien vérifier : le filtre qui pose {@code X-Tenant} avant la chaîne. */
    public static Optional<String> tenantOf(String token) {
        return parse(token).map(Parsed::tenantId);
    }

    public static String sha256(String secret) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(secret.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Comparaison en temps constant de deux empreintes. */
    public static boolean matches(String secret, String expectedHash) {
        if (secret == null || expectedHash == null) {
            return false;
        }
        return MessageDigest.isEqual(sha256(secret).getBytes(StandardCharsets.UTF_8), expectedHash.getBytes(StandardCharsets.UTF_8));
    }

    static String randomPart(int bytes) {
        byte[] raw = new byte[bytes];
        RANDOM.nextBytes(raw);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(raw);
    }
}
