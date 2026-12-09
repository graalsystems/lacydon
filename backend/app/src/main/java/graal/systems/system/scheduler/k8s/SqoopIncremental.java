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
 * Sqoop incrémental (ADR 0105, lot H7) : la dernière valeur d'un import {@code --incremental} sans {@code --last-value}
 * explicite. La façade ({@code sqoop.facade.py.ftl}) publie {@code last_value} dans {@code GRAAL_RUN_RESULTS} ; graal-api
 * la range dans {@code run.metadata.results} ({@code EventManager.copyResults}) et la relit ici, au lancement suivant,
 * depuis le DERNIER run réussi du job. Aucun run réussi, ou aucun {@code last_value} : rien (la façade importe tout et le
 * dit dans le journal). Une valeur hors forme est écartée (WARN), jamais passée telle quelle : elle vient d'un run.
 */
@Slf4j
@Component
public class SqoopIncremental {

    /** La clé du modèle des gabarits ({@code sqoop.run.sh.ftl}). */
    public static final String MODEL = "sqoopLastValue";
    /** Les états d'un run réussi. */
    static final Set<String> SUCCEEDED = Set.of("complete", "completed", "succeeded");

    private final JobRepositoryAdapter jobRepositoryAdapter;

    public SqoopIncremental(JobRepositoryAdapter jobRepositoryAdapter) {
        this.jobRepositoryAdapter = jobRepositoryAdapter;
    }

    /** La dernière valeur à passer en {@code --last-value}, ou vide. */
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

    /** {@code results.last_value} d'un run, ou {@code null}. */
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

    /** La forme que {@code SqoopCommand} exige d'un {@code --last-value} explicite ; sinon {@code null}. */
    static String accepted(Job job, JobRun run, String value) {
        if (value.isEmpty() || value.length() > 256 || value.chars().anyMatch(Character::isISOControl)) {
            log.warn("Sqoop incrémental : last_value du run {} du job {} hors forme, ignorée (tout sera importé)",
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
