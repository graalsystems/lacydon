package graal.systems.system.iceberg;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import com.fasterxml.jackson.databind.ObjectMapper;
import graal.systems.core.FeatureDisabledException;
import graal.systems.core.AuthenticationType;
import graal.systems.core.InternalAuthentication;
import graal.systems.core.InternalException;
import graal.systems.core.SystemAuthentications;
import graal.systems.core.Tenant;
import graal.systems.core.reactive.Blocking;
import graal.systems.security.rbac.CommonActions;
import graal.systems.security.rbac.RbacService;
import graal.systems.system.TenantSchemas;
import graal.systems.system.port.JobManagerInputPort;
import graal.systems.system.port.TenantManagerInputPort;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.apache.iceberg.ManifestFile;
import org.apache.iceberg.ManifestFiles;
import org.apache.iceberg.MetadataUpdate;
import org.apache.iceberg.UpdateRequirement;
import org.apache.iceberg.Snapshot;
import org.apache.iceberg.TableMetadata;
import org.apache.iceberg.catalog.Namespace;
import org.apache.iceberg.catalog.TableIdentifier;
import org.apache.iceberg.exceptions.AlreadyExistsException;
import org.apache.iceberg.exceptions.BadRequestException;
import org.apache.iceberg.exceptions.CommitFailedException;
import org.apache.iceberg.exceptions.ForbiddenException;
import org.apache.iceberg.exceptions.NoSuchNamespaceException;
import org.apache.iceberg.exceptions.NoSuchTableException;
import org.apache.iceberg.exceptions.NotAuthorizedException;
import org.apache.iceberg.exceptions.ValidationException;
import org.apache.iceberg.io.CloseableIterable;
import org.apache.iceberg.io.FileIO;
import org.apache.iceberg.jdbc.JdbcCatalog;
import org.apache.iceberg.rest.CatalogHandlers;
import org.apache.iceberg.rest.RESTUtil;
import org.apache.iceberg.rest.requests.CreateNamespaceRequest;
import org.apache.iceberg.rest.RESTSerializers;
import org.apache.iceberg.rest.requests.CreateTableRequest;
import org.apache.iceberg.rest.requests.UpdateTableRequest;
import org.apache.iceberg.rest.responses.ConfigResponse;
import org.apache.iceberg.rest.responses.ErrorResponse;
import org.apache.iceberg.rest.responses.ListNamespacesResponse;
import org.apache.iceberg.rest.responses.LoadTableResponse;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.http.MediaType;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;
import reactor.core.publisher.Mono;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.net.URI;
import java.time.Instant;
import java.util.*;
import java.util.function.Function;

/**
 * graal-api's Iceberg REST facade (ADR 0021 D-O1, ADR 0029): the subset of Iceberg's
 * REST Catalog protocol that PyIceberg and Spark need to read and write tables, served under
 * {@code /iceberg/<tenant>/v1/**}, OUTSIDE the {@code /api/v1} contract, on top of the JDBC catalog that
 * Trino reads. A run never reaches PostgreSQL; it never receives an S3 key.
 *
 * <h2>Isolation</h2>
 * <ul>
 *   <li><strong>Namespace</strong>: a tenant sees, creates and modifies ONLY
 *       {@code t_<tenant>} ({@link TenantSchemas}). Any other namespace → 403 on write, 404 on
 *       read (existence probes of engines, 2026-10-19).</li>
 *   <li><strong>Permissions</strong>: reading requires {@code /catalog/read}, writing {@code /catalog/edit}, on
 *     the
 *       tenant (Catalog Reader / Contributor roles; the Tenant Member no longer has read since 2026-10-02).</li>
 *   <li><strong>Storage</strong>: remote S3 signing ({@code /v1/aws/s3/sign}) only signs
 *       requests toward the warehouse bucket, under the prefix {@code <warehouse>/t_<tenant>/}; a
 *       table location, a write location property or a snapshot file outside
 *       this prefix is refused at commit — otherwise a tenant could have Trino (which has
 *       the keys of the whole warehouse) read another's files.</li>
 * </ul>
 */
@Slf4j
public class IcebergRestHandler {

    static final String SIGN_ENDPOINT = "v1/aws/s3/sign";
    static final Set<String> LOCATION_PROPERTIES = Set.of(
            "write.data.path", "write.metadata.path", "write.object-storage.path", "write.folder-storage.path");

    private final IcebergCatalogs catalogs;
    private final RbacService rbacService;
    private final TenantManagerInputPort tenants;
    private final RunTokens runTokens;
    private final JobManagerInputPort jobs;
    private TenantS3Isolation isolation;
    private boolean isolationRequired = true;
    /** ADR 0087: Polaris; {@code null} = absent (tests, local loop). */
    private PolarisCatalog polaris;
    /** Rest mode: runs reach Polaris through graal-api's relay ({@link IcebergPolarisRelay}), not directly. */
    private boolean polarisRelay;
    /** ADR 0136: what the rules of the lake ask before files are handed over. */
    private LakeFiles lakeFiles = LakeFiles.NONE;
    private final ObjectMapper mapper;
    private final JsonMapper json = JsonMapper.builder().build();

    public IcebergRestHandler(IcebergCatalogs catalogs, RbacService rbacService, TenantManagerInputPort tenants) {
        this(catalogs, rbacService, tenants, null, null);
    }

    /** S3 isolation per tenant; {@code required=false}: local loopback only. */
    public IcebergRestHandler withIsolation(TenantS3Isolation isolation, boolean required) {
        this.isolation = isolation;
        this.isolationRequired = required;
        if (!required) {
            log.warn("Iceberg facade: per-tenant S3 isolation DISABLED (graal.iceberg.tenant-isolation-required=false) — "
                    + "signatures use the key of the whole warehouse. Local loop only, never in a cluster.");
        }
        return this;
    }

    /** The S3 isolation set by {@link #withIsolation} ({@code null} without a warehouse). */
    TenantS3Isolation isolation() {
        return this.isolation;
    }

    /** Polaris (ADR 0087): {@code catalog} block of the run token, freeze of the facade. */
    public IcebergRestHandler withPolaris(PolarisCatalog polaris) {
        return withPolaris(polaris, false);
    }

    /** {@code relay}: the {@code catalog} block designates graal-api's relay rather than Polaris itself. */
    public IcebergRestHandler withPolaris(PolarisCatalog polaris, boolean relay) {
        this.polaris = polaris;
        this.polarisRelay = relay;
        return this;
    }

