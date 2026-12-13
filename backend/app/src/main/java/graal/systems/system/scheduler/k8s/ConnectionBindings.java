package graal.systems.system.scheduler.k8s;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.SystemAuthentications;
import graal.systems.core.Tenant;
import graal.systems.security.rbac.CommonActions;
import graal.systems.security.rbac.RbacService;
import graal.systems.security.rbac.Scope;
import graal.systems.system.ConnectionBinding;
import graal.systems.system.ConnectionBindingRules;
import graal.systems.system.ConnectionBindingRules.Kind;
import graal.systems.system.DataConnection;
import graal.systems.system.DataWarehouse;
import graal.systems.system.ExternalDataWarehouseOptions;
import graal.systems.system.Job;
import graal.systems.system.JobRun;
import graal.systems.system.LowCodeCredentials;
import graal.systems.system.MariaDBOptions;
import graal.systems.system.MySQLOptions;
import graal.systems.system.OAuthTokens;
import graal.systems.system.PostgreSQLOptions;
import graal.systems.system.StandardErrorCodes;
import graal.systems.system.port.DataConnectionManagerInputPort;
import graal.systems.system.port.DataWarehouseManagerInputPort;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

/**
 * Les connexions LIÉES à un job (ADR 0109, 2026-11-05) : au lancement, chaque liaison {@code {connection_id, role,
 * prefix}} devient des variables {@code <prefix>_*} du conteneur principal. Généralise {@link SqoopConnections} (une
 * connexion pour un type de job) à tous les types de job et à trois familles : les bases, {@code http}, {@code s3}.
 *
 * <h2>Où vont les valeurs</h2>
 * <ul>
 *   <li>en clair dans le Job : ce qui n'est pas secret (hôte, port, base, utilisateur, URL d'API, bucket…) ;</li>
 *   <li>au Secret du run ({@code <clé>-run-credentials}, ADR 0025), sous la clé {@value #SECRET_KEY_PREFIX}{@code <nom>},
 *       lu par {@code secretKeyRef} : mot de passe, jeton, clés S3, et tout DSN ({@code _URL}, {@code _CREDENTIALS}),
 *       qui porte le mot de passe ;</li>
 *   <li>en fichier monté en lecture seule sous {@value #MOUNT} : le certificat d'un entrepôt GÉRÉ ({@code _SSLROOTCERT},
 *       ADR 0108), que le run épingle ({@code sslmode=verify-full}) ;</li>
 *   <li>pour une API REST en mode OAuth (ADR 0112) : le jeton n'existe pas encore. Le secret client, ou l'assertion
 *       que graal-api signe ici avec la clé du compte de service, va au Secret du run sous {@value #TOKEN_SECRET_PREFIX}{@code <P>},
 *       que SEUL l'init-container {@code connection-token} de la plateforme lit ; il écrit le jeton dans un volume en
 *       mémoire que le conteneur principal monte en lecture seule sous {@value #TOKENS_MOUNT} ({@link TokenRequest}).</li>
 * </ul>
 * <p>Le préfixe de clé {@value #SECRET_KEY_PREFIX} contient un point, qu'aucun nom de variable ne contient : les clés
 * d'une liaison ne rencontrent jamais celles de la plateforme dans le Secret du run.</p>
 *
 * <h2>Qui décide : l'IDENTITÉ du job, jamais le lanceur</h2>
 * <p>Comme {@link LowCodeSecrets#boundSecret} : le secret d'une connexion n'est remis que si l'identité du job porte
 * {@code /secret/read} sur lui, et qu'il est lié au projet du job et à la destination de la connexion (labels immuables) —
 * sans exception, y compris pour la connexion de la PLATEFORME d'un entrepôt géré (ADR 0108, secret compagnon créé par
 * graal). Une connexion qui désigne un entrepôt ({@code data_warehouse_id}) exige EN PLUS {@code /datawarehouse/read}
 * de l'identité sur lui, avant d'ouvrir son hôte et de monter son certificat. Les clés d'un bucket : celles du bucket, aux règles de
 * {@link LowCodeS3Credentials} ({@code /bucket/read}, {@code /bucket/edit} pour une destination). Refus : 400
 * {@code RUN_CONNECTION_INVALID}, avant tout objet Kubernetes. Jamais vers le cluster d'un device.</p>
 */
@Slf4j
@Component
public class ConnectionBindings {

    /** La clé du Secret du run d'une variable de liaison : {@code binding.<NOM>}. */
    static final String SECRET_KEY_PREFIX = "binding.";
    /** Le dossier des fichiers d'une liaison (certificat d'un entrepôt géré), monté en lecture seule. */
    static final String MOUNT = "/etc/graal-connections";
    /** Le modèle des gabarits ({@code job.yaml.ftl}). */
    static final String MODEL = "connectionBindings";
    /**
     * La clé du Secret du run de ce que l'init-container {@code connection-token} envoie au point de jeton (ADR 0112) :
     * {@code token.<P>}. Un préfixe distinct de {@value #SECRET_KEY_PREFIX} : la liste des variables du conteneur
     * principal ({@code secretEnv}) ne le cite jamais.
     */
    static final String TOKEN_SECRET_PREFIX = "token.";
    /** Le volume en mémoire des jetons obtenus, monté en lecture seule dans le conteneur principal. */
    static final String TOKENS_MOUNT = "/var/run/graal-connection-tokens";

    private final ObjectProvider<DataConnectionManagerInputPort> connections;
    private final ObjectProvider<DataWarehouseManagerInputPort> dataWarehouses;
    private final LowCodeSecrets secrets;
    private final LowCodeS3Credentials buckets;
    private final RbacService rbacService;
    private final String issuers;
    /** L'horloge de l'assertion JWT ({@code iat}) ; remplaçable par les tests. */
    private java.time.Clock clock = java.time.Clock.systemUTC();

