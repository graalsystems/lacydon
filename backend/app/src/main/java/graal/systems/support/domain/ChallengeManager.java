package graal.systems.support.domain;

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

import graal.systems.core.FeatureDisabledException;
import graal.systems.core.date.InstantFactory;
import graal.systems.support.StandardErrorCodes;
import graal.systems.support.TicketChallenge;
import graal.systems.support.adapter.ChallengeReplayAdapter;
import graal.systems.support.port.ChallengeManagerInputPort;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.Base64;
import java.util.HexFormat;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The challenge for opening a ticket without an account: ALTCHA, self-hosted proof of work (SEC-8,
 * 2026-10-06). Replaces Google reCAPTCHA, which sent the address and response of each visitor
 * to a third-party service at every ticket — contrary to the sovereignty (P10) that the site promises.
 *
 * <h2>The protocol (ALTCHA v1, which the {@code altcha} 3.x widget reads as is)</h2>
 * <ol>
 *   <li>issue: {@code salt} = 12 random bytes in hexadecimal + {@code ?expires=<epoch s>},
 *       {@code number} drawn in {@code [0, maxNumber]}, {@code challenge} = hex(SHA-256(salt + number)),
 *       {@code signature} = hex(HMAC-SHA-256(key, challenge)). Nothing is kept on the server side;</li>
 *   <li>the browser searches for {@code number} and sends back base64(JSON {@code algorithm, challenge,
 *       number, salt, signature});</li>
 *   <li>verification: algorithm, signature (constant-time comparison), expiry read from
 *       {@code salt} — it is covered by the signature, since {@code challenge} depends on the salt —,
 *       solution, then SINGLE consumption of the challenge in the database (all replicas).</li>
 * </ol>
 * <p>Any refused payload returns 400 {@code INVALID_CHALLENGE}, without saying which of the conditions
 * failed (logged at WARN, never the payload itself).</p>
 */
@Slf4j
@Service
public class ChallengeManager implements ChallengeManagerInputPort {

    public static final String FEATURE = "altcha";
    static final String ALGORITHM = "SHA-256";
    static final int MIN_KEY_LENGTH = 32;
    /** A longer payload is not an ALTCHA payload: refused before any decoding. */
    static final int MAX_PAYLOAD_LENGTH = 2048;
    private static final Pattern EXPIRES = Pattern.compile("[?&]expires=(\\d{1,12})(?:&|$)");
    private static final Pattern HEX64 = Pattern.compile("[0-9a-f]{64}");

    private final AltchaSettings settings;
    private final ChallengeReplayAdapter replay;
    private final InstantFactory instantFactory;
    private final ObjectMapper objectMapper = new ObjectMapper();
    private final SecureRandom random = new SecureRandom();

    public ChallengeManager(AltchaSettings settings, ChallengeReplayAdapter replay, InstantFactory instantFactory) {
        this.settings = settings;
        this.replay = replay;
        this.instantFactory = instantFactory;
        String key = settings.getHmacKey();
        if (StringUtils.isNotBlank(key) && key.length() < MIN_KEY_LENGTH) {
            throw new IllegalStateException("GRAAL_ALTCHA_HMAC_KEY is too short (" + key.length()
                    + " characters, at least " + MIN_KEY_LENGTH + "): graal-api refuses to start."
                    + " Generate it: openssl rand -hex 32");
        }
        if (StringUtils.isBlank(key)) {
            log.warn("GRAAL_ALTCHA_HMAC_KEY missing: the challenge for tickets without an account is disabled (501 {}).", FEATURE);
        }
    }

    private boolean enabled() {
        return StringUtils.isNotBlank(this.settings.getHmacKey());
    }