    /** The access rules of the lake (ADR 0136): without an add-on module they ask nothing and change nothing. */
    public IcebergRestHandler withLakeFiles(LakeFiles files) {
        this.lakeFiles = files;
        return this;
    }

    /**
     * The JDBC facade no longer writes (ADR 0084 §5): frozen for the switchover (step 4.1), or flag set to
     * {@code rest} — Polaris is then master, and a write here would contradict it. EXPLICIT 503;
     * reads are still served (a run from before the switchover finishes reading).
     */
    boolean facadeWritesRefused() {
        return this.polaris != null && (this.polaris.rest() || this.polaris.settings().facadeFrozen());
    }

    private static RuntimeException facadeFrozen() {
        return new org.apache.iceberg.exceptions.ServiceUnavailableException(
                "The graal JDBC Iceberg catalog is frozen for writes: the catalog is Polaris (ADR 0087), use the catalog block of the run token");
    }

    /**
     * @param runTokens the run tokens (ADR 0029); {@code null} = {@code POST .../run-token} answers 501
     * @param jobs      to check, at issuance, that the run belongs to a job of the calling identity
     */
    public IcebergRestHandler(IcebergCatalogs catalogs, RbacService rbacService, TenantManagerInputPort tenants,
                              RunTokens runTokens, JobManagerInputPort jobs) {
        this.catalogs = catalogs;
        this.rbacService = rbacService;
        this.tenants = tenants;
        this.runTokens = runTokens;
        this.jobs = jobs;
        // The OFFICIAL mapper of the Iceberg REST protocol: field visibility, kebab-case naming and REST
        // serializers. A fresh ObjectMapper + RESTSerializers is not enough: the private request fields
        // (CreateTableRequest.name…) stayed null → 400 "Invalid table name: null" on PyIceberg's
        // create_table (measured on 2026-10-02).
        // RESTObjectMapper is not public (Iceberg package): its configuration, read from the bytecode of
        // iceberg-core 1.11.0, is reproduced identically.
        ObjectMapper m = new ObjectMapper(new com.fasterxml.jackson.core.JsonFactoryBuilder()
                .configure(com.fasterxml.jackson.core.JsonFactory.Feature.INTERN_FIELD_NAMES, false)
                .configure(com.fasterxml.jackson.core.JsonFactory.Feature.FAIL_ON_SYMBOL_HASH_OVERFLOW, false)
                .build());
        m.setVisibility(com.fasterxml.jackson.annotation.PropertyAccessor.FIELD,
                com.fasterxml.jackson.annotation.JsonAutoDetect.Visibility.ANY);
        m.configure(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);
        m.setPropertyNamingStrategy(new com.fasterxml.jackson.databind.PropertyNamingStrategies.KebabCaseStrategy());
        RESTSerializers.registerAll(m);
        this.mapper = m;
    }

    // ── Routes ─────────────────────────────────────────────────────────────────────────────────

    public Mono<ServerResponse> config(ServerRequest request) {
        return read(request, (tenant, catalog) -> ConfigResponse.builder()
                .withOverrides(ioProperties(tenant))
                .build());
    }

    public Mono<ServerResponse> listNamespaces(ServerRequest request) {
        return read(request, (tenant, catalog) -> {
            Namespace own = namespaceOf(tenant);
            ListNamespacesResponse.Builder b = ListNamespacesResponse.builder();
            if (request.queryParam("parent").filter(StringUtils::isNotBlank).isEmpty() && catalog.namespaceExists(own)) {
                b.add(own);
            }
            return b.build();
        });
    }

    public Mono<ServerResponse> createNamespace(ServerRequest request) {
        return write(request, (tenant, body) -> ruled(() -> {
            LakeRelayRules.guardLocations(this.json.readTree(body.isBlank() ? "{}" : body), null);
            return Mono.empty();
        }), (tenant, catalog, body) -> {
            CreateNamespaceRequest create = parse(body, CreateNamespaceRequest.class);
            guardNamespaceCreation(tenant, create);
            return CatalogHandlers.createNamespace(catalog, create);
        });
    }

    public Mono<ServerResponse> loadNamespace(ServerRequest request) {
        return read(request, (tenant, catalog) -> CatalogHandlers.loadNamespace(catalog, probedNamespace(request, tenant)));
    }

    public Mono<ServerResponse> namespaceExists(ServerRequest request) {
        return read(request, (tenant, catalog) -> {
            CatalogHandlers.namespaceExists(catalog, probedNamespace(request, tenant));
            return null;
        });
    }

    public Mono<ServerResponse> listTables(ServerRequest request) {
        return read(request, (tenant, catalog) -> CatalogHandlers.listTables(catalog, namespace(request, tenant)));
    }

    public Mono<ServerResponse> createTable(ServerRequest request) {
        return write(request, (tenant, body) -> ruled(() -> {
            Namespace ns = namespace(request, tenant);
            CreateTableRequest create = parse(body, CreateTableRequest.class);
            guardOwnDirectory(tenant, TableIdentifier.of(ns, create.name()), body);
            // A staged creation answers with what it takes to write and read in the table's directory.
            return caller(tenant).flatMap(c -> this.lakeFiles.create(c, create.name(), true));
        }), (tenant, catalog, body) -> {
            Namespace ns = namespace(request, tenant);
            CreateTableRequest create = parse(body, CreateTableRequest.class);
            if (create.location() != null) {
                guardLocation(tenant, create.location());
            }
            guardProperties(tenant, create.properties());
            LoadTableResponse response = create.stageCreate()
                    ? CatalogHandlers.stageTableCreate(catalog, ns, create)
                    : CatalogHandlers.createTable(catalog, ns, create);
            return withConfig(tenant, response);
        });
    }

    public Mono<ServerResponse> loadTable(ServerRequest request) {
        return read(request, tenant -> ruled(() -> {
            guardFrozenReads();
            String table = probedTable(request, tenant).name();
            return caller(tenant).flatMap(c -> this.lakeFiles.exists(c, table).then(this.lakeFiles.open(c, table)));
        }), (tenant, catalog) -> withConfig(tenant, CatalogHandlers.loadTable(catalog, probedTable(request, tenant))));
    }

    public Mono<ServerResponse> tableExists(ServerRequest request) {
        return read(request, (tenant, catalog) -> {
            CatalogHandlers.tableExists(catalog, probedTable(request, tenant));
            return null;
        });
    }

