package graal.systems.core.storage.sts;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * ADR 0101 : la charge que graal-api met sur le STS reste bornée dans TOUS les cas — cache, appel partagé, plafond de
 * concurrence et de débit, reprises bornées, disjoncteur, refus sans reprise.
 */
class RunStorageCredentialsTest {

    private static final String EP = "http://rgw:80";

    /** Un STS simulé : compte les appels, la concurrence observée, et rend ce qu'on lui dit. */
    static final class FakeSts implements StsCaller {
        final AtomicInteger calls = new AtomicInteger();
        final AtomicInteger inFlight = new AtomicInteger();
        final AtomicInteger maxInFlight = new AtomicInteger();
        volatile long sleepMillis;
        volatile Supplier<RuntimeException> failure;
        volatile Instant now = Instant.parse("2026-11-01T10:00:00Z");

        @Override
        public TemporaryCredentials assumeRole(String sessionName, String sessionPolicy, int durationSeconds) {
            this.calls.incrementAndGet();
            int n = this.inFlight.incrementAndGet();
            this.maxInFlight.accumulateAndGet(n, Math::max);
            try {
                if (this.sleepMillis > 0) {
                    Thread.sleep(this.sleepMillis);
                }
                if (this.failure != null) {
                    throw this.failure.get();
                }
                assertThat(sessionName).matches("[\\w+=,.@-]{2,64}");
                assertThat(durationSeconds).isBetween(900, 3600);
                return new TemporaryCredentials("AK" + this.calls.get(), "SK", "TOKEN", this.now.plusSeconds(durationSeconds));
            } catch (InterruptedException e) {
                throw new IllegalStateException(e);
            } finally {
                this.inFlight.decrementAndGet();
            }
        }
    }

    private static StsSettings settings(int maxConcurrent, double rate, Duration acquire, int retries, int circuitFailures) {
        return new StsSettings(true, false, EP, "us-east-1", "arn:aws:iam:::role/graal-run", "ak", "sk", maxConcurrent, rate,
                acquire, Duration.ofHours(1), Duration.ofMinutes(5), retries, Duration.ofMillis(10), circuitFailures,
                Duration.ofSeconds(30), 100);
    }

    private static RunStorageScope scope(String key) {
        return RunStorageScope.of(EP, List.of(RunStorageScope.Grant.readObject("t1-libraries", key)));
    }

    private static Clock clock(FakeSts sts) {
        return new Clock() {
            @Override
            public ZoneOffset getZone() {
                return ZoneOffset.UTC;
            }

            @Override
            public Clock withZone(java.time.ZoneId zone) {
                return this;
            }

            @Override
            public Instant instant() {
                return sts.now;
            }
        };
    }

    @Test
    @DisplayName("N runs SIMULTANÉS de même portée : UN seul AssumeRole (les autres le rejoignent), puis le cache")
    void identicalScopesShareOneCall() {
        FakeSts sts = new FakeSts();
        sts.sleepMillis = 200;
        SimpleMeterRegistry meters = new SimpleMeterRegistry();
        RunStorageCredentials broker = new RunStorageCredentials(settings(4, 100, Duration.ofSeconds(5), 2, 5), sts, meters, clock(sts));
        List<TemporaryCredentials> got = Flux.range(0, 20)
                .flatMap(i -> broker.credentials("t1", scope("p/a.jar"), Duration.ofMinutes(10)), 20)
                .collectList().block(Duration.ofSeconds(10));
        assertThat(got).hasSize(20).allMatch(c -> c.accessKeyId().equals("AK1"));
        assertThat(sts.calls.get()).isEqualTo(1);
        assertThat(broker.credentials("t1", scope("p/a.jar"), Duration.ofMinutes(10)).block()).isNotNull();
        assertThat(sts.calls.get()).as("servi par le cache").isEqualTo(1);
        assertThat(meters.counter("graal.storage.sts.calls", "outcome", "issued").count()).isEqualTo(1);
        assertThat(meters.counter("graal.storage.sts.calls", "outcome", "cached").count()
                + meters.counter("graal.storage.sts.calls", "outcome", "joined").count()).isEqualTo(20);
    }

