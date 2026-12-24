package graal.systems.support.domain;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.FeatureDisabledException;
import graal.systems.core.InternalException;
import graal.systems.support.TicketChallenge;
import graal.systems.support.adapter.ChallengeReplayAdapter;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The ALTCHA challenge of tickets without an account (SEC-8, 2026-10-06), which replaces Google reCAPTCHA: a
 * solved challenge passes once; replayed, expired, signed by another key, wrong, unreadable or of another
 * algorithm, it is refused with 400 {@code INVALID_CHALLENGE}; without a key, the function answers 501.
 */
class ChallengeManagerTest {

    static final String KEY = "altcha-key-of-the-unit-test-long-enough";
    private final AtomicReference<Instant> now = new AtomicReference<>(Instant.parse("2026-10-06T10:00:00Z"));
    private final Set<String> claimed = new HashSet<>();
    private final ChallengeReplayAdapter replay = (challenge, expiresAt, at) -> Mono.just(this.claimed.add(challenge));

    private ChallengeManager manager(String key) {
        AltchaSettings settings = new AltchaSettings();
        settings.setHmacKey(key);
        settings.setMaxNumber(500);
        settings.setExpires(Duration.ofMinutes(10));
        return new ChallengeManager(settings, this.replay, this.now::get);
    }

    /** What the widget does: find the number, then base64(JSON). */
    static String solve(TicketChallenge c) {
        for (long n = 0; n <= c.getMaxnumber(); n++) {
            if (ChallengeManager.sha256(c.getSalt() + n).equals(c.getChallenge())) {
                return payload(c.getAlgorithm(), c.getChallenge(), n, c.getSalt(), c.getSignature());
            }
        }
        throw new AssertionError("no solution in [0, maxnumber]");
    }

    static String payload(String algorithm, String challenge, long number, String salt, String signature) {
        String json = "{\"algorithm\":\"" + algorithm + "\",\"challenge\":\"" + challenge + "\",\"number\":" + number
                + ",\"salt\":\"" + salt + "\",\"signature\":\"" + signature + "\",\"took\":12}";
        return Base64.getEncoder().encodeToString(json.getBytes(StandardCharsets.UTF_8));
    }

    private static void refused(Mono<Boolean> result) {
        StepVerifier.create(result)
                .expectErrorSatisfies(e -> assertThat(e).isInstanceOf(InternalException.class).hasMessageContaining("INVALID_CHALLENGE"))
                .verify();
    }

    @Test
    @DisplayName("an issued challenge carries SHA-256, an expiring salt, an HMAC signature; solved, it passes")
    void aSolvedChallengeIsAccepted() {
        ChallengeManager m = manager(KEY);
        TicketChallenge c = m.createChallenge().block();
        assertThat(c.getAlgorithm()).isEqualTo("SHA-256");
        assertThat(c.getMaxnumber()).isEqualTo(500);
        assertThat(c.getSalt()).matches("[0-9a-f]{24}\\?expires=" + this.now.get().plusSeconds(600).getEpochSecond());
        assertThat(c.getChallenge()).matches("[0-9a-f]{64}");
        assertThat(c.getSignature()).isEqualTo(m.hmac(c.getChallenge()));
        StepVerifier.create(m.processResponse(solve(c), "203.0.113.7")).expectNext(true).verifyComplete();
    }

    @Test
    @DisplayName("replayed: refused, even solved (single use)")
    void aReplayedChallengeIsRefused() {
        ChallengeManager m = manager(KEY);
        String payload = solve(m.createChallenge().block());
        StepVerifier.create(m.processResponse(payload, null)).expectNext(true).verifyComplete();
        refused(m.processResponse(payload, null));
    }

    @Test
    @DisplayName("expired: refused, and without consuming the registry")
    void anExpiredChallengeIsRefused() {
        ChallengeManager m = manager(KEY);
        String payload = solve(m.createChallenge().block());
        this.now.set(this.now.get().plus(Duration.ofMinutes(10)));
        refused(m.processResponse(payload, null));
        assertThat(this.claimed).isEmpty();
    }

    @Test
    @DisplayName("signed by another key, or whose expiry is pushed back: refused")
    void aForgedChallengeIsRefused() {
        TicketChallenge other = manager("another-altcha-key-just-as-long-ok").createChallenge().block();
        refused(manager(KEY).processResponse(solve(other), null));

        // Pushing back the deadline changes the salt, hence the challenge: the signature no longer covers anything valid.
        ChallengeManager m = manager(KEY);
        TicketChallenge c = m.createChallenge().block();
        String salt = c.getSalt().replaceAll("expires=\\d+", "expires=" + this.now.get().plus(Duration.ofDays(365)).getEpochSecond());
        String challenge = ChallengeManager.sha256(salt + 3);
        refused(m.processResponse(payload("SHA-256", challenge, 3, salt, c.getSignature()), null));
    }

    @Test
    @DisplayName("wrong solution, other algorithm, unreadable or too long payload: refused")
    void aWrongOrMalformedPayloadIsRefused() {
        ChallengeManager m = manager(KEY);
        TicketChallenge c = m.createChallenge().block();
        String good = solve(c);
        long number = Long.parseLong(new String(Base64.getDecoder().decode(good), StandardCharsets.UTF_8).replaceAll(".*\"number\":(\\d+).*", "$1"));
        refused(m.processResponse(payload("SHA-256", c.getChallenge(), number + 1, c.getSalt(), c.getSignature()), null));
        refused(m.processResponse(payload("SHA-1", c.getChallenge(), number, c.getSalt(), c.getSignature()), null));
        refused(m.processResponse("$(touch /tmp/pwn)", null));
        refused(m.processResponse(Base64.getEncoder().encodeToString("[1,2]".getBytes(StandardCharsets.UTF_8)), null));
        refused(m.processResponse("A".repeat(4000), null));
        refused(m.processResponse("", null));
        assertThat(this.claimed).isEmpty();
        // The right payload still passes after these refusals: none of them consumed the challenge.
        StepVerifier.create(m.processResponse(good, null)).expectNext(true).verifyComplete();
    }

    @Test
    @DisplayName("without a key: 501 altcha on issuance as on verification; key too short: refusal to start")
    void withoutKeyTheFeatureIsDisabled() {
        ChallengeManager m = manager("");
        StepVerifier.create(m.createChallenge()).expectError(FeatureDisabledException.class).verify();
        StepVerifier.create(m.processResponse("x", null)).expectError(FeatureDisabledException.class).verify();
        assertThatThrownBy(() -> manager("too-short")).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("GRAAL_ALTCHA_HMAC_KEY");
    }
}