    public Mono<ServerResponse> updateTable(ServerRequest request) {
        return write(request, (tenant, body) -> ruled(() -> {
            TableIdentifier id = table(request, tenant);
            guardOwnDirectory(tenant, id, body);
            // The end of a staged creation: the table does not exist yet.
            boolean creation = parse(body, UpdateTableRequest.class).requirements().stream()
                    .anyMatch(UpdateRequirement.AssertTableDoesNotExist.class::isInstance);
            return caller(tenant).flatMap(c -> creation ? this.lakeFiles.create(c, id.name(), false) : this.lakeFiles.check(c, id.name()));
        }), (tenant, catalog, body) -> {
            TableIdentifier id = table(request, tenant);
            UpdateTableRequest update = parse(body, UpdateTableRequest.class);
            guardUpdates(tenant, this.catalogs.io(), update.updates());
            return withConfig(tenant, CatalogHandlers.updateTable(catalog, id, update));
        });
    }

    public Mono<ServerResponse> dropTable(ServerRequest request) {
        // Dropped then created again, a table of the same name would take over the files it left.
        return write(request, (tenant, body) -> ruled(() -> {
            String table = table(request, tenant).name();
            return caller(tenant).flatMap(c -> this.lakeFiles.check(c, table));
        }), (tenant, catalog, body) -> {
            CatalogHandlers.dropTable(catalog, table(request, tenant));
            return null;
        });
    }

    /**
     * {@code POST /iceberg/<tenant>/run-token} {@code {"job_id", "run_id"}} — OUTSIDE the Iceberg
     * protocol (ADR 0029). Called by the {@code pull-secrets-and-files} init container with the Keycloak
     * token of the job's identity; returns a run token valid as long as the run has not finished,
     * which the run writes to {@code /workspace/secrets/iceberg.json} in place of the Keycloak token,
     * which expires within a few minutes.
     *
     * <p>Refused (403) if the caller is not the job's identity, if the run is finished or unknown, or
     * if the call itself is authenticated by a run token: a run token does not issue another one.</p>
     */
    public Mono<ServerResponse> runToken(ServerRequest request) {
        if (this.runTokens == null || this.jobs == null) {
            return error(new FeatureDisabledException(IcebergCatalogs.FEATURE));
        }
        return request.bodyToMono(String.class).defaultIfEmpty("")
                .flatMap(body -> {
                    JsonNode node = this.json.readTree(body.isBlank() ? "{}" : body);
                    String jobId = node.path("job_id").asString("");
                    String runId = node.path("run_id").asString("");
                    if (jobId.isBlank() || runId.isBlank()) {
                        return Mono.error(new BadRequestException("job_id and run_id are required"));
                    }
                    return ReactiveSecurityContextHolder.getContext()
                            .map(SecurityContext::getAuthentication)
                            .switchIfEmpty(Mono.error(() -> new NotAuthorizedException("Not authenticated")))
                            .flatMap(auth -> {
                                String clientId = callerClientId(auth);
                                if (clientId == null) {
                                    return Mono.error(new ForbiddenException("Only the identity of the job can obtain a run token"));
                                }
                                return guardedReactive(request, CommonActions.CATALOG_READ, tenant ->
                                        SystemAuthentications.runAsSystem(
                                                this.jobs.findJobByJobId(tenant, jobId)
                                                        .filter(job -> clientId.equals(job.getIdentityId()))
                                                        .flatMap(job -> this.jobs.findRunByJobIdAndRunId(tenant, jobId, runId)
                                                                .filter(run -> RunTokenAuthenticator.acceptable(run, job, Instant.now(), Instant.now()))),
                                                tenant.getId(), null)
                                                .switchIfEmpty(Mono.error(() -> new ForbiddenException(
                                                        "No running run %s of a job of this identity", runId)))
                                                .map(run -> {
                                                    Map<String, Object> out = new LinkedHashMap<>();
                                                    String token = this.runTokens.issue(tenant.getId(), jobId, runId, clientId, Instant.now());
                                                    out.put("token", token);
                                                    out.put("token_type", "bearer");
                                                    out.put("catalog", catalogBlock(tenant, token));
                                                    return this.json.writeValueAsString(out);
                                                }));
                            });
                })
                .flatMap(payload -> ServerResponse.ok().contentType(MediaType.APPLICATION_JSON).bodyValue(payload))
                .onErrorResume(this::error);
    }

    /**
     * What the run must configure (ADR 0084 §2, §5), ADDITIVE to {@code token}: in {@code jdbc} mode,
     * the facade (previous shape, unchanged); in {@code rest} mode, Polaris — {@code uri},
     * {@code warehouse}, and the run token as OAuth2 {@code credential} against
     * {@code oauth2-server-uri} (graal-api), which returns a 10-minute Polaris JWT while the run lives.
     * This is the ONLY point the templates ({@code pull-secrets-and-files}, {@code iceberg.catalog.sh})
     * have to read to switch over: {@code /workspace/secrets/iceberg.json} keeps its shape.
     */
    Map<String, Object> catalogBlock(Tenant tenant, String token) {
        Map<String, Object> c = new LinkedHashMap<>();
        String api = StringUtils.removeEnd(this.catalogs.settings.apiUrl(), "/");
        c.put("namespace", TenantSchemas.of(tenant));
        if (this.polaris != null && this.polaris.rest()) {
            c.put("mode", "rest");
            // The relay (IcebergPolarisRelay): reachable wherever graal-api is, including from an infrastructure
            // namespace through a kubeconfig; without it, Polaris directly (graal-run namespace only).
            c.put("uri", this.polarisRelay ? api + "/iceberg/" + tenant.getId() + "/polaris" : this.polaris.settings().catalogUri());
            c.put("warehouse", this.polaris.settings().catalog());
            c.put("credential", token);
            c.put("oauth2-server-uri", api + "/iceberg/" + tenant.getId() + "/v1/oauth/tokens");
            c.put("scope", IcebergOidcIssuer.SCOPE);
            c.put("header.X-Iceberg-Access-Delegation", "vended-credentials");
        } else {
            c.put("mode", "jdbc");
            c.put("uri", api + "/iceberg/" + tenant.getId());
            c.put("token", token);
        }
        return c;
    }

