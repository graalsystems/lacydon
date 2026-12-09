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

/**
 * La façade REST Iceberg de graal-api (ADR 0021 D-O1, ADR 0029) : le sous-ensemble du protocole
 * REST Catalog d'Iceberg dont PyIceberg et Spark ont besoin pour lire et écrire des tables, servi sous
 * {@code /iceberg/<locataire>/v1/**}, HORS du contrat {@code /api/v1}, au-dessus du catalogue JDBC que
 * lit Trino. Un run ne joint jamais PostgreSQL ; il ne reçoit jamais de clé S3.
 *
 * <h2>Isolation</h2>
 * <ul>
 *   <li><strong>Namespace</strong> : un locataire ne voit, ne crée et ne modifie QUE
 *       {@code t_<locataire>} ({@link TenantSchemas}). Tout autre namespace → 403 en écriture, 404 en
 *       lecture (sondes d'existence des moteurs, 2026-10-19).</li>
 *   <li><strong>Droits</strong> : lire exige {@code /catalog/read}, écrire {@code /catalog/edit}, sur le
 *       locataire (rôles Catalog Reader / Contributor ; le Tenant Member n'a plus la lecture depuis le 2026-10-02).</li>
 *   <li><strong>Stockage</strong> : la signature S3 déportée ({@code /v1/aws/s3/sign}) ne signe que des
 *       requêtes vers le bucket de l'entrepôt, sous le préfixe {@code <entrepôt>/t_<locataire>/} ; un
 *       emplacement de table, une propriété d'emplacement d'écriture ou un fichier de snapshot hors de
 *       ce préfixe est refusé au commit — sans quoi un locataire pourrait faire lire par Trino (qui a
 *       les clés de tout l'entrepôt) les fichiers d'un autre.</li>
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
    /** ADR 0087 : Polaris ; {@code null} = absent (tests, boucle locale). */
    private PolarisCatalog polaris;
    /** Mode rest : les runs joignent Polaris par le relais de graal-api ({@link IcebergPolarisRelay}), pas en direct. */
    private boolean polarisRelay;
    private final ObjectMapper mapper;
    private final JsonMapper json = JsonMapper.builder().build();

    public IcebergRestHandler(IcebergCatalogs catalogs, RbacService rbacService, TenantManagerInputPort tenants) {
        this(catalogs, rbacService, tenants, null, null);
    }

    /** L'isolation S3 par locataire ; {@code required=false} : boucle locale seulement. */
    public IcebergRestHandler withIsolation(TenantS3Isolation isolation, boolean required) {
        this.isolation = isolation;
        this.isolationRequired = required;
        if (!required) {
            log.warn("Façade Iceberg : isolation S3 par locataire DÉSACTIVÉE (graal.iceberg.tenant-isolation-required=false) — "
                    + "les signatures utilisent la clé de l'entrepôt entier. Boucle locale seulement, jamais en cluster.");
        }
        return this;
    }

    /** L'isolation S3 posée par {@link #withIsolation} ({@code null} sans entrepôt). */
    TenantS3Isolation isolation() {
        return this.isolation;
    }

    /** Polaris (ADR 0087) : bloc {@code catalog} du jeton de run, gel de la façade. */
    public IcebergRestHandler withPolaris(PolarisCatalog polaris) {
        return withPolaris(polaris, false);
    }

    /** {@code relay} : le bloc {@code catalog} désigne le relais de graal-api plutôt que Polaris lui-même. */
    public IcebergRestHandler withPolaris(PolarisCatalog polaris, boolean relay) {
        this.polaris = polaris;
        this.polarisRelay = relay;
        return this;
    }

    /**
     * La façade JDBC n'écrit plus (ADR 0084 §5) : gelée pour la bascule (étape 4.1), ou drapeau à
     * {@code rest} — Polaris est alors maître, et une écriture ici le contredirait. 503 NOMMÉ ;
     * les lectures restent servies (un run d'avant la bascule finit de lire).
     */
    boolean facadeWritesRefused() {
        return this.polaris != null && (this.polaris.rest() || this.polaris.settings().facadeFrozen());
    }

    private static RuntimeException facadeFrozen() {
        return new org.apache.iceberg.exceptions.ServiceUnavailableException(
                "The graal JDBC Iceberg catalog is frozen for writes: the catalog is Polaris (ADR 0087), use the catalog block of the run token");
    }

    /**
     * @param runTokens les jetons de run (ADR 0029) ; {@code null} = {@code POST .../run-token} répond 501
     * @param jobs      pour vérifier, à l'émission, que le run appartient à un job de l'identité appelante
     */
    public IcebergRestHandler(IcebergCatalogs catalogs, RbacService rbacService, TenantManagerInputPort tenants,
                              RunTokens runTokens, JobManagerInputPort jobs) {
        this.catalogs = catalogs;
        this.rbacService = rbacService;
        this.tenants = tenants;
        this.runTokens = runTokens;
        this.jobs = jobs;
        // Le mapper OFFICIEL du protocole REST d'Iceberg : visibilité des champs, nommage kebab-case et
        // sérialiseurs REST. Un ObjectMapper neuf + RESTSerializers ne suffit pas : les champs privés
        // des requêtes (CreateTableRequest.name…) restaient null → 400 « Invalid table name: null »
        // sur create_table de PyIceberg (mesuré le 2026-10-02).
        // RESTObjectMapper n'est pas public (paquet d'Iceberg) : sa configuration, relevée au bytecode
        // d'iceberg-core 1.11.0, est reproduite à l'identique.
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
        return write(request, (tenant, catalog, body) -> {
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
        return write(request, (tenant, catalog, body) -> {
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
        return read(request, (tenant, catalog) -> withConfig(tenant, CatalogHandlers.loadTable(catalog, probedTable(request, tenant))));
    }

    public Mono<ServerResponse> tableExists(ServerRequest request) {
        return read(request, (tenant, catalog) -> {
            CatalogHandlers.tableExists(catalog, probedTable(request, tenant));
            return null;
        });
    }

    public Mono<ServerResponse> updateTable(ServerRequest request) {
        return write(request, (tenant, catalog, body) -> {
            TableIdentifier id = table(request, tenant);
            UpdateTableRequest update = parse(body, UpdateTableRequest.class);
            guardUpdates(tenant, this.catalogs.io(), update.updates());
            return withConfig(tenant, CatalogHandlers.updateTable(catalog, id, update));
        });
    }

    public Mono<ServerResponse> dropTable(ServerRequest request) {
        return write(request, (tenant, catalog, body) -> {
            CatalogHandlers.dropTable(catalog, table(request, tenant));
            return null;
        });
    }

    /**
     * {@code POST /iceberg/<locataire>/run-token} {@code {"job_id", "run_id"}} — HORS du protocole
     * Iceberg (ADR 0029). Appelé par l'init-container {@code pull-secrets-and-files} avec le jeton
     * Keycloak de l'identité du job ; rend un jeton de run valable tant que le run n'est pas terminé,
     * que le run dépose dans {@code /workspace/secrets/iceberg.json} à la place du jeton Keycloak, qui
     * expire en quelques minutes.
     *
     * <p>Refusé (403) si l'appelant n'est pas l'identité du job, si le run est terminé ou inconnu, ou
     * si l'appel est lui-même authentifié par un jeton de run : un jeton de run n'en émet pas d'autre.</p>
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
     * Ce que le run doit configurer (ADR 0084 §2, §5), ADDITIF à {@code token} : en mode {@code jdbc},
     * la façade (forme d'avant, inchangée) ; en mode {@code rest}, Polaris — {@code uri},
     * {@code warehouse}, et le jeton de run comme {@code credential} OAuth2 auprès de
     * {@code oauth2-server-uri} (graal-api), qui rend un JWT Polaris de 10 min tant que le run vit.
     * C'est le SEUL point que les gabarits ({@code pull-secrets-and-files}, {@code iceberg.catalog.sh})
     * ont à lire pour basculer : {@code /workspace/secrets/iceberg.json} garde sa forme.
     */
    Map<String, Object> catalogBlock(Tenant tenant, String token) {
        Map<String, Object> c = new LinkedHashMap<>();
        String api = StringUtils.removeEnd(this.catalogs.settings.apiUrl(), "/");
        c.put("namespace", TenantSchemas.of(tenant));
        if (this.polaris != null && this.polaris.rest()) {
            c.put("mode", "rest");
            // Le relais (IcebergPolarisRelay) : joignable partout où graal-api l'est, y compris d'un namespace
            // d'infrastructure par kubeconfig ; sans lui, Polaris en direct (namespace graal-run seulement).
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

    /** L'identité (jeton CLIENT Keycloak, {@code azp}) — {@code null} pour un utilisateur ou un jeton de run. */
    static String callerClientId(org.springframework.security.core.Authentication auth) {
        if (!(auth instanceof InternalAuthentication internal) || internal.getType() != AuthenticationType.CLIENT
                || internal.getUser() != null || RunTokenAuthenticator.isRunToken(auth)
                || !(internal.getPrincipal() instanceof Jwt jwt)) {
            return null;
        }
        String azp = jwt.getClaimAsString("azp");
        return StringUtils.isBlank(azp) ? null : azp.trim();
    }

    /** Rapports de métriques des clients Java : acceptés, ignorés (aucune donnée n'est stockée). */
    public Mono<ServerResponse> reportMetrics(ServerRequest request) {
        return read(request, (tenant, catalog) -> {
            table(request, tenant);
            return null;
        });
    }

    /**
     * Signature S3 déportée : la requête que le run veut faire, signée avec les clés de l'entrepôt si
     * — et seulement si — elle vise le préfixe du locataire. Lecture ({@code GET}, {@code HEAD}) sous
     * {@code /catalog/read}, tout le reste sous {@code /catalog/edit}.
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
                    return guarded(request, permission, tenant -> {
                        URI uri = URI.create(node.path("uri").asString(""));
                        Map<String, List<String>> headers = new LinkedHashMap<>();
                        JsonNode h = node.path("headers");
                        for (String name : h.propertyNames()) {
                            List<String> values = new ArrayList<>();
                            h.path(name).forEach(v -> values.add(v.asString("")));
                            headers.put(name, values);
                        }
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
     * Le signataire du locataire : identifiants STS bornés à son préfixe (ADR 0029 §5). Isolation exigée
     * et non configurée ⇒ 501 ; STS ou politique du bucket en échec ⇒ 503 : on ne signe JAMAIS avec la
     * clé de l'entrepôt entier, sauf boucle locale déclarée ({@code tenant-isolation-required=false},
     * SeaweedFS n'a pas de STS).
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
            log.warn("Façade Iceberg : identifiants STS ou politique du bucket indisponibles pour {} : {}", keyPrefix, e.toString());
            throw new org.apache.iceberg.exceptions.ServiceUnavailableException("Tenant storage isolation is unavailable");
        }
        return new S3RequestSigner(c.accessKey(), c.secretKey(), c.sessionToken());
    }

    // ── Gardes ─────────────────────────────────────────────────────────────────────────────────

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
     * LIRE un namespace ou une table : hors du namespace du locataire, 404 (« n'existe pas ») et non 403.
     * Les moteurs SONDENT des noms qui ne sont pas des namespaces : Flink (Calcite) résout
     * {@code graal.t_x.t} en essayant aussi le namespace {@code graal}, et seul un 404 vaut « non »
     * ({@code FlinkCatalog.databaseExists}) — un 403 faisait échouer toute requête Flink (mesuré sur k3d le
     * 2026-10-19). 404 ne dit pas davantage qu'un 403 : ni qu'un autre locataire existe, ni ce qu'il a.
     * Écrire, créer, supprimer hors du namespace reste 403 ({@link #namespace}).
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

    /** Le namespace du locataire, et son emplacement (racine par défaut de ses tables) sous son préfixe. */
    void guardNamespaceCreation(Tenant tenant, CreateNamespaceRequest create) {
        guardNamespace(tenant, create.namespace());
        if (create.properties() != null && create.properties().get("location") != null) {
            guardLocation(tenant, create.properties().get("location"));
        }
        guardProperties(tenant, create.properties());
    }

    /** {@code s3://<bucket>/[<préfixe de l'entrepôt>/]t_<locataire>/} */
    String allowedPrefix(Tenant tenant) {
        String p = this.catalogs.warehousePrefix();
        return "s3://" + this.catalogs.warehouseBucket() + "/" + (p.isEmpty() ? "" : p + "/") + TenantSchemas.of(tenant) + "/";
    }

    void guardLocation(Tenant tenant, String location) {
        checkUnder(allowedPrefix(tenant), location);
    }

    /** {@code location} est sous {@code prefix} ({@code s3://…/}), sans {@code ..} ; sinon 403. Partagé avec la réconciliation inverse. */
    static void checkUnder(String prefix, String location) {
        String normalized = StringUtils.removeEnd(location.replaceFirst("^s3a?://", "s3://"), "/") + "/";
        if (!normalized.startsWith(prefix) || normalized.contains("/../")) {
            throw new ForbiddenException("Location %s is outside of %s", location, prefix);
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
     * Un commit ne peut ni déplacer la table, ni écrire hors du préfixe, ni ajouter un snapshot dont
     * un fichier (liste de manifestes, manifeste, fichier de données ou de suppression) est hors du
     * préfixe du locataire.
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
                // Un fichier de statistiques (Puffin) est lu par Trino : même préfixe que les données.
                guardLocation(tenant, stats.statisticsFile().path());
            } else if (update instanceof MetadataUpdate.SetPartitionStatistics stats && stats.partitionStatisticsFile() != null) {
                guardLocation(tenant, stats.partitionStatisticsFile().path());
            }
        }
    }

    /**
     * Bornes de la lecture des manifestes d'un commit (dette 49, 2026-10-02) : un commit géant ne doit
     * pas tenir un fil de graal-api indéfiniment. Au-delà, le commit est refusé (400) — un écrivain
     * légitime découpe ses commits bien en deçà.
     */
    static final int MAX_MANIFESTS_PER_COMMIT = 10_000;
    static final long MAX_FILES_PER_COMMIT = 1_000_000L;
    static final java.time.Duration MAX_COMMIT_CHECK = java.time.Duration.ofSeconds(60);

    private void guardSnapshot(Tenant tenant, FileIO io, Snapshot snapshot) {
        checkSnapshotFiles(io, snapshot, p -> guardLocation(tenant, p));
    }

    /**
     * Chaque fichier d'un snapshot (liste de manifestes, manifestes, fichiers de données et de
     * suppression) passe {@code guard}, dans les bornes ci-dessus. Partagé par la façade (commit) et la
     * réconciliation inverse de Polaris (snapshots postérieurs à la bascule).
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

    /** Paramètres admis sur une requête d'OBJET : lecture, versions, et téléversement en plusieurs parties. */
    static final Set<String> OBJECT_PARAMS = Set.of("versionId", "partNumber", "uploadId", "uploads");
    /** Paramètres admis sur la LISTE du bucket (seule opération de bucket signée). */
    static final Set<String> LIST_PARAMS = Set.of(
            "list-type", "prefix", "delimiter", "max-keys", "continuation-token", "start-after", "encoding-type", "marker");
    /**
     * En-têtes qui changent la NATURE d'une requête S3 et que la signature n'autorise jamais : copie
     * depuis une autre clé (lecture des données d'un autre locataire), ACL et droits (objet rendu
     * public), site web, étiquettes, verrouillage. Refusés (403) même si le client ne demande pas à les
     * signer : S3 exige que tout {@code x-amz-*} présent soit signé, mais on ne parie pas là-dessus.
     */
    static boolean forbiddenHeader(String lower) {
        return lower.startsWith("x-amz-copy-source") || lower.equals("x-amz-acl") || lower.startsWith("x-amz-grant-")
                || lower.startsWith("x-amz-website-") || lower.equals("x-amz-tagging") || lower.startsWith("x-amz-tagging-")
                || lower.startsWith("x-amz-object-lock-") || lower.equals("x-amz-bypass-governance-retention");
    }

    /**
     * Une requête S3 n'est signée que si elle vise le bucket de l'entrepôt sous {@code t_<locataire>/},
     * avec une méthode, des paramètres et des en-têtes d'une liste blanche (revue sécurité du
     * 2026-10-02) : sans quoi une signature valide autorise la copie d'une clé d'un autre locataire
     * ({@code x-amz-copy-source}), une ACL publique, ou une sous-ressource ({@code ?acl}, {@code ?policy},
     * {@code ?tagging}, {@code ?retention}, {@code ?legal-hold}…) que la garde du chemin ne voit pas.
     */
    void guardS3Request(Tenant tenant, String method, URI uri, Map<String, List<String>> headers) {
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
        // Même schéma et même port que le S3 de l'entrepôt, sans identifiants dans l'URI (dette 50) :
        // un hôte identique sur un autre port peut être un autre service.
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
            // Opération sur le BUCKET : seule la liste, bornée au préfixe du locataire.
            // Le multi-delete (`POST /<bucket>?delete`) en est exclu : son corps nommerait des clés
            // que la signature (UNSIGNED-PAYLOAD) ne verrait pas.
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
            return;
        }
        if (!decodedKey.startsWith(prefix)) {
            throw new ForbiddenException("Refusing to sign a request outside of %s", prefix);
        }
        for (String name : params.keySet()) {
            if (!OBJECT_PARAMS.contains(name)) {
                throw new ForbiddenException("Refusing to sign a request with ?%s", name);
            }
        }
        if ("POST".equals(m) && !(params.containsKey("uploads") || params.containsKey("uploadId"))) {
            throw new ForbiddenException("Refusing to sign a POST other than a multipart upload");
        }
    }

    static int effectivePort(URI uri) {
        if (uri.getPort() >= 0) {
            return uri.getPort();
        }
        return "https".equalsIgnoreCase(uri.getScheme()) ? 443 : "http".equalsIgnoreCase(uri.getScheme()) ? 80 : -1;
    }

    /**
     * Les paramètres de la requête, décodés. Un paramètre en DOUBLE est refusé (400) : le signataire et
     * S3 pourraient ne pas retenir la même occurrence (par exemple deux {@code prefix}).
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

    /** Ce qu'un client doit savoir pour lire et écrire les fichiers : signature déportée, jamais de clé. */
    Map<String, String> ioProperties(Tenant tenant) {
        String base = StringUtils.removeEnd(this.catalogs.settings.apiUrl(), "/") + "/iceberg/" + tenant.getId();
        Map<String, String> p = new LinkedHashMap<>();
        p.put("s3.endpoint", this.catalogs.settings.s3PublicEndpoint());
        p.put("s3.region", this.catalogs.settings.s3Region());
        p.put("client.region", this.catalogs.settings.s3Region());
        p.put("s3.path-style-access", "true");
        // PyIceberg (FsspecFileIO) et Iceberg Java (S3FileIO) : signature par la façade.
        p.put("py-io-impl", "pyiceberg.io.fsspec.FsspecFileIO");
        p.put("s3.signer", "S3V4RestSigner");
        p.put("s3.signer.uri", base);
        p.put("s3.signer.endpoint", SIGN_ENDPOINT);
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
        return respond(request.method().name(), guarded(request, CommonActions.CATALOG_READ, tenant -> work.apply(tenant, this.catalogs.catalog())));
    }

    private Mono<ServerResponse> write(ServerRequest request, Write work) {
        if (facadeWritesRefused()) {
            return error(facadeFrozen());
        }
        return request.bodyToMono(String.class).defaultIfEmpty("")
                .flatMap(body -> guarded(request, CommonActions.CATALOG_EDIT, tenant -> work.apply(tenant, this.catalogs.catalog(), body)))
                .transform(m -> respond(request.method().name(), m));
    }

    /** Locataire relu, droit vérifié sur le locataire, puis le travail BLOQUANT sur un fil élastique. */
    private <T> Mono<T> guarded(ServerRequest request, String permission, java.util.function.Function<Tenant, T> work) {
        if (!this.catalogs.enabled()) {
            return Mono.error(new FeatureDisabledException(IcebergCatalogs.FEATURE));
        }
        String tenantId = request.pathVariable("tenant_id");
        return this.tenants.findTenantById(tenantId)
                .switchIfEmpty(Mono.error(() -> new ForbiddenException("Not allowed")))  // uniforme : ni « locataire inconnu », ni 404 (dette 43)
                .flatMap(tenant -> this.rbacService.doIfPermission(tenant, CommonActions.TENANT, tenant.getId(), permission,
                        Blocking.call(() -> Optional.ofNullable(work.apply(tenant))))
                        .flatMap(o -> o.map(Mono::just).orElseGet(Mono::empty)));
    }

    /** {@link #guarded}, pour un travail déjà réactif. */
    private <T> Mono<T> guardedReactive(ServerRequest request, String permission, java.util.function.Function<Tenant, Mono<T>> work) {
        if (!this.catalogs.enabled()) {
            return Mono.error(new FeatureDisabledException(IcebergCatalogs.FEATURE));
        }
        String tenantId = request.pathVariable("tenant_id");
        return this.tenants.findTenantById(tenantId)
                .switchIfEmpty(Mono.error(() -> new ForbiddenException("Not allowed")))  // uniforme : ni « locataire inconnu », ni 404 (dette 43)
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
            log.warn("Façade Iceberg : erreur inattendue", t);
            status = HttpStatus.INTERNAL_SERVER_ERROR;
            type = "ServiceFailureException";
        }
        String message = t instanceof InternalException ie ? ie.getError().getMessage() : StringUtils.defaultString(t.getMessage(), type);
        ErrorResponse body = ErrorResponse.builder().responseCode(status.value()).withType(type).withMessage(message).build();
        return ServerResponse.status(status).contentType(MediaType.APPLICATION_JSON).bodyValue(serialize(body));
    }
}
