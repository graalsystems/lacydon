package graal.systems.system.yarn;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.AuthenticationType;
import graal.systems.core.InternalAuthentication;
import graal.systems.core.Metadata;
import graal.systems.core.SystemAuthentications;
import graal.systems.core.Tenant;
import graal.systems.system.BashOptions;
import graal.systems.system.Bridge;
import graal.systems.system.InstanceType;
import graal.systems.system.Job;
import graal.systems.system.JobRun;
import graal.systems.system.StandardErrorCodes;
import graal.systems.system.adapter.BridgeRepositoryAdapter;
import graal.systems.system.port.InstanceTypeManagerInputPort;
import graal.systems.system.port.JobManagerInputPort;
import graal.systems.system.port.ProjectManagerInputPort;
import graal.systems.system.port.TenantManagerInputPort;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Le domaine des applications YARN (ADR 0054) : ce que le pont ({@code runtime-images/yarn-bridge}) demande à
 * graal-api pour une application soumise par un client Hadoop.
 *
 * <p><strong>Une application = un run</strong> du job du pont (un job {@code bash} par pont, {@code bridge_id}
 * posé, créé à la première soumission), sous l'IDENTITÉ que nomme le jeton : jeton CLIENT dont {@code azp} est
 * l'identité, comme celui de Keycloak, d'un émetteur propre ({@link #ISSUER}). Le RBAC est donc celui de
 * l'identité (créer un job et un run dans le projet du pont) : le jeton ne donne aucun droit qu'elle n'a pas.
 * Le run exécute l'application dans un pod (mode local, D1) par {@code LocalReplay} ; le stockage de
 * l'application est le bucket du pont, dont les clés arrivent au run par son Secret, pour l'identité du job
 * seulement ({@code LowCodeS3Credentials}).</p>
 */
@Slf4j
public class YarnApplications implements graal.systems.system.port.YarnBridgeClientPort {

    public static final String ISSUER = "http://graal-api.internal/yarn-bridge-token";
    /** Métadonnées d'un pont qui le rendent utilisable par un client Hadoop. */
    public static final String META_PROJECT = graal.systems.system.YarnBridgeMetadata.PROJECT;
    public static final String META_IDENTITY = graal.systems.system.YarnBridgeMetadata.IDENTITY;
    public static final String META_INFRASTRUCTURE = graal.systems.system.YarnBridgeMetadata.INFRASTRUCTURE;
    public static final String META_BUCKET = graal.systems.system.YarnBridgeMetadata.BUCKET;
    public static final String META_INSTANCE_TYPE = graal.systems.system.YarnBridgeMetadata.INSTANCE_TYPE;
    /** Labels du job du pont : le pont, et le bucket dont le run reçoit les clés. */
    public static final String LABEL_BRIDGE = "graal.systems/yarn-bridge";
    public static final String LABEL_BUCKET = "graal.systems/yarn-bucket";
    static final String RUN_META = "yarn";
    private static final Pattern APP_ID = Pattern.compile("application_\\d{1,19}_\\d{1,10}");
    private static final Set<String> SUPPORTED_TYPES = Set.of("MAPREDUCE", "SPARK");
    public static final String META_MODE = "mode";
    private static final Pattern SLOT = Pattern.compile("c[0-9]{1,4}");
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final YarnBridgeTokens tokens;
    private final YarnBridgeSettings settings;
    private final TenantManagerInputPort tenants;
    private final BridgeRepositoryAdapter bridges;
    private final ProjectManagerInputPort projects;
    private final JobManagerInputPort jobs;
    private final InstanceTypeManagerInputPort instanceTypes;
    private final java.util.function.Supplier<graal.systems.system.adapter.YarnContainerSchedulerAdapter> containers;
    private YarnApplicationStates states;
    private graal.systems.system.port.BucketKeysPort bucketKeys;

    /** Les clés S3 du bucket du pont pour le client (absent : la configuration n'en porte pas). */
    public YarnApplications withBucketKeys(graal.systems.system.port.BucketKeysPort bucketKeys) {
        this.bucketKeys = bucketKeys;
        return this;
    }

    /** H11 (ADR 0105) : clés temporaires pour le client externe ; absent = clés du bucket. */
    private YarnS3SessionTokens sessionTokens;
    /** L'identifiant de la clé S3 d'ADMINISTRATION de la plateforme ({@code s3.admin.access-id}) : jamais remise. */
    private String platformAdminAccessKey;

    public YarnApplications withSessionTokens(YarnS3SessionTokens sessionTokens) {
        this.sessionTokens = sessionTokens;
        return this;
    }

    public YarnApplications withPlatformAdminAccessKey(String accessKey) {
        this.platformAdminAccessKey = StringUtils.trimToNull(accessKey);
        return this;
    }

    /**
     * Les clés d'un bucket ne sortent vers un client que si ce ne sont pas celles de l'administration S3 de la
     * plateforme. Mesuré sur dev le 2026-11-06 : le bucket de démo `energie-demo` avait été déclaré avec les clés de
     * `graal-app-dev`, utilisateur RGW aux caps `users=*`, `buckets=*`, et `graal-s3.env` les remettait à tout client
     * du pont — l'administration du RGW partagé (dev, prod, sauvegardes) depuis un poste. Refus nommé (WARN, jamais la
     * clé) et aucune clé remise, AVANT tout échange STS (des clés temporaires de ce compte auraient la même portée).
     */
    Optional<graal.systems.system.port.BucketKeysPort.Keys> notPlatformAdmin(Bridge bridge,
            Optional<graal.systems.system.port.BucketKeysPort.Keys> keys) {
        if (this.platformAdminAccessKey != null && keys.isPresent()
                && this.platformAdminAccessKey.equals(StringUtils.trim(keys.get().accessKey()))) {
            log.warn("Pont YARN {} : le bucket {} est déclaré avec la clé S3 d'administration de la plateforme ; aucune clé "
                    + "remise au client (déclarer le bucket avec un utilisateur S3 borné au bucket)",
                    bridge.getId(), meta(bridge, META_BUCKET));
            return Optional.empty();
        }
        return keys;
    }

    /** ADR 0105, H7 : les quotas du locataire ({@code yarn.*}) ; absent = le seul réglage global. */
    private java.util.function.Supplier<graal.systems.system.port.QuotaManagerInputPort> quotas = () -> null;

    public YarnApplications withQuotas(java.util.function.Supplier<graal.systems.system.port.QuotaManagerInputPort> quotas) {
        this.quotas = quotas;
        return this;
    }

    /**
     * ADR 0105, H7 : une demande de conteneurs tenue aux plafonds DU LOCATAIRE (quotas {@code yarn.containers.max},
     * {@code yarn.container.memory-mb.max}, {@code yarn.container.vcores.max} : portée tenant, puis sku, puis le
     * réglage global qui tient lieu de défaut), jamais au-dessus du réglage global ({@code specs()} l'a déjà vérifié).
     * Au-delà : 400 qui nomme la clé et le plafond, aucun pod créé.
     */
    Mono<Integer> withinTenantLimits(Tenant tenant,
                                     List<graal.systems.system.adapter.YarnContainerSchedulerAdapter.ContainerSpec> specs) {
        graal.systems.system.port.QuotaManagerInputPort port = this.quotas.get();
        if (port == null) {
            return Mono.just(this.settings.maxContainers());
        }
        return port.findQuotaLimitsForTenantOrSkuOrDefault(tenant)
                .filter(q -> q.getKey() != null && q.getKey().startsWith("yarn."))
                .collectMap(graal.systems.system.Quota::getKey, graal.systems.system.Quota::getLimit)
                .flatMap(limits -> {
                    long containers = Math.min(this.settings.maxContainers(),
                            limits.getOrDefault(graal.systems.core.Quotas.YARN_CONTAINERS_MAX, this.settings.maxContainers()));
                    long memory = Math.min(this.settings.maxContainerMemoryMb(), limits.getOrDefault(
                            graal.systems.core.Quotas.YARN_CONTAINER_MEMORY_MAX, (int) this.settings.maxContainerMemoryMb()));
                    long vcores = Math.min(this.settings.maxContainerVcores(), limits.getOrDefault(
                            graal.systems.core.Quotas.YARN_CONTAINER_VCORES_MAX, this.settings.maxContainerVcores()));
                    if (specs.size() > containers) {
                        return Mono.error(new YarnError(400, specs.size() + " conteneur(s) demandé(s), plafond du locataire "
                                + graal.systems.core.Quotas.YARN_CONTAINERS_MAX + " = " + containers));
                    }
                    for (graal.systems.system.adapter.YarnContainerSchedulerAdapter.ContainerSpec spec : specs) {
                        if (spec.memoryMb() > memory) {
                            return Mono.error(new YarnError(400, "conteneur " + spec.slot() + " : " + spec.memoryMb()
                                    + " Mio, plafond du locataire " + graal.systems.core.Quotas.YARN_CONTAINER_MEMORY_MAX + " = " + memory));
                        }
                        if (spec.vcores() > vcores) {
                            return Mono.error(new YarnError(400, "conteneur " + spec.slot() + " : " + spec.vcores()
                                    + " vCPU, plafond du locataire " + graal.systems.core.Quotas.YARN_CONTAINER_VCORES_MAX + " = " + vcores));
                        }
                    }
                    return Mono.just((int) containers);
                });
    }

    /** ADR 0105, H7 : la réservation des conteneurs au quota des runs (absent : aucune, tests sans base). */
    private java.util.function.Supplier<graal.systems.system.port.YarnContainerReservationPort> reservations = () -> null;

    public YarnApplications withReservations(java.util.function.Supplier<graal.systems.system.port.YarnContainerReservationPort> reservations) {
        this.reservations = reservations;
        return this;
    }

    /**
     * Les conteneurs pas encore enregistrés du run, réservés au quota des runs du locataire AVANT leurs pods ; un refus
     * ({@code QUOTA_EXCEEDED}) est rendu au pont en 400, avec son message.
     */
    Mono<Void> reserve(Tenant tenant, Job job, JobRun run, String applicationId,
                       List<graal.systems.system.adapter.YarnContainerSchedulerAdapter.ContainerSpec> specs, int maxContainers) {
        graal.systems.system.port.YarnContainerReservationPort port = this.reservations.get();
        if (port == null) {
            return Mono.empty();
        }
        return port.reserve(tenant, job, run, applicationId, specs, maxContainers)
                .onErrorMap(graal.systems.core.InternalException.class, e -> new YarnError(400, e.getMessage()));
    }

    /** Le magasin de l'état des applications réparties (absent dans les tests sans base). */
    public YarnApplications withStates(YarnApplicationStates states) {
        this.states = states;
        return this;
    }

    public YarnApplications(YarnBridgeTokens tokens, YarnBridgeSettings settings, TenantManagerInputPort tenants,
                            BridgeRepositoryAdapter bridges, ProjectManagerInputPort projects, JobManagerInputPort jobs,
                            InstanceTypeManagerInputPort instanceTypes) {
        this(tokens, settings, tenants, bridges, projects, jobs, instanceTypes, () -> null);
    }

    public YarnApplications(YarnBridgeTokens tokens, YarnBridgeSettings settings, TenantManagerInputPort tenants,
                            BridgeRepositoryAdapter bridges, ProjectManagerInputPort projects, JobManagerInputPort jobs,
                            InstanceTypeManagerInputPort instanceTypes,
                            java.util.function.Supplier<graal.systems.system.adapter.YarnContainerSchedulerAdapter> containers) {
        this.containers = containers;
        this.tokens = tokens;
        this.settings = settings;
        this.tenants = tenants;
        this.bridges = bridges;
        this.projects = projects;
        this.jobs = jobs;
        this.instanceTypes = instanceTypes;
    }

    /** Une erreur rendue au pont avec son code HTTP (il la relaie au client Hadoop). */
    public static final class YarnError extends RuntimeException {
        final int status;

        YarnError(int status, String message) {
            super(message);
            this.status = status;
        }
    }

    public YarnBridgeSettings settings() {
        return this.settings;
    }

    /** Les jetons ({@code null} sans clé). */
    public YarnBridgeTokens tokens() {
        return this.tokens;
    }

    public boolean enabled() {
        return this.tokens != null;
    }

    /** Un appel authentifié : le jeton vérifié, le locataire et le pont relus. */
    record Caller(YarnBridgeTokens.Claims claims, Tenant tenant, Bridge bridge) {
    }

    Mono<Caller> authenticate(String authorization) {
        if (this.tokens == null) {
            return Mono.error(new graal.systems.core.FeatureDisabledException("yarn-bridge-token-key"));
        }
        String token = StringUtils.removeStart(StringUtils.trimToEmpty(authorization), "GraalYarn ").trim();
        Optional<YarnBridgeTokens.Claims> claims = this.tokens.verify(token, Instant.now().getEpochSecond());
        if (claims.isEmpty()) {
            return Mono.error(new YarnError(401, "jeton de pont invalide, expiré, ou pont qui ne le reconnaît plus"));
        }
        YarnBridgeTokens.Claims c = claims.get();
        return SystemAuthentications.runAsSystem(this.tenants.findTenantById(c.tenant())
                        .flatMap(tenant -> this.bridges.findBridgeById(tenant, c.bridge())
                                .map(bridge -> new Caller(c, tenant, bridge))), c.tenant(), null)
                .filter(caller -> "yarn".equalsIgnoreCase(caller.bridge().getType())
                        && c.identity().equals(meta(caller.bridge(), META_IDENTITY))
                        && c.project().equals(meta(caller.bridge(), META_PROJECT)))
                .switchIfEmpty(Mono.error(() -> new YarnError(401, "jeton de pont invalide, expiré, ou pont qui ne le reconnaît plus")));
    }

    public static String meta(Bridge bridge, String key) {
        return graal.systems.system.YarnBridgeMetadata.get(bridge, key);
    }

    @Override
    public Mono<Map<String, String>> clientConfiguration(Tenant tenant, Bridge bridge, boolean withToken, boolean withS3Keys) {
        Map<String, String> files = YarnClientConfig.render(bridge, this.settings, withToken ? this.tokens : null,
                tenant.getId(), Instant.now());
        // Les clés S3 du bucket avec le jeton seulement : sans elles, un client externe n'a aucun chemin par graal
        // vers le staging et les données (le fichier de jetons agit déjà sous l'identité du pont, qui les a).
        if (!withS3Keys || !files.containsKey(YarnClientConfig.TOKEN_FILE) || this.bucketKeys == null) {
            return Mono.just(files);
        }
        return this.bucketKeys.keysFor(tenant, meta(bridge, META_IDENTITY), meta(bridge, META_PROJECT), meta(bridge, META_BUCKET))
                .map(keys -> notPlatformAdmin(bridge, keys))
                .flatMap(keys -> this.sessionTokens == null ? Mono.just(keys)
                        : this.sessionTokens.exchange(keys, meta(bridge, META_BUCKET), "graal-yarn-" + bridge.getId()))
                .map(keys -> {
                    keys.flatMap(YarnClientConfig::s3Env).ifPresent(env -> files.put(YarnClientConfig.S3_FILE, env));
                    return files;
                });
    }

    /** L'authentification de l'identité du pont : un jeton CLIENT ({@code azp}), émetteur {@link #ISSUER}. */
    static InternalAuthentication identity(Caller caller) {
        Instant now = Instant.now();
        Jwt jwt = Jwt.withTokenValue("graal-yarn-bridge")
                .header("alg", "HS256")
                .issuer(ISSUER)
                .subject(caller.claims().identity())
                .claim("azp", caller.claims().identity())
                .claim("graal_bridge", caller.bridge().getId())
                .issuedAt(now)
                .expiresAt(now.plusSeconds(300))
                .build();
        return new InternalAuthentication(caller.tenant().getId(), AuthenticationType.CLIENT, null, jwt, List.of(), false, null);
    }

    <T> Mono<T> asIdentity(Caller caller, Mono<T> mono) {
        return mono.contextWrite(ReactiveSecurityContextHolder.withAuthentication(identity(caller)));
    }

    /** Le job du pont : celui qui porte {@code bridge_id}, sinon il est créé (une fois). */
    Mono<Job> bridgeJob(Caller caller) {
        String bridgeId = caller.bridge().getId();
        String projectId = caller.claims().project();
        Mono<Job> existing = this.projects.findProjectById(caller.tenant(), projectId)
                .flatMap(project -> this.jobs.findJobsByProject(caller.tenant(), project, Optional.empty(),
                        org.springframework.data.domain.PageRequest.of(0, 500)))
                .flatMapMany(page -> Flux.fromIterable(page.getContent()))
                .filter(j -> bridgeId.equals(j.getBridgeId()) || bridgeId.equals(j.getLabels() == null ? null : j.getLabels().get(LABEL_BRIDGE)))
                .next()
                .flatMap(j -> current(caller, j));
        return asIdentity(caller, existing.switchIfEmpty(Mono.defer(() -> createJob(caller))));
    }

    /** La commande du conteneur d'un run du pont (rejeu local, ou ApplicationMaster et conteneurs en mode réparti). */
    static final List<String> LAUNCH_LINES = List.of(
            "exec java -XX:MaxRAMPercentage=70 -cp \"/opt/graal/yarn-bridge/lib/*:$(hadoop classpath)\" "
                    + "graal.systems.yarn.LocalReplay \"$1\"");

    /**
     * Le job d'un pont est créé UNE fois puis réutilisé, et ses options figeaient l'image du pont de ce jour-là : une
     * montée de {@code graal.runtime.images.yarn-bridge} n'atteignait jamais un pont existant. Mesuré sur dev le
     * 2026-11-05 : le pont créé le 2026-10-23 lançait encore {@code yarn-bridge:31fc96ab} sous un graal-api qui annonçait
     * {@code 89ed1ab7}, et l'ApplicationMaster d'un {@code yarn jar} de Hadoop 3.4.3 partait sans commande puis s'arrêtait
     * en code 0 sans finir l'application. Le job réutilisé est donc réaligné (image, commande) avant chaque soumission ;
     * un échec de la mise à jour garde le job tel quel et le dit, sans refuser la soumission.
     */
    Mono<Job> current(Caller caller, Job job) {
        if (!(job.getOptions() instanceof BashOptions options)) {
            return Mono.just(job);
        }
        String image = this.settings.image();
        boolean staleImage = StringUtils.isNotBlank(image) && !image.equals(options.getDockerImage());
        boolean staleLines = !LAUNCH_LINES.equals(options.getLines());
        if (!staleImage && !staleLines) {
            return Mono.just(job);
        }
        String before = options.getDockerImage();
        List<String> beforeLines = options.getLines();
        return this.jobs.findJobByJobId(caller.tenant(), job.getId())
                .flatMap(old -> {
                    if (staleImage) {
                        options.setDockerImage(image);
                    }
                    options.setLines(LAUNCH_LINES);
                    return this.jobs.updateJob(caller.tenant(), old, job);
                })
                .doOnNext(updated -> log.info("Pont YARN {} : job {} réaligné (image {} -> {})",
                        caller.bridge().getId(), job.getId(), before, image))
                .onErrorResume(e -> {
                    log.warn("Pont YARN {} : le job {} n'a pas pu être réaligné sur l'image {} ({}) ; il garde {}",
                            caller.bridge().getId(), job.getId(), image, e.getMessage(), before);
                    options.setDockerImage(before);
                    options.setLines(beforeLines);
                    return Mono.just(job);
                })
                .defaultIfEmpty(job);
    }

    Mono<Job> createJob(Caller caller) {
        Bridge bridge = caller.bridge();
        String bucket = meta(bridge, META_BUCKET);
        if (bucket.isEmpty() || meta(bridge, META_INFRASTRUCTURE).isEmpty()) {
            return Mono.error(StandardErrorCodes.INVALID_DEFINITION.wrapAsException(
                    "Le pont " + bridge.getId() + " doit nommer dans ses métadonnées " + META_BUCKET + ", "
                            + META_INFRASTRUCTURE + ", " + META_PROJECT + " et " + META_IDENTITY));
        }
        Mono<String> instanceType = StringUtils.isNotBlank(meta(bridge, META_INSTANCE_TYPE))
                ? Mono.just(meta(bridge, META_INSTANCE_TYPE))
                : this.instanceTypes.findInstanceTypes(caller.tenant())
                .filter(t -> t.getMemory() != null && t.getGpus() == 0)
                .sort(Comparator.comparingLong((InstanceType t) -> t.getMemory().toMegabytes()).thenComparing(InstanceType::getId))
                .map(InstanceType::getId)
                .next()
                .switchIfEmpty(Mono.error(() -> StandardErrorCodes.INVALID_DEFINITION.wrapAsException("aucun type d'instance")));
        return instanceType.flatMap(it -> this.projects.findProjectById(caller.tenant(), caller.claims().project())
                .flatMap(project -> {
                    Job job = new Job();
                    job.setName("yarn-" + bridge.getId());
                    // `job.scope` est NOT NULL : le handler REST pose « user », pas JobManager — sans lui, la première
                    // soumission d'un pont rendait 400 « Parameter scope is mandatory » (mesuré sur dev le 2026-10-23).
                    job.setScope("user");
                    job.setDescription("Applications YARN soumises au pont " + bridge.getId() + " (ADR 0054)");
                    job.setProjectId(project.getId());
                    job.setBridgeId(bridge.getId());
                    job.setIdentityId(caller.claims().identity());
                    job.setOwner(caller.claims().identity());
                    job.setTimeoutSeconds(this.settings.applicationTimeoutSeconds());
                    BashOptions options = new BashOptions();
                    options.setInstanceType(it);
                    options.setDockerImage(this.settings.image());
                    options.setLines(LAUNCH_LINES);
                    job.setOptions(options);
                    Map<String, String> labels = new HashMap<>();
                    labels.put(LABEL_BRIDGE, bridge.getId());
                    labels.put(LABEL_BUCKET, bucket);
                    job.setLabels(labels);
                    log.info("Pont YARN {} : création du job de ses applications dans le projet {}", bridge.getId(), project.getId());
                    return this.jobs.createJob(caller.tenant(), project, job);
                }));
    }

    public Mono<Map<String, Object>> submit(String authorization, JsonNode body) {
        return authenticate(authorization).flatMap(caller -> {
            String appId = body.path("application_id").asString("");
            String type = body.path("type").asString("").toUpperCase(Locale.ROOT);
            if (!APP_ID.matcher(appId).matches()) {
                return Mono.error(StandardErrorCodes.INVALID_DEFINITION.wrapAsException("application_id invalide"));
            }
            if (!SUPPORTED_TYPES.contains(type)) {
                return Mono.error(StandardErrorCodes.INVALID_DEFINITION.wrapAsException(
                        "Le type d'application YARN « " + type + " » n'est pas pris en charge par le pont de graal "
                                + "(MAPREDUCE, SPARK ; ADR 0054)"));
            }
            String mode = StringUtils.defaultIfBlank(meta(caller.bridge(), META_MODE), this.settings.defaultMode())
                    .toLowerCase(Locale.ROOT);
            if (!mode.equals("local") && !mode.equals("distributed")) {
                return Mono.error(StandardErrorCodes.INVALID_DEFINITION.wrapAsException(
                        "mode du pont « " + mode + " » inconnu (local ou distributed)"));
            }
            if (!"MAPREDUCE".equals(type) && mode.equals("local")) {
                return Mono.error(StandardErrorCodes.INVALID_DEFINITION.wrapAsException(
                        "Une application " + type + " exige le mode réparti du pont (metadata mode=distributed)"));
            }
            Map<String, Object> app = new LinkedHashMap<>();
            app.put("application_id", appId);
            app.put("name", StringUtils.abbreviate(body.path("name").asString(""), 200));
            app.put("type", type);
            app.put("queue", body.path("queue").asString("default"));
            app.put("mode", mode);
            List<Map<String, String>> resources = new ArrayList<>();
            for (JsonNode r : body.path("am").path("resources")) {
                String url = r.path("url").asString("");
                if (!url.startsWith("s3a://")) {
                    return Mono.error(StandardErrorCodes.INVALID_DEFINITION.wrapAsException(
                            "Ressource « " + r.path("name").asString("") + " » hors du stockage du pont (s3a:// attendu) : " + url));
                }
                Map<String, String> m = new LinkedHashMap<>();
                m.put("name", r.path("name").asString(""));
                m.put("url", url);
                m.put("type", r.path("type").asString(""));
                resources.add(m);
            }
            app.put("am", Map.of("resources", resources));
            String encoded = Base64.getEncoder().encodeToString(JSON.writeValueAsString(app).getBytes(StandardCharsets.UTF_8));
            if (encoded.length() > 64 * 1024) {
                return Mono.error(StandardErrorCodes.INVALID_DEFINITION.wrapAsException("description d'application trop grande"));
            }
            return bridgeJob(caller).flatMap(job -> {
                JobRun run = new JobRun();
                run.setName(appId);
                run.setDescription("Application YARN " + appId + " (" + type + ")");
                run.setInfrastructureId(meta(caller.bridge(), META_INFRASTRUCTURE));
                run.setOwner(caller.claims().identity());
                run.setParameters(List.of(encoded));
                Metadata metadata = new Metadata();
                metadata.set(RUN_META, app);
                run.setMetadata(metadata);
                return asIdentity(caller, this.jobs.createRunForJob(caller.tenant(), job.getId(), run))
                        .flatMap(created -> this.states == null || !"distributed".equals(mode) ? Mono.just(created)
                                : this.states.create(appId, caller.tenant().getId(), job.getId(), created.getId()).thenReturn(created))
                        .map(created -> {
                            Map<String, Object> out = new LinkedHashMap<>();
                            out.put("application_id", appId);
                            out.put("job_id", job.getId());
                            out.put("run_id", created.getId());
                            out.put("mode", mode);
                            log.info("Pont YARN {} : application {} → run {}", caller.bridge().getId(), appId, created.getId());
                            return out;
                        });
            });
        });
    }

    Flux<JobRun> runs(Caller caller) {
        return bridgeJob(caller).flatMapMany(job -> asIdentity(caller, this.jobs.findRunsByJobId(caller.tenant(), job.getId()).collectList())
                .flatMapMany(Flux::fromIterable));
    }

    @SuppressWarnings("unchecked")
    static Optional<String> applicationId(JobRun run) {
        if (run.getMetadata() == null || run.getMetadata().any() == null) {
            return Optional.empty();
        }
        Object app = run.getMetadata().any().get(RUN_META);
        if (app instanceof Map<?, ?> m && m.get("application_id") != null) {
            return Optional.of(m.get("application_id").toString());
        }
        return Optional.empty();
    }

    @SuppressWarnings("unchecked")
    Map<String, Object> report(Caller caller, JobRun run) {
        Map<String, Object> app = (Map<String, Object>) run.getMetadata().any().get(RUN_META);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("application_id", app.get("application_id"));
        out.put("name", app.get("name"));
        out.put("type", app.get("type"));
        out.put("queue", app.get("queue"));
        out.put("user", caller.claims().identity());
        out.put("state", run.getStatus() == null ? "unknown" : run.getStatus());
        out.put("run_id", run.getId());
        out.put("job_id", run.getJobId());
        out.put("start", run.getCreated() == null ? 0 : run.getCreated().toEpochMilli());
        out.put("finish", run.getUpdated() == null ? 0 : run.getUpdated().toEpochMilli());
        Object results = run.getMetadata().any().get("results");
        if (results instanceof Map<?, ?> r && r.get("counters") instanceof Map<?, ?> counters) {
            out.put("counters", counters);
        }
        out.put("diagnostics", "run graal " + run.getId() + " (" + out.get("state") + ")");
        return out;
    }

    public Mono<Map<String, Object>> report(String authorization, String applicationId) {
        return authenticate(authorization).flatMap(caller -> runs(caller)
                .filter(r -> applicationId.equals(applicationId(r).orElse(null)))
                .next()
                .map(r -> report(caller, r))
                .switchIfEmpty(Mono.error(() -> new YarnError(404, "application " + applicationId + " inconnue"))));
    }

    public Mono<Map<String, Object>> list(String authorization) {
        return authenticate(authorization).flatMap(caller -> runs(caller)
                .filter(r -> applicationId(r).isPresent())
                .map(r -> report(caller, r))
                .collectList()
                .map(l -> Map.<String, Object>of("applications", l)));
    }

    public Mono<Map<String, Object>> kill(String authorization, String applicationId) {
        return authenticate(authorization).flatMap(caller -> runs(caller)
                .filter(r -> applicationId.equals(applicationId(r).orElse(null)))
                .next()
                .switchIfEmpty(Mono.error(() -> new YarnError(404, "application " + applicationId + " inconnue")))
                .flatMap(run -> asIdentity(caller, this.jobs.findJobByJobId(caller.tenant(), run.getJobId())
                        .flatMap(job -> {
                            JobRun killed = new JobRun();
                            killed.setId(run.getId());
                            killed.setJobId(run.getJobId());
                            killed.setProjectId(run.getProjectId());
                            killed.setInfrastructureId(run.getInfrastructureId());
                            killed.setDeviceId(run.getDeviceId());
                            killed.setName(run.getName());
                            killed.setDescription(run.getDescription());
                            killed.setOwner(run.getOwner());
                            killed.setCreated(run.getCreated());
                            killed.setUpdated(run.getUpdated());
                            killed.setMetadata(run.getMetadata());
                            killed.setParameters(run.getParameters());
                            killed.setStatus("killed");
                            return this.jobs.updateRun(caller.tenant(), job, run, killed);
                        })))
                .map(r -> Map.<String, Object>of("application_id", applicationId, "state", "killed")));
    }

    /**
     * Mode réparti : les conteneurs que l'ordonnanceur émulé demande pour l'application deviennent des pods du run
     * (un par conteneur), sous l'identité du jeton. Refusé pour une application en mode local, terminée, ou au-delà
     * des bornes du pont (nombre de conteneurs, mémoire, cœurs).
     */
    /**
     * L'appel d'un composant pour UNE application répartie (le pont, ses NodeManagers) : jeton
     * {@code HMAC(clé, "nm|" + application)} ({@code X-Graal-NM-Token}), et la ligne d'état que graal-api a créée à
     * la soumission (locataire, job, run). Rien d'autre que cette application n'est atteignable avec ce jeton.
     */
    Mono<YarnApplicationStates.Row> authenticateApplication(String nmToken, String applicationId) {
        if (this.tokens == null) {
            return Mono.error(new graal.systems.core.FeatureDisabledException("yarn-bridge-token-key"));
        }
        if (!APP_ID.matcher(applicationId).matches() || nmToken == null
                || !java.security.MessageDigest.isEqual(nmToken.getBytes(StandardCharsets.UTF_8),
                this.tokens.nmRegistrationToken(applicationId).getBytes(StandardCharsets.UTF_8))) {
            return Mono.error(new YarnError(401, "jeton d'application invalide"));
        }
        if (this.states == null) {
            return Mono.error(new YarnError(501, "état des applications réparties indisponible"));
        }
        return this.states.find(applicationId)
                .switchIfEmpty(Mono.error(() -> new YarnError(404, "application " + applicationId + " inconnue")));
    }

    public Mono<Map<String, Object>> loadState(String nmToken, String applicationId) {
        return authenticateApplication(nmToken, applicationId).map(row -> {
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("application_id", applicationId);
            out.put("state", row.state());
            return out;
        });
    }

    public Mono<Map<String, Object>> saveState(String nmToken, String applicationId, JsonNode body) {
        String state = body.path("state").isString() ? body.path("state").asString() : body.path("state").toString();
        if (state.length() > 4 * 1024 * 1024) {
            return Mono.error(new YarnError(413, "état d'application trop grand"));
        }
        return authenticateApplication(nmToken, applicationId)
                .flatMap(row -> this.states.save(applicationId, state))
                .map(saved -> Map.<String, Object>of("application_id", applicationId, "saved", saved));
    }

    /** Conteneurs demandés par le pont avec le jeton de l'application (après un redémarrage, sans jeton client). */
    public Mono<Map<String, Object>> containersForApplication(String nmToken, String applicationId, JsonNode body) {
        return authenticateApplication(nmToken, applicationId).flatMap(row -> {
            graal.systems.system.adapter.YarnContainerSchedulerAdapter launcher = this.containers.get();
            if (launcher == null) {
                return Mono.error(new YarnError(501, "aucun ordonnanceur de conteneurs YARN dans cette installation"));
            }
            List<graal.systems.system.adapter.YarnContainerSchedulerAdapter.ContainerSpec> specs;
            try {
                specs = specs(body);
            } catch (YarnError e) {
                return Mono.error(e);
            }
            return SystemAuthentications.runAsSystem(this.tenants.findTenantById(row.tenantId())
                    .flatMap(tenant -> withinTenantLimits(tenant, specs).flatMap(max -> this.jobs.findJobByJobId(tenant, row.jobId())
                            .flatMap(job -> this.jobs.findRunByJobIdAndRunId(tenant, row.jobId(), row.runId())
                                    .flatMap(run -> {
                                        String status = run.getStatus() == null ? "" : run.getStatus().toLowerCase(Locale.ROOT);
                                        if (Set.of("complete", "completed", "failed", "error", "killed", "cancelled").contains(status)) {
                                            return Mono.error(new YarnError(409, "l'application " + applicationId + " est terminée"));
                                        }
                                        return reserve(tenant, job, run, applicationId, specs, max)
                                                .then(launcher.createYarnContainers(tenant, job, run, applicationId, specs));
                                    })))), row.tenantId(), null)
                    .map(n -> Map.<String, Object>of("application_id", applicationId, "created", n));
        });
    }

    private List<graal.systems.system.adapter.YarnContainerSchedulerAdapter.ContainerSpec> specs(JsonNode body) {
        List<graal.systems.system.adapter.YarnContainerSchedulerAdapter.ContainerSpec> specs = new ArrayList<>();
        for (JsonNode c : body.path("containers")) {
            String slot = c.path("slot").asString("");
            long mem = c.path("memory_mb").asLong(0);
            int vcores = c.path("vcores").asInt(1);
            if (!SLOT.matcher(slot).matches() || Integer.parseInt(slot.substring(1)) > this.settings.maxContainers() * 4
                    || mem < 128 || mem > this.settings.maxContainerMemoryMb()
                    || vcores < 1 || vcores > this.settings.maxContainerVcores()) {
                throw new YarnError(400, "conteneur hors des bornes du pont : " + c);
            }
            specs.add(new graal.systems.system.adapter.YarnContainerSchedulerAdapter.ContainerSpec(slot, mem, vcores));
        }
        if (specs.isEmpty() || specs.size() > this.settings.maxContainers()) {
            throw new YarnError(400, "nombre de conteneurs demandés invalide (1 à " + this.settings.maxContainers() + ")");
        }
        return specs;
    }

    public Mono<Map<String, Object>> containers(String authorization, String applicationId, JsonNode body) {
        return authenticate(authorization).flatMap(caller -> {
            graal.systems.system.adapter.YarnContainerSchedulerAdapter launcher = this.containers.get();
            if (launcher == null) {
                return Mono.error(new YarnError(501, "aucun ordonnanceur de conteneurs YARN dans cette installation"));
            }
            List<graal.systems.system.adapter.YarnContainerSchedulerAdapter.ContainerSpec> specs = new ArrayList<>();
            for (JsonNode c : body.path("containers")) {
                String slot = c.path("slot").asString("");
                long mem = c.path("memory_mb").asLong(0);
                int vcores = c.path("vcores").asInt(1);
                if (!SLOT.matcher(slot).matches() || Integer.parseInt(slot.substring(1)) > this.settings.maxContainers() * 4
                        || mem < 128 || mem > this.settings.maxContainerMemoryMb()
                        || vcores < 1 || vcores > this.settings.maxContainerVcores()) {
                    return Mono.error(new YarnError(400, "conteneur hors des bornes du pont : " + c));
                }
                specs.add(new graal.systems.system.adapter.YarnContainerSchedulerAdapter.ContainerSpec(slot, mem, vcores));
            }
            if (specs.isEmpty() || specs.size() > this.settings.maxContainers()) {
                return Mono.error(new YarnError(400, "nombre de conteneurs demandés invalide (1 à "
                        + this.settings.maxContainers() + ")"));
            }
            return runs(caller)
                    .filter(r -> applicationId.equals(applicationId(r).orElse(null)))
                    .next()
                    .switchIfEmpty(Mono.error(() -> new YarnError(404, "application " + applicationId + " inconnue")))
                    .flatMap(run -> {
                        @SuppressWarnings("unchecked")
                        Map<String, Object> app = (Map<String, Object>) run.getMetadata().any().get(RUN_META);
                        if (!"distributed".equals(String.valueOf(app.get("mode")))) {
                            return Mono.error(new YarnError(409, "l'application " + applicationId + " n'est pas en mode réparti"));
                        }
                        String status = run.getStatus() == null ? "" : run.getStatus().toLowerCase(Locale.ROOT);
                        if (Set.of("complete", "completed", "failed", "error", "killed", "cancelled").contains(status)) {
                            return Mono.error(new YarnError(409, "l'application " + applicationId + " est terminée"));
                        }
                        return withinTenantLimits(caller.tenant(), specs)
                                .flatMap(max -> asIdentity(caller, this.jobs.findJobByJobId(caller.tenant(), run.getJobId()))
                                        .flatMap(job -> reserve(caller.tenant(), job, run, applicationId, specs, max)
                                                .then(launcher.createYarnContainers(caller.tenant(), job, run, applicationId, specs))))
                                .map(n -> Map.<String, Object>of("application_id", applicationId, "created", n));
                    });
        });
    }
}