    /** The identity (Keycloak CLIENT token, {@code azp}) — {@code null} for a user or a run token. */
    static String callerClientId(org.springframework.security.core.Authentication auth) {
        if (!(auth instanceof InternalAuthentication internal) || internal.getType() != AuthenticationType.CLIENT
                || internal.getUser() != null || RunTokenAuthenticator.isRunToken(auth)
                || !(internal.getPrincipal() instanceof Jwt jwt)) {
            return null;
        }
        String azp = jwt.getClaimAsString("azp");
        return StringUtils.isBlank(azp) ? null : azp.trim();
    }

    /** Metrics reports from Java clients: accepted, ignored (no data is stored). */
    public Mono<ServerResponse> reportMetrics(ServerRequest request) {
        return read(request, (tenant, catalog) -> {
            table(request, tenant);
            return null;
        });
    }

    /**
     * Remote S3 signing: the request the run wants to make, signed with the warehouse keys if —
     * and only if — it targets the tenant's prefix. Reads ({@code GET}, {@code HEAD}) under
     * {@code /catalog/read}, everything else under {@code /catalog/edit}.
     */
    public Mono<ServerResponse> sign(ServerRequest request) {
        return request.bodyToMono(String.class).defaultIfEmpty("")
                .flatMap(body -> {
                    JsonNode node = this.json.readTree(body);
                    String method = node.path("method").asString("");
                    String permission = "GET".equalsIgnoreCase(method) || "HEAD".equalsIgnoreCase(method)
                            ? CommonActions.CATALOG_READ : CommonActions.CATALOG_EDIT;
                    if (CommonActions.CATALOG_EDIT.equals(permission) && facadeWritesRefused()) {
                        return Mono.error(facadeFrozen());
                    }
                    Function<Tenant, Mono<Void>> rules = tenant -> ruled(() -> {
                        if (CommonActions.CATALOG_EDIT.equals(permission)) {
                            return Mono.empty();
                        }
                        guardFrozenReads();
                        URI uri = URI.create(node.path("uri").asString(""));
                        String key = guardS3Request(tenant, method, uri, headersOf(node));
                        return guardRead(tenant, uri, key);
                    });
                    return guarded(request, permission, rules, tenant -> {
                        URI uri = URI.create(node.path("uri").asString(""));
                        Map<String, List<String>> headers = headersOf(node);
                        guardS3Request(tenant, method, uri, headers);
                        String region = StringUtils.defaultIfBlank(node.path("region").asString(""), this.catalogs.settings.s3Region());
                        Map<String, String> signed = signerFor(tenant).sign(method, uri, headers, region, Instant.now());
                        Map<String, Object> out = new LinkedHashMap<>();
                        out.put("uri", uri.toString());
                        Map<String, List<String>> outHeaders = new LinkedHashMap<>();
                        signed.forEach((k, v) -> outHeaders.put(k, List.of(v)));
                        out.put("headers", outHeaders);
                        return this.json.writeValueAsString(out);
                    });
                })
                .flatMap(payload -> ServerResponse.ok().contentType(MediaType.APPLICATION_JSON).bodyValue(payload))
                .onErrorResume(this::error);
    }

    /**
     * The tenant's signer: STS credentials bounded to its prefix (ADR 0029 §5). Isolation required
     * and not configured ⇒ 501; STS or bucket policy failing ⇒ 503: we NEVER sign with the key
     * of the whole warehouse, except on a declared local loop ({@code tenant-isolation-required=false},
     * SeaweedFS has no STS).
     */
    S3RequestSigner signerFor(Tenant tenant) {
        if (!this.isolationRequired) {
            return new S3RequestSigner(this.catalogs.settings.s3AccessKey(), this.catalogs.settings.s3SecretKey());
        }
        if (this.isolation == null || !this.isolation.configured()) {
            throw new FeatureDisabledException("iceberg.tenant-isolation");
        }
        String keyPrefix = StringUtils.removeStart(allowedPrefix(tenant), "s3://" + this.catalogs.warehouseBucket() + "/");
        TenantS3Isolation.TenantCredentials c;
        try {
            c = this.isolation.credentials(keyPrefix);
        } catch (RuntimeException e) {
            log.warn("Iceberg facade: STS credentials or bucket policy unavailable for {}: {}", keyPrefix, e.toString());
            throw new org.apache.iceberg.exceptions.ServiceUnavailableException("Tenant storage isolation is unavailable");
        }
        return new S3RequestSigner(c.accessKey(), c.secretKey(), c.sessionToken());
    }

    private static Map<String, List<String>> headersOf(JsonNode signRequest) {
        Map<String, List<String>> headers = new LinkedHashMap<>();
        JsonNode h = signRequest.path("headers");
        for (String name : h.propertyNames()) {
            List<String> values = new ArrayList<>();
            h.path(name).forEach(v -> values.add(v.asString("")));
            headers.put(name, values);
        }
        return headers;
    }

    // ── The access rules of the lake (ADR 0136) ────────────────────────────────────────────────

    /** Who is calling, as the rules know them. */
    private Mono<LakeFiles.Caller> caller(Tenant tenant) {
        return ReactiveSecurityContextHolder.getContext()
                .map(SecurityContext::getAuthentication)
                .flatMap(auth -> Mono.justOrEmpty(LakeFiles.sessionOf(auth).map(session -> new LakeFiles.Caller(tenant, allowedPrefix(tenant),
                        session, RunTokenAuthenticator.isRunToken(auth) ? ((Jwt) auth.getPrincipal()).getClaimAsString("graal_run") : null))))
                .switchIfEmpty(Mono.error(() -> new ForbiddenException("Not allowed")));
    }

    /** {@code ask} when a module governs the reads; otherwise nothing at all. A silent or failing module is a 503. */
    private Mono<Void> ruled(java.util.function.Supplier<Mono<Void>> ask) {
        return Mono.defer(() -> this.lakeFiles.governed() ? ask.get() : Mono.<Void>empty()).onErrorMap(IcebergRestHandler::refusal);
    }

    /** A refusal of a module keeps its words; what is not a clear answer is "unavailable", never an answer. */
    private static Throwable refusal(Throwable e) {
        if (e instanceof InternalException module) {
            return module instanceof graal.systems.core.ServiceUnavailableException
                    ? new org.apache.iceberg.exceptions.ServiceUnavailableException("Lake access is unavailable")
                    : new ForbiddenException("%s", module.getError().getMessage());
        }
        if (e instanceof org.apache.iceberg.exceptions.RESTException || e instanceof ValidationException
                || e instanceof NoSuchTableException || e instanceof NoSuchNamespaceException
                || e instanceof tools.jackson.core.JacksonException || e instanceof IllegalArgumentException) {
            return e;
        }
        log.warn("Iceberg facade: refused, the rules of the lake are not known ({})", e.toString());
        return new org.apache.iceberg.exceptions.ServiceUnavailableException("Lake access is unavailable");
    }

