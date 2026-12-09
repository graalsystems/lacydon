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
 * Le catalogue des métriques MÉTIER de {@code graal-api} : un nom, un type, des CLÉS de tags fixées ici
 * et nulle part ailleurs. Tout compteur, minuteur ou jauge {@code graal.*} se construit par ce
 * catalogue — {@code MetricsCatalogueContextTest} refuse un nom exposé qui n'y est pas, et en tire
 * {@code deploy/graal/observability/metrics.txt}.
 *
 * <h2>Faible cardinalité, par construction</h2>
 * <p>Les valeurs de tags se passent dans l'ordre des clés déclarées : un appelant ne peut pas ajouter une
 * clé. Aucune clé ne nomme un locataire, un projet, un job, un run ou un utilisateur
 * ({@code MeterTagsContextTest}), sauf l'exception bornée {@link #boundedPerJob()} : une série par run ferait de
 * Prometheus une base de données des runs.
 * Ces identifiants vont aux traces (attributs de span), aux journaux et en base — jamais ici.</p>
 */
public enum GraalMeter {

    AUDIT_ACTIONS("graal.audit.actions", Kind.COUNTER,
            "Lignes du journal d'audit des actions : écrites, ou perdues (base indisponible)", "outcome"),
    METRICS_SAMPLES("graal.metrics.samples", Kind.COUNTER,
            "Relevés d'usage de pods écrits (ADR 0053)"),
    METRICS_SAMPLING_FAILURES("graal.metrics.sampling.failures", Kind.COUNTER,
            "Relevés d'usage impossibles, par infrastructure et par pas"),

    RUNS_LAUNCHED("graal.runs.launched", Kind.COUNTER,
            "Lancements de runs : scheduled (parti vers l'ordonnanceur), rejected (refus nommé), error", "type", "outcome"),
    RUNS_FINISHED("graal.runs.finished", Kind.COUNTER,
            "Runs terminés, une fois par run : complete, failed, killed", "type", "status"),
    RUNS_DURATION("graal.runs.duration", Kind.TIMER,
            "Durée d'un run, de sa création à sa fin", Slo.RUNS, "type", "status"),
    RUNS_QUEUE("graal.runs.queue", Kind.TIMER,
            "Attente d'un run, de sa création à son démarrage (événement started)", Slo.RUNS, "type", "status"),

    K8S_API_REQUESTS("graal.k8s.api.requests", Kind.COUNTER,
            "Requêtes vers les apiservers Kubernetes, par verbe HTTP et classe de réponse", "verb", "code_class"),

    CLUSTER_LEADER("graal.cluster.leader", Kind.GAUGE,
            "1 si cette réplique tient le verrou de l'élection nommée, 0 sinon", "name"),
    RUN_WATCHER_WATCHES("graal.run.watcher.watches", Kind.GAUGE,
            "Watches d'événements Kubernetes ouvertes par le suivi des runs (une par infrastructure)"),
    RUN_WATCHER_EVENTS("graal.run.watcher.events", Kind.COUNTER,
            "Événements de run remis au gestionnaire : applied, duplicate (déjà traité), error", "outcome"),

    WORKFLOW_TICKS("graal.workflow.ticks", Kind.TIMER,
            "Tics du moteur de workflows sur le leader", Slo.NONE, "outcome"),
    WORKFLOW_STEPS("graal.workflow.steps", Kind.COUNTER,
            "Étapes de workflow : launched, launch_failed, succeeded, failed", "outcome"),

    NOTIFICATIONS_DELIVERIES("graal.notifications.deliveries", Kind.COUNTER,
            "Alertes de run et de workflow : sent, failed, unsupported", "channel", "event", "outcome"),

    LLM_REQUESTS("graal.llm.requests", Kind.TIMER,
            "Requêtes de la passerelle LLM vers le fournisseur", Slo.NONE, "model", "outcome"),
    LLM_TOKENS("graal.llm.tokens", Kind.COUNTER,
            "Jetons de la passerelle LLM : in (prompt), out (complétion)", "model", "direction"),

    AGENT_DECISIONS("graal.agent.decisions", Kind.COUNTER,
            "Décisions de la gouvernance des agents appliquées à une requête", "decision"),

