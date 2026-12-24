package graal.systems.system.api.mlflow;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import com.google.common.cache.Cache;
import com.google.common.cache.CacheBuilder;
import graal.systems.core.FeatureDisabledException;
import graal.systems.core.InternalException;
import graal.systems.core.Tenant;
import graal.systems.security.rbac.CommonActions;
import graal.systems.security.rbac.RbacService;
import graal.systems.security.rbac.Scope;
import graal.systems.system.Project;
import graal.systems.system.adapter.RunTokenIssuer;
import graal.systems.system.port.ProjectManagerInputPort;
import graal.systems.system.port.TenantManagerInputPort;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.core.io.buffer.DataBufferLimitException;
import org.springframework.core.io.buffer.DataBufferUtils;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.reactive.function.BodyInserters;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;
import org.springframework.web.util.UriUtils;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.UnaryOperator;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * graal-api's MLflow proxy: {@code /mlflow/<tenant>/<project>/**} to the internal OSS MLflow
 * server (decision D3, review of 2026-09-28 R2.7).
 *
 * <h2>The contract</h2>
 * <ul>
 *   <li><strong>Authentication</strong>: the graal token (USER or CLIENT), validated by the single
 *       security chain ({@code GraalSecurityConfig}) under the realm of the tenant of the path
 *       ({@link MlflowTenantHeaderFilter}). The client plugs into it with
 *       {@code MLFLOW_TRACKING_URI=https://app.<domain>/mlflow/<tenant>/<project>} and
 *       {@code MLFLOW_TRACKING_TOKEN=<token>}. The token is NEVER relayed to MLflow.</li>
 *   <li><strong>Permission on the project</strong>: {@code /project/read} (reading the project) then the
 *       {@code /experiment/...} permission of the operation ({@link MlflowOperation}) on the project.
 *       Otherwise: 403 {@code PERMISSION_DENIED}.</li>
 *   <li><strong>Membership</strong>: an MLflow experiment belongs to ONE graal project, through
 *       two tags imposed at creation and protected afterwards ({@value #TAG_TENANT},
 *       {@value #TAG_PROJECT}). Each operation that designates an experiment, a run, a logged
 *       model or an artifact path walks up to its experiment and checks its tags; search
 *       is restricted by filter AND by sorting of the response. A resource of another
 *       project answers 404 {@code RESOURCE_DOES_NOT_EXIST}, as if it did not exist.</li>
 *   <li><strong>Names</strong>: MLflow imposes uniqueness of experiment names across the WHOLE
 *       server, shared by all tenants. The proxy therefore prefixes the name with
 *       {@code <tenant>/<project>/} on the way in and removes it on the way back: two projects can
 *       each have their own "demo" experiment, and a name reveals nothing about another project.</li>
 *   <li><strong>Model registry</strong> (since 2026-10-03): the name of a registered model
 *       is prefixed with {@code <tenant>.<project>.} (MLflow refuses "/" and ":" in this name),
 *       removed on the way back; search is filtered; a version is only created from a source OF the
 *       project ({@code runs:/}, {@code mlflow-artifacts:/<experiment>/}, {@code models:/<logged
 *       model>}). Permissions: those of experiments ({@code /experiment/*}).</li>
 *   <li><strong>Allowlist</strong>: what {@link MlflowOperation} does not know (traces,
 *       gateway…) answers 501 {@code feature_disabled}. Server not configured
 *       ({@code graal.mlflow.url} empty): 501 {@code feature_disabled: mlflow}.</li>
 * </ul>
 *
 * <p>Membership tags never change once set (the proxy refuses to write them):
 * the membership of an experiment, a run and a model is therefore cached.</p>
 */
@Slf4j
public class MlflowProxyHandler {

    static final String TAG_PROJECT = "graal.project";
    static final String TAG_TENANT = "graal.tenant";
    static final String RESERVED_TAG_PREFIX = "graal.";

    /** Cap on an inspected JSON body (request or response). Artifacts are relayed as a stream. */
    static final int MAX_JSON_BYTES = 16 * 1024 * 1024;

    private static final Set<String> REQUEST_HEADERS = Set.of(
            HttpHeaders.CONTENT_TYPE, HttpHeaders.ACCEPT);
    private static final Set<String> RESPONSE_HEADERS = Set.of(
            HttpHeaders.CONTENT_TYPE, HttpHeaders.CONTENT_DISPOSITION, HttpHeaders.CACHE_CONTROL,
            HttpHeaders.ETAG, HttpHeaders.LAST_MODIFIED);

    /** {@code name = '…'}, {@code attributes.name LIKE "…"} — not {@code tags.name}. */
    private static final Pattern NAME_COMPARISON = Pattern.compile(
            "(?i)(?<![\\w.`])((?:attributes?\\.)?name\\s*(?:=|!=|LIKE|ILIKE)\\s*)(['\"])(.*?)\\2");

    private final String baseUrl;
    private final WebClient client;
    private final TenantManagerInputPort tenants;
    private final ProjectManagerInputPort projects;
    private final RbacService rbac;
    /** Run tokens (ADR 0042 §2); {@code null}: {@code POST .../run-token} answers 501. */
    private RunTokenIssuer runTokens;
    private final JsonMapper json = JsonMapper.builder().build();

    /** Tags of an MLflow run created by a graal run (run token): the link experiment run ↔ job run. */
    static final String TAG_JOB = "graal.job_id";
    static final String TAG_JOB_RUN = "graal.job_run_id";
    /**
     * {@code POST /mlflow/<tenant>/<project>/run-token}: OUTSIDE MLflow's API, called by the init container of a
     * run.
     */
    static final String RUN_TOKEN = "/run-token";

    private final Cache<String, Owner> experimentOwners = cache();
    private final Cache<String, String> runExperiments = cache();
    private final Cache<String, String> modelExperiments = cache();

    /** The owner of an experiment, read from its tags; {@code null} everywhere = experiment outside graal. */
    record Owner(String tenant, String project) {
        boolean owns(Target target) {
            return target.tenant().getId().equals(this.tenant) && target.project().getId().equals(this.project);
        }
    }

    /** The project targeted by the URL, once the permission is checked. */
    record Target(Tenant tenant, Project project) {
        String prefix() {
            return this.tenant.getId() + "/" + this.project.getId() + "/";
        }
    }

    public MlflowProxyHandler(String baseUrl, WebClient client, TenantManagerInputPort tenants,
                              ProjectManagerInputPort projects, RbacService rbac) {
        this.baseUrl = trimTrailingSlash(baseUrl);
        this.client = client;
        this.tenants = tenants;
        this.projects = projects;
        this.rbac = rbac;
    }

    MlflowProxyHandler withRunTokens(RunTokenIssuer runTokens) {
        this.runTokens = runTokens;
        return this;
    }

    public Mono<ServerResponse> handle(ServerRequest request) {
        if (this.baseUrl.isEmpty()) {
            return Mono.error(new FeatureDisabledException("mlflow"));
        }
        if (RUN_TOKEN.equals(request.pathVariable("rest")) && HttpMethod.POST.equals(request.method())) {
            return runToken(request);
        }
        MlflowOperation op = MlflowOperation.classify(request.method(), request.pathVariable("rest"));
        if (op.kind() == MlflowOperation.Kind.UNSUPPORTED) {
            return Mono.error(new FeatureDisabledException(op.feature()));
        }
        return target(request.pathVariable("tenant_id"), request.pathVariable("project_id"), op.permission())
                .flatMap(target -> dispatch(request, target, op))
                .onErrorResume(MlflowRefusal.class, MlflowRefusal::toResponse);
    }

    // --- the project and the permission ---------------------------------------------------------------

    Mono<Target> target(String tenantId, String projectId, String permission) {
        MlflowRefusal unknown = MlflowRefusal.notFound("Project '%s' does not exist.".formatted(projectId));
        return this.tenants.findTenantById(tenantId)
                .switchIfEmpty(Mono.error(unknown))
                .flatMap(tenant -> this.projects.findProjectById(tenant, projectId)
                        .onErrorMap(InternalException.class, e -> e.getError() != null && "UNAUTHORIZED".equals(e.getError().getCode())
                                ? MlflowRefusal.denied("/project/read on project %s is required.".formatted(projectId))
                                : e)
                        .switchIfEmpty(Mono.error(unknown))
                        .flatMap(project -> this.rbac.hasPermission(tenant, Scope.of(CommonActions.PROJECT, project.getId(), permission))
                                .flatMap(allowed -> allowed
                                        ? Mono.just(new Target(tenant, project))
                                        : Mono.error(MlflowRefusal.denied("%s on project %s is required.".formatted(permission, projectId))))));
    }

    // --- the operations ------------------------------------------------------------------------

    private Mono<ServerResponse> dispatch(ServerRequest request, Target target, MlflowOperation op) {
        return switch (op.kind()) {
            case EXPERIMENT_CREATE -> jsonBody(request).flatMap(body -> createExperiment(request, target, body));
            case EXPERIMENT_GET -> ensureExperiment(target, request.queryParam("experiment_id").orElse(null))
                    .then(relayJson(request, rawQuery(request), null, response -> experimentResponse(target, response)));
            case EXPERIMENT_GET_BY_NAME -> getExperimentByName(request, target);
            case EXPERIMENT_SEARCH -> searchExperiments(request, target);
            case EXPERIMENT_UPDATE -> jsonBody(request).flatMap(body -> ensureExperiment(target, text(body, "experiment_id"))
                    .then(Mono.defer(() -> {
                        String newName = text(body, "new_name");
                        if (newName != null && !newName.isBlank()) {
                            body.put("new_name", target.prefix() + newName);
                        }
                        return relayJson(request, rawQuery(request), body, null);
                    })));
            case EXPERIMENT_BODY -> jsonBody(request).flatMap(body -> ensureExperiment(target, text(body, "experiment_id"))
                    .then(relayJson(request, rawQuery(request), body, null)));
            case EXPERIMENT_TAG -> jsonBody(request).flatMap(body -> {
                String key = text(body, "key");
                if (key != null && key.startsWith(RESERVED_TAG_PREFIX)) {
                    return Mono.error(MlflowRefusal.denied("Tags '%s*' are reserved to graal.".formatted(RESERVED_TAG_PREFIX)));
                }
                return ensureExperiment(target, text(body, "experiment_id")).then(relayJson(request, rawQuery(request), body, null));
            });
            case RUN_CREATE -> jsonBody(request).flatMap(body -> ensureExperiment(target, text(body, "experiment_id"))
                    .then(runTags(body))
                    // defer: relayJson serializes the body at assembly, BEFORE runTags has rewritten it.
                    .then(Mono.defer(() -> relayJson(request, rawQuery(request), body, response -> {
                        JsonNode info = response.path("run").path("info");
                        remember(this.runExperiments, text(info, "run_id"), text(info, "experiment_id"));
                        return response;
                    }))));
            case RUN_SEARCH, LOGGED_MODEL_SEARCH -> jsonBody(request).flatMap(body -> ensureExperiments(target, strings(body.get("experiment_ids")))
                    .then(relayJson(request, rawQuery(request), body, null)));
            case RUN_BODY -> jsonBody(request).flatMap(body -> reservedRunTags(body)
                    .then(ensureRun(target, firstNonBlank(text(body, "run_id"), text(body, "run_uuid"))))
                    .then(relayJson(request, rawQuery(request), body, null)));
            case RUN_QUERY -> ensureRun(target, firstNonBlank(request.queryParam("run_id").orElse(null), request.queryParam("run_uuid").orElse(null)))
                    .then(relayStream(request));
            case RUNS_QUERY -> Flux.fromIterable(nonEmpty(request.queryParams().get("run_ids"), "run_ids"))
                    .concatMap(runId -> ensureRun(target, runId))
                    .then(relayStream(request));
            case LOGGED_MODEL_CREATE -> jsonBody(request).flatMap(body -> ensureExperiment(target, text(body, "experiment_id"))
                    .then(relayJson(request, rawQuery(request), body, response -> {
                        JsonNode info = response.path("model").path("info");
                        remember(this.modelExperiments, text(info, "model_id"), text(info, "experiment_id"));
                        return response;
                    })));
            case LOGGED_MODEL_ID -> ensureModel(target, op.detail()).then(relayStream(request));
            case ARTIFACT_PATH -> ensureArtifactPath(target, op.detail()).then(relayStream(request));
            case ARTIFACT_LIST -> ensureArtifactPath(target, request.queryParam("path").orElse(null)).then(relayStream(request));
            case REGISTRY_CREATE -> jsonBody(request).flatMap(body -> createRegisteredModel(request, target, body));
            case REGISTRY_NAME -> registryByName(request, target);
            case REGISTRY_SEARCH -> searchRegistry(request, target, "registered_models");
            case VERSION_CREATE -> jsonBody(request).flatMap(body -> createModelVersion(request, target, body));
            case VERSION_SEARCH -> searchRegistry(request, target, "model_versions");
            case UNSUPPORTED -> Mono.error(new FeatureDisabledException(op.feature()));
        };
    }

    // --- the runs of a job (ADR 0042 §2) ---------------------------------------------------------

    /**
     * {@code runs/create}: the caller's {@code graal.*} tags are discarded; a graal run (run
     * token) receives there those of its job and its run — the link that the API returns in {@code job_id} and
     * {@code job_run_id} of an experiment run, and that nobody can forge.
     */
    private Mono<Void> runTags(ObjectNode body) {
        ArrayNode kept = this.json.createArrayNode();
        JsonNode given = body.get("tags");
        if (given != null && given.isArray()) {
            for (JsonNode tag : given) {
                String key = text(tag, "key");
                if (key != null && !key.startsWith(RESERVED_TAG_PREFIX)) {
                    kept.add(tag);
                }
            }
        }
        return ReactiveSecurityContextHolder.getContext()
                .map(SecurityContext::getAuthentication)
                .doOnNext(auth -> {
                    if (auth != null && auth.getPrincipal() instanceof Jwt jwt
                            && jwt.getClaimAsString("graal_run") != null && jwt.getClaimAsString("graal_job") != null) {
                        kept.addObject().put("key", TAG_JOB).put("value", jwt.getClaimAsString("graal_job"));
                        kept.addObject().put("key", TAG_JOB_RUN).put("value", jwt.getClaimAsString("graal_run"));
                    }
                })
                .then(Mono.fromRunnable(() -> body.set("tags", kept)));
    }

    /** {@code set-tag}, {@code delete-tag}, {@code log-batch}: a {@code graal.*} tag of a run cannot be written. */
    private Mono<Void> reservedRunTags(ObjectNode body) {
        String key = text(body, "key");
        boolean reserved = key != null && key.startsWith(RESERVED_TAG_PREFIX);
        JsonNode tags = body.get("tags");
        if (tags != null && tags.isArray()) {
            for (JsonNode tag : tags) {
                String k = text(tag, "key");
                reserved |= k != null && k.startsWith(RESERVED_TAG_PREFIX);
            }
        }
        return reserved
                ? Mono.error(MlflowRefusal.denied("Tags '%s*' are reserved to graal.".formatted(RESERVED_TAG_PREFIX)))
                : Mono.empty();
    }

    /**
     * {@code POST /mlflow/<tenant>/<project>/run-token} {@code {"job_id","run_id"}}: the run token of the
     * run (ADR 0042 §2), which the {@code pull-secrets-and-files} init container puts into
     * {@code /workspace/secrets/mlflow.env}. The caller is the job identity (Keycloak token), with the
     * READ permission on the project's experiments; the job belongs to this project; the run is running.
     */
    private Mono<ServerResponse> runToken(ServerRequest request) {
        if (this.runTokens == null) {
            return Mono.error(new FeatureDisabledException("run-token"));
        }
        return target(request.pathVariable("tenant_id"), request.pathVariable("project_id"), CommonActions.EXPERIMENT_READ)
                .flatMap(target -> jsonBody(request).flatMap(body -> {
                    String jobId = text(body, "job_id");
                    String runId = text(body, "run_id");
                    if (jobId == null || jobId.isBlank() || runId == null || runId.isBlank()) {
                        return Mono.error(MlflowRefusal.invalid("job_id and run_id are required."));
                    }
                    return this.runTokens.issue(target.tenant(), target.project().getId(), jobId, runId)
                            .onErrorMap(InternalException.class, e -> MlflowRefusal.denied(e.getError() == null ? "refused" : e.getError().getMessage()));
                }))
                .flatMap(token -> ServerResponse.ok().contentType(MediaType.APPLICATION_JSON)
                        .bodyValue(this.json.writeValueAsBytes(this.json.createObjectNode().put("token", token).put("token_type", "bearer"))))
                .onErrorResume(MlflowRefusal.class, MlflowRefusal::toResponse);
    }

    // --- the model registry (2026-10-03) -----------------------------------------------------
    //
    // MLflow refuses "/" and ":" in the name of a registered model: the prefix of a project is
    // therefore <tenant>.<project>. (neither contains a dot). The name is ALWAYS prefixed on the
    // way in with the project of the path, and removed on the way back: an operation by name can only target
    // the models of THIS project. Search is restricted by filter and by sorting of the response. A
    // version is only created from a source of the project (run, artifact, logged model): otherwise the
    // registry would be used to publish, under a name of the project, the weights of another project.

    static String registryPrefix(Target target) {
        return target.tenant().getId() + "." + target.project().getId() + ".";
    }

    private Mono<ServerResponse> createRegisteredModel(ServerRequest request, Target target, ObjectNode body) {
        String name = text(body, "name");
        if (name == null || name.isBlank()) {
            return Mono.error(MlflowRefusal.invalid("Missing value for required parameter 'name'."));
        }
        body.put("name", registryPrefix(target) + name);
        body.set("tags", ownedTags(target, body.get("tags")));
        return relayJson(request, rawQuery(request), body, response -> stripRegistryNames(target, response));
    }

    private ArrayNode ownedTags(Target target, JsonNode given) {
        ArrayNode tags = this.json.createArrayNode();
        if (given != null && given.isArray()) {
            for (JsonNode tag : given) {
                String key = text(tag, "key");
                if (key != null && !key.startsWith(RESERVED_TAG_PREFIX)) {
                    tags.add(tag);
                }
            }
        }
        tags.addObject().put("key", TAG_TENANT).put("value", target.tenant().getId());
        tags.addObject().put("key", TAG_PROJECT).put("value", target.project().getId());
        return tags;
    }

    private Mono<ServerResponse> registryByName(ServerRequest request, Target target) {
        if (HttpMethod.GET.equals(request.method())) {
            Map<String, List<String>> params = new HashMap<>(request.queryParams());
            List<String> names = params.get("name");
            if (names == null || names.isEmpty() || names.get(0) == null || names.get(0).isBlank()) {
                return Mono.error(MlflowRefusal.invalid("Missing value for required parameter 'name'."));
            }
            params.put("name", List.of(registryPrefix(target) + names.get(0)));
            return relayJson(request, encodeQuery(params), null, response -> stripRegistryNames(target, response));
        }
        return jsonBody(request).flatMap(body -> {
            String name = text(body, "name");
            if (name == null || name.isBlank()) {
                return Mono.error(MlflowRefusal.invalid("Missing value for required parameter 'name'."));
            }
            String key = text(body, "key");
            if (key != null && key.startsWith(RESERVED_TAG_PREFIX)) {
                return Mono.error(MlflowRefusal.denied("Tags '%s*' are reserved to graal.".formatted(RESERVED_TAG_PREFIX)));
            }
            body.put("name", registryPrefix(target) + name);
            String newName = text(body, "new_name");
            if (newName != null && !newName.isBlank()) {
                body.put("new_name", registryPrefix(target) + newName);
            }
            return relayJson(request, rawQuery(request), body, response -> stripRegistryNames(target, response));
        });
    }

    private Mono<ServerResponse> createModelVersion(ServerRequest request, Target target, ObjectNode body) {
        String name = text(body, "name");
        String source = text(body, "source");
        if (name == null || name.isBlank() || source == null || source.isBlank()) {
            return Mono.error(MlflowRefusal.invalid("Missing value for required parameter 'name' or 'source'."));
        }
        body.put("name", registryPrefix(target) + name);
        JsonNode tags = body.get("tags");
        if (tags != null && tags.isArray()) {
            ArrayNode kept = this.json.createArrayNode();
            tags.forEach(tag -> {
                String key = text(tag, "key");
                if (key != null && !key.startsWith(RESERVED_TAG_PREFIX)) {
                    kept.add(tag);
                }
            });
            body.set("tags", kept);
        }
        Mono<Void> checks = ensureSource(target, source);
        String runId = text(body, "run_id");
        if (runId != null && !runId.isBlank()) {
            checks = checks.then(ensureRun(target, runId));
        }
        String modelId = text(body, "model_id");
        if (modelId != null && !modelId.isBlank()) {
            checks = checks.then(ensureModel(target, modelId));
        }
        return checks.then(relayJson(request, rawQuery(request), body, response -> stripRegistryNames(target, response)));
    }

    /** The source of a version: a run, a served artifact or a logged model OF the project; nothing else. */
    Mono<Void> ensureSource(Target target, String source) {
        if (source.startsWith("runs:/")) {
            String rest = source.substring("runs:/".length());
            return ensureRun(target, rest.split("/", 2)[0]);
        }
        if (source.startsWith("mlflow-artifacts:/")) {
            String path = source.substring("mlflow-artifacts:".length());
            while (path.startsWith("/")) {
                path = path.substring(1);
            }
            return ensureArtifactPath(target, path);
        }
        if (source.startsWith("models:/")) {
            String id = source.substring("models:/".length()).split("/", 2)[0];
            return ensureModel(target, id);
        }
        return Mono.error(MlflowRefusal.invalid(
                "A model version source must be a run (runs:/), a served artifact (mlflow-artifacts:/) or a logged model (models:/) of this project."));
    }

    private Mono<ServerResponse> searchRegistry(ServerRequest request, Target target, String field) {
        Map<String, List<String>> params = new HashMap<>(request.queryParams());
        String filter = params.containsKey("filter") && !params.get("filter").isEmpty() ? params.get("filter").get(0) : null;
        String prefixed = filter == null || filter.isBlank() ? null : NAME_COMPARISON.matcher(filter).replaceAll(m -> Matcher.quoteReplacement(
                m.group(1) + m.group(2) + registryPrefix(target) + m.group(3) + m.group(2)));
        if ("registered_models".equals(field)) {
            // `name LIKE` is understood by the registered model search: the filter saves
            // the transfer; the response is sorted anyway (it is what provides the security).
            String scope = "name LIKE '" + quote(registryPrefix(target)) + "%'";
            prefixed = prefixed == null ? scope : prefixed + " AND " + scope;
        }
        if (prefixed != null) {
            params.put("filter", List.of(prefixed));
        }
        return relayJson(request, encodeQuery(params), null, response -> {
            JsonNode items = response.get(field);
            if (response instanceof ObjectNode object && items != null && items.isArray()) {
                ArrayNode kept = this.json.createArrayNode();
                for (JsonNode item : items) {
                    String name = text(item, "name");
                    if (name != null && name.startsWith(registryPrefix(target))) {
                        kept.add(item);
                    }
                }
                object.set(field, kept);
            }
            return stripRegistryNames(target, response);
        });
    }

    /** Removes the project prefix from every {@code name} field of the response (model, versions, latest versions). */
    JsonNode stripRegistryNames(Target target, JsonNode node) {
        String prefix = registryPrefix(target);
        if (node instanceof ObjectNode object) {
            JsonNode name = object.get("name");
            if (name != null && name.isString() && name.asString().startsWith(prefix)) {
                object.put("name", name.asString().substring(prefix.length()));
            }
            object.properties().forEach(e -> stripRegistryNames(target, e.getValue()));
        } else if (node instanceof ArrayNode array) {
            array.forEach(item -> stripRegistryNames(target, item));
        }
        return node;
    }

    private Mono<ServerResponse> createExperiment(ServerRequest request, Target target, ObjectNode body) {
        String name = text(body, "name");
        if (name == null || name.isBlank()) {
            return Mono.error(MlflowRefusal.invalid("Missing value for required parameter 'name'."));
        }
        String location = text(body, "artifact_location");
        if (location != null && !location.isBlank()) {
            // The artifact location DECIDES what an artifact path belongs to (its
            // first segment is the experiment): it is set by the server, never by the caller.
            return Mono.error(MlflowRefusal.invalid("artifact_location is set by graal: artifacts are served by the tracking server."));
        }
        body.remove("artifact_location");
        body.put("name", target.prefix() + name);
        ArrayNode tags = this.json.createArrayNode();
        JsonNode given = body.get("tags");
        if (given != null && given.isArray()) {
            for (JsonNode tag : given) {
                String key = text(tag, "key");
                if (key != null && !key.startsWith(RESERVED_TAG_PREFIX)) {
                    tags.add(tag);
                }
            }
        }
        tags.addObject().put("key", TAG_TENANT).put("value", target.tenant().getId());
        tags.addObject().put("key", TAG_PROJECT).put("value", target.project().getId());
        body.set("tags", tags);
        return relayJson(request, rawQuery(request), body, response -> {
            String id = text(response, "experiment_id");
            if (id != null) {
                this.experimentOwners.put(id, new Owner(target.tenant().getId(), target.project().getId()));
            }
            return response;
        });
    }

    private Mono<ServerResponse> getExperimentByName(ServerRequest request, Target target) {
        String name = request.queryParam("experiment_name").orElse(null);
        if (name == null || name.isBlank()) {
            return Mono.error(MlflowRefusal.invalid("Missing value for required parameter 'experiment_name'."));
        }
        String query = "experiment_name=" + UriUtils.encodeQueryParam(target.prefix() + name, StandardCharsets.UTF_8);
        return relayJson(request, query, null, response -> {
            JsonNode experiment = response.path("experiment");
            Owner owner = ownerOf(experiment);
            remember(experiment, owner);
            if (!owner.owns(target)) {
                throw MlflowRefusal.notFound("Could not find experiment with name '%s'".formatted(name));
            }
            return experimentResponse(target, response);
        });
    }

    private Mono<ServerResponse> searchExperiments(ServerRequest request, Target target) {
        UnaryOperator<JsonNode> onlyOwned = response -> {
            JsonNode experiments = response.get("experiments");
            if (response instanceof ObjectNode object && experiments != null && experiments.isArray()) {
                ArrayNode kept = this.json.createArrayNode();
                for (JsonNode experiment : experiments) {
                    Owner owner = ownerOf(experiment);
                    remember(experiment, owner);
                    if (owner.owns(target)) {
                        kept.add(stripName(target, experiment));
                    }
                }
                object.set("experiments", kept);
            }
            return response;
        };
        if (HttpMethod.GET.equals(request.method())) {
            Map<String, List<String>> params = new HashMap<>(request.queryParams());
            String filter = params.containsKey("filter") && !params.get("filter").isEmpty() ? params.get("filter").get(0) : null;
            params.put("filter", List.of(scopedFilter(filter, target)));
            return relayJson(request, encodeQuery(params), null, onlyOwned);
        }
        return jsonBody(request).flatMap(body -> {
            body.put("filter", scopedFilter(text(body, "filter"), target));
            return relayJson(request, rawQuery(request), body, onlyOwned);
        });
    }

    // --- l'membership ------------------------------------------------------------------------

    Mono<Void> ensureExperiment(Target target, String experimentId) {
        if (experimentId == null || experimentId.isBlank()) {
            return Mono.error(MlflowRefusal.invalid("Missing value for required parameter 'experiment_id'."));
        }
        MlflowRefusal foreign = MlflowRefusal.notFound("Could not find experiment with ID %s".formatted(experimentId));
        return ownerOfExperiment(experimentId, foreign)
                .flatMap(owner -> owner.owns(target) ? Mono.<Void>empty() : Mono.error(foreign));
    }

    private Mono<Void> ensureExperiments(Target target, List<String> experimentIds) {
        return Flux.fromIterable(nonEmpty(experimentIds, "experiment_ids"))
                .concatMap(id -> ensureExperiment(target, id))
                .then();
    }

    private Mono<Owner> ownerOfExperiment(String experimentId, MlflowRefusal missing) {
        Owner cached = this.experimentOwners.getIfPresent(experimentId);
        if (cached != null) {
            return Mono.just(cached);
        }
        return fetch("/api/2.0/mlflow/experiments/get?experiment_id=" + encode(experimentId), missing)
                .map(response -> {
                    Owner owner = ownerOf(response.path("experiment"));
                    this.experimentOwners.put(experimentId, owner);
                    return owner;
                });
    }

    Mono<Void> ensureRun(Target target, String runId) {
        if (runId == null || runId.isBlank()) {
            return Mono.error(MlflowRefusal.invalid("Missing value for required parameter 'run_id'."));
        }
        MlflowRefusal missing = MlflowRefusal.notFound("Run with id=%s not found".formatted(runId));
        String cached = this.runExperiments.getIfPresent(runId);
        Mono<String> experiment = cached != null
                ? Mono.just(cached)
                : fetch("/api/2.0/mlflow/runs/get?run_id=" + encode(runId), missing)
                .flatMap(response -> {
                    String id = text(response.path("run").path("info"), "experiment_id");
                    remember(this.runExperiments, runId, id);
                    return id == null ? Mono.error(missing) : Mono.just(id);
                });
        return experiment.flatMap(id -> ownerOfExperiment(id, missing)
                .flatMap(owner -> owner.owns(target) ? Mono.<Void>empty() : Mono.error(missing)));
    }

    private Mono<Void> ensureModel(Target target, String modelId) {
        MlflowRefusal missing = MlflowRefusal.notFound("Logged model with ID '%s' not found.".formatted(modelId));
        String cached = this.modelExperiments.getIfPresent(modelId);
        Mono<String> experiment = cached != null
                ? Mono.just(cached)
                : fetch("/api/2.0/mlflow/logged-models/" + UriUtils.encodePathSegment(modelId, StandardCharsets.UTF_8), missing)
                .flatMap(response -> {
                    String id = text(response.path("model").path("info"), "experiment_id");
                    remember(this.modelExperiments, modelId, id);
                    return id == null ? Mono.error(missing) : Mono.just(id);
                });
        return experiment.flatMap(id -> ownerOfExperiment(id, missing)
                .flatMap(owner -> owner.owns(target) ? Mono.<Void>empty() : Mono.error(missing)));
    }

    /**
     * A served artifact path: {@code <experiment>/<run>/artifacts/...} or
     * {@code <experiment>/models/<model>/artifacts/...}. Its FIRST segment is the experiment,
     * because the experiments created by the proxy only have the server's default
     * location ({@code mlflow-artifacts:/<experiment>}).
     */
    Mono<Void> ensureArtifactPath(Target target, String path) {
        if (path == null || path.isBlank() || path.startsWith("/") || path.contains("\\")) {
            return Mono.error(MlflowRefusal.invalid("An artifact path relative to an experiment is required."));
        }
        String[] segments = path.split("/");
        for (String segment : segments) {
            if (segment.equals("..") || segment.equals(".")) {
                return Mono.error(MlflowRefusal.invalid("Invalid artifact path: '%s'".formatted(path)));
            }
        }
        return ensureExperiment(target, segments[0]);
    }

    private static Owner ownerOf(JsonNode experiment) {
        Map<String, String> tags = new HashMap<>();
        JsonNode array = experiment == null ? null : experiment.get("tags");
        if (array != null && array.isArray()) {
            for (JsonNode tag : array) {
                String key = text(tag, "key");
                if (key != null) {
                    tags.put(key, text(tag, "value"));
                }
            }
        }
        return new Owner(tags.get(TAG_TENANT), tags.get(TAG_PROJECT));
    }

    private void remember(JsonNode experiment, Owner owner) {
        String id = text(experiment, "experiment_id");
        if (id != null) {
            this.experimentOwners.put(id, owner);
        }
    }

    private static void remember(Cache<String, String> cache, String key, String value) {
        if (key != null && value != null) {
            cache.put(key, value);
        }
    }

    private JsonNode experimentResponse(Target target, JsonNode response) {
        JsonNode experiment = response.get("experiment");
        if (response instanceof ObjectNode object && experiment != null) {
            object.set("experiment", stripName(target, experiment));
        }
        return response;
    }

    private static JsonNode stripName(Target target, JsonNode experiment) {
        String name = text(experiment, "name");
        if (experiment instanceof ObjectNode object && name != null && name.startsWith(target.prefix())) {
            object.put("name", name.substring(target.prefix().length()));
        }
        return experiment;
    }

    /**
     * The experiment search filter, restricted to the project. MLflow's filter only knows
     * conjunction ({@code AND}): the restriction is appended at the end, and comparisons on the
     * name receive the project prefix. The response is sorted anyway
     * ({@code searchExperiments}): the filter saves the transfer, it is not what provides security.
     */
    static String scopedFilter(String filter, Target target) {
        String scope = "tags.`%s` = '%s' AND tags.`%s` = '%s'".formatted(
                TAG_TENANT, quote(target.tenant().getId()), TAG_PROJECT, quote(target.project().getId()));
        if (filter == null || filter.isBlank()) {
            return scope;
        }
        Matcher matcher = NAME_COMPARISON.matcher(filter);
        String prefixed = matcher.replaceAll(m -> Matcher.quoteReplacement(
                m.group(1) + m.group(2) + target.prefix() + m.group(3) + m.group(2)));
        return prefixed + " AND " + scope;
    }

    private static String quote(String value) {
        return value.replace("'", "''");
    }

    // --- the relay -------------------------------------------------------------------------------

    /** Relays as a STREAM, request and response: artifacts, metric histories, reads. */
    private Mono<ServerResponse> relayStream(ServerRequest request) {
        WebClient.RequestBodySpec spec = this.client.method(request.method())
                .uri(upstream(request, rawQuery(request)))
                .headers(h -> copyRequestHeaders(request, h, true));
        WebClient.RequestHeadersSpec<?> withBody = hasBody(request)
                ? spec.body(BodyInserters.fromDataBuffers(request.bodyToFlux(DataBuffer.class)))
                : spec;
        return withBody.retrieve()
                .onStatus(status -> true, response -> Mono.empty())
                .toEntityFlux(DataBuffer.class)
                .onErrorMap(e -> !(e instanceof MlflowRefusal), this::unreachable)
                .flatMap(entity -> ServerResponse.status(entity.getStatusCode())
                        .headers(h -> copyResponseHeaders(entity.getHeaders(), h, true))
                        .body(BodyInserters.fromDataBuffers(entity.getBody() == null ? Flux.empty() : entity.getBody())));
    }

    /**
     * Relays a JSON body (possibly rewritten) and, if {@code rewrite} is not null, reads the
     * response back to rewrite it — only when it is a success.
     */
    private Mono<ServerResponse> relayJson(ServerRequest request, String rawQuery, ObjectNode body, UnaryOperator<JsonNode> rewrite) {
        WebClient.RequestBodySpec spec = this.client.method(request.method())
                .uri(upstream(request, rawQuery))
                .headers(h -> copyRequestHeaders(request, h, false));
        WebClient.RequestHeadersSpec<?> withBody = body != null
                ? spec.contentType(MediaType.APPLICATION_JSON).bodyValue(this.json.writeValueAsBytes(body))
                : spec;
        return withBody.retrieve()
                .onStatus(status -> true, response -> Mono.empty())
                .toEntity(byte[].class)
                .onErrorMap(e -> !(e instanceof MlflowRefusal), this::unreachable)
                .flatMap(entity -> respond(entity, rewrite));
    }

    private Mono<ServerResponse> respond(ResponseEntity<byte[]> entity, UnaryOperator<JsonNode> rewrite) {
        byte[] out = entity.getBody() == null ? new byte[0] : entity.getBody();
        if (rewrite != null && entity.getStatusCode().is2xxSuccessful() && out.length > 0) {
            JsonNode tree;
            try {
                tree = this.json.readTree(out);
            } catch (JacksonException e) {
                return Mono.error(MlflowRefusal.unavailable("Unreadable response from the tracking server."));
            }
            out = this.json.writeValueAsBytes(rewrite.apply(tree));
        }
        return ServerResponse.status(entity.getStatusCode())
                .headers(h -> copyResponseHeaders(entity.getHeaders(), h, false))
                .bodyValue(out);
    }

    /** Internal read (membership): a 4xx from MLflow = the resource does not exist. */
    private Mono<JsonNode> fetch(String pathAndQuery, MlflowRefusal missing) {
        return this.client.get()
                .uri(URI.create(this.baseUrl + pathAndQuery))
                .accept(MediaType.APPLICATION_JSON)
                .exchangeToMono(response -> {
                    if (response.statusCode().is2xxSuccessful()) {
                        return response.bodyToMono(byte[].class).map(this::tree);
                    }
                    if (response.statusCode().is4xxClientError()) {
                        return response.releaseBody().then(Mono.error(missing));
                    }
                    return response.releaseBody().then(Mono.error(
                            MlflowRefusal.unavailable("The tracking server answered %s.".formatted(response.statusCode().value()))));
                })
                .onErrorMap(e -> !(e instanceof MlflowRefusal), this::unreachable);
    }

    private MlflowRefusal unreachable(Throwable e) {
        log.warn("MLflow server unreachable ({}): {}", this.baseUrl, e.toString());
        return MlflowRefusal.unavailable("The tracking server is unreachable.");
    }

    private JsonNode tree(byte[] bytes) {
        try {
            return this.json.readTree(bytes);
        } catch (JacksonException e) {
            throw MlflowRefusal.unavailable("Unreadable response from the tracking server.");
        }
    }

    private Mono<ObjectNode> jsonBody(ServerRequest request) {
        return DataBufferUtils.join(request.bodyToFlux(DataBuffer.class), MAX_JSON_BYTES)
                .map(buffer -> {
                    byte[] bytes = new byte[buffer.readableByteCount()];
                    buffer.read(bytes);
                    DataBufferUtils.release(buffer);
                    return bytes;
                })
                .defaultIfEmpty(new byte[0])
                .map(bytes -> {
                    if (bytes.length == 0) {
                        return this.json.createObjectNode();
                    }
                    JsonNode node;
                    try {
                        node = this.json.readTree(bytes);
                    } catch (JacksonException e) {
                        throw MlflowRefusal.invalid("Malformed JSON request body.");
                    }
                    if (node instanceof ObjectNode object) {
                        return object;
                    }
                    throw MlflowRefusal.invalid("A JSON object is expected.");
                })
                .onErrorMap(DataBufferLimitException.class, e -> MlflowRefusal.invalid("Request body larger than %d bytes.".formatted(MAX_JSON_BYTES)));
    }

    /** The upstream URI: the base + the RAW path after {@code /mlflow/<tenant>/<project>} (encoding preserved). */
    private URI upstream(ServerRequest request, String rawQuery) {
        String rawPath = request.uri().getRawPath();
        int slash = 0;
        int index = -1;
        while (slash < 4) {
            index = rawPath.indexOf('/', index + 1);
            if (index < 0) {
                throw MlflowRefusal.invalid("Malformed path.");
            }
            slash++;
        }
        String rest = rawPath.substring(index);
        return URI.create(this.baseUrl + rest + (rawQuery == null || rawQuery.isEmpty() ? "" : "?" + rawQuery));
    }

    private static String rawQuery(ServerRequest request) {
        return request.uri().getRawQuery();
    }

    private static String encodeQuery(Map<String, List<String>> params) {
        StringBuilder query = new StringBuilder();
        params.forEach((key, values) -> {
            for (String value : values) {
                if (!query.isEmpty()) {
                    query.append('&');
                }
                query.append(UriUtils.encodeQueryParam(key, StandardCharsets.UTF_8))
                        .append('=')
                        .append(UriUtils.encodeQueryParam(value == null ? "" : value, StandardCharsets.UTF_8));
            }
        });
        return query.toString();
    }

    private static boolean hasBody(ServerRequest request) {
        HttpHeaders headers = request.headers().asHttpHeaders();
        return headers.getContentLength() > 0 || headers.containsHeader(HttpHeaders.TRANSFER_ENCODING);
    }

    /** No {@code Authorization}, no cookie, no {@code X-Tenant}: MLflow never sees the graal token. */
    private static void copyRequestHeaders(ServerRequest request, HttpHeaders target, boolean streaming) {
        HttpHeaders source = request.headers().asHttpHeaders();
        for (String name : REQUEST_HEADERS) {
            List<String> values = source.get(name);
            if (values != null && !values.isEmpty()) {
                target.put(name, values);
            }
        }
        if (streaming && source.getContentLength() >= 0) {
            target.setContentLength(source.getContentLength());
        }
    }

    private static void copyResponseHeaders(HttpHeaders source, HttpHeaders target, boolean streaming) {
        for (String name : RESPONSE_HEADERS) {
            List<String> values = source.get(name);
            if (values != null && !values.isEmpty()) {
                target.put(name, values);
            }
        }
        if (streaming && source.getContentLength() >= 0) {
            target.setContentLength(source.getContentLength());
        }
    }

    // --- utilitaires ---------------------------------------------------------------------------

    private static String text(JsonNode node, String field) {
        JsonNode value = node == null ? null : node.get(field);
        return value == null || value.isNull() ? null : value.asString();
    }

    private static List<String> strings(JsonNode array) {
        List<String> values = new ArrayList<>();
        if (array != null && array.isArray()) {
            for (JsonNode value : array) {
                values.add(value.asString());
            }
        }
        return values;
    }

    private static List<String> nonEmpty(List<String> values, String parameter) {
        if (values == null || values.isEmpty()) {
            throw MlflowRefusal.invalid("Missing value for required parameter '%s'.".formatted(parameter));
        }
        return values;
    }

    private static String firstNonBlank(String first, String second) {
        return first != null && !first.isBlank() ? first : second;
    }

    private static String encode(String value) {
        return UriUtils.encodeQueryParam(value, StandardCharsets.UTF_8);
    }

    private static String trimTrailingSlash(String url) {
        String value = url == null ? "" : url.trim();
        while (value.endsWith("/")) {
            value = value.substring(0, value.length() - 1);
        }
        return value;
    }

    private static <V> Cache<String, V> cache() {
        return CacheBuilder.newBuilder().maximumSize(10_000).expireAfterWrite(Duration.ofHours(1)).build();
    }
}
