/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */
package graal.systems.system.scheduler.k8s;

import graal.systems.core.Tenant;
import graal.systems.system.Job;
import graal.systems.system.JobRun;
import graal.systems.system.SqoopCommand;
import graal.systems.system.SqoopOptions;
import graal.systems.system.adapter.JobRepositoryAdapter;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.util.Comparator;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Incremental Sqoop (ADR 0105, lot H7): the last value of an {@code --incremental} import without an explicit
 * {@code --last-value}. The facade ({@code sqoop.facade.py.ftl}) publishes {@code last_value} in {@code
 * GRAAL_RUN_RESULTS};
 * graal-api stores it in {@code run.metadata.results} ({@code EventManager.copyResults}) and re-reads it here,
 * at the next launch, from the job's LAST successful run. No successful run, or no {@code last_value}: nothing
 * (the facade imports everything and says so in the log). A malformed value is dropped (WARN), never passed as
 * is: it comes from a run.
 */
@Slf4j
@Component
public class SqoopIncremental {

    /** The key of the templates' model ({@code sqoop.run.sh.ftl}). */
    public static final String MODEL = "sqoopLastValue";
    /** The states of a successful run. */
    static final Set<String> SUCCEEDED = Set.of("complete", "completed", "succeeded");

    private final JobRepositoryAdapter jobRepositoryAdapter;

    public SqoopIncremental(JobRepositoryAdapter jobRepositoryAdapter) {
        this.jobRepositoryAdapter = jobRepositoryAdapter;
    }

    /** The last value to pass as {@code --last-value}, or empty. */
    public Mono<Optional<String>> lastValue(Tenant tenant, Job job) {
        if (!(job.getOptions() instanceof SqoopOptions options) || options.getCommand() == null
                || !SqoopCommand.needsLastValue(SqoopCommand.parse(options.getCommand()))) {
            return Mono.just(Optional.empty());
        }
        return this.jobRepositoryAdapter.findRunsByJobId(tenant, job)
                .filter(run -> run.getStatus() != null && SUCCEEDED.contains(run.getStatus().toLowerCase()))
                .filter(run -> lastValueOf(run) != null)
                .sort(Comparator.comparing(SqoopIncremental::when).reversed())
                .next()
                .map(run -> Optional.ofNullable(accepted(job, run, lastValueOf(run))))
                .defaultIfEmpty(Optional.empty());
    }

    /** {@code results.last_value} of a run, or {@code null}. */
    static String lastValueOf(JobRun run) {
        if (run.getMetadata() == null) {
            return null;
        }
        Object results = run.getMetadata().any().get("results");
        if (!(results instanceof Map<?, ?> map)) {
            return null;
        }
        Object value = map.get("last_value");
        return value == null ? null : String.valueOf(value);
    }

    /** The form that {@code SqoopCommand} requires of an explicit {@code --last-value}; otherwise {@code null}. */
    static String accepted(Job job, JobRun run, String value) {
        if (value.isEmpty() || value.length() > 256 || value.chars().anyMatch(Character::isISOControl)) {
            log.warn("Incremental Sqoop: last_value of run {} of job {} malformed, ignored (everything will be imported)",
                    run.getId(), job.getId());
            return null;
        }
        return value;
    }

    private static Instant when(JobRun run) {
        Instant at = run.getStartedAt() != null ? run.getStartedAt() : run.getCreated();
        return at == null ? Instant.EPOCH : at;
    }
}