    public ConnectionBindings(ObjectProvider<DataConnectionManagerInputPort> connections,
                              ObjectProvider<DataWarehouseManagerInputPort> dataWarehouses,
                              LowCodeSecrets secrets, LowCodeS3Credentials buckets, RbacService rbacService,
                              @Value("${keycloak.issuers:}") String issuers) {
        this.connections = connections;
        this.dataWarehouses = dataWarehouses;
        this.secrets = secrets;
        this.buckets = buckets;
        this.rbacService = rbacService;
        this.issuers = issuers;
    }

    void setClock(java.time.Clock clock) {
        this.clock = clock;
    }

    /** Les magasins gérés (ADR 0120 §4) : absent quand leur module est coupé — un DAG qui en cite un est alors refusé. */
    private ObjectProvider<graal.systems.system.port.DataStoreManagerInputPort> dataStores;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setDataStores(ObjectProvider<graal.systems.system.port.DataStoreManagerInputPort> dataStores) {
        this.dataStores = dataStores;
    }

    /**
     * Un jeton à obtenir par l'init-container {@code connection-token} (ADR 0112) : le mode, le point de jeton, le client,
     * les portées, et {@code credential} — le secret client ou l'assertion signée —, qui ne va qu'au Secret du run.
     */
    public record TokenRequest(String prefix, String grant, String tokenUrl, String clientId, String scope, String credential) {
        @Override
        public String toString() {
            return "TokenRequest[" + this.prefix + " → " + this.tokenUrl + "]";
        }

        /** La clé du Secret du run : {@code token.<P>}. */
        String secretKey() {
            return TOKEN_SECRET_PREFIX + this.prefix;
        }
    }

    /** Une variable du conteneur principal. {@code value} : la valeur, ou le CONTENU du fichier pour {@link Kind#FILE}. */
    public record Variable(String name, String value, Kind kind) {
        @Override
        public String toString() {
            return this.name + "(" + this.kind + ")";
        }

        /** La clé du Secret du run (variables secrètes et fichiers). */
        String secretKey() {
            return SECRET_KEY_PREFIX + this.name;
        }

        /** Le nom du fichier sous {@value #MOUNT}. */
        String fileName() {
            return this.name + ".pem";
        }
    }

    /**
     * @param variables les variables, dans l'ordre des liaisons
     * @param hosts     les destinations {@code hôte:port} à ouvrir en plus des connexions citées (l'hôte d'un entrepôt
     *                  géré, relu au lancement)
     */
    public record Resolved(List<Variable> variables, Set<String> hosts, List<TokenRequest> tokens) {
        public static final Resolved NONE = new Resolved(List.of(), Set.of(), List.of());

        public Resolved(List<Variable> variables, Set<String> hosts) {
            this(variables, hosts, List.of());
        }

        public boolean isEmpty() {
            return this.variables.isEmpty() && this.tokens.isEmpty();
        }

        /** Les liaisons explicites ({@code connection_bindings}) suivies des liaisons implicites du low-code (ADR 0120 §4). */
        public Resolved and(Resolved other) {
            if (other == null || other.isEmpty() && other.hosts().isEmpty()) {
                return this;
            }
            if (this.isEmpty() && this.hosts.isEmpty()) {
                return other;
            }
            List<Variable> v = new ArrayList<>(this.variables);
            v.addAll(other.variables());
            Set<String> h = new LinkedHashSet<>(this.hosts);
            h.addAll(other.hosts());
            List<TokenRequest> t = new ArrayList<>(this.tokens);
            t.addAll(other.tokens());
            return new Resolved(List.copyOf(v), Set.copyOf(h), List.copyOf(t));
        }

        /** Vrai si le Secret du run reçoit quelque chose (valeur secrète, fichier, preuve d'un client OAuth). */
        public boolean hasSecretMaterial() {
            return !this.tokens.isEmpty() || this.variables.stream().anyMatch(v -> v.kind() != Kind.PLAIN);
        }

        /**
         * Les entrées du Secret du run : {@code binding.<NOM>} → valeur (ou contenu du fichier) ; {@code token.<P>} → ce
         * que l'init-container {@code connection-token} envoie au point de jeton.
         */
        public Map<String, String> secretData() {
            Map<String, String> data = new LinkedHashMap<>();
            this.variables.stream().filter(v -> v.kind() != Kind.PLAIN).forEach(v -> data.put(v.secretKey(), v.value()));
            this.tokens.forEach(t -> data.put(t.secretKey(), t.credential()));
            return data;
        }

        /**
         * Le modèle de {@code job.yaml.ftl} : {@code env} ({@code name}, {@code value} : en clair, ou le CHEMIN d'un
         * fichier), {@code secretEnv} ({@code name}, {@code key}), {@code files} ({@code key}, {@code path}) et
         * {@code mountPath}. Jamais une valeur secrète.
         */
        Map<String, Object> model() {
            List<Map<String, String>> env = new ArrayList<>();
            List<Map<String, String>> secretEnv = new ArrayList<>();
            List<Map<String, String>> files = new ArrayList<>();
            for (Variable v : this.variables) {
                switch (v.kind()) {
                    case PLAIN -> env.add(Map.of("name", v.name(), "value", v.value()));
                    case SECRET -> secretEnv.add(Map.of("name", v.name(), "key", v.secretKey()));
                    case FILE -> {
                        env.add(Map.of("name", v.name(), "value", MOUNT + "/" + v.fileName()));
                        files.add(Map.of("key", v.secretKey(), "path", v.fileName()));
                    }
                }
            }
            List<Map<String, String>> tokenModels = new ArrayList<>();
            for (TokenRequest t : this.tokens) {
                Map<String, String> tm = new LinkedHashMap<>();
                tm.put("grant", t.grant());
                tm.put("url", t.tokenUrl());
                tm.put("clientId", StringUtils.defaultString(t.clientId()));
                tm.put("scope", StringUtils.defaultString(t.scope()));
                tm.put("key", t.secretKey());
                tm.put("tokenName", ConnectionBindingRules.name(t.prefix(), "TOKEN"));
                tm.put("headerName", ConnectionBindingRules.name(t.prefix(), "AUTH_HEADER"));
                tm.put("expiresName", ConnectionBindingRules.name(t.prefix(), "TOKEN_EXPIRES_AT"));
                tokenModels.add(tm);
            }
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("env", env);
            m.put("secretEnv", secretEnv);
            m.put("files", files);
            m.put("mountPath", MOUNT);
            m.put("tokens", tokenModels);
            m.put("tokensMountPath", TOKENS_MOUNT);
            return m;
        }

