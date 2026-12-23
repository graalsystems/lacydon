package graal.systems.system.iceberg;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/**
 * The RUN token of the Iceberg REST facade (ADR 0029): {@code grt1.<payload>.<HMAC-SHA256>}.
 *
 * <p>It replaces, for the facade only, the Keycloak token of the job's identity, which expires within a few
 * minutes: a Spark or dbt run longer than five minutes lost the catalog. This token carries NO
 * secret reusable outside graal-api: it designates a run ({@code tenant}, {@code job}, {@code run})
 * and the job's identity ({@code client}). Its validity is that of the RUN — {@link RunTokenAuthenticator}
 * re-reads the run state on each use — bounded by {@code maxLifetime}.</p>
 *
 * <p>Key: {@code graal.iceberg.run-token-key} if set, otherwise DERIVED from the S3 secret key of
 * the warehouse (HMAC, dedicated label). No extra secret to distribute, the same key on every
 * replica, and a rotation of the S3 key revokes all run tokens.</p>
 */
public final class RunTokens {

    public static final String PREFIX = "grt1.";
    private static final String KEY_LABEL = "graal-iceberg-run-token-v1";
    private static final Base64.Encoder B64 = Base64.getUrlEncoder().withoutPadding();
    private static final Base64.Decoder B64D = Base64.getUrlDecoder();

    /** What a valid run token designates (signature and maximum duration verified). */
    public record Claims(String tenantId, String jobId, String runId, String clientId, Instant issuedAt) {
    }

    private final byte[] key;
    private final Duration maxLifetime;
    private final JsonMapper json = JsonMapper.builder().build();

    RunTokens(byte[] key, Duration maxLifetime) {
        this.key = key.clone();
        this.maxLifetime = maxLifetime;
    }

    /** The maximum lifetime of a run token (and of everything derived from it: Polaris token exchanges). */
    public Duration maxLifetime() {
        return this.maxLifetime;
    }

    /** Minimum length of the dedicated key (HMAC-SHA256: 32 bytes). */
    public static final int MIN_KEY_BYTES = 32;

    /**
     * @param explicitKey       {@code graal.iceberg.run-token-key} ({@code ICEBERG_RUN_TOKEN_KEY}): the dedicated
     *   key
     * @param s3SecretKey       the warehouse's S3 secret key, from which the key is derived — LOCAL fallback only
     * @param derivationAllowed {@code graal.iceberg.run-token-key-derivation-allowed} (false by default)
     * @return empty if no usable key: no token is then issued or accepted
     * @throws IllegalStateException if the dedicated key is set but too short (graal-api refuses to start)
     */
    public static Optional<RunTokens> of(String explicitKey, String s3SecretKey, boolean derivationAllowed, Duration maxLifetime) {
        if (explicitKey != null && !explicitKey.isBlank()) {
            byte[] key = explicitKey.getBytes(StandardCharsets.UTF_8);
            if (key.length < MIN_KEY_BYTES) {
                throw new IllegalStateException("ICEBERG_RUN_TOKEN_KEY is " + key.length
                        + " bytes long: at least " + MIN_KEY_BYTES + " are required (openssl rand -base64 48)");
            }
            return Optional.of(new RunTokens(key, maxLifetime));
        }
        if (!derivationAllowed || s3SecretKey == null || s3SecretKey.isBlank()) {
            return Optional.empty();
        }
        return Optional.of(new RunTokens(hmac(s3SecretKey.getBytes(StandardCharsets.UTF_8), KEY_LABEL), maxLifetime));
    }

    public static boolean looksLikeRunToken(String value) {
        return value != null && value.startsWith(PREFIX);
    }

    public String issue(String tenantId, String jobId, String runId, String clientId, Instant now) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("t", tenantId);
        payload.put("j", jobId);
        payload.put("r", runId);
        payload.put("c", clientId);
        payload.put("iat", now.getEpochSecond());
        String body = B64.encodeToString(this.json.writeValueAsBytes(payload));
        return PREFIX + body + "." + B64.encodeToString(hmac(this.key, PREFIX + body));
    }

    /** Empty if the token is malformed, forged, or older than {@code maxLifetime}. */
    public Optional<Claims> verify(String token, Instant now) {
        if (!looksLikeRunToken(token)) {
            return Optional.empty();
        }
        String rest = token.substring(PREFIX.length());
        int dot = rest.indexOf('.');
        if (dot <= 0 || dot != rest.lastIndexOf('.')) {
            return Optional.empty();
        }
        String body = rest.substring(0, dot);
        try {
            byte[] expected = hmac(this.key, PREFIX + body);
            if (!MessageDigest.isEqual(expected, B64D.decode(rest.substring(dot + 1)))) {
                return Optional.empty();
            }
            JsonNode node = this.json.readTree(B64D.decode(body));
            Claims claims = new Claims(node.path("t").asString(""), node.path("j").asString(""),
                    node.path("r").asString(""), node.path("c").asString(""),
                    Instant.ofEpochSecond(node.path("iat").asLong(0)));
            if (claims.tenantId().isBlank() || claims.jobId().isBlank() || claims.runId().isBlank() || claims.clientId().isBlank()) {
                return Optional.empty();
            }
            if (claims.issuedAt().isAfter(now.plus(Duration.ofMinutes(5))) || claims.issuedAt().plus(this.maxLifetime).isBefore(now)) {
                return Optional.empty();
            }
            return Optional.of(claims);
        } catch (IllegalArgumentException | tools.jackson.core.JacksonException e) {
            return Optional.empty();
        }
    }

    private static byte[] hmac(byte[] key, String data) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            return mac.doFinal(data.getBytes(StandardCharsets.UTF_8));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("HmacSHA256 unavailable", e);
        }
    }
}
