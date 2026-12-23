// SPDX-License-Identifier: Apache-2.0
package graal.systems.system.adapter;

import graal.systems.system.PlannedJob;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.util.Optional;
import java.util.function.Function;

/** The due times of scheduled jobs (R2.3, ADR 0018): {@code s_system.job_schedule}. */
public interface JobScheduleRepositoryAdapter {

    /** Creates or replaces the due time of a job (creation, or PATCH of its {@code schedule}). */
    Mono<Void> save(PlannedJob planned);

    /** Removes the due time of a job (job deleted, or whose {@code schedule} is no longer a cron). */
    Mono<Void> delete(String tenantId, String jobId);

    Mono<PlannedJob> find(String tenantId, String jobId);

    /**
     * RESERVES at most {@code limit} due times that are due at {@code now}, in ONE transaction:
     * {@code SELECT … FOR UPDATE SKIP LOCKED}, then {@code next_fire_at} advanced to {@code next(row)}
     * (or the row deleted if empty). Two concurrent schedulers never receive the same
     * due time: the second skips the rows the first has locked, and finds them advanced.
     *
     * @return the reserved due times, with the {@code nextFireAt} value that was DUE
     */
    Flux<PlannedJob> claimDue(Instant now, int limit, Function<PlannedJob, Optional<Instant>> next);
}