        @Override
        public String toString() {
            return "Resolved[" + this.variables + " → " + this.hosts + (this.tokens.isEmpty() ? "" : ", " + this.tokens) + "]";
        }
    }

    /** Les variables des liaisons du job ; {@link Resolved#NONE} sans liaison. */
    public Mono<Resolved> resolve(Tenant tenant, Job job, JobRun run) {
        List<ConnectionBinding> bindings = job.getOptions() == null ? null : job.getOptions().getConnectionBindings();
        if (bindings == null || bindings.isEmpty()) {
            return Mono.just(Resolved.NONE);
        }
        try {
            ConnectionBindingRules.validate(bindings);
        } catch (RuntimeException refused) {
            return Mono.error(refused);
        }
        if (run != null && StringUtils.isNotBlank(run.getDeviceId())) {
            return Mono.error(refused("connection_bindings: the connections of a job are never sent to the cluster of a device"));
        }
        DataConnectionManagerInputPort port = this.connections == null ? null : this.connections.getIfAvailable();
        if (port == null) {
            return Mono.error(refused("connection_bindings: the data connection service is not available"));
        }
        Map<String, String> userEnv = job.getOptions().getEnv();
        return port.internalFindConnections(tenant, job.getProjectId()).collectList()
                .flatMap(all -> Flux.range(0, bindings.size())
                        .concatMap(i -> {
                            ConnectionBinding b = bindings.get(i);
                            DataConnection c = all.stream().filter(x -> b.getConnectionId().equals(x.getId())).findFirst().orElse(null);
                            if (c == null) {
                                return Mono.error(refused("connection_bindings[" + i + "]: " + b.getConnectionId()
                                        + " is not a data connection of project " + job.getProjectId()));
                            }
                            try {
                                ConnectionBindingRules.check(i, b, c, userEnv);
                            } catch (RuntimeException e) {
                                return Mono.error(e);
                            }
                            return one(tenant, job, i, b, c);
                        })
                        .collectList())
                .map(parts -> {
                    List<Variable> variables = new ArrayList<>();
                    Set<String> hosts = new LinkedHashSet<>();
                    List<TokenRequest> tokens = new ArrayList<>();
                    parts.forEach(p -> {
                        variables.addAll(p.variables());
                        hosts.addAll(p.hosts());
                        tokens.addAll(p.tokens());
                    });
                    return new Resolved(List.copyOf(variables), Set.copyOf(hosts), List.copyOf(tokens));
                });
    }

    // ── Liaisons IMPLICITES d'un DAG low-code (ADR 0120 §4, 2026-11-14) ─────────────────────────────

    /**
     * Chaque connexion de magasin géré que le DAG FIGÉ du run cite ({@code options.connection} d'un connecteur
     * {@code neo4j|milvus|qdrant|opensearch}, {@link graal.systems.system.LowCodeConnections}) devient
     * {@code LOWCODE_CONN_<ID>_BASE_URL}, {@code _HOST}, {@code _PORT}, {@code _USER} (en clair ; vide pour une clé d'API
     * Qdrant), {@code _PASSWORD} (Secret du run, comme {@code LOWCODE_SECRET_*}) et {@code _SSLROOTCERT} (le certificat
     * du magasin, monté sous {@value #MOUNT}), plus l'egress vers {@code <service>.<ns>.svc:<port>}. Le compte vient de
     * l'IDENTITÉ du job ({@code DataStoreManagerInputPort#internalRunAccount}) : lecture seule sous
     * {@code /datastore/read}, écriture (connexion d'un nœud {@code write}) sous {@code /datastore/edit} — sinon 400
     * {@code JOB_INVALID}. Connexion inconnue, d'un autre projet, d'un autre type ou qui ne désigne pas un magasin
     * géré : 400 {@code JOB_INVALID}. Jamais vers le cluster d'un device.
     */
    public Mono<Resolved> resolveLowCode(Tenant tenant, Job job, JobRun run) {
        if (!(job.getOptions() instanceof graal.systems.system.LowCodeOptions options)) {
            return Mono.just(Resolved.NONE);
        }
        List<graal.systems.system.LowCodeConnections.Reference> references;
        try {
            references = graal.systems.system.LowCodeConnections.references(frozenOrCurrent(run, options));
        } catch (RuntimeException e) {
            return Mono.error(e);
        }
        if (references.isEmpty()) {
            return Mono.just(Resolved.NONE);
        }
        if (references.size() > ConnectionBindingRules.MAX) {
            return Mono.error(ConnectionBindingRules.invalid("a low-code DAG cites at most " + ConnectionBindingRules.MAX + " data store connections"));
        }
        if (run != null && StringUtils.isNotBlank(run.getDeviceId())) {
            return Mono.error(ConnectionBindingRules.invalid("the data store connections of a low-code DAG are never sent to the cluster of a device"));
        }
        DataConnectionManagerInputPort port = this.connections == null ? null : this.connections.getIfAvailable();
        graal.systems.system.port.DataStoreManagerInputPort stores = this.dataStores == null ? null : this.dataStores.getIfAvailable();
        if (port == null || stores == null) {
            return Mono.error(ConnectionBindingRules.invalid("the data store connections of this low-code DAG cannot be bound: the data connection or data store service is not available"));
        }
        return port.internalFindConnections(tenant, job.getProjectId()).collectList()
                .flatMap(all -> Flux.fromIterable(references)
                        .concatMap(r -> {
                            DataConnection c = all.stream().filter(x -> r.connectionId().equalsIgnoreCase(x.getId())).findFirst().orElse(null);
                            if (c == null) {
                                return Mono.error(ConnectionBindingRules.invalid("the low-code DAG cites the connection " + r.connectionId()
                                        + ", which is not a data connection of project " + job.getProjectId()));
                            }
                            if (!r.type().equals(c.getType()) || StringUtils.isBlank(c.getDataStoreId())) {
                                return Mono.error(ConnectionBindingRules.invalid("the low-code DAG cites the connection " + r.connectionId() + " in a "
                                        + r.type() + " connector, but it is a " + c.getType() + " connection"
                                        + (StringUtils.isBlank(c.getDataStoreId()) ? " that designates no managed data store" : "")));
                            }
                            return stores.internalRunAccount(tenant, c.getDataStoreId(), job.getIdentityId(), r.write())
                                    .map(account -> new Resolved(dataStoreVariables(graal.systems.system.LowCodeConnections.prefix(r.connectionId()), account),
                                            Set.of(account.host().toLowerCase(Locale.ROOT) + ":" + account.port())));
                        })
                        .collectList())
                .map(parts -> parts.stream().reduce(Resolved.NONE, Resolved::and));
    }

