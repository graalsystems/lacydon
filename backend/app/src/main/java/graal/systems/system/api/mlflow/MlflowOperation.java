package graal.systems.system.api.mlflow;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.security.rbac.CommonActions;
import org.springframework.http.HttpMethod;

import java.util.Map;
import java.util.Set;

/**
 * What the proxy knows how to do with a request of the MLflow client: the <strong>allowlist</strong>
 * of relayed operations, and for each the graal permission required on the PROJECT and the way
 * membership in the project is checked.
 *
 * <p>Everything not in this list answers 501 {@code feature_disabled} (traces,
 * gateway, prompts…): relaying an operation without knowing which project it touches would
 * open the whole of MLflow to any token bearer. The MODEL REGISTRY (registered-models,
 * model-versions) has been relayed since 2026-10-03, under the same {@code /experiment/*} permissions as
 * experiments (a written choice: a registered model extends the runs of a project; no separate
 * roles) — see {@code MlflowProxyHandler}. The paths are those of
 * {@code mlflow/server/handlers.py} (MLflow 3.16.1): {@code /api/2.0/mlflow/...} and
 * {@code /api/2.0/mlflow-artifacts/...}.</p>
 *
 * @param kind       how membership is checked
 * @param permission the graal permission required on the project ({@code /experiment/...})
 * @param detail     the identifier taken from the path ({@code logged-models/<id>}) or the artifact
 *                   path; {@code null} otherwise
 * @param feature    set for a NON-relayed operation: the feature named by the 501
 */
record MlflowOperation(Kind kind, String permission, String detail, String feature) {

    static final String TRACKING = "/api/2.0/mlflow/";
    static final String ARTIFACTS = "/api/2.0/mlflow-artifacts/";

    enum Kind {
        /** {@code experiments/create}: prefixed name, imposed {@code graal.*} tags. */
        EXPERIMENT_CREATE,
        /** {@code experiments/get?experiment_id=} */
        EXPERIMENT_GET,
        /** {@code experiments/get-by-name?experiment_name=}: name prefixed on the way in, removed on the way back. */
        EXPERIMENT_GET_BY_NAME,
        /** {@code experiments/search}: filter restricted to the project, filtered response. */
        EXPERIMENT_SEARCH,
        /** {@code experiments/update} : {@code new_name} prefixe. */
        EXPERIMENT_UPDATE,
        /** Body {@code experiment_id} : delete, restore. */
        EXPERIMENT_BODY,
        /** {@code set-experiment-tag}, {@code delete-experiment-tag}: {@code graal.*} tags are refused. */
        EXPERIMENT_TAG,
        /** {@code runs/create} : body {@code experiment_id}. */
        RUN_CREATE,
        /** {@code runs/search}: {@code experiment_ids} body, all of the project. */
        RUN_SEARCH,
        /** Body {@code run_id} (or {@code run_uuid}): log-*, set-tag, update, delete… */
        RUN_BODY,
        /** Query {@code run_id} (or {@code run_uuid}): runs/get, metrics/get-history, artifacts/list. */
        RUN_QUERY,
        /** Query {@code run_ids} (several): metrics/get-history-bulk-interval. */
        RUNS_QUERY,
        /** {@code logged-models} (POST) : body {@code experiment_id}. */
        LOGGED_MODEL_CREATE,
        /** {@code logged-models/search} : body {@code experiment_ids}. */
        LOGGED_MODEL_SEARCH,
        /** {@code logged-models/<id>[/...]}: the model's experiment. */
        LOGGED_MODEL_ID,
        /** {@code mlflow-artifacts/artifacts/<path>} and {@code mpu/.../<path>}: 1st segment = experiment. */
        ARTIFACT_PATH,
        /** {@code mlflow-artifacts/artifacts?path=<path>}: list. */
        ARTIFACT_LIST,
        /** {@code registered-models/create}: prefixed name, imposed {@code graal.*} tags. */
        REGISTRY_CREATE,
        /** Any registry operation that designates a model by its {@code name} (body or query). */
        REGISTRY_NAME,
        /** {@code registered-models/search}: filter restricted to the project, filtered response. */
        REGISTRY_SEARCH,
        /** {@code model-versions/create}: prefixed name, SOURCE of the project (run, artifact, logged model). */
        VERSION_CREATE,
        /** {@code model-versions/search}: filter restricted to the project, filtered response. */
        VERSION_SEARCH,
        /** Non relayee : 501. */
        UNSUPPORTED
    }

    private static final String READ = CommonActions.EXPERIMENT_READ;
    private static final String EDIT = CommonActions.EXPERIMENT_EDIT;

    private static final Set<String> RUN_BODY_WRITES = Set.of(
            "runs/update", "runs/delete", "runs/restore", "runs/log-metric", "runs/log-parameter",
            "runs/log-batch", "runs/set-tag", "runs/delete-tag", "runs/log-model", "runs/log-inputs",
            "runs/outputs");

    private static final Map<String, MlflowOperation> TRACKING_POST = Map.of(
            "experiments/create", of(Kind.EXPERIMENT_CREATE, CommonActions.EXPERIMENT_CREATE),
            "experiments/search", of(Kind.EXPERIMENT_SEARCH, READ),
            "experiments/update", of(Kind.EXPERIMENT_UPDATE, EDIT),
            "experiments/delete", of(Kind.EXPERIMENT_BODY, CommonActions.EXPERIMENT_DELETE),
            "experiments/restore", of(Kind.EXPERIMENT_BODY, CommonActions.EXPERIMENT_DELETE),
            "experiments/set-experiment-tag", of(Kind.EXPERIMENT_TAG, EDIT),
            "experiments/delete-experiment-tag", of(Kind.EXPERIMENT_TAG, EDIT),
            "runs/create", of(Kind.RUN_CREATE, EDIT),
            "runs/search", of(Kind.RUN_SEARCH, READ),
            "logged-models/search", of(Kind.LOGGED_MODEL_SEARCH, READ));

