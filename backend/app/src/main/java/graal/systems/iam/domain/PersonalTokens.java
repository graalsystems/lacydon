/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

package graal.systems.iam.domain;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The format of a personal token: {@code gp1.<tenant>.<id>.<secret>} (ADR 0138). The fixed prefix lets a secret scanner
 * find a leaked one; the tenant is in it because a tool only has one field, the password. The secret is 256 random bits,
 * of which only the SHA-256 digest is kept.
 */
public final class PersonalTokens {

    public static final String PREFIX = "gp1.";

    /** The identifier: 12 random bytes. */
    private static final int ID_BYTES = 12;
    private static final int SECRET_BYTES = 32;

    /** The lengths are exact: a truncated or lengthened token does not parse. */
    private static final Pattern FORMAT = Pattern.compile("gp1\\.([A-Za-z0-9_-]{1,128})\\.([A-Za-z0-9_-]{16})\\.([A-Za-z0-9_-]{43})");
    private static final Pattern TENANT = Pattern.compile("[A-Za-z0-9_-]{1,128}");
    private static final SecureRandom RANDOM = new SecureRandom();

    /** Compared with when no row has the identifier, so that an unknown one costs what a wrong secret costs. */
    static final String NO_DIGEST = "0".repeat(64);

    record Parsed(String tenantId, String tokenId, String secret) {
        @Override
        public String toString() {
            return "Parsed[" + this.tenantId + "/" + this.tokenId + "]";
        }
    }

    record Generated(String tokenId, String value, String secretHash, String lastFour) {
        @Override
        public String toString() {
            return "Generated[" + this.tokenId + "]";
        }
    }

    private PersonalTokens() {
    }

    static Generated generate(String tenantId) {
        if (tenantId == null || !TENANT.matcher(tenantId).matches()) {
            throw new IllegalStateException("The identifier of the tenant cannot be written in a token");
        }
        String tokenId = random(ID_BYTES);
        String secret = random(SECRET_BYTES);
        return new Generated(tokenId, PREFIX + tenantId + "." + tokenId + "." + secret, sha256(secret),
                secret.substring(secret.length() - 4));
    }

    static Optional<Parsed> parse(String presented) {
        if (presented == null) {
            return Optional.empty();
        }
        Matcher matcher = FORMAT.matcher(presented);
        return matcher.matches() ? Optional.of(new Parsed(matcher.group(1), matcher.group(2), matcher.group(3))) : Optional.empty();
    }

    static String sha256(String secret) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(secret.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Constant-time comparison of two digests. */
    static boolean matches(String secret, String expectedHash) {
        return MessageDigest.isEqual(sha256(secret).getBytes(StandardCharsets.UTF_8), expectedHash.getBytes(StandardCharsets.UTF_8));
    }

    private static String random(int bytes) {
        byte[] raw = new byte[bytes];
        RANDOM.nextBytes(raw);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(raw);
    }
}