    /** Les variables d'une liaison implicite de magasin (statique pour les tests : aucune lecture, aucun droit). */
    static List<Variable> dataStoreVariables(String prefix, graal.systems.system.DataStoreRunAccount account) {
        List<Variable> v = new ArrayList<>();
        v.add(new Variable(ConnectionBindingRules.name(prefix, "BASE_URL"), account.baseUrl(), Kind.PLAIN));
        v.add(new Variable(ConnectionBindingRules.name(prefix, "HOST"), account.host(), Kind.PLAIN));
        v.add(new Variable(ConnectionBindingRules.name(prefix, "PORT"), String.valueOf(account.port()), Kind.PLAIN));
        // Toujours posée, même vide (Qdrant : clé d'API seule) : le module d'exécution l'exige.
        v.add(new Variable(ConnectionBindingRules.name(prefix, "USER"), StringUtils.defaultString(account.user()), Kind.PLAIN));
        v.add(new Variable(ConnectionBindingRules.name(prefix, "PASSWORD"), account.password(), Kind.SECRET));
        v.add(new Variable(ConnectionBindingRules.name(prefix, "SSLROOTCERT"), account.certificate(), Kind.FILE));
        return v;
    }

    private static tools.jackson.databind.JsonNode frozenOrCurrent(JobRun run, graal.systems.system.LowCodeOptions options) {
        if (run != null && run.getMetadata() != null
                && run.getMetadata().any().get(graal.systems.system.LowCodeCredentials.RUN_DEFINITION) instanceof String frozen) {
            return graal.systems.system.LowCodeCredentials.parse(frozen);
        }
        return options.getDefinition();
    }

    private Mono<Resolved> one(Tenant tenant, Job job, int index, ConnectionBinding b, DataConnection c) {
        if (DataConnection.S3.equals(c.getType())) {
            return s3(tenant, job, index, b, c);
        }
        if (DataConnection.HTTP.equals(c.getType())) {
            return http(tenant, job, index, b, c);
        }
        if (DataConnection.ECPHORIA.equals(c.getType())) {
            return ecphoria(tenant, job, index, b, c);
        }
        if (c.getDataWarehouseId() != null) {
            // Toute connexion qui DÉSIGNE un entrepôt (gérée ou non, avec ou sans secret) : l'identité du job doit pouvoir
            // le lire AVANT que son hôte soit ouvert à l'egress et son certificat monté (revue du 2026-11-05).
            return warehouseReadable(tenant, job, index, c)
                    // defer : l'entrepôt n'est pas même demandé au port tant que le droit n'est pas acquis.
                    .then(Mono.defer(() -> managedWarehouse(tenant, index, c)))
                    .flatMap(dw -> database(tenant, job, index, b, c, dw));
        }
        return database(tenant, job, index, b, c, null);
    }

    // ── Bases ──────────────────────────────────────────────────────────────────────────────────

    /** {@code /datawarehouse/read} de l'IDENTITÉ du job sur l'entrepôt que la connexion désigne, sinon refus. */
    private Mono<Void> warehouseReadable(Tenant tenant, Job job, int index, DataConnection c) {
        Supplier<RuntimeException> refusal = () -> refused("connection_bindings[" + index + "]: connection " + c.getId()
                + " designates the data warehouse " + c.getDataWarehouseId() + ", which the identity of job " + job.getId()
                + " (identity_id " + StringUtils.defaultIfBlank(job.getIdentityId(), "absent") + ") may not read: this identity needs "
                + CommonActions.DATAWAREHOUSE_READ + " on " + CommonActions.DATAWAREHOUSE + " " + c.getDataWarehouseId());
        if (StringUtils.isBlank(job.getIdentityId())) {
            return Mono.error(refusal);
        }
        return this.rbacService.hasPermission(tenant,
                        Scope.of(CommonActions.DATAWAREHOUSE, c.getDataWarehouseId(), CommonActions.DATAWAREHOUSE_READ), "client", job.getIdentityId())
                .defaultIfEmpty(false)
                .flatMap(granted -> granted ? Mono.<Void>empty() : Mono.error(refusal));
    }

    /** L'entrepôt GÉRÉ que la connexion désigne (ADR 0108), relu dans le locataire du job : hôte, port, certificat. */
    private Mono<DataWarehouse> managedWarehouse(Tenant tenant, int index, DataConnection c) {
        DataWarehouseManagerInputPort port = this.dataWarehouses == null ? null : this.dataWarehouses.getIfAvailable();
        if (port == null) {
            return Mono.error(refused("connection_bindings[" + index + "]: the data warehouse service is not available"));
        }
        Supplier<RuntimeException> absent = () -> refused("connection_bindings[" + index + "]: connection " + c.getId()
                + " designates the data warehouse " + c.getDataWarehouseId() + ", which is not a data warehouse managed by graal of this tenant");
        return SystemAuthentications.runAsSystem(port.findDataWarehouseById(tenant, c.getDataWarehouseId()), tenant.getId(), this.issuers)
                .onErrorResume(graal.systems.core.InternalException.class, e -> Mono.empty())
                .filter(dw -> managedEngine(dw, c.getType()))
                .switchIfEmpty(Mono.error(absent));
    }

