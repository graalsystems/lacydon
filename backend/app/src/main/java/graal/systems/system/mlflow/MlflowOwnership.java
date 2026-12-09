package graal.systems.system.mlflow;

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
import graal.systems.system.StandardErrorCodes;
import org.springframework.web.util.UriUtils;
import reactor.core.publisher.Mono;
import tools.jackson.databind.JsonNode;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;

/**
 * L'appartenance d'une expérience, d'un run ou d'un modèle journalisé MLflow à UN projet graal : les
 * tags {@value MlflowNames#TAG_TENANT} / {@value MlflowNames#TAG_PROJECT} de son expérience, posés à la
 * création et protégés ensuite (proxy et adaptateurs). Les tags ne changent jamais : mis en cache.
 * Même règle que {@code MlflowProxyHandler#ensureSource} — une version de modèle ne se crée que depuis
 * une source du projet, sinon le registre servirait à publier, sous un nom du projet, les poids d'un
 * autre.
 */
public class MlflowOwnership {

    record Owner(String tenant, String project) {
        boolean is(String tenant, String project) {
            return tenant.equals(this.tenant) && project.equals(this.project);
        }
    }

    private final MlflowClient mlflow;
    private final Cache<String, Owner> experiments = cache();
    private final Cache<String, String> runExperiments = cache();
    private final Cache<String, String> runArtifacts = cache();
    private final Cache<String, String> loggedModels = cache();

    public MlflowOwnership(MlflowClient mlflow) {
        this.mlflow = mlflow;
    }

    public Mono<Void> ensureSource(String tenant, String project, String source) {
        return artifactRoot(tenant, project, source).then();
    }

    public Mono<Void> ensureRun(String tenant, String project, String runId) {
        return experimentOfRun(runId)
                .switchIfEmpty(Mono.error(() -> foreign("run " + runId)))
                .flatMap(experiment -> ensureExperiment(tenant, project, experiment, "run " + runId));
    }

    public Mono<Void> ensureExperiment(String tenant, String project, String experimentId, String what) {
        return owner(experimentId)
                .filter(owner -> owner.is(tenant, project))
                .switchIfEmpty(Mono.error(() -> foreign(what)))
                .then();
    }

    /** L'expérience d'un run, ou vide s'il n'existe pas. */
    public Mono<String> experimentOfRun(String runId) {
        String cached = this.runExperiments.getIfPresent(runId);
        if (cached != null) {
            return Mono.just(cached);
        }
        return run(runId).map(info -> {
            String experiment = MlflowNames.text(info, "experiment_id");
            this.runExperiments.put(runId, experiment);
            String artifacts = MlflowNames.text(info, "artifact_uri");
            if (artifacts != null) {
                this.runArtifacts.put(runId, artifacts);
            }
            return experiment;
        });
    }

    /**
     * Le dossier d'artefacts SERVIS ({@code <expérience>/...}, chemin relatif de l'API
     * {@code mlflow-artifacts}) que désigne une source, après en avoir vérifié l'appartenance.
     */
    public Mono<String> artifactRoot(String tenant, String project, String source) {
        if (source == null || source.isBlank()) {
            return Mono.error(StandardErrorCodes.MISSING_PARAMETER.wrapAsException("source"));
        }
        if (source.startsWith("runs:/")) {
            String rest = trimSlashes(source.substring("runs:/".length()));
            String runId = rest.split("/", 2)[0];
            String sub = rest.contains("/") ? rest.substring(rest.indexOf('/') + 1) : "";
            if (runId.isBlank() || hasDotSegment(sub)) {
                return Mono.error(invalidSource());
            }
            return ensureRun(tenant, project, runId)
                    .then(Mono.defer(() -> {
                        String artifacts = this.runArtifacts.getIfPresent(runId);
                        return artifacts != null ? Mono.just(artifacts) : run(runId).map(info -> MlflowNames.text(info, "artifact_uri"));
                    }))
                    .flatMap(uri -> served(uri).map(root -> sub.isEmpty() ? root : root + "/" + trimSlashes(sub)));
        }
        if (source.startsWith("mlflow-artifacts:/")) {
            String path = trimSlashes(source.substring("mlflow-artifacts:".length()));
            if (path.isBlank() || hasDotSegment(path) || path.contains("\\")) {
                return Mono.error(invalidSource());
            }
            return ensureExperiment(tenant, project, path.split("/", 2)[0], "artifact " + path).thenReturn(path);
        }
        if (source.startsWith("models:/")) {
            String id = trimSlashes(source.substring("models:/".length())).split("/", 2)[0];
            if (id.isBlank()) {
                return Mono.error(invalidSource());
            }
            return loggedModel(id)
                    .switchIfEmpty(Mono.error(() -> foreign("logged model " + id)))
                    .flatMap(info -> ensureExperiment(tenant, project, MlflowNames.text(info, "experiment_id"), "logged model " + id)
                            .then(served(MlflowNames.text(info, "artifact_uri"))));
        }
        return Mono.error(invalidSource());
    }

