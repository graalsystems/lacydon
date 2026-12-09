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
 * Les créations idempotentes : <strong>réserver, puis créer, puis relire au rejeu</strong>.
 *
 * <ol>
 *   <li><b>Réserver</b> : une ligne (locataire, appelant, opération, clé) avec l'identifiant que la ressource AURA,
 *       tiré d'avance. L'insertion est atomique : de deux requêtes simultanées, une seule réserve. C'est ce qui
 *       évite un second lancement — la réservation précède tout effet de bord (objet Kubernetes, quota, usage).</li>
 *   <li><b>Créer</b> sous cet identifiant ({@link IdempotentCreation#ID_KEY}). Si la création échoue et n'a rien
 *       laissé, la réservation est libérée (la clé redevient utilisable) ; si la ressource existe malgré l'erreur,
 *       la réservation reste.</li>
 *   <li><b>Rejouer</b> : la clé est déjà réservée. Même empreinte et ressource présente : on la rend, rien n'est
 *       créé — y compris si la réponse d'origine s'est perdue, ou si le client a coupé avant sa fin. Ressource
 *       absente et réservation récente : la première requête s'exécute encore, {@code InProgress}. Absente et
 *       réservation vieille de plus de {@link #IN_FLIGHT} : abandonnée (arrêt du processus, run supprimé), elle est
 *       reprise sous un identifiant neuf.</li>
 * </ol>
 * Les réservations plus vieilles que {@link IdempotencyKeys#RETENTION} sont retirées à chaque réservation du
 * locataire (au mieux : une panne du ménage ne refuse rien).
 */
@Slf4j
@Service
public class IdempotentCreationManager implements IdempotentCreationInputPort {

    /** Au-delà, une réservation sans ressource n'est plus « en cours » : sa requête est perdue. */
    static final Duration IN_FLIGHT = Duration.ofMinutes(2);
    static final int RETRY_AFTER_SECONDS = 2;
    /** Reprises face à une course (réservation reprise ou retirée entre deux lectures). */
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
            // Course perdue quatre fois de suite : un rejeu à froid saura mieux dire.
            return Mono.just(new Outcome.InProgress<>(RETRY_AFTER_SECONDS));
        }
        Instant now = this.instantFactory.now();
        Claim mine = new Claim(tenantId, principal, operation, key, fingerprint, UUID.randomUUID().toString(), now);
        return this.repository.purgeBefore(tenantId, now.minus(IdempotencyKeys.RETENTION))
                .onErrorResume(e -> {
                    log.warn("Idempotency-Key : ménage des réservations expirées impossible ({})", e.toString());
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
                // Réservation retirée entre l'insertion refusée et la lecture : on recommence.
                .switchIfEmpty(Mono.defer(() -> attempt(mine.tenantId(), mine.principalId(), mine.operation(), mine.key(),
                        mine.fingerprint(), create, find, round + 1)));
    }

    /** Réservée, sans ressource : en cours, ou abandonnée. */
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
                // La cible n'existe pas (404 du handler) : rien n'a été créé, la clé redevient libre.
                .switchIfEmpty(Mono.defer(() -> this.repository.release(claim).then(Mono.<Outcome<T>>empty())))
                .onErrorResume(error -> releaseUnlessCreated(claim, find).then(Mono.<Outcome<T>>error(error)));
    }

    /** Une création en échec ne garde sa clé que si la ressource existe malgré tout (un rejeu la rendra). */
    private <T> Mono<Void> releaseUnlessCreated(Claim claim, Function<String, Mono<T>> find) {
        return Mono.defer(() -> find.apply(claim.resourceId()))
                .map(found -> true)
                .onErrorReturn(false)
                .defaultIfEmpty(false)
                .flatMap(exists -> exists ? Mono.<Void>empty() : this.repository.release(claim))
                .onErrorResume(e -> {
                    log.warn("Idempotency-Key : réservation {} non libérée ({})", claim.key(), e.toString());
                    return Mono.empty();
                });
    }
}