    /** Une base GÉRÉE du même moteur que la connexion (postgresql, mysql, mariadb), avec un hôte. */
    static boolean managedEngine(DataWarehouse dw, String type) {
        if (!"managed".equals(dw.getType()) || !(dw.getOptions() instanceof ExternalDataWarehouseOptions o) || StringUtils.isBlank(o.getHost())) {
            return false;
        }
        return switch (type) {
            case DataConnection.POSTGRESQL -> o instanceof PostgreSQLOptions;
            case DataConnection.MARIADB -> o instanceof MariaDBOptions;
            case DataConnection.MYSQL -> o instanceof MySQLOptions;
            default -> false;
        };
    }

    private Mono<Resolved> database(Tenant tenant, Job job, int index, ConnectionBinding b, DataConnection c, DataWarehouse dw) {
        DataConnection target = copy(c);
        String certificate = null;
        if (dw != null) {
            ExternalDataWarehouseOptions o = (ExternalDataWarehouseOptions) dw.getOptions();
            target.setHost(o.getHost().strip().toLowerCase(Locale.ROOT));
            target.setPort(o.getPort() == null ? c.effectivePort() : o.getPort());
            if (StringUtils.isBlank(target.getDatabase())) {
                target.setDatabase(o.getDatabase());
            }
            certificate = StringUtils.trimToNull(o.getTlsCertificate());
            if (certificate != null) {
                // Épinglé sur le certificat de l'entrepôt, quel que soit ssl_mode (ADR 0108, « Non couvert » fermé).
                target.setSslMode("verify");
            }
        }
        String destination = target.destination();
        String pinnedCertificate = certificate;
        Mono<String> password;
        if (StringUtils.isBlank(c.getSecretId())) {
            password = Mono.just("");
        } else {
            // /secret/read de l'identité sur le secret, y compris pour la connexion de la PLATEFORME d'un entrepôt géré
            // (secret compagnon créé par graal) : lire l'entrepôt ne remet pas le mot de passe de graal_ro (revue du
            // 2026-11-05, option A). Aucune exception.
            password = this.secrets.boundSecret(tenant, job, c.getSecretId(), destination, () -> secretRefused(job, index, c, destination));
        }
        return password.map(pw -> new Resolved(databaseVariables(b, target, pw.isEmpty() ? null : pw, pinnedCertificate),
                dw == null || destination == null ? Set.of() : Set.of(destination)));
    }

    /**
     * Les variables d'une base, connexion déjà résolue ({@code c} : hôte et port de l'entrepôt pour une base gérée).
     * Statique pour les tests : aucune lecture, aucun droit.
     */
    static List<Variable> databaseVariables(ConnectionBinding b, DataConnection c, String password, String certificate) {
        String p = b.getPrefix();
        List<Variable> v = new ArrayList<>();
        String host = c.getHost().strip();
        int port = c.effectivePort();
        String database = StringUtils.trimToNull(c.getDatabase());
        String user = StringUtils.trimToNull(c.getUsername());
        String sslMode = libpqSslMode(c.getSslMode());
        String certificatePath = certificate == null ? null : MOUNT + "/" + ConnectionBindingRules.name(p, "SSLROOTCERT") + ".pem";
        plain(v, p, "TYPE", c.getType());
        plain(v, p, "ROLE", b.getRole());
        plain(v, p, "HOST", host);
        plain(v, p, "PORT", String.valueOf(port));
        plain(v, p, "DATABASE", database);
        plain(v, p, "SCHEMA", StringUtils.trimToNull(c.getSchema()));
        plain(v, p, "USER", user);
        plain(v, p, "SSLMODE", sslMode);
        if (certificate != null) {
            v.add(new Variable(ConnectionBindingRules.name(p, "SSLROOTCERT"), certificate, Kind.FILE));
        }
        if (password != null) {
            v.add(new Variable(ConnectionBindingRules.name(p, "PASSWORD"), password, Kind.SECRET));
        }
        String dsn = dsn(c.getType(), host, port, database, user, password, sslMode, certificatePath);
        // Le DSN porte le mot de passe : au Secret du run, toujours (même sans mot de passe, la règle reste simple).
        v.add(new Variable(ConnectionBindingRules.name(p, "URL"), dsn, Kind.SECRET));
        v.add(new Variable(ConnectionBindingRules.name(p, "CREDENTIALS"), dsn, Kind.SECRET));
        String jdbc = jdbcUrl(c, certificatePath);
        plain(v, p, "JDBC_URL", jdbc);
        return v;
    }

    /** {@code ssl_mode} de la connexion dans le vocabulaire de libpq ; absent : {@code null} (le défaut du client). */
    static String libpqSslMode(String sslMode) {
        String s = StringUtils.trimToEmpty(sslMode).toLowerCase(Locale.ROOT);
        return switch (s) {
            case "" -> null;
            case "disable" -> "disable";
            case "require" -> "require";
            default -> "verify-full";
        };
    }