    @Override
    public Mono<TicketChallenge> createChallenge() {
        if (!enabled()) {
            return Mono.error(new FeatureDisabledException(FEATURE));
        }
        return Mono.fromSupplier(() -> {
            byte[] bytes = new byte[12];
            this.random.nextBytes(bytes);
            long expires = this.instantFactory.now().plus(this.settings.getExpires()).getEpochSecond();
            String salt = HexFormat.of().formatHex(bytes) + "?expires=" + expires;
            long number = (long) (this.random.nextDouble() * (this.settings.getMaxNumber() + 1));
            String challenge = sha256(salt + number);
            return new TicketChallenge(ALGORITHM, challenge, this.settings.getMaxNumber(), salt, hmac(challenge));
        });
    }

    @Override
    public Mono<Boolean> processResponse(String response, String clientIP) {
        if (!enabled()) {
            return Mono.error(new FeatureDisabledException(FEATURE));
        }
        Instant now = this.instantFactory.now();
        Payload payload;
        try {
            payload = check(response, now);
        } catch (Refused refused) {
            log.warn("ALTCHA challenge refused ({}) for {}", refused.getMessage(), clientIP);
            return Mono.error(invalid());
        }
        return this.replay.claim(payload.challenge(), payload.expires(), now)
                .flatMap(first -> {
                    if (!first) {
                        log.warn("ALTCHA challenge already used, replayed by {}", clientIP);
                        return Mono.<Boolean>error(invalid());
                    }
                    return Mono.just(true);
                });
    }

    record Payload(String challenge, Instant expires) {
    }

    private static final class Refused extends Exception {
        Refused(String reason) {
            super(reason, null, false, false);
        }
    }

    /** Everything that is checked statelessly: shape, algorithm, signature, expiry, solution. */
    Payload check(String response, Instant now) throws Refused {
        if (StringUtils.isBlank(response) || response.length() > MAX_PAYLOAD_LENGTH) {
            throw new Refused("payload missing or too long");
        }
        JsonNode json;
        try {
            json = this.objectMapper.readTree(Base64.getDecoder().decode(response.trim()));
        } catch (RuntimeException e) {
            throw new Refused("unreadable payload");
        }
        if (json == null || !json.isObject()) {
            throw new Refused("unreadable payload");
        }
        String algorithm = text(json, "algorithm");
        String challenge = text(json, "challenge");
        String salt = text(json, "salt");
        String signature = text(json, "signature");
        JsonNode number = json.get("number");
        if (!ALGORITHM.equals(algorithm)) {
            throw new Refused("algorithm " + StringUtils.abbreviate(String.valueOf(algorithm), 16));
        }
        if (challenge == null || !HEX64.matcher(challenge).matches() || salt == null || salt.length() > 128
                || signature == null || number == null || !number.isIntegralNumber() || number.asLong() < 0) {
            throw new Refused("missing or malformed field");
        }
        if (!MessageDigest.isEqual(hmac(challenge).getBytes(StandardCharsets.US_ASCII), signature.getBytes(StandardCharsets.US_ASCII))) {
            throw new Refused("signature");
        }
        Matcher expires = EXPIRES.matcher(salt);
        if (!expires.find()) {
            throw new Refused("challenge without an expiry");
        }
        Instant expiresAt = Instant.ofEpochSecond(Long.parseLong(expires.group(1)));
        if (!now.isBefore(expiresAt)) {
            throw new Refused("challenge expired");
        }
        if (!MessageDigest.isEqual(sha256(salt + number.asLong()).getBytes(StandardCharsets.US_ASCII), challenge.getBytes(StandardCharsets.US_ASCII))) {
            throw new Refused("solution");
        }
        return new Payload(challenge, expiresAt);
    }

    private static String text(JsonNode json, String field) {
        JsonNode node = json.get(field);
        return node != null && node.isString() ? node.asString() : null;
    }

    private static RuntimeException invalid() {
        return StandardErrorCodes.INVALID_CHALLENGE.wrapAsException("invalid challenge");
    }

    static String sha256(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    String hmac(String value) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(this.settings.getHmacKey().getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal(value.getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }
}