    /** In rest mode Polaris holds the tables: what this catalog remembers of them is not what the rules describe. */
    private void guardFrozenReads() {
        if (this.polaris != null && this.polaris.rest()) {
            throw new ForbiddenException("The reads of the lake are governed: read the tables through the catalog block of the run token");
        }
    }

    /** A body may only designate the directory of its own table: see {@link LakeRelayRules#guardLocations}. */
    private void guardOwnDirectory(Tenant tenant, TableIdentifier id, String body) {
        LakeRelayRules.guardLocations(this.json.readTree(body), allowedPrefix(tenant) + id.name());
    }

    /** What a server may read otherwise than we do: "." and ".." segments, an empty one, a backslash. */
    private static final java.util.regex.Pattern AMBIGUOUS_PATH = java.util.regex.Pattern.compile("(^|/)\\.\\.?(/|$)|//|\\\\");

    /**
     * A file, or a listing, is signed for reading only if every table it belongs to is open to the caller, dropped tables
     * included. The path alone says which: a commit that names the files of another table opens nothing of it.
     */
    private Mono<Void> guardRead(Tenant tenant, URI uri, String key) {
        String query = StringUtils.defaultString(uri.getRawQuery());
        boolean listing = key.isEmpty();
        String path = listing ? queryParams(query).get("prefix") : key;
        String written = listing ? query : StringUtils.defaultString(uri.getRawPath());
        if (written.contains("+") || written.contains(";") || AMBIGUOUS_PATH.matcher(path).find()) {
            return Mono.error(new ForbiddenException("Refusing to sign the read of an ambiguous path"));
        }
        String place = "s3://" + this.catalogs.warehouseBucket() + "/" + path;
        return caller(tenant).flatMap(c -> listing ? this.lakeFiles.list(c, place) : this.lakeFiles.openFile(c, place, Mono.defer(() ->
                this.rbacService.hasPermission(tenant, CommonActions.TENANT, tenant.getId(), CommonActions.CATALOG_EDIT))));
    }

    // ── Guards ─────────────────────────────────────────────────────────────────────────────────

    static Namespace namespaceOf(Tenant tenant) {
        return Namespace.of(TenantSchemas.of(tenant));
    }

    private Namespace namespace(ServerRequest request, Tenant tenant) {
        Namespace ns = RESTUtil.decodeNamespace(request.pathVariable("namespace"));
        guardNamespace(tenant, ns);
        return ns;
    }

    private TableIdentifier table(ServerRequest request, Tenant tenant) {
        return TableIdentifier.of(namespace(request, tenant), RESTUtil.decodeString(request.pathVariable("table")));
    }

    /**
     * READING a namespace or a table: outside the tenant's namespace, 404 ("does not exist") and not 403.
     * Engines PROBE names that are not namespaces: Flink (Calcite) resolves
     * {@code graal.t_x.t} by also trying the {@code graal} namespace, and only a 404 means "no"
     * ({@code FlinkCatalog.databaseExists}) — a 403 made every Flink query fail (measured on k3d on
     * 2026-10-19). A 404 says no more than a 403: neither that another tenant exists, nor what it has.
     * Writing, creating, deleting outside the namespace remains 403 ({@link #namespace}).
     */
    static void guardProbedNamespace(Tenant tenant, Namespace ns) {
        if (!namespaceOf(tenant).equals(ns)) {
            throw new NoSuchNamespaceException("Namespace does not exist: %s", ns);
        }
    }

    private Namespace probedNamespace(ServerRequest request, Tenant tenant) {
        Namespace ns = RESTUtil.decodeNamespace(request.pathVariable("namespace"));
        guardProbedNamespace(tenant, ns);
        return ns;
    }

    private TableIdentifier probedTable(ServerRequest request, Tenant tenant) {
        Namespace ns = RESTUtil.decodeNamespace(request.pathVariable("namespace"));
        TableIdentifier id = TableIdentifier.of(ns, RESTUtil.decodeString(request.pathVariable("table")));
        if (!namespaceOf(tenant).equals(ns)) {
            throw new NoSuchTableException("Table does not exist: %s", id);
        }
        return id;
    }

    static void guardNamespace(Tenant tenant, Namespace ns) {
        if (!namespaceOf(tenant).equals(ns)) {
            throw new ForbiddenException("Namespace %s is not accessible: this tenant only reads and writes %s", ns, namespaceOf(tenant));
        }
    }

    /** The tenant's namespace, and its location (default root of its tables) under its prefix. */
    void guardNamespaceCreation(Tenant tenant, CreateNamespaceRequest create) {
        guardNamespace(tenant, create.namespace());
        if (create.properties() != null && create.properties().get("location") != null) {
            guardLocation(tenant, create.properties().get("location"));
        }
        guardProperties(tenant, create.properties());
    }

    /** {@code s3://<bucket>/[<warehouse prefix>/]t_<tenant>/} */
    String allowedPrefix(Tenant tenant) {
        String p = this.catalogs.warehousePrefix();
        return "s3://" + this.catalogs.warehouseBucket() + "/" + (p.isEmpty() ? "" : p + "/") + TenantSchemas.of(tenant) + "/";
    }

    void guardLocation(Tenant tenant, String location) {
        checkUnder(allowedPrefix(tenant), location);
    }

    /** {@code location} under {@code prefix} ({@code s3://…/}), no {@code ..}; else 403. Shared with reverse reconcile. */
    static void checkUnder(String prefix, String location) {
        checkUnder(List.of(prefix), location);
    }

    /** {@link #checkUnder(String, String)}, under one of these. */
    static void checkUnder(List<String> prefixes, String location) {
        String normalized = StringUtils.removeEnd(location.replaceFirst("^s3a?://", "s3://"), "/") + "/";
        if (prefixes.stream().noneMatch(normalized::startsWith) || normalized.contains("/../")) {
            throw new ForbiddenException("Location %s is outside of %s", location, String.join(", ", prefixes));
        }
    }

    private void guardProperties(Tenant tenant, Map<String, String> properties) {
        if (properties == null) {
            return;
        }
        properties.forEach((k, v) -> {
            if (LOCATION_PROPERTIES.contains(k) && v != null) {
                guardLocation(tenant, v);
            }
        });
    }

