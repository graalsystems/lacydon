// SPDX-License-Identifier: Apache-2.0
package graal.systems.system.adapter;

import graal.systems.system.PlannedJob;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.util.Optional;
import java.util.function.Function;

/** Les échéances des jobs planifiés (R2.3, ADR 0018) : {@code s_system.job_schedule}. */
public interface JobScheduleRepositoryAdapter {

    /** Crée ou remplace l'échéance d'un job (création, ou PATCH de son {@code schedule}). */
    Mono<Void> save(PlannedJob planned);

    /** Retire l'échéance d'un job (job supprimé, ou dont le {@code schedule} n'est plus un cron). */
    Mono<Void> delete(String tenantId, String jobId);

    Mono<PlannedJob> find(String tenantId, String jobId);

    /**
     * RÉSERVE au plus {@code limit} échéances dues à {@code now}, dans UNE transaction :
     * {@code SELECT … FOR UPDATE SKIP LOCKED}, puis {@code next_fire_at} avancé à {@code next(ligne)}
     * (ou la ligne supprimée si vide). Deux planificateurs concurrents ne reçoivent jamais la même
     * échéance : le second saute les lignes que le premier a verrouillées, et les retrouve avancées.
     *
     * @return les échéances réservées, avec la valeur {@code nextFireAt} qui était DUE
     */
    Flux<PlannedJob> claimDue(Instant now, int limit, Function<PlannedJob, Optional<Instant>> next);
}