    /**
     * Le DSN {@code <schéma>://utilisateur:motdepasse@hôte:port/base[?sslmode=…&sslrootcert=…]} ; utilisateur, mot de
     * passe et base encodés (RFC 3986). Paramètres TLS :
     * <ul>
     *   <li>PostgreSQL : {@code sslmode} et {@code sslrootcert} (libpq, psycopg, SQLAlchemy, dlt) ;</li>
     *   <li>MySQL et MariaDB, certificat épinglé (entrepôt géré) : {@code ssl_ca=<chemin>&ssl_check_hostname=true}, la forme
     *       du dialecte MySQLdb de SQLAlchemy, que {@code mysql+pymysql://}, {@code mariadb+pymysql://} et
     *       {@code mysql://} (mysqlclient) partagent : les clés {@code ssl_*} deviennent le dictionnaire {@code ssl}
     *       du pilote ; avec {@code ca}, PyMySQL exige le certificat ({@code CERT_REQUIRED}) et vérifie le nom.
     *       mysql-connector-python REFUSE ces clés ({@code ssl_check_hostname} lui est inconnue) : avec lui, lire
     *       {@code _HOST}, {@code _PORT}, {@code _USER}, {@code _PASSWORD} et passer {@code ssl_ca=_SSLROOTCERT},
     *       {@code ssl_verify_identity=True} (ADR 0109). Sans certificat : aucun paramètre, comme avant ;</li>
     *   <li>les autres : aucun ; {@code _SSLMODE} et {@code _SSLROOTCERT} les portent.</li>
     * </ul>
     */
    static String dsn(String type, String host, int port, String database, String user, String password, String sslMode, String certificatePath) {
        String scheme = switch (type) {
            case DataConnection.POSTGRESQL -> "postgresql";
            case DataConnection.MYSQL -> "mysql";
            case DataConnection.MARIADB -> "mariadb";
            case DataConnection.SQLSERVER -> "mssql";
            case DataConnection.ORACLE -> "oracle";
            default -> throw new IllegalArgumentException("type " + type);
        };
        StringBuilder s = new StringBuilder(scheme).append("://");
        if (user != null) {
            s.append(encode(user));
            if (password != null) {
                s.append(':').append(encode(password));
            }
            s.append('@');
        }
        s.append(host.contains(":") ? "[" + host + "]" : host).append(':').append(port);
        if (database != null) {
            s.append('/').append(encode(database));
        }
        if (DataConnection.POSTGRESQL.equals(type)) {
            List<String> query = new ArrayList<>();
            if (sslMode != null) {
                query.add("sslmode=" + sslMode);
            }
            if (certificatePath != null) {
                query.add("sslrootcert=" + certificatePath);
            }
            if (!query.isEmpty()) {
                s.append('?').append(String.join("&", query));
            }
        } else if ((DataConnection.MYSQL.equals(type) || DataConnection.MARIADB.equals(type)) && certificatePath != null) {
            // Épinglé : sans ces paramètres, _URL et _CREDENTIALS partiraient sans TLS (revue du 2026-11-05).
            s.append("?ssl_ca=").append(certificatePath).append("&ssl_check_hostname=true");
        }
        return s.toString();
    }

    /** L'URL JDBC sans mot de passe ({@link SqoopConnections#jdbcUrl}), épinglée sur le certificat monté ; {@code null} sans base. */
    static String jdbcUrl(DataConnection c, String certificatePath) {
        if (StringUtils.isBlank(c.getDatabase())) {
            return null;
        }
        String url;
        try {
            url = SqoopConnections.jdbcUrl(c);
        } catch (IllegalArgumentException e) {
            return null;
        }
        if (certificatePath == null) {
            return url;
        }
        return switch (c.getType()) {
            case DataConnection.POSTGRESQL -> url + "&sslrootcert=" + certificatePath;
            case DataConnection.MYSQL, DataConnection.MARIADB -> url + "&serverSslCert=" + certificatePath;
            default -> url;
        };
    }

    private static String encode(String s) {
        return URLEncoder.encode(s, StandardCharsets.UTF_8).replace("+", "%20");
    }

    // ── API REST ───────────────────────────────────────────────────────────────────────────────

    private Mono<Resolved> http(Tenant tenant, Job job, int index, ConnectionBinding b, DataConnection c) {
        String auth = StringUtils.defaultIfBlank(c.getAuthType(), "none").strip().toLowerCase(Locale.ROOT);
        if ("none".equals(auth)) {
            return Mono.just(new Resolved(httpVariables(b, c, auth, null), Set.of()));
        }
        if (StringUtils.isBlank(c.getSecretId())) {
            return Mono.error(refused("connection_bindings[" + index + "]: connection " + c.getId() + " authenticates by " + auth + " but has no secret_id"));
        }
        // ADR 0112 : pour un mode OAuth, le secret est lié à l'hôte de token_url, là où il part.
        String destination = c.secretDestination();
        Mono<String> secret = c.oauth()
                // Revue du 2026-11-05 : le secret lie aussi l'hôte de base_url, où part le jeton obtenu.
                ? this.secrets.boundSecret(tenant, job, c.getSecretId(), destination, c.secretApiDestination(), () -> secretRefused(job, index, c, destination))
                : this.secrets.boundSecret(tenant, job, c.getSecretId(), destination, () -> secretRefused(job, index, c, destination));
        if (c.oauth()) {
            return secret.flatMap(value -> {
                String credential;
                String clientId = c.getClientId();
                try {
                    if (DataConnection.OAUTH2_JWT_BEARER.equals(auth)) {
                        // La clé ne quitte pas graal-api : le run ne reçoit que l'assertion signée maintenant.
                        OAuthTokens.SigningKey key = OAuthTokens.signingKey(value, c.getClientId());
                        clientId = key.issuer();
                        credential = OAuthTokens.assertion(c, key, this.clock.instant());
                    } else {
                        credential = OAuthTokens.credential(c, value, this.clock.instant());
                    }
                } catch (OAuthTokens.InvalidCredentialException e) {
                    return Mono.error(refused("connection_bindings[" + index + "]: connection " + c.getId() + ": " + e.getMessage()));
                }
                TokenRequest request = new TokenRequest(b.getPrefix(), OAuthTokens.grantType(c), c.getTokenUrl(), clientId, c.getScope(), credential);
                return Mono.just(new Resolved(oauthVariables(b, c, clientId), Set.of(), List.of(request)));
            });
        }
        return secret.map(value -> new Resolved(httpVariables(b, c, auth, value), Set.of()));
    }

