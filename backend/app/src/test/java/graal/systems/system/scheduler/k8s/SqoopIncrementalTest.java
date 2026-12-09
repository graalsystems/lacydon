package graal.systems.system.scheduler.k8s;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Metadata;
import graal.systems.core.Tenant;
import graal.systems.system.Job;
import graal.systems.system.JobRun;
import graal.systems.system.SqoopOptions;
import graal.systems.system.adapter.JobRepositoryAdapter;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;
import reactor.test.StepVerifier;

import java.time.Instant;
import java.util.Map;
import java.util.Optional;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Sqoop incrémental (ADR 0105, lot H7) : la dernière valeur vient du dernier run RÉUSSI du job, jamais d'un autre. */
class SqoopIncrementalTest {

    private static Job job(String command) {
        SqoopOptions o = new SqoopOptions();
        o.setCommand(command);
        Job job = new Job();
        job.setId("job-1");
        job.setOptions(o);
        return job;
    }

    private static JobRun run(String id, String status, Instant started, Object lastValue) {
        JobRun run = new JobRun();
        run.setId(id);
        run.setStatus(status);
        run.setStartedAt(started);
        if (lastValue != null) {
            Metadata m = new Metadata();
            m.set("results", Map.of("rows", 3, "last_value", lastValue));
            run.setMetadata(m);
        }
        return run;
    }

    private static final String INCREMENTAL = "import --table conso --hive-import --hive-table demo.conso --incremental append --check-column id";

    @Test
    @DisplayName("le dernier run réussi l'emporte ; un run en échec, plus récent, est ignoré")
    void lastSucceededRun() {
        JobRepositoryAdapter runs = mock(JobRepositoryAdapter.class);
        Instant t0 = Instant.parse("2026-10-28T00:00:00Z");
        when(runs.findRunsByJobId(any(), any())).thenReturn(Flux.just(
                run("r1", "complete", t0, 10),
                run("r2", "complete", t0.plusSeconds(3600), 42),
                run("r3", "failed", t0.plusSeconds(7200), 99),
                run("r4", "complete", t0.plusSeconds(10800), null)));
        StepVerifier.create(new SqoopIncremental(runs).lastValue(new Tenant(), job(INCREMENTAL)))
                .expectNext(Optional.of("42")).verifyComplete();
    }

    @Test
    @DisplayName("aucun run réussi, valeur hors forme : rien ; --last-value explicite ou import complet : la base n'est pas lue")
    void nothing() {
        JobRepositoryAdapter runs = mock(JobRepositoryAdapter.class);
        when(runs.findRunsByJobId(any(), any())).thenReturn(Flux.just(run("r1", "failed", Instant.now(), 5)));
        StepVerifier.create(new SqoopIncremental(runs).lastValue(new Tenant(), job(INCREMENTAL)))
                .expectNext(Optional.empty()).verifyComplete();
        when(runs.findRunsByJobId(any(), any())).thenReturn(Flux.just(run("r1", "complete", Instant.now(), "a\nb")));
        StepVerifier.create(new SqoopIncremental(runs).lastValue(new Tenant(), job(INCREMENTAL)))
                .expectNext(Optional.empty()).verifyComplete();

        JobRepositoryAdapter untouched = mock(JobRepositoryAdapter.class);
        StepVerifier.create(new SqoopIncremental(untouched).lastValue(new Tenant(), job(INCREMENTAL + " --last-value 7")))
                .expectNext(Optional.empty()).verifyComplete();
        StepVerifier.create(new SqoopIncremental(untouched).lastValue(new Tenant(), job("import --table conso --target-dir /tmp/x")))
                .expectNext(Optional.empty()).verifyComplete();
        verify(untouched, never()).findRunsByJobId(any(), any());
    }
}
