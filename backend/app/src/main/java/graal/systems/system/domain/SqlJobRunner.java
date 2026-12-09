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
 * Le job SQL (F3.3, lot L05) : une instruction de LECTURE exécutée par graal-api sur un entrepôt du
 * locataire, à travers la façade SQL (le même classifieur que {@code POST /datawarehouses/{id}/queries},
 * la même garde de plan sur le Trino de la plateforme), sans pod ni image. Le résultat va dans une
 * table Iceberg du schéma de l'entrepôt ({@code CREATE TABLE … AS}, Trino de la plateforme seulement)
 * ou dans un fichier CSV / JSON Lines du lac de données du locataire.
 *
 * <h2>Droits</h2>
 * <p>Créer ou modifier le job exige de LIRE l'entrepôt ({@code /datawarehouse/read}, contrôlé par
 * {@code findDataWarehouseById}), comme l'interroger ; le lancer aussi, sous l'identité du lanceur.
 * L'exécution elle-même tourne ensuite sous l'identité système du locataire, comme les événements
 * d'un run Kubernetes ({@code RunEventWatcher}) : le secret d'un moteur externe ne quitte jamais le
 * serveur.</p>
 *
 * <h2>Cycle de vie</h2>
 * <p>{@link #prepare} vérifie tout ce qui peut l'être AVANT d'écrire le statut (entrepôt lisible,
 * moteur joignable : 501 {@code datawarehouse.*} s'il manque un pilote ou le Trino de la plateforme) ;
 * {@link #start} n'est appelé qu'une fois le run écrit en base, et exécute en tâche de fond : événement
 * {@code running}, requête, écriture du résultat, événement {@code complete} (résultats dans
 * {@code run.metadata.results}) ou {@code failed} (avec le motif). <strong>Limites assumées</strong> :
 * l'exécution vit dans la réplique qui a lancé le run (un redémarrage la perd : le run reste
 * {@code running}, comme une exécution de workflow) ; tuer le run ne coupe pas la requête en cours,
 * bornée par le délai du job.</p>
 */
@Slf4j
@Service
public class SqlJobRunner {

    public static final String DEFAULT_FOLDER = "sql-results";
    /** Le stockage objet du lac du locataire (métadonnées {@code datalake-blob-storage-*}). */
    static final String DATALAKE = "datalake";
    private static final Pattern PATH = Pattern.compile("[A-Za-z0-9][A-Za-z0-9_./-]{0,250}");

    private final DataWarehouseManagerInputPort dataWarehouseManagerInputPort;
    private final DataWarehouseSqlAdapter dataWarehouseSqlAdapter;
    private final SecretManagerInputPort secretManagerInputPort;
    private final DataManagerInputPort dataManagerInputPort;
    private final EventManagerInputPort eventManagerInputPort;
    private final graal.systems.security.rbac.RbacService rbacService;
    /** La clé des métadonnées du run qui porte l'entrepôt validé par {@code prepare}. */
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
     * La définition d'un job SQL (création, modification) : options cohérentes, instruction de LECTURE
     * classée, entrepôt LISIBLE par l'appelant, sortie table seulement sur le Trino de la plateforme.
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
     * Avant d'écrire le run : l'entrepôt est-il toujours lisible par le lanceur, son moteur joignable ?
     * Rend le run marqué {@code running}.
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
                        // L'entrepôt VALIDÉ (droits du lanceur compris) est figé dans le run : start le relit par son identifiant,
                        // il ne refait pas la recherche du Trino du locataire sous l'identité système (revue du 2026-11-07).
                        if (run.getMetadata() == null) {
                            run.setMetadata(new Metadata());
                        }
                        run.getMetadata().set(WAREHOUSE_KEY, dataWarehouse.getId());
                        run.setStatus("running");
                        return run;
                    });
        });
    }

    /** Exécute le run en tâche de fond, sous l'identité système du locataire. N'échoue jamais l'appelant. */
    public void start(Tenant tenant, Job job, JobRun run) {
        SqlOptions options = (SqlOptions) job.getOptions();
        Instant started = Instant.now();
        Mono<Void> execution = emit(tenant, job, run, "started", "SQL statement started", "running", null)
                // Le MÊME entrepôt que celui validé par prepare (nommé, ou Trino du locataire pour output=table), sous
                // l'identité système : les droits du lanceur ont été vérifiés par checkDefinition et prepare.
                .then(SystemAuthentications.runAsSystem(frozenWarehouse(tenant, options, run), tenant.getId(), this.issuerOrigin))
                .flatMap(dataWarehouse -> execute(tenant, job, run, options, dataWarehouse))
                .flatMap(results -> {
                    results.put("elapsed_ms", Duration.between(started, Instant.now()).toMillis());
                    return emit(tenant, job, run, "complete", "Done!", "complete", results);
                })
                .onErrorResume(e -> {
                    log.warn("Job SQL {} / run {} en échec : {}", job.getId(), run.getId(), e.getMessage());
                    Map<String, Object> results = new LinkedHashMap<>();
                    results.put("error", e instanceof InternalException ? e.getMessage() : e.getClass().getSimpleName() + ": " + e.getMessage());
                    return emit(tenant, job, run, "failed", "Oups...", "failed", results);
                });
        execution.subscribeOn(Schedulers.boundedElastic())
                .subscribe(null, e -> log.error("Job SQL {} / run {} : événement de fin non écrit", job.getId(), run.getId(), e));
    }

    private Mono<Map<String, Object>> execute(Tenant tenant, Job job, JobRun run, SqlOptions options, DataWarehouse dataWarehouse) {
        SqlStatement statement = classify(options.getStatement());
        long asked = job.getTimeoutSeconds() == null || job.getTimeoutSeconds() <= 0 ? this.maxSeconds : job.getTimeoutSeconds();
        int timeout = (int) Math.min(this.maxSeconds, Math.max(1, asked));
        if (SqlOptions.OUTPUT_TABLE.equals(options.getOutput())) {
            return this.dataWarehouseSqlAdapter.createTableAs(tenant, dataWarehouse, statement, options.getTable(),
                            SqlOptions.MODE_REPLACE.equals(options.getMode()), timeout)
                    .map(rows -> {
                        Map<String, Object> results = new LinkedHashMap<>();
                        results.put("output", SqlOptions.OUTPUT_TABLE);
                        if (graal.systems.system.DataWarehouseEngines.isDedicatedTrino(dataWarehouse)) {
                            // ADR 0104, D3 : la table du lac du locataire, écrite par le Trino du locataire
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
        // Le fichier va au lac du locataire : s'il n'est pas provisionné, le dire AVANT la requête, et dire
        // quoi (prod, 2026-10-30, job 3767838d : la requête tournait, puis le run échouait sur « Tenant is
        // misconfigured », sans plus, et sans aucune ligne de journal qui nomme la clé).
        String missing = graal.systems.core.TenantStorage.missing(tenant.getMetadata(), DATALAKE);
        if (missing != null) {
            return Mono.error(graal.systems.core.TenantStorage.notConfigured(DATALAKE, missing,
                    "a file output is written to the tenant data lake; output=table (the tenant's Trino) does not need it"));
        }
        return engineSecret(tenant, dataWarehouse)
                .map(java.util.Optional::of).defaultIfEmpty(java.util.Optional.empty())
                .flatMap(secret -> this.dataWarehouseSqlAdapter.queryForJob(tenant, dataWarehouse, secret.orElse(null), statement, cap, timeout))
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

    /** Le dossier du lac : {@code path} de l'utilisateur (relatif, sans {@code ..}), sinon {@code sql-results/<job>/<run>}. */
    static String folder(SqlOptions options, Job job, JobRun run) {
        String path = StringUtils.trimToNull(options.getPath());
        if (path == null) {
            return DEFAULT_FOLDER + "/" + job.getId() + "/" + run.getId();
        }
        return StringUtils.removeEnd(path, "/");
    }

    /** Le motif du refus d'une définition, ou {@code null}. Visible pour les tests. */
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
            // Un Trino dédié lit le lac sous le compte interne du moteur (graal_reader) : le lanceur doit pouvoir LIRE le catalogue.
            return resolved.flatMap(dw -> graal.systems.system.DataWarehouseEngines.isDedicatedTrino(dw)
                    ? this.rbacService.doIfPermission(tenant, CommonActions.TENANT, tenant.getId(), CommonActions.CATALOG_READ, Mono.just(dw))
                    : Mono.just(dw));
        }
        // La table s'écrit dans le lac (ADR 0113) : le lanceur doit pouvoir LIRE et ÉDITER le catalogue du locataire,
        // le moteur écrivant sous son propre principal, pas sous le sien.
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
     * L'entrepôt qui exécute : celui du job, ou pour {@code output=table} le Trino du locataire (ADR 0104, D3). Un
     * entrepôt nommé qui n'est ni le Trino de la plateforme (legacy) ni un Trino dédié est refusé en 400 : la table
     * ne s'écrit jamais ailleurs que là où le job le dit.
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
     * L'entrepôt que {@code prepare} a validé, relu par son identifiant ; à défaut (run écrit avant ce correctif), la
     * résolution d'avant. Le Trino du locataire n'est JAMAIS recherché ici pour un run préparé.
     */
    private Mono<DataWarehouse> frozenWarehouse(Tenant tenant, SqlOptions options, JobRun run) {
        Object frozen = run.getMetadata() == null ? null : run.getMetadata().any().get(WAREHOUSE_KEY);
        if (frozen == null) {
            return resolveWarehouse(tenant, options);
        }
        return this.dataWarehouseManagerInputPort.findDataWarehouseById(tenant, String.valueOf(frozen))
                .switchIfEmpty(Mono.error(() -> StandardErrorCodes.DATAWAREHOUSE_NOT_FOUND.wrapAsException(String.valueOf(frozen))));
    }

    /** Le mot de passe d'un moteur EXTERNE, ouvert sous l'identité système ; vide pour Trino. */
    private Mono<Secret> engineSecret(Tenant tenant, DataWarehouse dataWarehouse) {
        if (graal.systems.system.DataWarehouseEngines.isPlatformTrino(dataWarehouse) || StringUtils.isBlank(dataWarehouse.getPassword())) {
            return Mono.empty();
        }
        return SystemAuthentications.runAsSystem(this.secretManagerInputPort.findSecretById(tenant, dataWarehouse.getPassword()),
                tenant.getId(), this.issuerOrigin);
    }

    /** CSV RFC 4180 : en-tête, virgules, guillemets doublés, toute cellule qui en a besoin entre guillemets. */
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
        // Une cellule qui commencerait par = + - @ est neutralisée (injection de formule à l'ouverture).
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
