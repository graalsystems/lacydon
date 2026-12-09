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
 * Le jeton de RUN de la façade REST Iceberg (ADR 0029) : {@code grt1.<charge>.<HMAC-SHA256>}.
 *
 * <p>Il remplace, pour la seule façade, le jeton Keycloak de l'identité du job, qui expire en quelques
 * minutes : un run Spark ou dbt de plus de cinq minutes perdait le catalogue. Ce jeton ne porte AUCUN
 * secret réutilisable hors de graal-api : il désigne un run ({@code tenant}, {@code job}, {@code run})
 * et l'identité du job ({@code client}). Sa validité est celle du RUN — {@link RunTokenAuthenticator}
 * relit l'état du run à chaque usage — bornée par {@code maxLifetime}.</p>
 *
 * <p>Clé : {@code graal.iceberg.run-token-key} si posée, sinon DÉRIVÉE de la clé secrète S3 de
 * l'entrepôt (HMAC, étiquette dédiée). Aucun secret de plus à distribuer, la même clé sur chaque
 * réplique, et une rotation de la clé S3 révoque tous les jetons de run.</p>
 */
public final class RunTokens {

    public static final String PREFIX = "grt1.";
    private static final String KEY_LABEL = "graal-iceberg-run-token-v1";
    private static final Base64.Encoder B64 = Base64.getUrlEncoder().withoutPadding();
    private static final Base64.Decoder B64D = Base64.getUrlDecoder();

    /** Ce que désigne un jeton de run valide (signature et durée maximale vérifiées). */
    public record Claims(String tenantId, String jobId, String runId, String clientId, Instant issuedAt) {
    }

    private final byte[] key;
    private final Duration maxLifetime;
    private final JsonMapper json = JsonMapper.builder().build();

    RunTokens(byte[] key, Duration maxLifetime) {
        this.key = key.clone();
        this.maxLifetime = maxLifetime;
    }

    /** La durée de vie maximale d'un jeton de run (et de tout ce qui en dérive : échanges de jetons Polaris). */
    public Duration maxLifetime() {
        return this.maxLifetime;
    }

    /** Longueur minimale de la clé dédiée (HMAC-SHA256 : 32 octets). */
    public static final int MIN_KEY_BYTES = 32;

    /**
     * @param explicitKey       {@code graal.iceberg.run-token-key} ({@code ICEBERG_RUN_TOKEN_KEY}) : la clé dédiée
     * @param s3SecretKey       la clé secrète S3 de l'entrepôt, d'où la clé est dérivée — repli LOCAL seulement
     * @param derivationAllowed {@code graal.iceberg.run-token-key-derivation-allowed} (faux par défaut)
     * @return vide si aucune clé utilisable : aucun jeton n'est alors émis ni accepté
     * @throws IllegalStateException si la clé dédiée est posée mais trop courte (graal-api refuse de démarrer)
     */
    public static Optional<RunTokens> of(String explicitKey, String s3SecretKey, boolean derivationAllowed, Duration maxLifetime) {
        if (explicitKey != null && !explicitKey.isBlank()) {
            byte[] key = explicitKey.getBytes(StandardCharsets.UTF_8);
            if (key.length < MIN_KEY_BYTES) {
                throw new IllegalStateException("ICEBERG_RUN_TOKEN_KEY fait " + key.length
                        + " octets : au moins " + MIN_KEY_BYTES + " sont exigés (openssl rand -base64 48)");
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

    /** Vide si le jeton est mal formé, falsifié, ou plus vieux que {@code maxLifetime}. */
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
            throw new IllegalStateException("HmacSHA256 indisponible", e);
        }
    }
}