    /**
     * Les variables EN CLAIR d'une API REST en mode OAuth (ADR 0112) : le jeton n'est pas encore obtenu. {@code _TOKEN},
     * {@code _AUTH_HEADER} et {@code _TOKEN_EXPIRES_AT} sont des fichiers de {@value #TOKENS_MOUNT}, écrits par
     * l'init-container {@code connection-token} et exportés par le fragment {@code secrets.env.sh.ftl} des {@code run.sh}
     * de la plateforme ; {@code _TOKEN_FILE} et {@code _AUTH_HEADER_FILE} en donnent les chemins.
     */
    static List<Variable> oauthVariables(ConnectionBinding b, DataConnection c, String clientId) {
        String p = b.getPrefix();
        List<Variable> v = new ArrayList<>();
        plain(v, p, "TYPE", c.getType());
        plain(v, p, "ROLE", b.getRole());
        plain(v, p, "BASE_URL", c.getBaseUrl().strip());
        // le même URL sous <P>_URL : le nom que lisent les programmes d'client360 (BOOND_API_URL, WEBFLOW_API_URL…)
        plain(v, p, "URL", c.getBaseUrl().strip());
        plain(v, p, "AUTH_HEADER_NAME", "Authorization");
        plain(v, p, "TOKEN_URL", c.getTokenUrl());
        plain(v, p, "CLIENT_ID", StringUtils.trimToNull(clientId));
        plain(v, p, "SCOPE", StringUtils.trimToNull(c.getScope()));
        plain(v, p, "TOKEN_FILE", TOKENS_MOUNT + "/" + ConnectionBindingRules.name(p, "TOKEN"));
        plain(v, p, "AUTH_HEADER_FILE", TOKENS_MOUNT + "/" + ConnectionBindingRules.name(p, "AUTH_HEADER"));
        return v;
    }

    /**
     * Les variables d'une API REST : {@code _BASE_URL} et {@code _URL} (la même valeur) ; selon l'authentification, {@code _TOKEN} (porteur, en-tête),
     * {@code _USER} et {@code _PASSWORD} (basique), et toujours {@code _AUTH_HEADER_NAME} + {@code _AUTH_HEADER}
     * (l'en-tête prêt à envoyer : {@code Bearer …}, {@code Basic …}, ou la valeur brute de l'en-tête nommé).
     */
    static List<Variable> httpVariables(ConnectionBinding b, DataConnection c, String auth, String secret) {
        String p = b.getPrefix();
        List<Variable> v = new ArrayList<>();
        plain(v, p, "TYPE", c.getType());
        plain(v, p, "ROLE", b.getRole());
        plain(v, p, "BASE_URL", c.getBaseUrl().strip());
        // le même URL sous <P>_URL : le nom que lisent les programmes d'client360 (BOOND_API_URL, WEBFLOW_API_URL…)
        plain(v, p, "URL", c.getBaseUrl().strip());
        switch (auth) {
            case "bearer" -> {
                v.add(new Variable(ConnectionBindingRules.name(p, "TOKEN"), secret, Kind.SECRET));
                plain(v, p, "AUTH_HEADER_NAME", "Authorization");
                v.add(new Variable(ConnectionBindingRules.name(p, "AUTH_HEADER"), "Bearer " + secret, Kind.SECRET));
            }
            case "basic" -> {
                String user = StringUtils.defaultString(c.getUsername());
                plain(v, p, "USER", StringUtils.trimToNull(user));
                v.add(new Variable(ConnectionBindingRules.name(p, "PASSWORD"), secret, Kind.SECRET));
                plain(v, p, "AUTH_HEADER_NAME", "Authorization");
                v.add(new Variable(ConnectionBindingRules.name(p, "AUTH_HEADER"),
                        "Basic " + Base64.getEncoder().encodeToString((user + ":" + secret).getBytes(StandardCharsets.UTF_8)), Kind.SECRET));
            }
            case "header" -> {
                v.add(new Variable(ConnectionBindingRules.name(p, "TOKEN"), secret, Kind.SECRET));
                plain(v, p, "AUTH_HEADER_NAME", StringUtils.trimToNull(c.getAuthHeader()));
                v.add(new Variable(ConnectionBindingRules.name(p, "AUTH_HEADER"), secret, Kind.SECRET));
            }
            default -> {
                // none : rien de plus.
            }
        }
        return v;
    }

    // ── Bucket (S3) ────────────────────────────────────────────────────────────────────────────

    private Mono<Resolved> s3(Tenant tenant, Job job, int index, ConnectionBinding b, DataConnection c) {
        boolean writes = ConnectionBinding.DESTINATION.equals(b.getRole());
        Supplier<RuntimeException> refusal = () -> refused("connection_bindings[" + index + "]: the bucket " + c.getBucketId()
                + " of connection " + c.getId() + " is not usable by the identity of job " + job.getId()
                + " (identity_id " + StringUtils.defaultIfBlank(job.getIdentityId(), "absent") + "): the bucket must carry the label "
                + LowCodeCredentials.PROJECT_LABEL + "=" + job.getProjectId() + " and grant this identity /bucket/read"
                + (writes ? " and /bucket/edit (role destination)" : ""));
        return this.buckets.resolveById(tenant, job, c.getBucketId(), writes, refusal)
                .map(e -> new Resolved(s3Variables(b, c, LowCodeS3Credentials.s3BucketName(e.getKey()), e.getValue()), Set.of()));
    }