    /**
     * A commit can neither move the table, nor write outside the prefix, nor add a snapshot with a
     * file (manifest list, manifest, data or delete file) that is outside the tenant's
     * prefix.
     */
    void guardUpdates(Tenant tenant, FileIO io, List<MetadataUpdate> updates) {
        for (MetadataUpdate update : updates) {
            if (update instanceof MetadataUpdate.SetLocation set) {
                guardLocation(tenant, set.location());
            } else if (update instanceof MetadataUpdate.SetProperties set) {
                guardProperties(tenant, set.updated());
            } else if (update instanceof MetadataUpdate.AddSnapshot add) {
                guardSnapshot(tenant, io, add.snapshot());
            } else if (update instanceof MetadataUpdate.SetStatistics stats && stats.statisticsFile() != null) {
                // A statistics file (Puffin) is read by Trino: same prefix as the data.
                guardLocation(tenant, stats.statisticsFile().path());
            } else if (update instanceof MetadataUpdate.SetPartitionStatistics stats && stats.partitionStatisticsFile() != null) {
                guardLocation(tenant, stats.partitionStatisticsFile().path());
            }
        }
    }

    /**
     * Bounds on reading the manifests of a commit (debt 49, 2026-10-02): a giant commit must not
     * hold a graal-api thread indefinitely. Beyond them, the commit is refused (400) — a legitimate
     * writer splits its commits well below that.
     */
    static final int MAX_MANIFESTS_PER_COMMIT = 10_000;
    static final long MAX_FILES_PER_COMMIT = 1_000_000L;
    static final java.time.Duration MAX_COMMIT_CHECK = java.time.Duration.ofSeconds(60);

    private void guardSnapshot(Tenant tenant, FileIO io, Snapshot snapshot) {
        checkSnapshotFiles(io, snapshot, p -> guardLocation(tenant, p));
    }

    /**
     * Every file of a snapshot (manifest list, manifests, data and delete files) goes through
     * {@code guard}, within the bounds above. Shared by the facade (commit) and the reverse
     * reconciliation of Polaris (snapshots after the switchover).
     */
    static void checkSnapshotFiles(FileIO io, Snapshot snapshot, java.util.function.Consumer<String> guard) {
        if (snapshot.manifestListLocation() != null) {
            guard.accept(snapshot.manifestListLocation());
        }
        List<ManifestFile> manifests = snapshot.allManifests(io);
        if (manifests.size() > MAX_MANIFESTS_PER_COMMIT) {
            throw new BadRequestException("Commit refused: %s manifests, at most %s are checked", manifests.size(), MAX_MANIFESTS_PER_COMMIT);
        }
        Instant deadline = Instant.now().plus(MAX_COMMIT_CHECK);
        long[] files = {0};
        java.util.function.Consumer<String> check = p -> {
            if (++files[0] > MAX_FILES_PER_COMMIT) {
                throw new BadRequestException("Commit refused: more than %s files to check", MAX_FILES_PER_COMMIT);
            }
            if ((files[0] & 1023) == 0 && Instant.now().isAfter(deadline)) {
                throw new BadRequestException("Commit refused: its files could not be checked within %s", MAX_COMMIT_CHECK);
            }
            guard.accept(p);
        };
        for (ManifestFile manifest : manifests) {
            guard.accept(manifest.path());
            if (Instant.now().isAfter(deadline)) {
                throw new BadRequestException("Commit refused: its files could not be checked within %s", MAX_COMMIT_CHECK);
            }
            try {
                if (manifest.content() == org.apache.iceberg.ManifestContent.DATA) {
                    try (CloseableIterable<String> paths = CloseableIterable.transform(
                            ManifestFiles.read(manifest, io), f -> f.location())) {
                        paths.forEach(check);
                    }
                } else {
                    try (CloseableIterable<String> paths = CloseableIterable.transform(
                            ManifestFiles.readDeleteManifest(manifest, io, null), f -> f.location())) {
                        paths.forEach(check);
                    }
                }
            } catch (java.io.IOException e) {
                throw new BadRequestException("Cannot read manifest %s: %s", manifest.path(), e.getMessage());
            }
        }
    }

    /** Parameters accepted on an OBJECT request: read, versions, and multipart upload. */
    static final Set<String> OBJECT_PARAMS = Set.of("versionId", "partNumber", "uploadId", "uploads");
    /** Parameters accepted on the bucket LIST (the only bucket operation signed). */
    static final Set<String> LIST_PARAMS = Set.of(
            "list-type", "prefix", "delimiter", "max-keys", "continuation-token", "start-after", "encoding-type", "marker");
    /**
     * Headers that change the NATURE of an S3 request and that the signature never allows: copy
     * from another key (reading another tenant's data), ACLs and permissions (object made
     * public), website, tags, locking. Refused (403) even if the client does not ask for them to be
     * signed: S3 requires every {@code x-amz-*} present to be signed, but we do not bet on it.
     */
    static boolean forbiddenHeader(String lower) {
        return lower.startsWith("x-amz-copy-source") || lower.equals("x-amz-acl") || lower.startsWith("x-amz-grant-")
                || lower.startsWith("x-amz-website-") || lower.equals("x-amz-tagging") || lower.startsWith("x-amz-tagging-")
                || lower.startsWith("x-amz-object-lock-") || lower.equals("x-amz-bypass-governance-retention");
    }

