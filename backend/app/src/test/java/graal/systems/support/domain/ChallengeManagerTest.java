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
 * Le défi ALTCHA des tickets sans compte (SEC-8, 2026-10-06), qui remplace Google reCAPTCHA : un défi
 * résolu passe une fois ; rejoué, expiré, signé par une autre clé, faux, illisible ou d'un autre
 * algorithme, il est refusé en 400 {@code INVALID_CHALLENGE} ; sans clé, la fonction répond 501.
 */
class ChallengeManagerTest {

    static final String KEY = "cle-altcha-du-test-unitaire-assez-longue";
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

    /** Ce que fait le widget : retrouver le nombre, puis base64(JSON). */
    static String solve(TicketChallenge c) {
        for (long n = 0; n <= c.getMaxnumber(); n++) {
            if (ChallengeManager.sha256(c.getSalt() + n).equals(c.getChallenge())) {
                return payload(c.getAlgorithm(), c.getChallenge(), n, c.getSalt(), c.getSignature());
            }
        }
        throw new AssertionError("aucune solution dans [0, maxnumber]");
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
    @DisplayName("un défi émis porte SHA-256, un sel à échéance, une signature HMAC ; résolu, il passe")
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
    @DisplayName("rejoué : refusé, même résolu (usage unique)")
    void aReplayedChallengeIsRefused() {
        ChallengeManager m = manager(KEY);
        String payload = solve(m.createChallenge().block());
        StepVerifier.create(m.processResponse(payload, null)).expectNext(true).verifyComplete();
        refused(m.processResponse(payload, null));
    }

    @Test
    @DisplayName("expiré : refusé, et sans consommer le registre")
    void anExpiredChallengeIsRefused() {
        ChallengeManager m = manager(KEY);
        String payload = solve(m.createChallenge().block());
        this.now.set(this.now.get().plus(Duration.ofMinutes(10)));
        refused(m.processResponse(payload, null));
        assertThat(this.claimed).isEmpty();
    }

    @Test
    @DisplayName("signé par une autre clé, ou dont l'échéance est repoussée : refusé")
    void aForgedChallengeIsRefused() {
        TicketChallenge other = manager("une-autre-cle-altcha-tout-aussi-longue").createChallenge().block();
        refused(manager(KEY).processResponse(solve(other), null));

        // Repousser l'échéance change le sel, donc le défi : la signature ne couvre plus rien de valable.
        ChallengeManager m = manager(KEY);
        TicketChallenge c = m.createChallenge().block();
        String salt = c.getSalt().replaceAll("expires=\\d+", "expires=" + this.now.get().plus(Duration.ofDays(365)).getEpochSecond());
        String challenge = ChallengeManager.sha256(salt + 3);
        refused(m.processResponse(payload("SHA-256", challenge, 3, salt, c.getSignature()), null));
    }

    @Test
    @DisplayName("mauvaise solution, autre algorithme, charge illisible ou trop longue : refusé")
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
        // La bonne charge passe toujours après ces refus : aucun n'a consommé le défi.
        StepVerifier.create(m.processResponse(good, null)).expectNext(true).verifyComplete();
    }

    @Test
    @DisplayName("sans clé : 501 altcha à l'émission comme à la vérification ; clé trop courte : refus de démarrer")
    void withoutKeyTheFeatureIsDisabled() {
        ChallengeManager m = manager("");
        StepVerifier.create(m.createChallenge()).expectError(FeatureDisabledException.class).verify();
        StepVerifier.create(m.processResponse("x", null)).expectError(FeatureDisabledException.class).verify();
        assertThatThrownBy(() -> manager("trop-courte")).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("GRAAL_ALTCHA_HMAC_KEY");
    }
}
