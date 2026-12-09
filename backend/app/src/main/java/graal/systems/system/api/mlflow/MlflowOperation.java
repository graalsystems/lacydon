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
 * Ce que le proxy sait faire d'une requete du client MLflow : la <strong>liste blanche</strong>
 * des operations relayees, et pour chacune le droit graal exige sur le PROJET et la facon dont
 * l'appartenance au projet se verifie.
 *
 * <p>Tout ce qui n'est pas dans cette liste repond 501 {@code feature_disabled} (traces,
 * passerelle, prompts…) : relayer une operation sans savoir a quel projet elle touche, ce serait
 * ouvrir MLflow entier a tout porteur de jeton. Le REGISTRE DE MODELES (registered-models,
 * model-versions) est relaye depuis le 2026-10-03, sous les memes droits {@code /experiment/*} que
 * les experiences (choix ecrit : un modele enregistre prolonge les runs d'un projet ; pas de roles
 * a part) — voir {@code MlflowProxyHandler}. Les chemins sont ceux de
 * {@code mlflow/server/handlers.py} (MLflow 3.16.1) : {@code /api/2.0/mlflow/...} et
 * {@code /api/2.0/mlflow-artifacts/...}.</p>
 *
 * @param kind       comment l'appartenance se verifie
 * @param permission le droit graal exige sur le projet ({@code /experiment/...})
 * @param detail     l'identifiant tire du chemin ({@code logged-models/<id>}) ou le chemin
 *                   d'artefact ; {@code null} sinon
 * @param feature    renseigne pour une operation NON relayee : la fonction nommee par le 501
 */
record MlflowOperation(Kind kind, String permission, String detail, String feature) {

    static final String TRACKING = "/api/2.0/mlflow/";
    static final String ARTIFACTS = "/api/2.0/mlflow-artifacts/";

    enum Kind {
        /** {@code experiments/create} : nom prefixe, tags {@code graal.*} imposes. */
        EXPERIMENT_CREATE,
        /** {@code experiments/get?experiment_id=} */
        EXPERIMENT_GET,
        /** {@code experiments/get-by-name?experiment_name=} : nom prefixe a l'aller, retire au retour. */
        EXPERIMENT_GET_BY_NAME,
        /** {@code experiments/search} : filtre restreint au projet, reponse filtree. */
        EXPERIMENT_SEARCH,
        /** {@code experiments/update} : {@code new_name} prefixe. */
        EXPERIMENT_UPDATE,
        /** Corps {@code experiment_id} : delete, restore. */
        EXPERIMENT_BODY,
        /** {@code set-experiment-tag}, {@code delete-experiment-tag} : les tags {@code graal.*} sont refuses. */
        EXPERIMENT_TAG,
        /** {@code runs/create} : corps {@code experiment_id}. */
        RUN_CREATE,
        /** {@code runs/search} : corps {@code experiment_ids}, tous du projet. */
        RUN_SEARCH,
        /** Corps {@code run_id} (ou {@code run_uuid}) : log-*, set-tag, update, delete… */
        RUN_BODY,
        /** Requete {@code run_id} (ou {@code run_uuid}) : runs/get, metrics/get-history, artifacts/list. */
        RUN_QUERY,
        /** Requete {@code run_ids} (plusieurs) : metrics/get-history-bulk-interval. */
        RUNS_QUERY,
        /** {@code logged-models} (POST) : corps {@code experiment_id}. */
        LOGGED_MODEL_CREATE,
        /** {@code logged-models/search} : corps {@code experiment_ids}. */
        LOGGED_MODEL_SEARCH,
        /** {@code logged-models/<id>[/...]} : l'experience du modele. */
        LOGGED_MODEL_ID,
        /** {@code mlflow-artifacts/artifacts/<chemin>} et {@code mpu/.../<chemin>} : 1er segment = experience. */
        ARTIFACT_PATH,
        /** {@code mlflow-artifacts/artifacts?path=<chemin>} : liste. */
        ARTIFACT_LIST,
        /** {@code registered-models/create} : nom prefixe, tags {@code graal.*} imposes. */
        REGISTRY_CREATE,
        /** Toute operation du registre qui designe un modele par son {@code name} (corps ou requete). */
        REGISTRY_NAME,
        /** {@code registered-models/search} : filtre restreint au projet, reponse filtree. */
        REGISTRY_SEARCH,
        /** {@code model-versions/create} : nom prefixe, SOURCE du projet (run, artefact, modele journalise). */
        VERSION_CREATE,
        /** {@code model-versions/search} : filtre restreint au projet, reponse filtree. */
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
     * @param rest le chemin APRES {@code /mlflow/<locataire>/<projet>}, decode, commencant par {@code /}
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

    /** Le registre de modeles de MLflow 3.16.1 (mlflow/protos/model_registry.proto) : 19 operations. */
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