    /**
     * An S3 request is signed only if it targets the warehouse bucket under {@code t_<tenant>/},
     * with a method, parameters and headers from an allowlist (security review of
     * 2026-10-02): otherwise a valid signature allows copying another tenant's key
     * ({@code x-amz-copy-source}), a public ACL, or a subresource ({@code ?acl}, {@code ?policy},
     * {@code ?tagging}, {@code ?retention}, {@code ?legal-hold}…) that the path guard does not see.
     */
    String guardS3Request(Tenant tenant, String method, URI uri, Map<String, List<String>> headers) {
        String m = StringUtils.defaultString(method).toUpperCase(java.util.Locale.ROOT);
        if (!Set.of("GET", "HEAD", "PUT", "DELETE", "POST").contains(m)) {
            throw new ForbiddenException("Refusing to sign a %s request", method);
        }
        if (headers != null) {
            for (String name : headers.keySet()) {
                if (forbiddenHeader(StringUtils.defaultString(name).toLowerCase(java.util.Locale.ROOT))) {
                    throw new ForbiddenException("Refusing to sign a request carrying %s", name);
                }
            }
        }
        Map<String, String> params = queryParams(uri.getRawQuery());
        String bucket = this.catalogs.warehouseBucket();
        URI endpoint = URI.create(this.catalogs.settings.s3PublicEndpoint());
        // Same scheme and same port as the warehouse S3, without credentials in the URI (debt 50):
        // an identical host on another port can be another service.
        if (uri.getRawUserInfo() != null || !StringUtils.equalsIgnoreCase(uri.getScheme(), endpoint.getScheme())
                || effectivePort(uri) != effectivePort(endpoint)) {
            throw new ForbiddenException("Refusing to sign a request outside of the warehouse endpoint");
        }
        String path = StringUtils.defaultString(uri.getRawPath());
        String key;
        if (uri.getHost() != null && uri.getHost().equals(bucket + "." + endpoint.getHost())) {
            key = StringUtils.removeStart(path, "/");             // virtual-hosted
        } else if (uri.getHost() != null && uri.getHost().equals(endpoint.getHost()) && path.startsWith("/" + bucket + "/")) {
            key = path.substring(bucket.length() + 2);           // path-style
        } else if (uri.getHost() != null && uri.getHost().equals(endpoint.getHost()) && (path.equals("/" + bucket) || path.equals("/" + bucket + "/"))) {
            key = "";
        } else {
            throw new ForbiddenException("Refusing to sign a request outside of the warehouse bucket");
        }
        String prefix = StringUtils.removeStart(allowedPrefix(tenant), "s3://" + bucket + "/");
        String decodedKey = java.net.URLDecoder.decode(key.replace("+", "%2B"), java.nio.charset.StandardCharsets.UTF_8);
        if (decodedKey.contains("/../") || decodedKey.startsWith("../") || decodedKey.endsWith("/..")) {
            throw new ForbiddenException("Refusing to sign a request with a relative path");
        }
        if (decodedKey.isEmpty()) {
            // Operation on the BUCKET: only the list, bounded to the tenant's prefix.
            // Multi-delete (`POST /<bucket>?delete`) is excluded: its body would name keys
            // that the signature (UNSIGNED-PAYLOAD) would not see.
            if (!"GET".equals(m)) {
                throw new ForbiddenException("Refusing to sign a bucket-level %s request", method);
            }
            for (String name : params.keySet()) {
                if (!LIST_PARAMS.contains(name)) {
                    throw new ForbiddenException("Refusing to sign a bucket-level request with ?%s", name);
                }
            }
            if (!StringUtils.defaultString(params.get("prefix")).startsWith(prefix)) {
                throw new ForbiddenException("Refusing to sign a bucket-level request outside of %s", prefix);
            }
            return decodedKey;
        }
        if (!decodedKey.startsWith(prefix)) {
            throw new ForbiddenException("Refusing to sign a request outside of %s", prefix);
        }
        if (Set.of("PUT", "POST").contains(m) && decodedKey.contains(".metadata.json")) {
            // graal-api writes it, once a commit has been checked. Written by a client, it could declare the files of anybody.
            throw new ForbiddenException("Refusing to sign the write of a metadata file: the catalog writes it");
        }
        for (String name : params.keySet()) {
            if (!OBJECT_PARAMS.contains(name)) {
                throw new ForbiddenException("Refusing to sign a request with ?%s", name);
            }
        }
        if ("POST".equals(m) && !(params.containsKey("uploads") || params.containsKey("uploadId"))) {
            throw new ForbiddenException("Refusing to sign a POST other than a multipart upload");
        }
        return decodedKey;
    }

    static int effectivePort(URI uri) {
        if (uri.getPort() >= 0) {
            return uri.getPort();
        }
        return "https".equalsIgnoreCase(uri.getScheme()) ? 443 : "http".equalsIgnoreCase(uri.getScheme()) ? 80 : -1;
    }

    /**
     * The request parameters, decoded. A DUPLICATE parameter is refused (400): the signer and
     * S3 might not keep the same occurrence (for example two {@code prefix}).
     */
    static Map<String, String> queryParams(String rawQuery) {
        Map<String, String> out = new LinkedHashMap<>();
        if (rawQuery == null || rawQuery.isEmpty()) {
            return out;
        }
        for (String pair : rawQuery.split("&")) {
            if (pair.isEmpty()) {
                continue;
            }
            int eq = pair.indexOf('=');
            String k = java.net.URLDecoder.decode(eq < 0 ? pair : pair.substring(0, eq), java.nio.charset.StandardCharsets.UTF_8);
            String v = eq < 0 ? "" : java.net.URLDecoder.decode(pair.substring(eq + 1).replace("+", "%2B"), java.nio.charset.StandardCharsets.UTF_8);
            if (out.put(k, v) != null) {
                throw new BadRequestException("Duplicate query parameter %s", k);
            }
        }
        return out;
    }

    /** What a client needs to know to read and write the files: remote signing, never a key. */
    Map<String, String> ioProperties(Tenant tenant) {
        String base = StringUtils.removeEnd(this.catalogs.settings.apiUrl(), "/") + "/iceberg/" + tenant.getId();
        Map<String, String> p = new LinkedHashMap<>();
        p.put("s3.endpoint", this.catalogs.settings.s3PublicEndpoint());
        p.put("s3.region", this.catalogs.settings.s3Region());
        p.put("client.region", this.catalogs.settings.s3Region());
        p.put("s3.path-style-access", "true");
        // PyIceberg (FsspecFileIO) and Iceberg Java (S3FileIO): signing by the facade.
        p.put("py-io-impl", "pyiceberg.io.fsspec.FsspecFileIO");
        p.put("s3.signer", "S3V4RestSigner");
        p.put("s3.signer.uri", base);
        p.put("s3.signer.endpoint", SIGN_ENDPOINT);
        // Iceberg Java 1.12 only reads these names (the two above are gone from it, and there is no default endpoint).
        p.put("signer.uri", base);
        p.put("signer.endpoint", SIGN_ENDPOINT);
        p.put("s3.remote-signing-enabled", "true");
        return p;
    }

    private LoadTableResponse withConfig(Tenant tenant, LoadTableResponse response) {
        TableMetadata metadata = response.tableMetadata();
        return LoadTableResponse.builder().withTableMetadata(metadata).addAllConfig(ioProperties(tenant)).build();
    }