    private Mono<String> served(String uri) {
        if (uri == null || !uri.startsWith("mlflow-artifacts:")) {
            return Mono.error(StandardErrorCodes.MODEL_INVALID.wrapAsException(
                    "the artifacts of this source are not served by the tracking server"));
        }
        return Mono.just(trimSlashes(uri.substring("mlflow-artifacts:".length())));
    }

    private Mono<Owner> owner(String experimentId) {
        if (experimentId == null || experimentId.isBlank()) {
            return Mono.empty();
        }
        Owner cached = this.experiments.getIfPresent(experimentId);
        if (cached != null) {
            return Mono.just(cached);
        }
        return found(this.mlflow.get("experiments/get", Map.of("experiment_id", experimentId)))
                .map(response -> {
                    JsonNode experiment = response.path("experiment");
                    Owner owner = new Owner(MlflowNames.tag(experiment, MlflowNames.TAG_TENANT), MlflowNames.tag(experiment, MlflowNames.TAG_PROJECT));
                    this.experiments.put(experimentId, owner);
                    return owner;
                })
                .filter(owner -> owner.tenant() != null && owner.project() != null);
    }

    private Mono<JsonNode> run(String runId) {
        return found(this.mlflow.get("runs/get", Map.of("run_id", runId))).map(response -> response.path("run").path("info"));
    }

    private Mono<JsonNode> loggedModel(String id) {
        String cached = this.loggedModels.getIfPresent(id);
        if (cached != null) {
            return Mono.just(this.mlflow.object().put("experiment_id", cached.split("\n", 2)[0]).put("artifact_uri", cached.split("\n", 2)[1]));
        }
        return found(this.mlflow.get("logged-models/" + UriUtils.encodePathSegment(id, StandardCharsets.UTF_8), Map.of()))
                .map(response -> {
                    JsonNode info = response.path("model").path("info");
                    String experiment = MlflowNames.text(info, "experiment_id");
                    String artifacts = MlflowNames.text(info, "artifact_uri");
                    if (experiment != null && artifacts != null) {
                        this.loggedModels.put(id, experiment + "\n" + artifacts);
                    }
                    return info;
                });
    }

    private static <T> Mono<T> found(Mono<T> call) {
        return call.onErrorResume(MlflowClient.MlflowError.class, e -> e.notFound() ? Mono.empty() : Mono.error(e));
    }

    private static RuntimeException foreign(String what) {
        return StandardErrorCodes.MODEL_INVALID.wrapAsException(what + " is not a source of this project");
    }

    private static RuntimeException invalidSource() {
        return StandardErrorCodes.MODEL_INVALID.wrapAsException(
                "a model version source must be a run (runs:/<run_id>/<path>), a served artifact (mlflow-artifacts:/<experiment_id>/...) or a logged model (models:/<model_id>) of this project");
    }

    private static boolean hasDotSegment(String path) {
        for (String segment : path.split("/")) {
            if (segment.equals("..") || segment.equals(".")) {
                return true;
            }
        }
        return false;
    }

    static String trimSlashes(String value) {
        String result = value;
        while (result.startsWith("/")) {
            result = result.substring(1);
        }
        while (result.endsWith("/")) {
            result = result.substring(0, result.length() - 1);
        }
        return result;
    }

    private static <V> Cache<String, V> cache() {
        return CacheBuilder.newBuilder().maximumSize(10_000).expireAfterWrite(Duration.ofHours(1)).build();
    }
}