    private static final Map<String, MlflowOperation> TRACKING_GET = Map.of(
            "experiments/get", of(Kind.EXPERIMENT_GET, READ),
            "experiments/get-by-name", of(Kind.EXPERIMENT_GET_BY_NAME, READ),
            "experiments/search", of(Kind.EXPERIMENT_SEARCH, READ),
            "runs/get", of(Kind.RUN_QUERY, READ),
            "metrics/get-history", of(Kind.RUN_QUERY, READ),
            "metrics/get-history-bulk-interval", of(Kind.RUNS_QUERY, READ),
            "artifacts/list", of(Kind.RUN_QUERY, READ));

    private static MlflowOperation of(Kind kind, String permission) {
        return new MlflowOperation(kind, permission, null, null);
    }

    private static MlflowOperation unsupported(String feature) {
        return new MlflowOperation(Kind.UNSUPPORTED, null, null, feature);
    }

    /**
     * @param rest the path AFTER {@code /mlflow/<tenant>/<project>}, decoded, starting with {@code /}
     */
    static MlflowOperation classify(HttpMethod method, String rest) {
        if (rest.startsWith(TRACKING)) {
            return tracking(method, rest.substring(TRACKING.length()));
        }
        if (rest.startsWith(ARTIFACTS)) {
            return artifacts(method, rest.substring(ARTIFACTS.length()));
        }
        return unsupported("mlflow");
    }

    private static MlflowOperation tracking(HttpMethod method, String op) {
        if (HttpMethod.POST.equals(method)) {
            MlflowOperation known = TRACKING_POST.get(op);
            if (known != null) {
                return known;
            }
            if (RUN_BODY_WRITES.contains(op)) {
                return of(Kind.RUN_BODY, EDIT);
            }
            if (op.equals("logged-models")) {
                return of(Kind.LOGGED_MODEL_CREATE, EDIT);
            }
        }
        if (HttpMethod.GET.equals(method)) {
            MlflowOperation known = TRACKING_GET.get(op);
            if (known != null) {
                return known;
            }
        }
        if (op.startsWith("logged-models/") && !op.equals("logged-models/search")) {
            String id = op.substring("logged-models/".length()).split("/", 2)[0];
            if (!id.isBlank()) {
                return new MlflowOperation(Kind.LOGGED_MODEL_ID, HttpMethod.GET.equals(method) ? READ : EDIT, id, null);
            }
        }
        if (op.startsWith("registered-models/") || op.startsWith("model-versions/")) {
            return registry(method, op);
        }
        if (op.startsWith("traces")) {
            return unsupported("mlflow.traces");
        }
        return unsupported("mlflow");
    }

    /** The model registry of MLflow 3.16.1 (mlflow/protos/model_registry.proto): 19 operations. */
    private static MlflowOperation registry(HttpMethod method, String op) {
        boolean get = HttpMethod.GET.equals(method);
        return switch (op) {
            case "registered-models/create" -> HttpMethod.POST.equals(method) ? of(Kind.REGISTRY_CREATE, EDIT) : unsupported("mlflow");
            case "registered-models/search" -> get ? of(Kind.REGISTRY_SEARCH, READ) : unsupported("mlflow");
            case "model-versions/create" -> HttpMethod.POST.equals(method) ? of(Kind.VERSION_CREATE, EDIT) : unsupported("mlflow");
            case "model-versions/search" -> get ? of(Kind.VERSION_SEARCH, READ) : unsupported("mlflow");
            case "registered-models/get", "model-versions/get", "model-versions/get-download-uri" ->
                    get ? of(Kind.REGISTRY_NAME, READ) : unsupported("mlflow");
            case "registered-models/get-latest-versions" -> of(Kind.REGISTRY_NAME, READ);
            case "registered-models/alias" -> of(Kind.REGISTRY_NAME, get ? READ : EDIT);
            case "registered-models/delete", "model-versions/delete" ->
                    HttpMethod.DELETE.equals(method) ? of(Kind.REGISTRY_NAME, CommonActions.EXPERIMENT_DELETE) : unsupported("mlflow");
            case "registered-models/rename", "registered-models/update", "registered-models/set-tag", "registered-models/delete-tag",
                 "model-versions/update", "model-versions/transition-stage", "model-versions/set-tag", "model-versions/delete-tag" ->
                    get ? unsupported("mlflow") : of(Kind.REGISTRY_NAME, EDIT);
            default -> unsupported("mlflow.model-registry");
        };
    }

    private static MlflowOperation artifacts(HttpMethod method, String op) {
        if (op.equals("artifacts") && HttpMethod.GET.equals(method)) {
            return of(Kind.ARTIFACT_LIST, READ);
        }
        if (op.startsWith("artifacts/")) {
            String path = op.substring("artifacts/".length());
            if (HttpMethod.GET.equals(method)) {
                return new MlflowOperation(Kind.ARTIFACT_PATH, READ, path, null);
            }
            if (HttpMethod.PUT.equals(method) || HttpMethod.DELETE.equals(method)) {
                return new MlflowOperation(Kind.ARTIFACT_PATH, EDIT, path, null);
            }
        }
        for (String mpu : new String[]{"mpu/create/", "mpu/complete/", "mpu/abort/"}) {
            if (op.startsWith(mpu) && HttpMethod.POST.equals(method)) {
                return new MlflowOperation(Kind.ARTIFACT_PATH, EDIT, op.substring(mpu.length()), null);
            }
        }
        return unsupported("mlflow");
    }
}