    /** Les variables d'un bucket : endpoint, nom, région, préfixe, URL {@code s3://}, et ses deux clés (secrètes). */
    static List<Variable> s3Variables(ConnectionBinding b, DataConnection c, String bucketName, LowCodeS3Credentials.Resolved keys) {
        String p = b.getPrefix();
        List<Variable> v = new ArrayList<>();
        String path = c.getPath() == null ? null : StringUtils.trimToNull(c.getPath().replaceAll("^/+", ""));
        plain(v, p, "TYPE", c.getType());
        plain(v, p, "ROLE", b.getRole());
        plain(v, p, "ENDPOINT_URL", StringUtils.trimToNull(keys.endpoint()));
        plain(v, p, "BUCKET", bucketName);
        plain(v, p, "REGION", StringUtils.trimToNull(keys.region()));
        plain(v, p, "PATH", path);
        if (bucketName != null) {
            plain(v, p, "URL", "s3://" + bucketName + (path == null ? "" : "/" + path));
        }
        v.add(new Variable(ConnectionBindingRules.name(p, "ACCESS_KEY_ID"), keys.accessKey(), Kind.SECRET));
        v.add(new Variable(ConnectionBindingRules.name(p, "SECRET_ACCESS_KEY"), keys.secretKey(), Kind.SECRET));
        return v;
    }

    // ── Magasin Ecphoria (ADR 0109 étendue) ────────────────────────────────────────────────────

    /**
     * Un magasin {@code ecphoria} GÉRÉ, lié explicitement. Le rôle de la liaison est le mode d'accès : {@code source} reçoit la
     * clé de LECTURE SEULE ({@code read-only-api-key}), {@code destination} la clé d'ÉCRITURE ({@code write-api-key}) ; la clé
     * d'administration n'est jamais remise (le port n'en connaît pas le chemin). Le droit est celui de l'usage du magasin par
     * le projet, décidé par l'IDENTITÉ du job sur le magasin ({@code /datastore/read}, ou {@code /datastore/edit} pour
     * l'écriture) dans {@code DataStoreManagerInputPort#internalRunAccount} ; la connexion, elle, est cherchée dans les
     * connexions du projet du job : celle d'un autre projet n'existe pas ici. La clé va au Secret du run, jamais en clair.
     */
    private Mono<Resolved> ecphoria(Tenant tenant, Job job, int index, ConnectionBinding b, DataConnection c) {
        graal.systems.system.port.DataStoreManagerInputPort stores = this.dataStores == null ? null : this.dataStores.getIfAvailable();
        if (stores == null) {
            return Mono.error(refused("connection_bindings[" + index + "]: the data store service is not available, connection "
                    + c.getId() + " cannot be bound"));
        }
        if (StringUtils.isBlank(c.getDataStoreId())) {
            return Mono.error(refused("connection_bindings[" + index + "]: connection " + c.getId() + " designates no managed data store"));
        }
        boolean writes = ConnectionBinding.DESTINATION.equals(b.getRole());
        return stores.internalRunAccount(tenant, c.getDataStoreId(), job.getIdentityId(), writes)
                .flatMap(account -> graal.systems.system.DataStoreEngines.ECPHORIA.equals(account.engine())
                        ? Mono.just(new Resolved(ecphoriaVariables(b, account),
                                Set.of(account.host().toLowerCase(Locale.ROOT) + ":" + account.port())))
                        : Mono.<Resolved>error(refused("connection_bindings[" + index + "]: connection " + c.getId()
                                + " designates a data store of engine " + account.engine() + ", not ecphoria")));
    }

    /**
     * Les variables d'une liaison ecphoria : {@code _BASE_URL}, {@code _TENANT} et {@code _TYPE}/{@code _ROLE} en clair ;
     * {@code _API_KEY} au Secret du run ; {@code _SSLROOTCERT} (fichier monté) SEULEMENT si l'adresse est en https — Ecphoria
     * sert du HTTP clair aujourd'hui, le certificat du magasin ne sert alors à rien. Statique pour les tests.
     */
    static List<Variable> ecphoriaVariables(ConnectionBinding b, graal.systems.system.DataStoreRunAccount account) {
        String p = b.getPrefix();
        List<Variable> v = new ArrayList<>();
        plain(v, p, "TYPE", DataConnection.ECPHORIA);
        plain(v, p, "ROLE", b.getRole());
        plain(v, p, "BASE_URL", account.baseUrl());
        v.add(new Variable(ConnectionBindingRules.name(p, "API_KEY"), account.password(), Kind.SECRET));
        plain(v, p, "TENANT", EcphoriaEngine.TENANT);
        if (account.baseUrl() != null && account.baseUrl().toLowerCase(Locale.ROOT).startsWith("https://") && StringUtils.isNotBlank(account.certificate())) {
            v.add(new Variable(ConnectionBindingRules.name(p, "SSLROOTCERT"), account.certificate(), Kind.FILE));
        }
        return v;
    }

    // ── Outils ─────────────────────────────────────────────────────────────────────────────────

    private static void plain(List<Variable> v, String prefix, String suffix, String value) {
        if (value != null) {
            v.add(new Variable(ConnectionBindingRules.name(prefix, suffix), value, Kind.PLAIN));
        }
    }

    private static RuntimeException secretRefused(Job job, int index, DataConnection c, String destination) {
        return refused("connection_bindings[" + index + "]: the secret of connection " + c.getId() + " is not usable by the identity of job "
                + job.getId() + " (identity_id " + StringUtils.defaultIfBlank(job.getIdentityId(), "absent") + "): this identity needs "
                + CommonActions.SECRET_READ + " on " + CommonActions.SECRET + " " + c.getSecretId()
                + ", and the secret must carry the labels " + LowCodeCredentials.PROJECT_LABEL + "=" + job.getProjectId()
                + " and " + LowCodeCredentials.SECRET_HOST_LABEL + "=" + destination
                + (c.oauth() ? " (the host of its token_url, where the secret is sent) and " + LowCodeCredentials.SECRET_API_HOST_LABEL
                + "=" + c.secretApiDestination() + " (the host of its base_url, where the token is sent)" : ""));
    }

    static RuntimeException refused(String reason) {
        return StandardErrorCodes.RUN_CONNECTION_INVALID.wrapAsException(reason);
    }

    private static DataConnection copy(DataConnection c) {
        DataConnection d = new DataConnection();
        org.springframework.beans.BeanUtils.copyProperties(c, d);
        return d;
    }
}