    // ── Plomberie ──────────────────────────────────────────────────────────────────────────────

    @FunctionalInterface
    interface Read {
        Object apply(Tenant tenant, JdbcCatalog catalog);
    }

    @FunctionalInterface
    interface Write {
        Object apply(Tenant tenant, JdbcCatalog catalog, String body);
    }

    private Mono<ServerResponse> read(ServerRequest request, Read work) {
        return read(request, tenant -> Mono.empty(), work);
    }

    /** {@code rules}: what is asked once the permission is checked, before the work. */
    private Mono<ServerResponse> read(ServerRequest request, Function<Tenant, Mono<Void>> rules, Read work) {
        return respond(request.method().name(),
                guarded(request, CommonActions.CATALOG_READ, rules, tenant -> work.apply(tenant, this.catalogs.catalog())));
    }

    private Mono<ServerResponse> write(ServerRequest request, java.util.function.BiFunction<Tenant, String, Mono<Void>> rules, Write work) {
        if (facadeWritesRefused()) {
            return error(facadeFrozen());
        }
        return request.bodyToMono(String.class).defaultIfEmpty("")
                .flatMap(body -> guarded(request, CommonActions.CATALOG_EDIT, tenant -> rules.apply(tenant, body),
                        tenant -> work.apply(tenant, this.catalogs.catalog(), body)))
                .transform(m -> respond(request.method().name(), m));
    }

    /** Tenant re-read, permission checked on the tenant, then the BLOCKING work on an elastic thread. */
    private <T> Mono<T> guarded(ServerRequest request, String permission, Function<Tenant, Mono<Void>> rules,
                                java.util.function.Function<Tenant, T> work) {
        if (!this.catalogs.enabled()) {
            return Mono.error(new FeatureDisabledException(IcebergCatalogs.FEATURE));
        }
        String tenantId = request.pathVariable("tenant_id");
        return this.tenants.findTenantById(tenantId)
                .switchIfEmpty(Mono.error(() -> new ForbiddenException("Not allowed")))  // uniform: neither "unknown tenant" nor 404 (debt 43)
                .flatMap(tenant -> this.rbacService.doIfPermission(tenant, CommonActions.TENANT, tenant.getId(), permission,
                        rules.apply(tenant).then(Blocking.call(() -> Optional.ofNullable(work.apply(tenant)))))
                        .flatMap(o -> o.map(Mono::just).orElseGet(Mono::empty)));
    }

    /** {@link #guarded}, for work that is already reactive. */
    private <T> Mono<T> guardedReactive(ServerRequest request, String permission, java.util.function.Function<Tenant, Mono<T>> work) {
        if (!this.catalogs.enabled()) {
            return Mono.error(new FeatureDisabledException(IcebergCatalogs.FEATURE));
        }
        String tenantId = request.pathVariable("tenant_id");
        return this.tenants.findTenantById(tenantId)
                .switchIfEmpty(Mono.error(() -> new ForbiddenException("Not allowed")))  // uniform: neither "unknown tenant" nor 404 (debt 43)
                .flatMap(tenant -> this.rbacService.doIfPermission(tenant, CommonActions.TENANT, tenant.getId(), permission,
                        Mono.defer(() -> work.apply(tenant))));
    }

    private Mono<ServerResponse> respond(String method, Mono<?> result) {
        return result
                .flatMap(body -> ServerResponse.ok().contentType(MediaType.APPLICATION_JSON).bodyValue(serialize(body)))
                .switchIfEmpty(Mono.defer(() -> ServerResponse.noContent().build()))
                .onErrorResume(this::error);
    }

    private String serialize(Object body) {
        try {
            return this.mapper.writeValueAsString(body);
        } catch (Exception e) {
            throw new IllegalStateException("serialisation Iceberg impossible", e);
        }
    }

    private <T> T parse(String body, Class<T> type) {
        try {
            return this.mapper.readValue(body, type);
        } catch (Exception e) {
            throw new BadRequestException("Malformed request body: %s", e.getMessage());
        }
    }

    Mono<ServerResponse> error(Throwable e) {
        Throwable t = e instanceof RuntimeException && e.getCause() instanceof RuntimeException r && !(e instanceof InternalException) ? r : e;
        HttpStatus status;
        String type;
        if (t instanceof FeatureDisabledException) {
            status = HttpStatus.NOT_IMPLEMENTED;
            type = "NotImplementedException";
        } else if (t instanceof NoSuchTableException) {
            status = HttpStatus.NOT_FOUND;
            type = "NoSuchTableException";
        } else if (t instanceof NoSuchNamespaceException) {
            status = HttpStatus.NOT_FOUND;
            type = "NoSuchNamespaceException";
        } else if (t instanceof AlreadyExistsException) {
            status = HttpStatus.CONFLICT;
            type = "AlreadyExistsException";
        } else if (t instanceof CommitFailedException) {
            status = HttpStatus.CONFLICT;
            type = "CommitFailedException";
        } else if (t instanceof ForbiddenException) {
            status = HttpStatus.FORBIDDEN;
            type = "ForbiddenException";
        } else if (t instanceof InternalException ie && "UNAUTHORIZED".equals(ie.getError().getCode())) {
            status = HttpStatus.FORBIDDEN;
            type = "ForbiddenException";
        } else if (t instanceof org.apache.iceberg.exceptions.ServiceUnavailableException) {
            status = HttpStatus.SERVICE_UNAVAILABLE;
            type = "ServiceUnavailableException";
        } else if (t instanceof NotAuthorizedException) {
            status = HttpStatus.UNAUTHORIZED;
            type = "NotAuthorizedException";
        } else if (t instanceof BadRequestException || t instanceof ValidationException || t instanceof IllegalArgumentException
                || t instanceof tools.jackson.core.JacksonException) {
            status = HttpStatus.BAD_REQUEST;
            type = "BadRequestException";
        } else {
            log.warn("Iceberg facade: unexpected error", t);
            status = HttpStatus.INTERNAL_SERVER_ERROR;
            type = "ServiceFailureException";
        }
        String message = t instanceof InternalException ie ? ie.getError().getMessage() : StringUtils.defaultString(t.getMessage(), type);
        ErrorResponse body = ErrorResponse.builder().responseCode(status.value()).withType(type).withMessage(message).build();
        return ServerResponse.status(status).contentType(MediaType.APPLICATION_JSON).bodyValue(serialize(body));
    }
}