    @Test
    @DisplayName("N runs de portées DIFFÉRENTES : N appels au plus, jamais plus de max-concurrent à la fois")
    void distinctScopesRespectTheConcurrencyCap() {
        FakeSts sts = new FakeSts();
        sts.sleepMillis = 50;
        RunStorageCredentials broker = new RunStorageCredentials(settings(2, 1000, Duration.ofSeconds(10), 0, 5), sts, null, clock(sts));
        List<TemporaryCredentials> got = Flux.range(0, 12)
                .flatMap(i -> broker.credentials("t1", scope("p/" + i + ".jar"), Duration.ofMinutes(10)), 12)
                .collectList().block(Duration.ofSeconds(20));
        assertThat(got).hasSize(12);
        assertThat(sts.calls.get()).isEqualTo(12);
        assertThat(sts.maxInFlight.get()).isLessThanOrEqualTo(2);
        assertThat(broker.stsCalls()).isEqualTo(12);
    }

    @Test
    @DisplayName("le débit est borné : 5 appels à 10/s prennent au moins 400 ms")
    void theRateIsCapped() {
        FakeSts sts = new FakeSts();
        RunStorageCredentials broker = new RunStorageCredentials(settings(8, 10, Duration.ofSeconds(5), 0, 5), sts, null, clock(sts));
        long t0 = System.nanoTime();
        Flux.range(0, 5).flatMap(i -> broker.credentials("t1", scope("r/" + i), Duration.ofMinutes(1)), 5).blockLast(Duration.ofSeconds(10));
        assertThat(Duration.ofNanos(System.nanoTime() - t0)).isGreaterThanOrEqualTo(Duration.ofMillis(380));
        assertThat(sts.calls.get()).isEqualTo(5);
    }

    @Test
    @DisplayName("plafond saturé : refus THROTTLED nommé, SANS appel et sans file qui grossit")
    void saturationRefusesWithoutCalling() throws Exception {
        FakeSts sts = new FakeSts();
        sts.sleepMillis = 1500;
        SimpleMeterRegistry meters = new SimpleMeterRegistry();
        RunStorageCredentials broker = new RunStorageCredentials(settings(1, 1000, Duration.ofMillis(100), 0, 5), sts, meters, clock(sts));
        CountDownLatch started = new CountDownLatch(1);
        broker.credentials("t1", scope("slow"), Duration.ofMinutes(1)).doOnSubscribe(s -> started.countDown()).subscribe();
        started.await(2, TimeUnit.SECONDS);
        Thread.sleep(200);
        assertThatThrownBy(() -> broker.credentials("t1", scope("other"), Duration.ofMinutes(1)).block(Duration.ofSeconds(5)))
                .isInstanceOf(RunStorageCredentialsException.class).hasMessageContaining("THROTTLED");
        assertThat(sts.calls.get()).isEqualTo(1);
        assertThat(meters.counter("graal.storage.sts.calls", "outcome", "throttled").count()).isEqualTo(1);
    }

    @Test
    @DisplayName("panne : reprises BORNÉES (1 + retries appels), puis UNAVAILABLE ; un refus ne se reprend jamais")
    void boundedRetriesAndNoRetryOnRefusal() {
        FakeSts sts = new FakeSts();
        sts.failure = () -> new RunStorageCredentialsException(RunStorageCredentialsException.Reason.UNAVAILABLE, "503");
        RunStorageCredentials broker = new RunStorageCredentials(settings(4, 1000, Duration.ofSeconds(1), 2, 50), sts, null, clock(sts));
        assertThatThrownBy(() -> broker.credentials("t1", scope("a"), Duration.ofMinutes(1)).block())
                .isInstanceOf(RunStorageCredentialsException.class).hasMessageContaining("UNAVAILABLE")
                .satisfies(e -> assertThat(((RunStorageCredentialsException) e).retryAfter()).isNotNull());
        assertThat(sts.calls.get()).isEqualTo(3);

        sts.calls.set(0);
        sts.failure = () -> new RunStorageCredentialsException(RunStorageCredentialsException.Reason.DENIED, "403 AccessDenied");
        assertThatThrownBy(() -> broker.credentials("t1", scope("b"), Duration.ofMinutes(1)).block())
                .hasMessageContaining("DENIED");
        assertThat(sts.calls.get()).as("un refus n'est pas repris").isEqualTo(1);
    }

