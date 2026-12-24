package graal.systems.system.domain;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.ConflictException;
import graal.systems.core.Tenant;
import graal.systems.core.date.InstantFactory;
import graal.systems.system.IdempotencyKeys;
import graal.systems.system.IdempotentCreation;
import graal.systems.system.IdempotentCreation.Claim;
import graal.systems.system.IdempotentCreation.Outcome;
import graal.systems.system.adapter.IdempotencyRepositoryAdapter;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Reserve, create, replay: the logic of idempotent creations, on an in-memory storage (the same
 * atomicity as PostgreSQL's primary key; the real storage is exercised by
 * {@code ComputeDelegationContextTest}).
 */
class IdempotentCreationManagerTest {

    static final String OP = "createRunForJob";

    /** A "resource": the id under which it was created. */
    record Created(String id) {
    }

    /** The in-memory storage: {@code putIfAbsent} provides the mutual exclusion of the primary key. */
    static class InMemory implements IdempotencyRepositoryAdapter {
        final Map<String, Claim> rows = new ConcurrentHashMap<>();

        static String id(String tenant, String principal, String operation, String key) {
            return tenant + "|" + principal + "|" + operation + "|" + key;
        }

        @Override
        public Mono<Boolean> claim(Claim c) {
            return Mono.fromSupplier(() -> this.rows.putIfAbsent(id(c.tenantId(), c.principalId(), c.operation(), c.key()), c) == null);
        }

        @Override
        public Mono<Claim> find(String tenantId, String principalId, String operation, String key) {
            return Mono.justOrEmpty(this.rows.get(id(tenantId, principalId, operation, key)));
        }

        @Override
        public Mono<Boolean> reclaim(Claim stale, String newResourceId, Instant now) {
            String id = id(stale.tenantId(), stale.principalId(), stale.operation(), stale.key());
            return Mono.fromSupplier(() -> this.rows.replace(id, stale,
                    new Claim(stale.tenantId(), stale.principalId(), stale.operation(), stale.key(), stale.fingerprint(), newResourceId, now)));
        }

        @Override
        public Mono<Void> release(Claim c) {
            return Mono.fromRunnable(() -> this.rows.computeIfPresent(id(c.tenantId(), c.principalId(), c.operation(), c.key()),
                    (k, v) -> v.resourceId().equals(c.resourceId()) ? null : v));
        }

        @Override
        public Mono<Long> purgeBefore(String tenantId, Instant cutoff) {
            return Mono.fromSupplier(() -> {
                long before = this.rows.size();
                this.rows.values().removeIf(v -> v.tenantId().equals(tenantId) && v.created().isBefore(cutoff));
                return before - this.rows.size();
            });
        }
    }

    final InMemory repository = new InMemory();
    final AtomicReference<Instant> clock = new AtomicReference<>(Instant.parse("2026-12-05T10:00:00Z"));
    final InstantFactory instants = this.clock::get;
    final Map<String, Created> store = new ConcurrentHashMap<>();
    final AtomicInteger creations = new AtomicInteger();
    Tenant tenant;
    IdempotentCreationManager manager;

    @BeforeEach
    void setUp() {
        this.tenant = new Tenant();
        this.tenant.setId("t1");
        this.manager = new IdempotentCreationManager(this.repository, this.instants);
    }

    /** Creates under the id read from the Reactor CONTEXT, like JobManager. */
    Mono<Created> create() {
        return Mono.deferContextual(context -> {
            String id = IdempotentCreation.idFrom(context);
            this.creations.incrementAndGet();
            Created created = new Created(id);
            this.store.put(id, created);
            return Mono.just(created);
        });
    }

    Mono<Outcome<Created>> run(String principal, String key, String fingerprint) {
        return this.manager.execute(this.tenant, principal, OP, key, fingerprint, id -> create(), id -> Mono.justOrEmpty(this.store.get(id)));
    }