    LOGS_STREAMS("graal.logs.streams", Kind.COUNTER,
            "Journaux de run en direct demandés (SSE) : opened, rejected (429 LOG_STREAM_LIMIT)", "outcome"),
    LOGS_STREAMS_OPEN("graal.logs.streams.open", Kind.GAUGE,
            "Journaux de run en direct ouverts sur cette réplique"),
    LOGS_ARCHIVES("graal.logs.archives", Kind.COUNTER,
            "Archives de journaux de run : archived, empty (rien à archiver), skipped (pas de stockage objet), failed", "outcome"),

    BILLING_MONTHLY_INVOICES("graal.billing.monthly.invoices", Kind.COUNTER,
            "Factures mensuelles automatiques (mode saas, ADR 0089), par locataire souscrit et par passage : issued, "
                    + "skipped (déjà facturé, ou rien à facturer), failed", "outcome"),

    STORAGE_STS_CALLS("graal.storage.sts.calls", Kind.COUNTER,
            "Identifiants temporaires des runs (ADR 0101), par demande : issued (un AssumeRole a abouti), cached, joined "
                    + "(un appel identique était en vol), refused, unavailable, throttled, circuit_open, invalid_scope", "outcome"),

    CLIENT_ERRORS("graal.client.errors", Kind.COUNTER,
            "Erreurs rapportées par la console (POST /client-errors)", "kind"),
    CLIENT_ERRORS_REJECTED("graal.client.errors.rejected", Kind.COUNTER,
            "Rapports d'erreur de la console refusés (POST /client-errors)", "reason"),

    /**
     * Séries PAR JOB du suivi de service (lot L5, ADR 0083 §5) : la seule exception à la règle de
     * cardinalité, BORNÉE à {@code graal.metrics.runs.max-series} séries (500, puis {@code _other}) et
     * coupée par {@code graal.metrics.runs.enabled=false} — voir {@link #boundedPerJob()}.
     */
    RUN_DURATION("graal.run.duration", Kind.TIMER,
            "Durée des runs terminés, par job (séries bornées)", "tenant", "project", "job"),
    RUN_LAST_SUCCESS("graal.run.last.success.timestamp.seconds", Kind.GAUGE,
            "Horodatage Unix du dernier succès du job (séries bornées)", "tenant", "project", "job");

    /** Les trois types de compteurs Micrometer qu'emploie graal-api. */
    public enum Kind { COUNTER, TIMER, GAUGE }

    /** Les seuils (SLO) des minuteurs : des buckets fixes, jamais un histogramme complet. */
    public enum Slo {
        NONE(),
        RUNS(Duration.ofMinutes(1), Duration.ofMinutes(5), Duration.ofMinutes(15), Duration.ofHours(1), Duration.ofHours(4));

        private final Duration[] thresholds;

        Slo(Duration... thresholds) {
            this.thresholds = thresholds;
        }
    }

    /** La valeur d'un tag absent ou vide : jamais {@code null} (Micrometer le refuse), jamais une chaîne vide. */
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
     * Un registre qui n'enregistre rien (composite sans enfant) : le défaut des classes construites à la
     * main (tests) ou d'un contexte sans actuator. Les instrumentations n'ont jamais à tester {@code null}.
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
     * Vrai pour les séries par job du suivi de service ({@code RunSlaMetrics}) : leurs clés {@code tenant},
     * {@code project}, {@code job} sont des identifiants, en nombre BORNÉ par {@code max-series}.
     */
    public boolean boundedPerJob() {
        return this == RUN_DURATION || this == RUN_LAST_SUCCESS;
    }

    /** Les tags, valeurs dans l'ordre des clés déclarées. */
    public Tags tags(String... values) {
        if (values.length != this.tagKeys.size()) {
            throw new IllegalArgumentException(this.meterName + " attend les tags " + this.tagKeys + ", reçu " + values.length + " valeur(s)");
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
            throw new IllegalStateException(this.meterName + " est un " + this.kind + ", pas un " + expected);
        }
    }

    /** Une valeur de tag : {@value #UNKNOWN} si absente ou vide. */
    static String value(String raw) {
        if (raw == null || raw.isBlank()) {
            return UNKNOWN;
        }
        return raw.trim();
    }

    /** Un nom de tag lisible depuis un code : {@code SOME_KIND} → {@code some_kind}. */
    public static String lower(String raw) {
        return raw == null ? UNKNOWN : raw.toLowerCase(Locale.ROOT);
    }
}
