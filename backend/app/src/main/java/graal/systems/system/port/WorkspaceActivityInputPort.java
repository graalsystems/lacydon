package graal.systems.system.port;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import reactor.core.publisher.Mono;

/**
 * L'activité d'un espace de travail (dette 58) : le relais la signale à chaque requête ou trame
 * relayée ; l'arrêt sur inactivité la lit.
 */
public interface WorkspaceActivityInputPort {

    /**
     * Signale une activité sur l'espace. Écrit au plus une fois par fenêtre et par espace (par
     * réplique) ; vide sans rien écrire sinon. L'appelant n'attend pas : une trace perdue retarde
     * au pire l'arrêt, elle n'arrête jamais un espace actif à tort plus d'une fenêtre trop tôt.
     */
    Mono<Void> touch(String tenantId, String workspaceId);

    /** Aucune trace (relais construit sans suivi, tests). */
    WorkspaceActivityInputPort NONE = (tenantId, workspaceId) -> Mono.empty();
}
