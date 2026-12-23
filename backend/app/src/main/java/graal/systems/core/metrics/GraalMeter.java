package graal.systems.core.metrics;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Tags;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.composite.CompositeMeterRegistry;

import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.function.ToDoubleFunction;

/**
 * The catalog of the BUSINESS metrics of {@code graal-api}: a name, a type, tag KEYS fixed here
 * and nowhere else. Every {@code graal.*} counter, timer or gauge is built through this
 * catalog — {@code MetricsCatalogueContextTest} refuses an exposed name that is not in it, and derives from it
 * {@code deploy/graal/observability/metrics.txt}.
 *
 * <h2>Low cardinality, by construction</h2>
 * <p>Tag values are passed in the order of the declared keys: a caller cannot add a
 * key. No key names a tenant, a project, a job, a run or a user
 * ({@code MeterTagsContextTest}), except the bounded exception {@link #boundedPerJob()}: one series per run
 * would turn
 * Prometheus into a database of runs.
 * Those identifiers go to traces (span attributes), logs and the database — never here.</p>
 */
public enum GraalMeter {

    AUDIT_ACTIONS("graal.audit.actions", Kind.COUNTER,
            "Action audit log entries: written, or lost (database unavailable)", "outcome"),
    METRICS_SAMPLES("graal.metrics.samples", Kind.COUNTER,
            "Pod usage readings written (ADR 0053)"),
    METRICS_SAMPLING_FAILURES("graal.metrics.sampling.failures", Kind.COUNTER,
            "Impossible usage readings, by infrastructure and by step"),

    RUNS_LAUNCHED("graal.runs.launched", Kind.COUNTER,
            "Run launches: scheduled (sent to the scheduler), rejected (explicit refusal), error", "type", "outcome"),
    RUNS_FINISHED("graal.runs.finished", Kind.COUNTER,
            "Finished runs, once per run: complete, failed, killed", "type", "status"),
    RUNS_DURATION("graal.runs.duration", Kind.TIMER,
            "Duration of a run, from its creation to its end", Slo.RUNS, "type", "status"),
    RUNS_QUEUE("graal.runs.queue", Kind.TIMER,
            "Wait time of a run, from its creation to its start (started event)", Slo.RUNS, "type", "status"),

    K8S_API_REQUESTS("graal.k8s.api.requests", Kind.COUNTER,
            "Requests to the Kubernetes apiservers, by HTTP verb and response class", "verb", "code_class"),

    CLUSTER_LEADER("graal.cluster.leader", Kind.GAUGE,
            "1 if this replica holds the lock of the named election, 0 otherwise", "name"),
    RUN_WATCHER_WATCHES("graal.run.watcher.watches", Kind.GAUGE,
            "Kubernetes event watches opened by run tracking (one per infrastructure)"),
    RUN_WATCHER_EVENTS("graal.run.watcher.events", Kind.COUNTER,
            "Run events handed to the manager: applied, duplicate (already processed), error", "outcome"),

    WORKFLOW_TICKS("graal.workflow.ticks", Kind.TIMER,
            "Workflow engine ticks on the leader", Slo.NONE, "outcome"),
    WORKFLOW_STEPS("graal.workflow.steps", Kind.COUNTER,
            "Workflow steps: launched, launch_failed, succeeded, failed", "outcome"),

    NOTIFICATIONS_DELIVERIES("graal.notifications.deliveries", Kind.COUNTER,
            "Run and workflow alerts: sent, failed, unsupported", "channel", "event", "outcome"),

    LLM_REQUESTS("graal.llm.requests", Kind.TIMER,
            "LLM gateway requests to the provider", Slo.NONE, "model", "outcome"),
    LLM_TOKENS("graal.llm.tokens", Kind.COUNTER,
            "LLM gateway tokens: in (prompt), out (completion)", "model", "direction"),

    AGENT_DECISIONS("graal.agent.decisions", Kind.COUNTER,
            "Agent governance decisions applied to a request", "decision"),

    LOGS_STREAMS("graal.logs.streams", Kind.COUNTER,
            "Live run logs requested (SSE): opened, rejected (429 LOG_STREAM_LIMIT)", "outcome"),
    LOGS_STREAMS_OPEN("graal.logs.streams.open", Kind.GAUGE,
            "Live run logs open on this replica"),
    LOGS_ARCHIVES("graal.logs.archives", Kind.COUNTER,
            "Run log archives: archived, empty (nothing to archive), skipped (no object storage), failed", "outcome"),

    BILLING_MONTHLY_INVOICES("graal.billing.monthly.invoices", Kind.COUNTER,
            "Automatic monthly invoices (saas mode, ADR 0089), per subscribed tenant and per pass: issued, "
                    + "skipped (already billed, or nothing to bill), failed", "outcome"),

    STORAGE_STS_CALLS("graal.storage.sts.calls", Kind.COUNTER,
            "Temporary run credentials (ADR 0101), per request: issued (an AssumeRole succeeded), cached, joined "
                    + "(an identical call was in flight), refused, unavailable, throttled, circuit_open, invalid_scope", "outcome"),