    @Test
    @DisplayName("first request: created, under the reserved id; replay: the same resource, nothing created")
    void aReplayReturnsTheSameResource() {
        Outcome<Created> first = run("agent", "k1", "job-1").block();
        assertThat(first).isInstanceOf(Outcome.Created.class);
        String id = ((Outcome.Created<Created>) first).value().id();
        assertThat(this.repository.rows.values()).singleElement().satisfies(c -> assertThat(c.resourceId()).isEqualTo(id));

        Outcome<Created> replay = run("agent", "k1", "job-1").block();
        assertThat(replay).isInstanceOfSatisfying(Outcome.Replayed.class, r -> assertThat(((Created) r.value()).id()).isEqualTo(id));
        assertThat(this.creations).hasValue(1);
    }

    @Test
    @DisplayName("same key, other target: 409 IDEMPOTENCY_KEY_REUSED, nothing created")
    void theSameKeyForAnotherTargetIsRefused() {
        run("agent", "k1", "job-1").block();
        StepVerifier.create(run("agent", "k1", "job-2"))
                .expectErrorSatisfies(e -> {
                    assertThat(e).isInstanceOf(ConflictException.class);
                    assertThat(((ConflictException) e).getError().getCode()).isEqualTo("IDEMPOTENCY_KEY_REUSED");
                })
                .verify();
        assertThat(this.creations).hasValue(1);
    }

    @Test
    @DisplayName("the key belongs to its caller: two principals, or two operations, with the same key each create their own")
    void theKeyBelongsToItsCaller() {
        run("agent-a", "k1", "job-1").block();
        run("agent-b", "k1", "job-1").block();
        this.manager.execute(this.tenant, "agent-a", "createJobForProject", "k1", "job-1", id -> create(), id -> Mono.justOrEmpty(this.store.get(id))).block();
        assertThat(this.creations).hasValue(3);
    }

    @Test
    @DisplayName("32 simultaneous requests with the same key: ONE creation, the others replay or wait")
    void concurrentRequestsCreateOnce() throws Exception {
        java.util.List<Outcome<Created>> outcomes = java.util.Collections.synchronizedList(new java.util.ArrayList<>());
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(16);
        java.util.concurrent.CountDownLatch start = new java.util.concurrent.CountDownLatch(1);
        for (int i = 0; i < 32; i++) {
            pool.submit(() -> {
                start.await();
                outcomes.add(run("agent", "k-race", "job-1").block());
                return null;
            });
        }
        start.countDown();
        pool.shutdown();
        assertThat(pool.awaitTermination(10, java.util.concurrent.TimeUnit.SECONDS)).isTrue();

        assertThat(this.creations).hasValue(1);
        assertThat(outcomes).filteredOn(o -> o instanceof Outcome.Created).hasSize(1);
        assertThat(outcomes).allSatisfy(o -> assertThat(o).isInstanceOfAny(Outcome.Created.class, Outcome.Replayed.class, Outcome.InProgress.class));
    }

    @Test
    @DisplayName("reserved without a resource and recent: 'in progress' (Retry-After), nothing created")
    void aRecentReservationWithoutResourceIsInProgress() {
        this.repository.claim(new Claim("t1", "agent", OP, "k1", "job-1", "res-1", this.clock.get())).block();
        this.clock.set(this.clock.get().plusSeconds(30));

        Outcome<Created> outcome = run("agent", "k1", "job-1").block();

        assertThat(outcome).isInstanceOfSatisfying(Outcome.InProgress.class, p -> assertThat(p.retryAfterSeconds()).isPositive());
        assertThat(this.creations).hasValue(0);
    }

    @Test
    @DisplayName("reserved without a resource for more than 2 minutes: abandoned, resumed under a new id")
    void anAbandonedReservationIsReclaimed() {
        this.repository.claim(new Claim("t1", "agent", OP, "k1", "job-1", "res-lost", this.clock.get())).block();
        this.clock.set(this.clock.get().plus(IdempotentCreationManager.IN_FLIGHT).plusSeconds(1));

        Outcome<Created> outcome = run("agent", "k1", "job-1").block();

        assertThat(outcome).isInstanceOf(Outcome.Created.class);
        String id = ((Outcome.Created<Created>) outcome).value().id();
        assertThat(id).isNotEqualTo("res-lost");
        assertThat(this.repository.rows.values()).singleElement().satisfies(c -> assertThat(c.resourceId()).isEqualTo(id));
    }

