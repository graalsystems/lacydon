package graal.systems.system.scheduler.k8s;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Tenant;
import graal.systems.system.Job;
import graal.systems.system.JobRun;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** F9.8 (ADR 0053) : les variables OTEL_* d'un run. */
class RunTelemetryTest {

    private static Tenant tenant() {
        Tenant tenant = new Tenant();
        tenant.setId("acme");
        return tenant;
    }

    private static Job job() {
        Job job = new Job();
        job.setId("j1");
        job.setProjectId("p1");
        return job;
    }

    private static JobRun run() {
        JobRun run = new JobRun();
        run.setId("r1");
        return run;
    }

    @Test
    @DisplayName("sans collecteur des runs : exportateurs à none, attributs et traceparent posés")
    void withoutCollector() {
        Map<String, String> env = RunTelemetry.env(tenant(), job(), run(), "python", List.of(),
                "00-0af7651916cd43dd8448eb211c80319c-b7ad6b7169203331-01", "");
        assertThat(env).containsEntry("OTEL_SERVICE_NAME", "graal-run-python")
                .containsEntry("OTEL_RESOURCE_ATTRIBUTES", "service.namespace=graal,graal.tenant.id=acme,graal.project.id=p1,graal.job.id=j1,graal.run.id=r1")
                .containsEntry("TRACEPARENT", "00-0af7651916cd43dd8448eb211c80319c-b7ad6b7169203331-01")
                .containsEntry("OTEL_TRACES_EXPORTER", "none")
                .doesNotContainKey("OTEL_EXPORTER_OTLP_ENDPOINT");
    }

    @Test
    @DisplayName("avec collecteur : son adresse ; une clé de l'utilisateur gagne ; une valeur hors format est omise")
    void withCollectorAndUserOverride() {
        Job job = job();
        job.setProjectId("p,1=x");
        Map<String, String> env = RunTelemetry.env(tenant(), job, run(), "spark", List.of("OTEL_SERVICE_NAME"), null, "http://otel.observability:4318");
        assertThat(env).containsEntry("OTEL_EXPORTER_OTLP_ENDPOINT", "http://otel.observability:4318")
                .doesNotContainKeys("OTEL_SERVICE_NAME", "TRACEPARENT", "OTEL_TRACES_EXPORTER");
        assertThat(env.get("OTEL_RESOURCE_ATTRIBUTES")).doesNotContain("graal.project.id");
    }

    @org.junit.jupiter.api.Test
    @org.junit.jupiter.api.DisplayName("cluster du locataire (contre-revue du 2026-10-24, I) : sans endpoint OTLP interne, exporteurs coupés, attributs gardés")
    void anUntrustedClusterGetsNoInternalExporter() {
        java.util.Map<String, String> env = RunTelemetry.withoutExporter(java.util.Map.of(
                "OTEL_SERVICE_NAME", "graal-run-bash",
                "OTEL_EXPORTER_OTLP_ENDPOINT", "http://otel-collector.observabilite.svc:4318",
                "OTEL_EXPORTER_OTLP_PROTOCOL", "http/protobuf"));
        org.assertj.core.api.Assertions.assertThat(env)
                .doesNotContainKeys("OTEL_EXPORTER_OTLP_ENDPOINT", "OTEL_EXPORTER_OTLP_PROTOCOL")
                .containsEntry("OTEL_TRACES_EXPORTER", "none")
                .containsEntry("OTEL_SERVICE_NAME", "graal-run-bash");
    }
}