    CLIENT_ERRORS("graal.client.errors", Kind.COUNTER,
            "Errors reported by the console (POST /client-errors)", "kind"),
    CLIENT_ERRORS_REJECTED("graal.client.errors.rejected", Kind.COUNTER,
            "Console error reports refused (POST /client-errors)", "reason"),

    /**
     * PER-JOB series of service monitoring (lot L5, ADR 0083 §5): the only exception to the cardinality
     * rule, BOUNDED to {@code graal.metrics.runs.max-series} series (500, then {@code _other}) and
     * turned off by {@code graal.metrics.runs.enabled=false} — see {@link #boundedPerJob()}.
     */
    RUN_DURATION("graal.run.duration", Kind.TIMER,
            "Duration of finished runs, per job (bounded series)", "tenant", "project", "job"),
    RUN_LAST_SUCCESS("graal.run.last.success.timestamp.seconds", Kind.GAUGE,
            "Unix timestamp of the job's last success (bounded series)", "tenant", "project", "job");

    /** The three types of Micrometer meters that graal-api uses. */
    public enum Kind { COUNTER, TIMER, GAUGE }

    /** The thresholds (SLOs) of timers: fixed buckets, never a full histogram. */
    public enum Slo {
        NONE(),
        RUNS(Duration.ofMinutes(1), Duration.ofMinutes(5), Duration.ofMinutes(15), Duration.ofHours(1), Duration.ofHours(4));

        private final Duration[] thresholds;

        Slo(Duration... thresholds) {
            this.thresholds = thresholds;
        }
    }

    /** The value of an absent or empty tag: never {@code null} (Micrometer refuses it), never an empty string. */
    public static final String UNKNOWN = "unknown";

    private static final MeterRegistry NOOP = new CompositeMeterRegistry();

    private final String meterName;
    private final Kind kind;
    private final String description;
    private final Slo slo;
    private final List<String> tagKeys;

    GraalMeter(String meterName, Kind kind, String description, String... tagKeys) {
        this(meterName, kind, description, Slo.NONE, tagKeys);
    }

    GraalMeter(String meterName, Kind kind, String description, Slo slo, String... tagKeys) {
        this.meterName = meterName;
        this.kind = kind;
        this.description = description;
        this.slo = slo;
        this.tagKeys = List.of(tagKeys);
    }

    /**
     * A registry that records nothing (composite without children): the default of classes built by
     * hand (tests) or of a context without actuator. The instrumentation never has to test for {@code null}.
     */
    public static MeterRegistry noop() {
        return NOOP;
    }

    public String meterName() {
        return this.meterName;
    }

    public Kind kind() {
        return this.kind;
    }

    public String description() {
        return this.description;
    }

    public List<String> tagKeys() {
        return this.tagKeys;
    }

    /**
     * True for the per-job series of service monitoring ({@code RunSlaMetrics}): their keys {@code tenant},
     * {@code project}, {@code job} are identifiers, in a number BOUNDED by {@code max-series}.
     */
    public boolean boundedPerJob() {
        return this == RUN_DURATION || this == RUN_LAST_SUCCESS;
    }

    /** The tags, values in the order of the declared keys. */
    public Tags tags(String... values) {
        if (values.length != this.tagKeys.size()) {
            throw new IllegalArgumentException(this.meterName + " expects the tags " + this.tagKeys + ", got " + values.length + " value(s)");
        }
        Tags tags = Tags.empty();
        for (int i = 0; i < values.length; i++) {
            tags = tags.and(this.tagKeys.get(i), value(values[i]));
        }
        return tags;
    }

    public Counter counter(MeterRegistry registry, String... tagValues) {
        require(Kind.COUNTER);
        return Counter.builder(this.meterName).description(this.description).tags(tags(tagValues)).register(registry);
    }

    public Timer timer(MeterRegistry registry, String... tagValues) {
        require(Kind.TIMER);
        Timer.Builder builder = Timer.builder(this.meterName).description(this.description).tags(tags(tagValues));
        if (this.slo.thresholds.length > 0) {
            builder.serviceLevelObjectives(this.slo.thresholds);
        }
        return builder.register(registry);
    }

    public <T> Gauge gauge(MeterRegistry registry, T state, ToDoubleFunction<T> value, String... tagValues) {
        require(Kind.GAUGE);
        return Gauge.builder(this.meterName, state, value).description(this.description).tags(tags(tagValues))
                .strongReference(false).register(registry);
    }

    private void require(Kind expected) {
        if (this.kind != expected) {
            throw new IllegalStateException(this.meterName + " is a " + this.kind + ", not a " + expected);
        }
    }

    /** A tag value: {@value #UNKNOWN} if absent or empty. */
    static String value(String raw) {
        if (raw == null || raw.isBlank()) {
            return UNKNOWN;
        }
        return raw.trim();
    }

    /** A readable tag name from a code: {@code SOME_KIND} → {@code some_kind}. */
    public static String lower(String raw) {
        return raw == null ? UNKNOWN : raw.toLowerCase(Locale.ROOT);
    }
}
