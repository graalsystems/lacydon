package graal.systems.system.adapter;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.util.Optional;

/**
 * Jusqu'où une ressource qui DURE (endpoint, espace de travail en marche, flux et entrepôt gérés) a été
 * facturée ({@code s_system.usage_period}, 2026-10-26). Chaque période se clôt à l'arrêt, à la suppression
 * et à chaque changement de mois ; la réservation d'une période est atomique.
 */
public interface UsagePeriodRepositoryAdapter {

    /**
     * Réserve la facturation de la ressource jusqu'à {@code until}, en UNE instruction. Rend :
     * <ul>
     *   <li>vide : déjà facturée jusqu'à {@code until} ou au-delà (un autre l'a fait) — rien à écrire ;</li>
     *   <li>{@code Optional.empty()} : première réservation — la période part du début de la ressource ;</li>
     *   <li>{@code Optional.of(t)} : la période part de {@code t} (fin de la précédente), ou du début de la
     *       marche s'il est postérieur.</li>
     * </ul>
     */
    Mono<Optional<Instant>> claim(String tenantId, String kind, String resourceId, Instant until);

    /**
     * Les ressources de TOUS les locataires qui tournaient avant {@code boundary} et ne sont pas encore
     * facturées jusqu'à elle : endpoints, espaces non arrêtés, flux et entrepôts {@code managed}.
     */
    Flux<OpenResource> findOpenResources(Instant boundary);

    /** Une ressource à clore ; {@code projectId} peut être nul. */
    record OpenResource(String kind, String tenantId, String resourceId, String projectId) {
    }
}
