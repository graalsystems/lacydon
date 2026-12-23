package graal.systems.system.domain;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Error;
import graal.systems.core.FeatureDisabledException;
import graal.systems.core.InternalException;
import graal.systems.core.ServiceUnavailableException;
import graal.systems.system.DatabaseMigrationOptions;
import graal.systems.system.Job;
import graal.systems.system.SparkOptions;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** {@code graal.runs.*}: bounded type (contract discriminant), outcome of a launch, duration and wait. */
class RunMetricsTest {

    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
    private final RunMetrics metrics = new RunMetrics(this.registry);

    private static Job job(graal.systems.system.Options options) {
        Job job = new Job();
        job.setOptions(options);
        return job;
    }

    private double launched(String type, String outcome) {
        var counter = this.registry.find("graal.runs.launched").tag("type", type).tag("outcome", outcome).counter();
        return counter == null ? 0 : counter.count();
    }

    @Test
    @DisplayName("the type of a job is the contract discriminator (spark, database-migration), 'unknown' without options")
    void typeIsTheContractDiscriminant() {
        assertThat(RunMetrics.type(job(new SparkOptions()))).isEqualTo("spark");
        assertThat(RunMetrics.type(job(new DatabaseMigrationOptions()))).isEqualTo("database-migration");
        assertThat(RunMetrics.type(job(null))).isEqualTo("unknown");
        assertThat(RunMetrics.type(null)).isEqualTo("unknown");
    }

    @Test
    @DisplayName("outcome: explicit refusal = rejected (including a disabled feature); unreachable service and outage = error")
    void outcomeOfAnError() {
        assertThat(RunMetrics.outcomeOf(new InternalException(new Error()))).isEqualTo("rejected");
        assertThat(RunMetrics.outcomeOf(new FeatureDisabledException("job.sql"))).isEqualTo("rejected");
        assertThat(RunMetrics.outcomeOf(new ServiceUnavailableException("mlflow"))).isEqualTo("error");
        assertThat(RunMetrics.outcomeOf(new IllegalStateException("outage"))).isEqualTo("error");
    }

    @Test
    @DisplayName("a launch is counted ONCE: scheduled, rejected (empty or refusal), error; the type read at the end")
    void launchesAreCountedOnce() {
        String[] type = {"unknown"};
        Mono<String> scheduled = Mono.fromSupplier(() -> {
            type[0] = "spark";
            return "run";
        });
        this.metrics.countLaunch(() -> type[0], scheduled).block();
        this.metrics.countLaunch(() -> "python", Mono.empty()).block();
        assertThatThrownBy(() -> this.metrics.countLaunch(() -> "python", Mono.error(new InternalException(new Error()))).block());
        assertThatThrownBy(() -> this.metrics.countLaunch(() -> "python", Mono.error(new IllegalStateException("x"))).block());

        assertThat(launched("spark", "scheduled")).isEqualTo(1);
        assertThat(launched("python", "rejected")).isEqualTo(2);
        assertThat(launched("python", "error")).isEqualTo(1);
        assertThat(launched("unknown", "scheduled")).isZero();
    }

    @Test
    @DisplayName("end: counter, duration (creation → end) and wait (creation → started); without started, no wait")
    void finishedRecordsDurationAndQueue() {
        Instant created = Instant.parse("2026-10-19T10:00:00Z");
        this.metrics.finished("spark", "complete", created, created.plusSeconds(90), created.plusSeconds(600));
        this.metrics.finished("spark", "killed", created, null, created.plusSeconds(30));

        assertThat(this.registry.get("graal.runs.finished").tag("status", "complete").counter().count()).isEqualTo(1);
        assertThat(this.registry.get("graal.runs.duration").tag("status", "complete").timer().totalTime(TimeUnit.SECONDS)).isEqualTo(600);
        assertThat(this.registry.get("graal.runs.queue").tag("status", "complete").timer().totalTime(TimeUnit.SECONDS)).isEqualTo(90);
        assertThat(this.registry.get("graal.runs.duration").tag("status", "killed").timer().totalTime(TimeUnit.SECONDS)).isEqualTo(30);
        assertThat(this.registry.find("graal.runs.queue").tag("status", "killed").timer()).isNull();
    }
}
