package graal.systems.system.domain;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Tenant;
import graal.systems.core.date.InstantFactory;
import graal.systems.security.rbac.CommonActions;
import graal.systems.security.rbac.RbacService;
import graal.systems.system.Job;
import graal.systems.system.JobRun;
import graal.systems.system.LineageDataset;
import graal.systems.system.LineageGraph;
import graal.systems.system.RunQuality;
import graal.systems.system.StandardErrorCodes;
import graal.systems.system.adapter.LineageRepositoryAdapter;
import graal.systems.system.adapter.LineageRepositoryAdapter.ColumnUse;
import graal.systems.system.adapter.LineageRepositoryAdapter.DatasetUse;
import graal.systems.system.adapter.MetaRepositoryAdapter;
import graal.systems.system.port.JobManagerInputPort;
import graal.systems.system.port.LineageManagerInputPort;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import tools.jackson.databind.json.JsonMapper;

import java.security.MessageDigest;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Lineage, quality and catalog at the end of a run (lot L07, ADR 0072).
 *
 * <h2>Where the data comes from</h2>
 * <p>A run's container has no token toward graal-api (ADR 0025): it PRINTS an OpenLineage
 * event ({@code GRAAL_OPENLINEAGE <json>}) and its quality report
 * ({@code GRAAL_QUALITY_REPORT <json>}); the scheduler reads back the end of the log at the end of the Job
 * ({@code RunArtifacts}) and hands them over here through the end event. These are facts DECLARED by the run
 * (like {@code GRAAL_RUN_RESULTS}): the identity of the run, the job and the project comes from the platform,
 * never from the event.</p>
 *
 * <h2>What is written</h2>
 * <ul>
 *   <li>the raw event ({@code lineage_event}), bounded;</li>
 *   <li>the projection: run → datasets edges, dataset schema, column lineage (facet
 *       {@code columnLineage}); a replayed run replaces its own;</li>
 *   <li>the run's quality report, and its status on the datasets it wrote (the catalog badge);</li>
 *   <li>graal's catalog: each written dataset (layer {@value #LINEAGE_LAYER}), and the tenant's
 *       Iceberg tables (layer {@value #ICEBERG_LAYER}).</li>
 * </ul>
 * <p>Each effect is isolated: a failure is logged and prevents neither the others nor the end of the run.</p>
 *
 * <h2>A run that declares nothing (2026-11-04)</h2>
 * <p>A customer image ({@code docker} job) emits no OpenLineage. The platform then writes, for the
 * end of EVERY run without a declared event, the job's START then COMPLETE or FAIL pair ({@link
 * #platformEvents}):
 * what it knows itself (the job, the run, its times, its outcome), WITHOUT any dataset — nothing is
 * deduced from the image, the command or the connections. No edge, no dataset, no catalog: the Lineage page
 * (centered on datasets) shows nothing of it; the run's events ({@code GET …/runs/{id}/lineage}) return
 * them. A run that wants datasets declares them through its {@code GRAAL_OPENLINEAGE} lines, and its
 * events prevail (no platform pair is then written).</p>
 */
@Slf4j
@Service
public class LineageManager implements LineageManagerInputPort {

    static final String LINEAGE_LAYER = "lineage";
    static final String ICEBERG_LAYER = "iceberg";
    /** 500 and 1000 since 2026-11-04 (20 and 200): a dbt run declares one event per model (RunArtifacts). */
    static final int MAX_EVENTS = 500;
    static final int MAX_DATASETS = 1000;
    /** The producer of the events that the PLATFORM writes for a run that declares none. */
    static final String PLATFORM_PRODUCER = "https://graal.systems/api";
    static final String RUN_EVENT_SCHEMA = "https://openlineage.io/spec/2-0-2/OpenLineage.json#/$defs/RunEvent";
    static final String JOB_TYPE_FACET = "https://openlineage.io/spec/facets/2-0-4/JobTypeJobFacet.json#/$defs/JobTypeJobFacet";
    static final int MAX_COLUMNS = 5000;
    static final int MAX_DEPTH = 5;
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final LineageRepositoryAdapter repository;
    private final MetaRepositoryAdapter catalog;
    private final ObjectProvider<JobManagerInputPort> jobs;
    private final RbacService rbacService;
    private final InstantFactory instantFactory;

    public LineageManager(LineageRepositoryAdapter repository, MetaRepositoryAdapter catalog,
                          ObjectProvider<JobManagerInputPort> jobs,
                          RbacService rbacService, InstantFactory instantFactory) {
        this.repository = repository;
        this.catalog = catalog;
        this.jobs = jobs;
        this.rbacService = rbacService;
        this.instantFactory = instantFactory;
    }

    // ── Writing: the end of a run ─────────────────────────────────────────────────────────────

    @Override
    @SuppressWarnings("unchecked")
    public Mono<Void> recordRun(Tenant tenant, Job job, JobRun run, String eventType, Map<String, Object> artifacts) {
        Map<String, Object> a = artifacts == null ? Map.of() : artifacts;
        List<Map<String, Object>> events = a.get(OPENLINEAGE) instanceof List<?> l
                ? l.stream().filter(Map.class::isInstance).map(m -> (Map<String, Object>) m).limit(MAX_EVENTS).toList() : List.of();
        Map<String, Object> quality = a.get(QUALITY) instanceof Map<?, ?> q ? (Map<String, Object>) q : null;
        Instant at = this.instantFactory.now();

        Mono<Void> lineage = (events.isEmpty() ? savePlatformEvents(tenant, job, run, eventType, at) : saveLineage(tenant, job, run, events, at))
                .onErrorResume(e -> {
                    log.error("Lineage of run {}/{} not recorded", job.getId(), run.getId(), e);
                    return Mono.empty();
                });
        Mono<Void> qualityReport = quality == null ? Mono.empty() : saveQuality(tenant, job, run, quality, at)
                .onErrorResume(e -> {
                    log.error("Quality report of run {}/{} not recorded", job.getId(), run.getId(), e);
                    return Mono.empty();
                });
        Mono<Void> catalogue = events.isEmpty() ? Mono.empty() : syncOutputs(tenant, job, run, events, quality)
                .onErrorResume(e -> {
                    log.error("Catalog not updated after run {}/{}", job.getId(), run.getId(), e);
                    return Mono.empty();
                });
        // 2026-10-19: the reconciliation of the governance catalog with Iceberg (meta, under a lease) is REQUESTED
        // and not awaited: the end of the run does not wait for the catalog, and two simultaneous ends make only one.
        Mono<Void> icebergTables = Mono.defer(() -> this.catalog.requestTechnicalSync(tenant))
                .onErrorResume(e -> {
                    log.error("Catalog synchronization not requested after run {}/{}", job.getId(), run.getId(), e);
                    return Mono.empty();
                });
        // Order: lineage first (quality marks the WRITTEN datasets, which it sets), then the catalog.
        return lineage.then(qualityReport).then(Mono.when(catalogue, icebergTables));
    }

    private Mono<Void> saveLineage(Tenant tenant, Job job, JobRun run, List<Map<String, Object>> events, Instant at) {
        Map<String, DatasetUse> datasets = new LinkedHashMap<>();
        List<ColumnUse> columns = new ArrayList<>();
        Mono<Void> raw = Mono.empty();
        for (Map<String, Object> event : events) {
            String payload = JSON.writeValueAsString(event);
            if (payload.length() > 1_048_576) {
                log.warn("OpenLineage event of run {} ignored: {} bytes", run.getId(), payload.length());
                continue;
            }
            String type = text(event.get("eventType"), "OTHER").toUpperCase(Locale.ROOT);
            Instant time = instant(event.get("eventTime"), at);
            raw = raw.then(this.repository.saveEvent(tenant, id(run.getId(), payload), job.getProjectId(), job.getId(), run.getId(),
                    type.length() > 16 ? type.substring(0, 16) : type, time, text(event.get("producer"), null), payload));
            collect(event.get("inputs"), "in", datasets, null);
            collect(event.get("outputs"), "out", datasets, columns);
        }
        return raw.then(this.repository.saveRunLineage(tenant, job.getProjectId(), job.getId(), job.getName(), run.getId(), at,
                List.copyOf(datasets.values()), columns));
    }

    private Mono<Void> savePlatformEvents(Tenant tenant, Job job, JobRun run, String eventType, Instant at) {
        Mono<Void> saved = Mono.empty();
        for (Map<String, Object> event : platformEvents(tenant, job, run, eventType, at)) {
            String payload = JSON.writeValueAsString(event);
            saved = saved.then(this.repository.saveEvent(tenant, id(run.getId(), payload), job.getProjectId(), job.getId(), run.getId(),
                    (String) event.get("eventType"), instant(event.get("eventTime"), at), PLATFORM_PRODUCER, payload));
        }
        return saved;
    }

    /**
     * The pair of OpenLineage events that the platform writes for a run that declared none: START at its
     * start (failing that its creation), then COMPLETE or FAIL at its end. Job = (tenant, job id), like the
     * low-code runs; run = the run id if it is a UUID. No dataset. Empty for an end other than
     * {@code complete} or {@code failed}.
     */
    static List<Map<String, Object>> platformEvents(Tenant tenant, Job job, JobRun run, String eventType, Instant at) {
        String terminal = "complete".equalsIgnoreCase(eventType) ? "COMPLETE" : "failed".equalsIgnoreCase(eventType) ? "FAIL" : null;
        if (terminal == null) {
            return List.of();
        }
        Instant started = run.getStartedAt() != null ? run.getStartedAt() : run.getCreated() != null ? run.getCreated() : at;
        Instant finished = run.getUpdated() != null && !run.getUpdated().isBefore(started) ? run.getUpdated() : at;
        Map<String, Object> jobFacets = Map.of("jobType", Map.of("_producer", PLATFORM_PRODUCER, "_schemaURL", JOB_TYPE_FACET,
                "processingType", "BATCH", "integration", "GRAAL", "jobType", "JOB"));
        Map<String, Object> runRef = Map.of("runId", runUuid(run.getId()));
        Map<String, Object> jobRef = Map.of("namespace", tenant.getId(), "name", job.getId(), "facets", jobFacets);
        List<Map<String, Object>> events = new ArrayList<>();
        for (String[] e : new String[][]{{"START", started.toString()}, {terminal, finished.toString()}}) {
            Map<String, Object> event = new LinkedHashMap<>();
            event.put("eventType", e[0]);
            event.put("eventTime", e[1]);
            event.put("producer", PLATFORM_PRODUCER);
            event.put("schemaURL", RUN_EVENT_SCHEMA);
            event.put("run", runRef);
            event.put("job", jobRef);
            event.put("inputs", List.of());
            event.put("outputs", List.of());
            events.add(event);
        }
        return events;
    }

    /** OpenLineage wants a UUID: the run's if it is one (graal's case), otherwise a derived stable UUID. */
    static String runUuid(String runId) {
        try {
            return java.util.UUID.fromString(runId).toString();
        } catch (IllegalArgumentException | NullPointerException e) {
            return java.util.UUID.nameUUIDFromBytes(("graal-run:" + runId).getBytes(java.nio.charset.StandardCharsets.UTF_8)).toString();
        }
    }

    @SuppressWarnings("unchecked")
    static void collect(Object list, String direction, Map<String, DatasetUse> datasets, List<ColumnUse> columns) {
        if (!(list instanceof List<?> items)) {
            return;
        }
        for (Object item : items) {
            if (!(item instanceof Map<?, ?> raw) || datasets.size() >= MAX_DATASETS) {
                continue;
            }
            Map<String, Object> d = (Map<String, Object>) raw;
            String namespace = bounded(text(d.get("namespace"), null), 512);
            String name = bounded(text(d.get("name"), null), 1024);
            if (namespace == null || name == null) {
                continue;
            }
            Map<String, Object> facets = d.get("facets") instanceof Map<?, ?> f ? (Map<String, Object>) f : Map.of();
            List<LineageDataset.Field> fields = new ArrayList<>();
            if (facets.get("schema") instanceof Map<?, ?> schema && schema.get("fields") instanceof List<?> fs) {
                for (Object f : fs) {
                    if (f instanceof Map<?, ?> fm && fm.get("name") != null && fields.size() < 500) {
                        fields.add(new LineageDataset.Field(bounded(String.valueOf(fm.get("name")), 512),
                                fm.get("type") == null ? null : bounded(String.valueOf(fm.get("type")), 128)));
                    }
                }
            }
            String key = direction + "|" + namespace + "|" + name;
            DatasetUse previous = datasets.get(key);
            if (previous == null || (previous.fields().isEmpty() && !fields.isEmpty())) {
                datasets.put(key, new DatasetUse(namespace, name, direction, fields));
            }
            if (columns != null && facets.get("columnLineage") instanceof Map<?, ?> cl && cl.get("fields") instanceof Map<?, ?> outFields) {
                for (Map.Entry<?, ?> e : outFields.entrySet()) {
                    if (!(e.getValue() instanceof Map<?, ?> spec) || !(spec.get("inputFields") instanceof List<?> inputs)) {
                        continue;
                    }
                    for (Object in : inputs) {
                        if (in instanceof Map<?, ?> im && im.get("namespace") != null && im.get("name") != null
                                && im.get("field") != null && columns.size() < MAX_COLUMNS) {
                            String transformation = null;
                            if (im.get("transformations") instanceof List<?> ts && !ts.isEmpty() && ts.get(0) instanceof Map<?, ?> t0) {
                                transformation = bounded(text(t0.get("subtype"), text(t0.get("type"), null)), 64);
                            }
                            columns.add(new ColumnUse(namespace, name, bounded(String.valueOf(e.getKey()), 512),
                                    bounded(String.valueOf(im.get("namespace")), 512), bounded(String.valueOf(im.get("name")), 1024),
                                    bounded(String.valueOf(im.get("field")), 512), transformation));
                        }
                    }
                }
            }
        }
    }

    private Mono<Void> saveQuality(Tenant tenant, Job job, JobRun run, Map<String, Object> report, Instant at) {
        String status = text(report.get("status"), "unknown").toLowerCase(Locale.ROOT);
        if (!Set.of("passed", "warning", "failed").contains(status)) {
            status = "unknown";
        }
        if (JSON.writeValueAsString(report).length() > 1_048_576) {
            log.warn("Quality report of run {} ignored: too large", run.getId());
            return Mono.empty();
        }
        RunQuality q = new RunQuality();
        q.setRunId(run.getId());
        q.setJobId(job.getId());
        q.setProjectId(job.getProjectId());
        q.setStatus(status);
        q.setReport(report);
        q.setCreated(at);
        return this.repository.saveQuality(tenant, q).then(this.repository.markOutputsQuality(tenant, run.getId(), status));
    }

    /** Each dataset WRITTEN by the run, with its schema, enters the catalog ("lineage" layer). */
    private Mono<Void> syncOutputs(Tenant tenant, Job job, JobRun run, List<Map<String, Object>> events, Map<String, Object> quality) {
        Map<String, DatasetUse> datasets = new LinkedHashMap<>();
        for (Map<String, Object> event : events) {
            collect(event.get("outputs"), "out", datasets, null);
        }
        String status = quality == null ? null : text(quality.get("status"), null);
        return Flux.fromIterable(datasets.values()).concatMap(d -> {
            Map<String, Object> metadata = new LinkedHashMap<>();
            metadata.put("lineage_namespace", d.namespace());
            metadata.put("last_run_id", run.getId());
            metadata.put("last_job_id", job.getId());
            if (status != null) {
                metadata.put("quality_status", status.toLowerCase(Locale.ROOT));
            }
            List<MetaRepositoryAdapter.CatalogField> fields = d.fields().stream()
                    .map(f -> new MetaRepositoryAdapter.CatalogField(bounded(f.getName(), 100), bounded(f.getType(), 100), null)).toList();
            return this.catalog.syncTable(tenant, new MetaRepositoryAdapter.CatalogEntry(LINEAGE_LAYER, catalogName(d.namespace()),
                    catalogName(d.name()), "Written by job " + job.getName(), null, location(d.namespace(), d.name()), fields, metadata));
        }).then();
    }

    /**
     * The location of a dataset, for the {@code uri} column of the catalog: {@code <namespace>/<name>}
     * when it is a URI (s3://bucket/path, postgres://host:port/database.schema.table), otherwise an encoded
     * {@code lineage:} URI.
     */
    static String location(String namespace, String name) {
        String candidate = namespace.replaceAll("/+$", "") + "/" + name.replaceAll("^/+", "");
        try {
            java.net.URI uri = java.net.URI.create(candidate);
            if (uri.getScheme() != null) {
                return uri.toString();
            }
        } catch (IllegalArgumentException ignored) {
            // a character outside URIs: encoded form below
        }
        return "lineage:" + java.net.URLEncoder.encode(candidate, java.nio.charset.StandardCharsets.UTF_8);
    }

    /** A technical catalog name: 255 characters at most. */
    static String catalogName(String raw) {
        return raw.length() > 255 ? raw.substring(0, 255) : raw;
    }

    // ── Read ────────────────────────────────────────────────────────────────────────────────

    /**
     * Who sees which dataset (2026-10-19). Before: {@code /catalog/read} on the TENANT, while the catalog
     * is protected per LAYER. Now:
     * <ul>
     *   <li>{@code /catalog/read} on the tenant: all datasets, as before;</li>
     *   <li>{@code /catalog/read} on the {@value #LINEAGE_LAYER} layer only: the datasets that ARE in the
     *       catalog in that layer (the datasets written by a run); the others (sources read, never
     *       registered) stay hidden;</li>
     *   <li>neither: 403, as before.</li>
     * </ul>
     */
    record Visibility(boolean tenantWide, java.util.Set<String> cataloged) {
        boolean sees(String namespace, String name) {
            return this.tenantWide || this.cataloged.contains(catalogName(namespace) + "|" + catalogName(name));
        }
    }

    Mono<Visibility> visibility(Tenant tenant) {
        Mono<Boolean> tenantWide = this.rbacService.hasPermission(tenant, CommonActions.CATALOG, tenant.getId(), CommonActions.CATALOG_READ);
        return tenantWide.flatMap(wide -> wide ? Mono.just(new Visibility(true, java.util.Set.of()))
                : this.catalog.catalogLayer(tenant, LINEAGE_LAYER)
                .filterWhen(view -> this.rbacService.hasPermission(tenant, CommonActions.CATALOG, view.layerId(), CommonActions.CATALOG_READ))
                .map(view -> new Visibility(false, view.tables()))
                // neither of the two permissions: the usual explicit refusal (403)
                .switchIfEmpty(Mono.defer(() -> this.rbacService.doIfPermission(tenant, CommonActions.CATALOG, tenant.getId(),
                        CommonActions.CATALOG_READ, Mono.<Visibility>empty()))));
    }

    @Override
    public Flux<LineageDataset> findDatasets(Tenant tenant, String search, int limit) {
        int bounded = Math.min(Math.max(limit, 1), 500);
        return visibility(tenant).flatMapMany(v -> this.repository.findDatasets(tenant, search, v.tenantWide() ? bounded : 500)
                .filter(d -> v.sees(d.getNamespace(), d.getName()))
                .take(bounded));
    }

    @Override
    public Mono<LineageGraph> findGraph(Tenant tenant, String namespace, String name, int depth) {
        if (namespace == null || namespace.isBlank() || name == null || name.isBlank()) {
            return Mono.error(StandardErrorCodes.MISSING_PARAMETER.wrapAsException("namespace, name"));
        }
        int hops = Math.min(Math.max(depth, 1), MAX_DEPTH);
        return visibility(tenant).flatMap(v -> !v.sees(namespace, name) ? Mono.<LineageGraph>empty()
                : this.repository.findDataset(tenant, namespace, name)
                .flatMap(start -> walk(tenant, start, hops, v))
                .map(graph -> v.tenantWide() ? graph : hide(graph, v)));
    }

    /**
     * Removes from the graph the datasets the caller does not see, with their edges and columns, then the
     * jobs that no longer have any visible edge (security review of 2026-10-20: a job reached through a hidden
     * dataset alone must give away neither its name nor its project). Second line: the traversal already does
     * not cross a hidden dataset anymore ({@link #expand}).
     */
    static LineageGraph hide(LineageGraph graph, Visibility v) {
        java.util.Set<String> hidden = new java.util.HashSet<>();
        for (LineageGraph.Node n : graph.getNodes()) {
            if ("dataset".equals(n.getKind()) && !v.sees(n.getNamespace(), n.getName())) {
                hidden.add(n.getId());
            }
        }
        LineageGraph out = new LineageGraph();
        graph.getEdges().stream().filter(e -> !hidden.contains(e.getFrom()) && !hidden.contains(e.getTo())).forEach(out.getEdges()::add);
        java.util.Set<String> linked = new java.util.HashSet<>();
        for (LineageGraph.Edge e : out.getEdges()) {
            linked.add(e.getFrom());
            linked.add(e.getTo());
        }
        graph.getNodes().stream()
                .filter(n -> !hidden.contains(n.getId()))
                .filter(n -> !"job".equals(n.getKind()) || linked.contains(n.getId()))
                .forEach(out.getNodes()::add);
        graph.getColumns().stream().filter(c -> !hidden.contains(c.getFromDataset()) && !hidden.contains(c.getToDataset()))
                .forEach(out.getColumns()::add);
        return out;
    }

    /**
     * Breadth-first traversal: dataset → jobs that read or write it → their datasets, {@code hops} times. In
     * partial visibility, a hidden dataset is neither added nor expanded: what is reached ONLY through it stays
     * out of the graph.
     */
    private Mono<LineageGraph> walk(Tenant tenant, LineageDataset start, int hops, Visibility visibility) {
        LineageGraph graph = new LineageGraph();
        Map<String, LineageGraph.Node> nodes = new LinkedHashMap<>();
        Set<LineageGraph.Edge> edges = new LinkedHashSet<>();
        String startId = "dataset:" + start.getNamespace() + "|" + start.getName();
        nodes.put(startId, datasetNode(start));
        Deque<String> frontier = new ArrayDeque<>(List.of(startId));
        // Iterative and bounded: at most hops levels of jobs, 200 nodes.
        return expand(tenant, frontier, nodes, edges, hops * 2, visibility)
                .then(Mono.defer(() -> {
                    graph.getNodes().addAll(nodes.values());
                    graph.getEdges().addAll(edges);
                    List<String> datasetIds = nodes.keySet().stream().filter(id -> id.startsWith("dataset:")).toList();
                    return this.repository.findColumns(tenant, datasetIds)
                            .filter(c -> nodes.containsKey(c.getFromDataset()))
                            .distinct()
                            .collectList()
                            .map(cols -> {
                                graph.getColumns().addAll(cols);
                                return graph;
                            });
                }));
    }

    private Mono<Void> expand(Tenant tenant, Deque<String> frontier, Map<String, LineageGraph.Node> nodes,
                              Set<LineageGraph.Edge> edges, int levels, Visibility visibility) {
        if (levels == 0 || frontier.isEmpty() || nodes.size() >= 200) {
            return Mono.empty();
        }
        List<String> current = new ArrayList<>(frontier);
        frontier.clear();
        return Flux.fromIterable(current).concatMap(id -> {
            Flux<LineageGraph.Edge> next;
            if (id.startsWith("job:")) {
                next = this.repository.findJobEdges(tenant, id.substring(4));
            } else {
                String[] parts = id.substring("dataset:".length()).split("\\|", 2);
                next = this.repository.findEdges(tenant, parts[0], parts[1]);
            }
            return next.concatMap(edge -> {
                String other = edge.getFrom().equals(id) ? edge.getTo() : edge.getFrom();
                if (!visibility.tenantWide() && other.startsWith("dataset:")) {
                    String[] seen = other.substring("dataset:".length()).split("\\|", 2);
                    if (seen.length < 2 || !visibility.sees(seen[0], seen[1])) {
                        // a hidden dataset: no node, no edge, no expansion beyond (review of 2026-10-20)
                        return Mono.empty();
                    }
                }
                edges.add(edge);
                if (nodes.containsKey(other) || nodes.size() >= 200) {
                    return Mono.empty();
                }
                frontier.add(other);
                if (other.startsWith("job:")) {
                    return this.repository.findJobNode(tenant, other.substring(4))
                            .defaultIfEmpty(new LineageGraph.Node(other, "job", null, other.substring(4), null, null))
                            .doOnNext(n -> nodes.put(other, n)).then();
                }
                String[] parts = other.substring("dataset:".length()).split("\\|", 2);
                return this.repository.findDataset(tenant, parts[0], parts[1])
                        .map(LineageManager::datasetNode)
                        .defaultIfEmpty(new LineageGraph.Node(other, "dataset", parts[0], parts[1], null, null))
                        .doOnNext(n -> nodes.put(other, n)).then();
            });
        }).then(Mono.defer(() -> expand(tenant, frontier, nodes, edges, levels - 1, visibility)));
    }

    private static LineageGraph.Node datasetNode(LineageDataset d) {
        return new LineageGraph.Node("dataset:" + d.getNamespace() + "|" + d.getName(), "dataset", d.getNamespace(), d.getName(),
                d.getLastProjectId(), d.getQualityStatus());
    }

    @Override
    public Mono<List<Map<String, Object>>> findRunLineage(Tenant tenant, String jobId, String runId) {
        // The permission to read the run (and its job): that of GET /jobs/{id}/runs/{id}.
        return this.jobs.getObject().findRunByJobIdAndRunId(tenant, jobId, runId)
                .flatMap(t -> this.repository.findRunEvents(tenant, runId).collectList());
    }

    @Override
    public Mono<RunQuality> findRunQuality(Tenant tenant, String jobId, String runId) {
        return this.jobs.getObject().findRunByJobIdAndRunId(tenant, jobId, runId)
                .flatMap(t -> this.repository.findQuality(tenant, runId));
    }

    // ── Tools ─────────────────────────────────────────────────────────────────────────────────

    private static String text(Object value, String fallback) {
        return value instanceof String s && !s.isBlank() ? s : fallback;
    }

    private static String bounded(String value, int max) {
        if (value == null) {
            return null;
        }
        return value.length() > max ? value.substring(0, max) : value;
    }

    private static Instant instant(Object value, Instant fallback) {
        if (value instanceof String s) {
            try {
                return java.time.OffsetDateTime.parse(s).toInstant();
            } catch (DateTimeParseException e) {
                try {
                    return Instant.parse(s);
                } catch (DateTimeParseException ignored) {
                    return fallback;
                }
            }
        }
        return fallback;
    }

    /** A stable event id: replaying the end of a run does not write the same one twice. */
    static String id(String runId, String payload) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest((runId + "\n" + payload).getBytes(java.nio.charset.StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest, 0, 24);
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
