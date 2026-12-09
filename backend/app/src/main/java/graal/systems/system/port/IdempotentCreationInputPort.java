package graal.systems.system.port;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Tenant;
import graal.systems.system.IdempotentCreation;
import reactor.core.publisher.Mono;

import java.util.function.Function;

/**
 * Les créations IDEMPOTENTES ({@code Idempotency-Key}) : réserver la clé AVANT de créer, créer sous un identifiant
 * attribué d'avance, et rendre la ressource déjà créée à tout rejeu. Voir {@link graal.systems.system.IdempotencyKeys}.
 */
public interface IdempotentCreationInputPort {

    /**
     * @param principal   l'appelant (la clé est à lui : deux appelants peuvent choisir la même clé sans se voir)
     * @param operation   l'opération du contrat ({@code createRunForJob}, {@code createJobForProject})
     * @param fingerprint ce que la clé désigne ; une clé déjà réservée pour une autre empreinte : 409
     *                    {@code IDEMPOTENCY_KEY_REUSED}
     * @param create      crée la ressource sous l'identifiant reçu (posé aussi dans le contexte Reactor,
     *                    {@link IdempotentCreation#ID_KEY}) ; vide = la cible n'existe pas
     * @param find        relit une ressource par son identifiant, droits compris ; vide = elle n'existe pas (ou plus)
     */
    <T> Mono<IdempotentCreation.Outcome<T>> execute(Tenant tenant, String principal, String operation, String key,
                                                    String fingerprint, Function<String, Mono<T>> create,
                                                    Function<String, Mono<T>> find);
}