    @Test
    @DisplayName("disjoncteur : après K pannes consécutives, plus AUCUN appel jusqu'à sa refermeture")
    void theCircuitStopsTheStorm() {
        FakeSts sts = new FakeSts();
        sts.failure = () -> new RunStorageCredentialsException(RunStorageCredentialsException.Reason.UNAVAILABLE, "timeout");
        RunStorageCredentials broker = new RunStorageCredentials(settings(4, 1000, Duration.ofSeconds(1), 0, 3), sts, null, clock(sts));
        for (int i = 0; i < 3; i++) {
            int n = i;
            assertThatThrownBy(() -> broker.credentials("t1", scope("k" + n), Duration.ofMinutes(1)).block()).hasMessageContaining("UNAVAILABLE");
        }
        int before = sts.calls.get();
        for (int i = 0; i < 50; i++) {
            int n = i;
            assertThatThrownBy(() -> broker.credentials("t1", scope("z" + n), Duration.ofMinutes(1)).block()).hasMessageContaining("CIRCUIT_OPEN");
        }
        assertThat(sts.calls.get()).as("50 runs pendant l'ouverture : 0 appel").isEqualTo(before);
        sts.now = sts.now.plusSeconds(31);
        sts.failure = null;
        assertThat(broker.credentials("t1", scope("after"), Duration.ofMinutes(1)).block()).isNotNull();
    }

    @Test
    @DisplayName("un appel abouti n'est plus « en vol » quand son résultat est remis : la demande suivante ne s'y joint pas")
    void aFinishedCallIsNoLongerInFlightWhenItsResultIsDelivered() throws InterruptedException {
        FakeSts sts = new FakeSts();
        RunStorageCredentials broker = new RunStorageCredentials(settings(4, 1000, Duration.ofSeconds(1), 0, 5), sts, null, clock(sts));
        CountDownLatch done = new CountDownLatch(1);
        AtomicReference<TemporaryCredentials> second = new AtomicReference<>();
        // La seconde demande part DANS la remise du premier résultat, six minutes plus tard à l'horloge : les 20 min
        // émises n'en couvrent plus 15. Avant le correctif, le premier vol était encore dans la table (retiré après
        // la remise) et la seconde demande recevait son résultat : cacheCoversTheRun rougissait ainsi sous charge.
        broker.credentials("t1", scope("a"), Duration.ofMinutes(10))
                .flatMap(first -> {
                    sts.now = sts.now.plus(Duration.ofMinutes(6));
                    return broker.credentials("t1", scope("a"), Duration.ofMinutes(10));
                })
                .subscribe(c -> {
                    second.set(c);
                    done.countDown();
                }, e -> done.countDown());
        assertThat(done.await(10, TimeUnit.SECONDS)).isTrue();
        assertThat(sts.calls.get()).as("14 min restantes < 15 : un nouvel appel, pas le vol déjà abouti").isEqualTo(2);
        assertThat(second.get()).isNotNull();
        assertThat(second.get().expiration()).isEqualTo(sts.now.plus(Duration.ofMinutes(20)));
    }

    @Test
    @DisplayName("cache : réutilisé seulement s'il couvre la durée du run plus la marge ; sinon un nouvel appel")
    void cacheCoversTheRun() {
        FakeSts sts = new FakeSts();
        RunStorageCredentials broker = new RunStorageCredentials(settings(4, 1000, Duration.ofSeconds(1), 0, 5), sts, null, clock(sts));
        // run de 10 min + marge 5 = 15 min exigées ; 20 min demandées (une marge de plus pour la réutilisation).
        broker.credentials("t1", scope("a"), Duration.ofMinutes(10)).block();
        sts.now = sts.now.plus(Duration.ofMinutes(4));
        broker.credentials("t1", scope("a"), Duration.ofMinutes(10)).block();
        assertThat(sts.calls.get()).as("16 min restantes ≥ 15 : le cache").isEqualTo(1);
        sts.now = sts.now.plus(Duration.ofMinutes(2));
        broker.credentials("t1", scope("a"), Duration.ofMinutes(10)).block();
        assertThat(sts.calls.get()).as("14 min restantes < 15 : un nouvel appel").isEqualTo(2);
        broker.credentials("t1", scope("a"), Duration.ofMinutes(1)).block();
        assertThat(sts.calls.get()).isEqualTo(2);
        broker.credentials("t2", scope("a"), Duration.ofMinutes(1)).block();
        assertThat(sts.calls.get()).as("autre locataire, autre entrée").isEqualTo(3);
    }

