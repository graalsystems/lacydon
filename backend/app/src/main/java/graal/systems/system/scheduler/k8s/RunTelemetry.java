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
 * F9.8 (ADR 0053) : la propagation OpenTelemetry vers le conteneur principal d'un run — des variables
 * {@code OTEL_*} standard, que lisent les SDK OpenTelemetry (Python, Java, Go…) sans une ligne de code.
 *
 * <ul>
 *   <li>{@code OTEL_SERVICE_NAME} = {@code graal-run-<type>} ; {@code OTEL_RESOURCE_ATTRIBUTES} porte le
 *       locataire, le projet, le job et le run (identifiants, jamais un nom saisi) ;</li>
 *   <li>{@code TRACEPARENT} (W3C) : le span de graal-api qui a lancé le run, s'il y en a un — la trace
 *       du run se rattache à la requête qui l'a créé ;</li>
 *   <li>collecteur des runs configuré ({@code graal.otel.runs.endpoint}) :
 *       {@code OTEL_EXPORTER_OTLP_ENDPOINT} et {@code OTEL_EXPORTER_OTLP_PROTOCOL=http/protobuf} ; sinon
 *       {@code OTEL_TRACES_EXPORTER}, {@code OTEL_METRICS_EXPORTER} et {@code OTEL_LOGS_EXPORTER} valent
 *       {@code none} : un SDK ne tente pas {@code localhost:4317} et ne remplit pas le journal d'erreurs.</li>
 * </ul>
 *
 * <p>Une variable que l'UTILISATEUR a posée dans {@code options.env} gagne : elle n'est pas rendue ici.</p>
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

    /** Le {@code traceparent} W3C du span courant, ou {@code null}. */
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
     * Les variables d'un pod de la plateforme qui n'est pas un run de job (endpoint, flux) : un nom de
     * service, ses identifiants en attributs de ressource, le TRACEPARENT du span courant et l'exportateur.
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
     * Les variables d'un run vers un cluster du LOCATAIRE (contre-revue du 2026-10-24, I) : sans l'endpoint
     * OTLP interne de la plateforme, exporteurs coupés ; les attributs et le traceparent restent.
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
        // Les identifiants de graal sont des UUID ou des noms techniques : un caractère hors liste (`,`, `=`)
        // casserait le format clé=valeur — la valeur est alors omise, pas échappée.
        if (value != null && SAFE.matcher(value).matches()) {
            attributes.append(',').append(key).append('=').append(value);
        }
    }
}
