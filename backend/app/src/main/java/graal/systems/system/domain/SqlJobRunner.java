package graal.systems.system.domain;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.BlobMetadata;
import graal.systems.core.BytesBlob;
import graal.systems.core.FeatureDisabledException;
import graal.systems.core.InternalException;
import graal.systems.core.Metadata;
import graal.systems.core.Secret;
import graal.systems.core.SystemAuthentications;
import graal.systems.core.Tenant;
import graal.systems.security.rbac.CommonActions;
import graal.systems.system.DataWarehouse;
import graal.systems.system.DataWarehouseQueryResult;
import graal.systems.system.Event;
import graal.systems.system.Job;
import graal.systems.system.JobRun;
import graal.systems.system.SqlOptions;
import graal.systems.system.SqlStatement;
import graal.systems.system.StandardErrorCodes;
import graal.systems.system.adapter.DataWarehouseSqlAdapter;
import graal.systems.system.domain.sql.ReadOnlySqlClassifier;
import graal.systems.system.port.DataManagerInputPort;
import graal.systems.system.port.DataWarehouseManagerInputPort;
import graal.systems.system.port.EventManagerInputPort;
import graal.systems.system.port.SecretManagerInputPort;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Service;
import org.springframework.util.MimeType;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * The SQL job (F3.3, lot L05): a READ statement executed by graal-api on a warehouse of the
 * tenant, through the SQL facade (the same classifier as {@code POST /datawarehouses/{id}/queries},
 * the same plan guard on the platform's Trino), without pod or image. The result goes into an
 * Iceberg table of the warehouse's schema ({@code CREATE TABLE … AS}, platform Trino only)
 * or into a CSV / JSON Lines file of the tenant's datalake.
 *
 * <h2>Permissions</h2>
 * <p>Creating or modifying the job requires READING the warehouse ({@code /datawarehouse/read}, checked by
 * {@code findDataWarehouseById}), like querying it; launching it too, under the identity of the launcher.
 * The execution itself then runs under the system identity of the tenant, like the events
 * of a Kubernetes run ({@code RunEventWatcher}): the secret of an external engine never leaves the
 * server.</p>
 *
 * <h2>Lifecycle</h2>
 * <p>{@link #prepare} checks everything that can be checked BEFORE writing the status (warehouse readable,
 * engine reachable: 501 {@code datawarehouse.*} if a driver or the platform's Trino is missing);
 * {@link #start} is only called once the run is written to the database, and runs in the background:
 * {@code running} event, query, writing of the result, {@code complete} event (results in
 * {@code run.metadata.results}) or {@code failed} (with the reason). <strong>Accepted limits</strong>:
 * the execution lives in the replica that launched the run (a restart loses it: the run stays
 * {@code running}, like a workflow execution); killing the run does not cut the query in progress,
 * bounded by the job's timeout.</p>
 */
@Slf4j
@Service
public class SqlJobRunner {

    public static final String DEFAULT_FOLDER = "sql-results";
    /** The object storage of the tenant's datalake (metadata {@code datalake-blob-storage-*}). */
    static final String DATALAKE = "datalake";
    private static final Pattern PATH = Pattern.compile("[A-Za-z0-9][A-Za-z0-9_./-]{0,250}");

    private final DataWarehouseManagerInputPort dataWarehouseManagerInputPort;
    private final DataWarehouseSqlAdapter dataWarehouseSqlAdapter;
    private final SecretManagerInputPort secretManagerInputPort;
    private final DataManagerInputPort dataManagerInputPort;
    private final EventManagerInputPort eventManagerInputPort;
    private final graal.systems.security.rbac.RbacService rbacService;
    /** The key of the run metadata that carries the warehouse validated by {@code prepare}. */
    static final String WAREHOUSE_KEY = "sql_warehouse_id";
    private final String issuerOrigin;
    private final int maxRows;
    private final int maxSeconds;
    private final ObjectMapper json = JsonMapper.builder().build();

    @Autowired
    public SqlJobRunner(@Lazy DataWarehouseManagerInputPort dataWarehouseManagerInputPort,
                        DataWarehouseSqlAdapter dataWarehouseSqlAdapter,
                        @Lazy SecretManagerInputPort secretManagerInputPort,
                        @Lazy DataManagerInputPort dataManagerInputPort,
                        @Lazy EventManagerInputPort eventManagerInputPort,
                        graal.systems.security.rbac.RbacService rbacService,
                        @Value("${keycloak.issuers:}") String issuerOrigin,
                        @Value("${graal.datawarehouse.job.max-rows:1000000}") int maxRows,
                        @Value("${graal.datawarehouse.job.max-seconds:3600}") int maxSeconds) {
        this.dataWarehouseManagerInputPort = dataWarehouseManagerInputPort;
        this.dataWarehouseSqlAdapter = dataWarehouseSqlAdapter;
        this.secretManagerInputPort = secretManagerInputPort;
        this.dataManagerInputPort = dataManagerInputPort;
        this.eventManagerInputPort = eventManagerInputPort;
        this.rbacService = rbacService;
        this.issuerOrigin = issuerOrigin;
        this.maxRows = Math.max(1, maxRows);
        this.maxSeconds = Math.max(1, maxSeconds);
    }

    /**
     * The definition of a SQL job (creation, modification): consistent options, classified READ
     * statement, warehouse READABLE by the caller, table output only on the platform's Trino.
     */
    public Mono<Void> checkDefinition(Tenant tenant, Job job) {
        if (!(job.getOptions() instanceof SqlOptions options)) {
            return Mono.empty();
        }
        return Mono.defer(() -> {
            String refusal = invalid(options, this.maxRows);
            if (refusal != null) {
                return Mono.error(StandardErrorCodes.INVALID_DEFINITION.wrapAsException(refusal));
            }
            classify(options.getStatement());
            return readableWarehouse(tenant, options).then();
        });
    }

    /**
     * Before writing the run: is the warehouse still readable by the launcher, its engine reachable?
     * Returns the run marked {@code running}.
     */
    public Mono<JobRun> prepare(Tenant tenant, Job job, JobRun run) {
        SqlOptions options = (SqlOptions) job.getOptions();
        return Mono.defer(() -> {
            classify(options.getStatement());
            return readableWarehouse(tenant, options)
                    .map(dataWarehouse -> {
                        String missing = this.dataWarehouseSqlAdapter.missingFeature(dataWarehouse);
                        if (missing != null) {
                            throw new FeatureDisabledException(missing);
                        }
                        // The VALIDATED warehouse (launcher's permissions included) is frozen in the run: start reads it back by its id,
                        // it does not redo the search for the tenant's Trino under the system identity (review of 2026-11-07).
                        if (run.getMetadata() == null) {
                            run.setMetadata(new Metadata());
                        }
                        run.getMetadata().set(WAREHOUSE_KEY, dataWarehouse.getId());
                        run.setStatus("running");
                        return run;
                    });
        });
    }

    /** Runs the run in the background, under the tenant's system identity. Never fails the caller. */
    public void start(Tenant tenant, Job job, JobRun run) {
        SqlOptions options = (SqlOptions) job.getOptions();
        Instant started = Instant.now();
        Mono<Void> execution = emit(tenant, job, run, "started", "SQL statement started", "running", null)
                // The SAME warehouse as the one validated by prepare (named, or the tenant's Trino for output=table), under
                // the system identity: the launcher's permissions were checked by checkDefinition and prepare.
                .then(SystemAuthentications.runAsSystem(frozenWarehouse(tenant, options, run), tenant.getId(), this.issuerOrigin))
                .flatMap(dataWarehouse -> execute(tenant, job, run, options, dataWarehouse))
                .flatMap(results -> {
                    results.put("elapsed_ms", Duration.between(started, Instant.now()).toMillis());
                    return emit(tenant, job, run, "complete", "Done!", "complete", results);
                })
                .onErrorResume(e -> {
                    log.warn("SQL job {} / run {} failed: {}", job.getId(), run.getId(), e.getMessage());
                    Map<String, Object> results = new LinkedHashMap<>();
                    results.put("error", e instanceof InternalException ? e.getMessage() : e.getClass().getSimpleName() + ": " + e.getMessage());
                    return emit(tenant, job, run, "failed", "Oops...", "failed", results);
                });
        execution.subscribeOn(Schedulers.boundedElastic())
                .subscribe(null, e -> log.error("SQL job {} / run {}: end event not written", job.getId(), run.getId(), e));
    }

    private Mono<Map<String, Object>> execute(Tenant tenant, Job job, JobRun run, SqlOptions options, DataWarehouse dataWarehouse) {
        SqlStatement statement = classify(options.getStatement());
        long asked = job.getTimeoutSeconds() == null || job.getTimeoutSeconds() <= 0 ? this.maxSeconds : job.getTimeoutSeconds();
        int timeout = (int) Math.min(this.maxSeconds, Math.max(1, asked));
        if (SqlOptions.OUTPUT_TABLE.equals(options.getOutput())) {
            return this.dataWarehouseSqlAdapter.createTableAs(tenant, dataWarehouse, statement, options.getTable(),
                            SqlOptions.MODE_REPLACE.equals(options.getMode()), timeout, job.getId())
                    .map(rows -> {
                        Map<String, Object> results = new LinkedHashMap<>();
                        results.put("output", SqlOptions.OUTPUT_TABLE);
                        if (graal.systems.system.DataWarehouseEngines.isDedicatedTrino(dataWarehouse)) {
                            // ADR 0104, D3: the table of the tenant's datalake, written by the tenant's Trino
                            results.put("table", "iceberg." + graal.systems.system.TenantSchemas.of(tenant) + "." + options.getTable());
                        } else {
                            Metadata metadata = dataWarehouse.getMetadata();
                            Object catalog = metadata == null ? null : metadata.any().get("catalog");
                            Object schema = metadata == null ? null : metadata.any().get("schema");
                            results.put("table", (catalog == null ? "" : catalog + ".") + (schema == null ? "" : schema + ".") + options.getTable());
                        }
                        results.put("rows", rows);
                        return results;
                    });
        }
        int cap = options.getMaxRows() == null ? this.maxRows : Math.min(options.getMaxRows(), this.maxRows);
        // The file goes to the tenant's datalake: if it is not provisioned, say so BEFORE the query, and say
        // what (prod, 2026-10-30, job 3767838d: the query ran, then the run failed on "Tenant is
        // misconfigured", nothing more, and without any log line naming the key).
        String missing = graal.systems.core.TenantStorage.missing(tenant.getMetadata(), DATALAKE);
        if (missing != null) {
            return Mono.error(graal.systems.core.TenantStorage.notConfigured(DATALAKE, missing,
                    "a file output is written to the tenant data lake; output=table (the tenant's Trino) does not need it"));
        }
        return engineSecret(tenant, dataWarehouse)
                .map(java.util.Optional::of).defaultIfEmpty(java.util.Optional.empty())
                .flatMap(secret -> this.dataWarehouseSqlAdapter.queryForJob(tenant, dataWarehouse, secret.orElse(null), statement, cap, timeout, job.getId()))
                .flatMap(result -> {
                    String folder = folder(options, job, run);
                    boolean csv = !SqlOptions.FORMAT_JSON.equals(options.getFormat());
                    String filename = csv ? "result.csv" : "result.jsonl";
                    byte[] bytes = csv ? csv(result) : jsonLines(result);
                    BlobMetadata metadata = new BlobMetadata();
                    metadata.setFilename(filename);
                    metadata.setSize((long) bytes.length);
                    metadata.setContentType(csv ? new MimeType("text", "csv", StandardCharsets.UTF_8) : new MimeType("application", "x-ndjson"));
                    BytesBlob blob = new BytesBlob(metadata, bytes);
                    return SystemAuthentications.runAsSystem(this.dataManagerInputPort.uploadFile(tenant, folder, Flux.just(blob)), tenant.getId(), this.issuerOrigin)
                            .then(Mono.fromSupplier(() -> {
                                Map<String, Object> results = new LinkedHashMap<>();
                                results.put("output", SqlOptions.OUTPUT_FILE);
                                results.put("path", folder + "/" + filename);
                                results.put("format", csv ? SqlOptions.FORMAT_CSV : SqlOptions.FORMAT_JSON);
                                results.put("rows", result.getRows().size());
                                results.put("bytes", bytes.length);
                                results.put("columns", result.getColumns().stream().map(DataWarehouseQueryResult.Column::getName).toList());
                                results.put("truncated", result.isTruncated());
                                return results;
                            }));
                });
    }

    /**
     * The datalake folder: the user's {@code path} (relative, without {@code ..}), otherwise
     * {@code sql-results/<job>/<run>}.
     */
    static String folder(SqlOptions options, Job job, JobRun run) {
        String path = StringUtils.trimToNull(options.getPath());
        if (path == null) {
            return DEFAULT_FOLDER + "/" + job.getId() + "/" + run.getId();
        }
        return StringUtils.removeEnd(path, "/");
    }

    /** The reason for refusing a definition, or {@code null}. Visible for tests. */
    static String invalid(SqlOptions options, int maxRows) {
        if (StringUtils.isBlank(options.getDatawarehouseId())) {
            return "datawarehouse_id is mandatory";
        }
        if (StringUtils.isBlank(options.getStatement())) {
            return "statement is mandatory";
        }
        String output = StringUtils.defaultIfBlank(options.getOutput(), SqlOptions.OUTPUT_FILE);
        options.setOutput(output);
        if (!SqlOptions.OUTPUT_FILE.equals(output) && !SqlOptions.OUTPUT_TABLE.equals(output)) {
            return "output must be file or table";
        }
        String mode = StringUtils.defaultIfBlank(options.getMode(), SqlOptions.MODE_CREATE);
        options.setMode(mode);
        if (!SqlOptions.MODE_CREATE.equals(mode) && !SqlOptions.MODE_REPLACE.equals(mode)) {
            return "mode must be create or replace";
        }
        if (SqlOptions.OUTPUT_TABLE.equals(output)
                && (options.getTable() == null || !Pattern.matches("[a-z_][a-z0-9_]{0,62}", options.getTable()))) {
            return "table must match [a-z_][a-z0-9_]{0,62}";
        }
        String format = StringUtils.defaultIfBlank(options.getFormat(), SqlOptions.FORMAT_CSV);
        options.setFormat(format);
        if (!SqlOptions.FORMAT_CSV.equals(format) && !SqlOptions.FORMAT_JSON.equals(format)) {
            return "format must be csv or json";
        }
        String path = StringUtils.trimToNull(options.getPath());
        if (path != null && (!PATH.matcher(path).matches() || path.contains("..") || path.contains("//"))) {
            return "path must be a relative folder of the data lake, without ..";
        }
        if (options.getMaxRows() != null && (options.getMaxRows() < 1 || options.getMaxRows() > maxRows)) {
            return "max_rows must be between 1 and " + maxRows;
        }
        if (options.isGpu()) {
            return "GPU unavailable for a SQL job";
        }
        return null;
    }

    private static SqlStatement classify(String sql) {
        SqlStatement statement = ReadOnlySqlClassifier.classify(sql);
        if (statement.kind() != SqlStatement.Kind.SELECT) {
            throw StandardErrorCodes.DATAWAREHOUSE_QUERY_FORBIDDEN.wrapAsException("a SQL job runs a SELECT (WITH, VALUES, TABLE), not " + statement.kind());
        }
        return statement;
    }

    private Mono<DataWarehouse> readableWarehouse(Tenant tenant, SqlOptions options) {
        Mono<DataWarehouse> resolved = resolveWarehouse(tenant, options);
        if (!SqlOptions.OUTPUT_TABLE.equals(options.getOutput())) {
            // A dedicated Trino reads the datalake under the engine's internal account (graal_reader): the launcher must be able
            // to READ the catalog.
            return resolved.flatMap(dw -> graal.systems.system.DataWarehouseEngines.isDedicatedTrino(dw)
                    ? this.rbacService.doIfPermission(tenant, CommonActions.TENANT, tenant.getId(), CommonActions.CATALOG_READ, Mono.just(dw))
                    : Mono.just(dw));
        }
        // The table is written into the datalake (ADR 0113): the launcher must be able to READ and EDIT the tenant's
        // catalog,
        // the engine writing under its own principal, not under theirs.
        return this.rbacService.doIfPermission(tenant, CommonActions.TENANT, tenant.getId(), CommonActions.CATALOG_EDIT,
                this.rbacService.doIfPermission(tenant, CommonActions.TENANT, tenant.getId(), CommonActions.CATALOG_READ,
                        resolved.flatMap(dw -> graal.systems.system.DataWarehouseEngines.isDedicatedTrino(dw) && SqlOptions.MODE_REPLACE.equals(options.getMode())
                                ? this.rbacService.hasPermission(tenant, CommonActions.TENANT, tenant.getId(), CommonActions.CATALOG_DELETE)
                                        .flatMap(allowed -> Boolean.TRUE.equals(allowed) ? Mono.just(dw)
                                                : Mono.<DataWarehouse>error(StandardErrorCodes.INVALID_DEFINITION.wrapAsException(
                                                        "mode replace drops the existing table of the lake: it needs /catalog/delete")))
                                : Mono.just(dw))));
    }

    /**
     * The warehouse that executes: the job's, or for {@code output=table} the tenant's Trino (ADR 0104, D3). A
     * named warehouse that is neither the platform's Trino (legacy) nor a dedicated Trino is refused with 400: the
     * table
     * is never written anywhere other than where the job says.
     */
    private Mono<DataWarehouse> resolveWarehouse(Tenant tenant, SqlOptions options) {
        return this.dataWarehouseManagerInputPort.findDataWarehouseById(tenant, options.getDatawarehouseId())
                .switchIfEmpty(Mono.error(() -> StandardErrorCodes.DATAWAREHOUSE_NOT_FOUND.wrapAsException(options.getDatawarehouseId())))
                .flatMap(dataWarehouse -> {
                    if (!SqlOptions.OUTPUT_TABLE.equals(options.getOutput())
                            || graal.systems.system.DataWarehouseEngines.isPlatformTrino(dataWarehouse)) {
                        return Mono.just(dataWarehouse);
                    }
                    if (!graal.systems.system.DataWarehouseEngines.isDedicatedTrino(dataWarehouse)) {
                        return Mono.error(StandardErrorCodes.INVALID_DEFINITION.wrapAsException(
                                "a table output is written by a dedicated Trino: datawarehouse_id must name one"));
                    }
                    return this.dataWarehouseManagerInputPort.findTenantTrino(tenant)
                            .switchIfEmpty(Mono.error(() -> StandardErrorCodes.INVALID_DEFINITION.wrapAsException(
                                    "a table output is written by the tenant's Trino: create a dedicated Trino (infrastructure_id) and start it")));
                });
    }

    /**
     * The warehouse that {@code prepare} validated, read back by its id; failing that (run written before this fix),
     * the
     * previous resolution. The tenant's Trino is NEVER looked up here for a prepared run.
     */
    private Mono<DataWarehouse> frozenWarehouse(Tenant tenant, SqlOptions options, JobRun run) {
        Object frozen = run.getMetadata() == null ? null : run.getMetadata().any().get(WAREHOUSE_KEY);
        if (frozen == null) {
            return resolveWarehouse(tenant, options);
        }
        return this.dataWarehouseManagerInputPort.findDataWarehouseById(tenant, String.valueOf(frozen))
                .switchIfEmpty(Mono.error(() -> StandardErrorCodes.DATAWAREHOUSE_NOT_FOUND.wrapAsException(String.valueOf(frozen))));
    }

    /** The password of an EXTERNAL engine, opened under the system identity; empty for Trino. */
    private Mono<Secret> engineSecret(Tenant tenant, DataWarehouse dataWarehouse) {
        if (graal.systems.system.DataWarehouseEngines.isPlatformTrino(dataWarehouse) || StringUtils.isBlank(dataWarehouse.getPassword())) {
            return Mono.empty();
        }
        return SystemAuthentications.runAsSystem(this.secretManagerInputPort.findSecretById(tenant, dataWarehouse.getPassword()),
                tenant.getId(), this.issuerOrigin);
    }

    /** RFC 4180 CSV: header, commas, doubled quotes, every cell that needs it in quotes. */
    static byte[] csv(DataWarehouseQueryResult result) {
        StringBuilder out = new StringBuilder();
        List<String> header = new ArrayList<>();
        result.getColumns().forEach(c -> header.add(cell(c.getName())));
        out.append(String.join(",", header)).append("\r\n");
        for (List<Object> row : result.getRows()) {
            List<String> cells = new ArrayList<>(row.size());
            row.forEach(v -> cells.add(v == null ? "" : cell(String.valueOf(v))));
            out.append(String.join(",", cells)).append("\r\n");
        }
        return out.toString().getBytes(StandardCharsets.UTF_8);
    }

    private static String cell(String value) {
        // A cell that would start with = + - @ is neutralized (formula injection on opening).
        String safe = !value.isEmpty() && "=+-@".indexOf(value.charAt(0)) >= 0 && !value.matches("-?[0-9.]+([eE][-+]?[0-9]+)?") ? "'" + value : value;
        if (safe.contains(",") || safe.contains("\"") || safe.contains("\n") || safe.contains("\r")) {
            return "\"" + safe.replace("\"", "\"\"") + "\"";
        }
        return safe;
    }

    private byte[] jsonLines(DataWarehouseQueryResult result) {
        StringBuilder out = new StringBuilder();
        for (List<Object> row : result.getRows()) {
            Map<String, Object> record = new LinkedHashMap<>();
            for (int i = 0; i < result.getColumns().size() && i < row.size(); i++) {
                record.put(result.getColumns().get(i).getName(), row.get(i));
            }
            out.append(this.json.writeValueAsString(record)).append('\n');
        }
        return out.toString().getBytes(StandardCharsets.UTF_8);
    }

    private Mono<Void> emit(Tenant tenant, Job job, JobRun run, String type, String message, String status, Map<String, Object> results) {
        Event event = new Event();
        event.setTenantId(tenant.getId());
        event.setObjectType("run");
        event.setObjectId(run.getId());
        event.setType(type);
        event.setMessage(message);
        event.setAt(Instant.now());
        Metadata metadata = new Metadata();
        metadata.set("project_id", job.getProjectId());
        metadata.set("job_id", job.getId());
        metadata.set("status", status);
        if (results != null) {
            metadata.set("results", results);
        }
        event.setMetadata(metadata);
        return SystemAuthentications.runAsSystem(this.eventManagerInputPort.createEventForObjectTypeAndId(tenant, event), tenant.getId(), this.issuerOrigin)
                .then();
    }
}