    @Test
    @DisplayName("revue du 2026-11-01 : l'audience (fiable / infrastructure non fiable) est dans la clé du cache")
    void untrustedAudiencesNeverShareCredentials() {
        FakeSts sts = new FakeSts();
        RunStorageCredentials broker = new RunStorageCredentials(settings(4, 1000, Duration.ofSeconds(1), 0, 5), sts, null, clock(sts));
        TemporaryCredentials trusted = broker.credentials("t1", RunStorageCredentials.PLATFORM_AUDIENCE, scope("a"), Duration.ofMinutes(1)).block();
        TemporaryCredentials untrustedA = broker.credentials("t1", "untrusted:infra-a", scope("a"), Duration.ofMinutes(1)).block();
        TemporaryCredentials untrustedB = broker.credentials("t1", "untrusted:infra-b", scope("a"), Duration.ofMinutes(1)).block();
        assertThat(sts.calls.get()).isEqualTo(3);
        assertThat(untrustedA.accessKeyId()).isNotEqualTo(trusted.accessKeyId()).isNotEqualTo(untrustedB.accessKeyId());
        assertThat(broker.credentials("t1", scope("a"), Duration.ofMinutes(1)).block().accessKeyId())
                .as("même audience : le cache").isEqualTo(trusted.accessKeyId());
        assertThat(sts.calls.get()).isEqualTo(3);
    }

    @Test
    @DisplayName("portée hors du stockage du STS ou trop grande : refus SANS appel ; coupé : DISABLED")
    void refusedBeforeAnyCall() {
        FakeSts sts = new FakeSts();
        RunStorageCredentials broker = new RunStorageCredentials(settings(4, 1000, Duration.ofSeconds(1), 0, 5), sts, null, clock(sts));
        assertThatThrownBy(() -> broker.credentials("t1", RunStorageScope.of("http://elsewhere:9000",
                List.of(RunStorageScope.Grant.readObject("t1-libraries", "a"))), Duration.ofMinutes(1)).block())
                .hasMessageContaining("NOT_ON_PLATFORM_STORE");
        assertThatThrownBy(() -> broker.credentials("t1", RunStorageScope.of(EP,
                List.of(RunStorageScope.Grant.readObject("t1-libraries", "x".repeat(800)))), Duration.ofMinutes(1)).block())
                .as("une clé trop longue n'est même pas accordable").isInstanceOf(IllegalArgumentException.class);
        List<RunStorageScope.Grant> uuids = new java.util.ArrayList<>();
        for (int i = 0; i < 40; i++) {
            uuids.add(RunStorageScope.Grant.readObject("t1-libraries", java.util.UUID.randomUUID().toString()));
        }
        assertThatThrownBy(() -> broker.credentials("t1", RunStorageScope.of(EP, uuids), Duration.ofMinutes(1)).block())
                .as("40 bibliothèques UUID : ni 2048 octets, ni préfixe commun").hasMessageContaining("SCOPE_TOO_LARGE");
        assertThat(sts.calls.get()).isZero();
        assertThatThrownBy(() -> RunStorageCredentials.disabled().credentials("t1", scope("a"), Duration.ZERO).block())
                .hasMessageContaining("DISABLED");
        assertThat(RunStorageCredentials.disabled().enabled()).isFalse();
    }

    @Test
    @DisplayName("la durée demandée : celle du run plus la marge, bornée à [900 s, max-duration]")
    void requestedDuration() {
        RunStorageCredentials broker = new RunStorageCredentials(settings(1, 1, Duration.ofSeconds(1), 0, 1), new FakeSts(), null, null);
        assertThat(broker.requestedSeconds(Duration.ofSeconds(10))).isEqualTo(900);
        assertThat(broker.requestedSeconds(Duration.ofMinutes(30))).isEqualTo(1800);
        assertThat(broker.requestedSeconds(Duration.ofHours(30))).isEqualTo(3600);
        assertThat(RunStorageCredentials.sessionName("graal-admin", "k")).matches("graal-graal-admin-[0-9a-f]{12}");
        assertThat(RunStorageCredentials.sessionName("x".repeat(200), "k")).hasSizeLessThanOrEqualTo(64);
        assertThat(Mono.just(1).block()).isEqualTo(1);
    }
}