    @Test
    @DisplayName("a failed creation releases the key: the replay creates")
    void aFailedCreationReleasesTheKey() {
        StepVerifier.create(this.manager.execute(this.tenant, "agent", OP, "k1", "job-1",
                        id -> Mono.<Created>error(new IllegalStateException("QUOTA_EXCEEDED")), id -> Mono.justOrEmpty(this.store.get(id))))
                .expectErrorMessage("QUOTA_EXCEEDED").verify();
        assertThat(this.repository.rows).isEmpty();

        assertThat(run("agent", "k1", "job-1").block()).isInstanceOf(Outcome.Created.class);
        assertThat(this.creations).hasValue(1);
    }

    @Test
    @DisplayName("an error AFTER the resource is written keeps the key: the replay returns the resource, it does not create a second one")
    void anErrorAfterTheWriteKeepsTheKey() {
        StepVerifier.create(this.manager.execute(this.tenant, "agent", OP, "k1", "job-1",
                        id -> Mono.deferContextual(context -> {
                            this.store.put(IdempotentCreation.idFrom(context), new Created(IdempotentCreation.idFrom(context)));
                            return Mono.<Created>error(new IllegalStateException("response lost"));
                        }), id -> Mono.justOrEmpty(this.store.get(id))))
                .expectErrorMessage("response lost").verify();

        assertThat(run("agent", "k1", "job-1").block()).isInstanceOf(Outcome.Replayed.class);
        assertThat(this.creations).hasValue(0);
    }

    @Test
    @DisplayName("nonexistent target (empty creation, the handler answers 404): the key is released")
    void anEmptyCreationReleasesTheKey() {
        Outcome<Created> outcome = this.manager.execute(this.tenant, "agent", OP, "k1", "job-x",
                id -> Mono.<Created>empty(), id -> Mono.justOrEmpty(this.store.get(id))).block();
        assertThat(outcome).isNull();
        assertThat(this.repository.rows).isEmpty();
    }

    @Test
    @DisplayName("after 24 hours the key no longer exists: it designates a new creation (and the cleanup removes it)")
    void aKeyExpiresAfterTheRetention() {
        run("agent", "k1", "job-1").block();
        this.clock.set(this.clock.get().plus(IdempotencyKeys.RETENTION).plusSeconds(1));

        assertThat(run("agent", "k1", "job-1").block()).isInstanceOf(Outcome.Created.class);
        assertThat(this.creations).hasValue(2);
        assertThat(this.repository.rows).hasSize(1);
    }

    @Test
    @DisplayName("just before 24 hours the key still replays")
    void aKeyStillReplaysJustBeforeTheRetention() {
        run("agent", "k1", "job-1").block();
        this.clock.set(this.clock.get().plus(IdempotencyKeys.RETENTION).minusSeconds(60));

        assertThat(run("agent", "k1", "job-1").block()).isInstanceOf(Outcome.Replayed.class);
        assertThat(this.creations).hasValue(1);
    }

    @Test
    @DisplayName("a resource deleted since (key more than 2 minutes old): the key is taken over, not replayed into the void")
    void aDeletedResourceIsRecreatedUnderANewId() {
        Outcome<Created> first = run("agent", "k1", "job-1").block();
        String id = ((Outcome.Created<Created>) first).value().id();
        this.store.remove(id);
        this.clock.set(this.clock.get().plus(Duration.ofMinutes(5)));

        Outcome<Created> again = run("agent", "k1", "job-1").block();

        assertThat(again).isInstanceOf(Outcome.Created.class);
        assertThat(((Outcome.Created<Created>) again).value().id()).isNotEqualTo(id);
    }
}
