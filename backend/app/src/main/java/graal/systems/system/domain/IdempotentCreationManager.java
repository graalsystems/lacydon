package graal.systems.system.domain;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Tenant;
import graal.systems.core.date.InstantFactory;
import graal.systems.system.IdempotencyKeys;
import graal.systems.system.IdempotentCreation;
import graal.systems.system.IdempotentCreation.Claim;
import graal.systems.system.IdempotentCreation.Outcome;
import graal.systems.system.StandardErrorCodes;
import graal.systems.system.adapter.IdempotencyRepositoryAdapter;
import graal.systems.system.port.IdempotentCreationInputPort;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import java.util.function.Function;

/**
 * Idempotent creations: <strong>reserve, then create, then read back on replay</strong>.
 *
 * <ol>
 *   <li><b>Reserve</b>: a row (tenant, caller, operation, key) with the id the resource WILL HAVE,
 *       drawn in advance. The insert is atomic: of two simultaneous requests, only one reserves.
 *       This is what
 *       avoids a second launch — the reservation precedes every side effect (Kubernetes object, quota,
 *       usage).</li>
 *   <li><b>Create</b> under this id ({@link IdempotentCreation#ID_KEY}). If the creation fails and has left
 *       nothing, the reservation is released (the key becomes usable again); if the resource exists despite
 *       the error, the reservation stays.</li>
 *   <li><b>Replay</b>: the key is already reserved. Same fingerprint and resource present: it is returned,
 *     nothing is
 *       created — including if the original response was lost, or if the client hung up before its end. Resource
 *       absent and recent reservation: the first request is still running, {@code InProgress}. Absent and
 *       reservation older than {@link #IN_FLIGHT}: abandoned (process stopped, run deleted), it is
 *       resumed under a new id.</li>
 * </ol>
 * Reservations older than {@link IdempotencyKeys#RETENTION} are removed on each reservation of the
 * tenant (best effort: a failure of the cleanup refuses nothing).
 */
@Slf4j
@Service
public class IdempotentCreationManager implements IdempotentCreationInputPort {

    /** Beyond that, a reservation without a resource is no longer "in progress": its request is lost. */
    static final Duration IN_FLIGHT = Duration.ofMinutes(2);
    static final int RETRY_AFTER_SECONDS = 2;
    /** Retries against a race (reservation taken over or removed between two reads). */
    static final int ATTEMPTS = 4;

    private final IdempotencyRepositoryAdapter repository;
    private final InstantFactory instantFactory;

    @Autowired
    public IdempotentCreationManager(IdempotencyRepositoryAdapter repository, InstantFactory instantFactory) {
        this.repository = repository;
        this.instantFactory = instantFactory;
    }

    @Override
    public <T> Mono<Outcome<T>> execute(Tenant tenant, String principal, String operation, String key,
                                        String fingerprint, Function<String, Mono<T>> create,
                                        Function<String, Mono<T>> find) {
        return attempt(tenant.getId(), principal, operation, key, fingerprint, create, find, 1);
    }

    private <T> Mono<Outcome<T>> attempt(String tenantId, String principal, String operation, String key,
                                         String fingerprint, Function<String, Mono<T>> create,
                                         Function<String, Mono<T>> find, int round) {
        if (round > ATTEMPTS) {
            // Race lost four times in a row: a cold replay will be able to say better.
            return Mono.just(new Outcome.InProgress<>(RETRY_AFTER_SECONDS));
        }
        Instant now = this.instantFactory.now();
        Claim mine = new Claim(tenantId, principal, operation, key, fingerprint, UUID.randomUUID().toString(), now);
        return this.repository.purgeBefore(tenantId, now.minus(IdempotencyKeys.RETENTION))
                .onErrorResume(e -> {
                    log.warn("Idempotency-Key: cleanup of expired reservations impossible ({})", e.toString());
                    return Mono.empty();
                })
                .then(this.repository.claim(mine))
                .flatMap(claimed -> claimed
                        ? creating(mine, create, find)
                        : replaying(mine, create, find, round, now));
    }

    private <T> Mono<Outcome<T>> replaying(Claim mine, Function<String, Mono<T>> create, Function<String, Mono<T>> find,
                                           int round, Instant now) {
        return this.repository.find(mine.tenantId(), mine.principalId(), mine.operation(), mine.key())
                .flatMap(existing -> {
                    if (!existing.fingerprint().equals(mine.fingerprint())) {
                        return Mono.<Outcome<T>>error(StandardErrorCodes.IDEMPOTENCY_KEY_REUSED
                                .conflict("it designates another " + mine.operation() + " target"));
                    }
                    return find.apply(existing.resourceId())
                            .<Outcome<T>>map(Outcome.Replayed::new)
                            .switchIfEmpty(Mono.defer(() -> absent(existing, mine, create, find, round, now)));
                })
                // Reservation removed between the refused insert and the read: start again.
                .switchIfEmpty(Mono.defer(() -> attempt(mine.tenantId(), mine.principalId(), mine.operation(), mine.key(),
                        mine.fingerprint(), create, find, round + 1)));
    }

    /** Reserved, without a resource: in progress, or abandoned. */
    private <T> Mono<Outcome<T>> absent(Claim existing, Claim mine, Function<String, Mono<T>> create,
                                        Function<String, Mono<T>> find, int round, Instant now) {
        if (existing.created().isAfter(now.minus(IN_FLIGHT))) {
            return Mono.just(new Outcome.InProgress<>(RETRY_AFTER_SECONDS));
        }
        String fresh = UUID.randomUUID().toString();
        return this.repository.reclaim(existing, fresh, now)
                .flatMap(reclaimed -> reclaimed
                        ? creating(new Claim(existing.tenantId(), existing.principalId(), existing.operation(),
                        existing.key(), existing.fingerprint(), fresh, now), create, find)
                        : attempt(mine.tenantId(), mine.principalId(), mine.operation(), mine.key(), mine.fingerprint(),
                        create, find, round + 1));
    }

    private <T> Mono<Outcome<T>> creating(Claim claim, Function<String, Mono<T>> create, Function<String, Mono<T>> find) {
        return Mono.defer(() -> create.apply(claim.resourceId()))
                .contextWrite(context -> context.put(IdempotentCreation.ID_KEY, claim.resourceId()))
                .<Outcome<T>>map(Outcome.Created::new)
                // The target does not exist (404 from the handler): nothing was created, the key becomes free again.
                .switchIfEmpty(Mono.defer(() -> this.repository.release(claim).then(Mono.<Outcome<T>>empty())))
                .onErrorResume(error -> releaseUnlessCreated(claim, find).then(Mono.<Outcome<T>>error(error)));
    }

    /** A failed creation keeps its key only if the resource exists nonetheless (a replay will return it). */
    private <T> Mono<Void> releaseUnlessCreated(Claim claim, Function<String, Mono<T>> find) {
        return Mono.defer(() -> find.apply(claim.resourceId()))
                .map(found -> true)
                .onErrorReturn(false)
                .defaultIfEmpty(false)
                .flatMap(exists -> exists ? Mono.<Void>empty() : this.repository.release(claim))
                .onErrorResume(e -> {
                    log.warn("Idempotency-Key: reservation {} not released ({})", claim.key(), e.toString());
                    return Mono.empty();
                });
    }
}
