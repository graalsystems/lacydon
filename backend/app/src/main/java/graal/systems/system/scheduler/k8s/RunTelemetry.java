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
import io.micrometer.tracing.Span;
import io.micrometer.tracing.TraceContext;
import io.micrometer.tracing.Tracer;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * F9.8 (ADR 0053): OpenTelemetry propagation to the main container of a run — standard {@code OTEL_*}
 * variables, which the OpenTelemetry SDKs (Python, Java, Go…) read without a line of code.
 *
 * <ul>
 *   <li>{@code OTEL_SERVICE_NAME} = {@code graal-run-<type>}; {@code OTEL_RESOURCE_ATTRIBUTES} carries the
 *       tenant, project, job and run (IDs, never a typed-in name);</li>
 *   <li>{@code TRACEPARENT} (W3C): the graal-api span that launched the run, if there is one — the run's
 *       trace attaches to the request that created it;</li>
 *   <li>run collector configured ({@code graal.otel.runs.endpoint}):
 *       {@code OTEL_EXPORTER_OTLP_ENDPOINT} and {@code OTEL_EXPORTER_OTLP_PROTOCOL=http/protobuf}; otherwise
 *       {@code OTEL_TRACES_EXPORTER}, {@code OTEL_METRICS_EXPORTER} and {@code OTEL_LOGS_EXPORTER} are
 *       {@code none}: an SDK does not try {@code localhost:4317} and does not fill the log with errors.</li>
 * </ul>
 *
 * <p>A variable that the USER set in {@code options.env} wins: it is not rendered here.</p>
 */
@Component
public class RunTelemetry {

    private static final Pattern SAFE = Pattern.compile("[A-Za-z0-9._:-]+");

    private final ObjectProvider<Tracer> tracer;
    private final String runsEndpoint;

    @Autowired
    public RunTelemetry(ObjectProvider<Tracer> tracer, @Value("${graal.otel.runs.endpoint:}") String runsEndpoint) {
        this.tracer = tracer;
        this.runsEndpoint = runsEndpoint == null ? "" : runsEndpoint.trim();
    }

    /** The W3C {@code traceparent} of the current span, or {@code null}. */
    String traceparent() {
        Tracer current = this.tracer.getIfAvailable();
        Span span = current == null ? null : current.currentSpan();
        if (span == null) {
            return null;
        }
        TraceContext context = span.context();
        if (context.traceId() == null || context.spanId() == null || context.traceId().isBlank()) {
            return null;
        }
        boolean sampled = Boolean.TRUE.equals(context.sampled());
        return "00-" + context.traceId() + "-" + context.spanId() + "-" + (sampled ? "01" : "00");
    }

    public Map<String, String> env(Tenant tenant, Job job, JobRun run, String jobType, Collection<String> userKeys) {
        return env(tenant, job, run, jobType, userKeys, traceparent(), this.runsEndpoint);
    }

    static Map<String, String> env(Tenant tenant, Job job, JobRun run, String jobType, Collection<String> userKeys,
                                   String traceparent, String runsEndpoint) {
        Map<String, String> env = new LinkedHashMap<>();
        env.put("OTEL_SERVICE_NAME", "graal-run-" + (jobType == null || !SAFE.matcher(jobType).matches() ? "job" : jobType));
        StringBuilder attributes = new StringBuilder("service.namespace=graal");
        attribute(attributes, "graal.tenant.id", tenant == null ? null : tenant.getId());
        attribute(attributes, "graal.project.id", job == null ? null : job.getProjectId());
        attribute(attributes, "graal.job.id", job == null ? null : job.getId());
        attribute(attributes, "graal.run.id", run == null ? null : run.getId());
        env.put("OTEL_RESOURCE_ATTRIBUTES", attributes.toString());
        if (traceparent != null) {
            env.put("TRACEPARENT", traceparent);
        }
        exporter(env, runsEndpoint);
        if (userKeys != null) {
            userKeys.forEach(env::remove);
        }
        return env;
    }

    /**
     * The variables of a platform pod that is not a job run (endpoint, stream): a service
     * name, its IDs as resource attributes, the TRACEPARENT of the current span and the exporter.
     */
    public Map<String, String> env(String serviceName, Map<String, String> identifiers) {
        return env(serviceName, identifiers, traceparent(), this.runsEndpoint);
    }

    static Map<String, String> env(String serviceName, Map<String, String> identifiers, String traceparent, String runsEndpoint) {
        Map<String, String> env = new LinkedHashMap<>();
        env.put("OTEL_SERVICE_NAME", serviceName == null || !SAFE.matcher(serviceName).matches() ? "graal-run" : serviceName);
        StringBuilder attributes = new StringBuilder("service.namespace=graal");
        if (identifiers != null) {
            identifiers.forEach((key, value) -> attribute(attributes, key, value));
        }
        env.put("OTEL_RESOURCE_ATTRIBUTES", attributes.toString());
        if (traceparent != null) {
            env.put("TRACEPARENT", traceparent);
        }
        exporter(env, runsEndpoint);
        return env;
    }

    /**
     * The variables of a run to a cluster of the TENANT (counter-review of 2026-10-24, I): without the platform's
     * internal OTLP endpoint, exporters turned off; the attributes and the traceparent stay.
     */
    public static Map<String, String> withoutExporter(Map<String, String> env) {
        Map<String, String> copy = new LinkedHashMap<>(env == null ? Map.of() : env);
        copy.remove("OTEL_EXPORTER_OTLP_ENDPOINT");
        copy.remove("OTEL_EXPORTER_OTLP_PROTOCOL");
        exporter(copy, null);
        return copy;
    }

    private static void exporter(Map<String, String> env, String runsEndpoint) {
        if (runsEndpoint == null || runsEndpoint.isBlank()) {
            env.put("OTEL_TRACES_EXPORTER", "none");
            env.put("OTEL_METRICS_EXPORTER", "none");
            env.put("OTEL_LOGS_EXPORTER", "none");
        } else {
            env.put("OTEL_EXPORTER_OTLP_ENDPOINT", runsEndpoint.trim());
            env.put("OTEL_EXPORTER_OTLP_PROTOCOL", "http/protobuf");
        }
    }

    private static void attribute(StringBuilder attributes, String key, String value) {
        // graal's IDs are UUIDs or technical names: a character outside the list (`,`, `=`)
        // would break the key=value format — the value is then omitted, not escaped.
        if (value != null && SAFE.matcher(value).matches()) {
            attributes.append(',').append(key).append('=').append(value);
        }
    }
}
