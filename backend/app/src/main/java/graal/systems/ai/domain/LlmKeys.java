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
 * The format of a project key: {@code gk1.<tenant>.<id>.<secret>}. The tenant is in the key
 * because an OpenAI client can only set one header ({@code Authorization}): it is through it that the
 * security chain chooses the realm, as for a run token (ADR 0029). The secret (32 random
 * bytes) is only kept as a SHA-256 digest.
 */
public final class LlmKeys {

    public static final String PREFIX = "gk1.";

    /** The issuer of a key's synthetic token: never that of a realm, hence never a platform token. */
    public static final String ISSUER = "http://graal-api.internal/llm-key";

    /** Claim that carries the key identifier. */
    public static final String KEY_CLAIM = "graal_llm_key";

    /** Claim that carries the key's project. */
    public static final String PROJECT_CLAIM = "graal_project";

    private static final Pattern PART = Pattern.compile("[A-Za-z0-9_-]+");
    private static final SecureRandom RANDOM = new SecureRandom();

    /** A key that has been read: the tenant, the identifier, the secret. */
    public record Parsed(String tenantId, String keyId, String secret) {
    }

    /** A new key: its full text (returned ONCE), its digest, its last four characters. */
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

    /** The tenant of a key, without verifying anything: the filter that sets {@code X-Tenant} before the chain. */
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

    /** Constant-time comparison of two digests. */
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
