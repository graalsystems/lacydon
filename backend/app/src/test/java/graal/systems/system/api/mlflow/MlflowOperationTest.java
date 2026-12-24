package graal.systems.system.api.mlflow;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Tenant;
import graal.systems.security.rbac.CommonActions;
import graal.systems.system.Project;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The MLflow proxy's allowlist and the restriction of the search filter, without a context. The
 * full journey (security, RBAC, relay) is in {@code MlflowProxyContextTest}.
 */
class MlflowOperationTest {

    @Test
    @DisplayName("the operations of the mlflow client are relayed, each with the expected graal permission")
    void trackingOperationsAreClassified() {
        assertThat(MlflowOperation.classify(HttpMethod.POST, "/api/2.0/mlflow/experiments/create"))
                .extracting(MlflowOperation::kind, MlflowOperation::permission)
                .containsExactly(MlflowOperation.Kind.EXPERIMENT_CREATE, CommonActions.EXPERIMENT_CREATE);
        assertThat(MlflowOperation.classify(HttpMethod.GET, "/api/2.0/mlflow/experiments/get-by-name").kind())
                .isEqualTo(MlflowOperation.Kind.EXPERIMENT_GET_BY_NAME);
        assertThat(MlflowOperation.classify(HttpMethod.POST, "/api/2.0/mlflow/runs/log-batch"))
                .extracting(MlflowOperation::kind, MlflowOperation::permission)
                .containsExactly(MlflowOperation.Kind.RUN_BODY, CommonActions.EXPERIMENT_EDIT);
        // Life cycle of a run (mlflow.end_run / MlflowClient.set_terminated → runs/update; there is no
        // "set-terminated" REST route): relayed under the run's ownership check.
        for (String op : new String[]{"runs/update", "runs/delete", "runs/restore"}) {
            assertThat(MlflowOperation.classify(HttpMethod.POST, "/api/2.0/mlflow/" + op))
                    .as(op).extracting(MlflowOperation::kind, MlflowOperation::permission)
                    .containsExactly(MlflowOperation.Kind.RUN_BODY, CommonActions.EXPERIMENT_EDIT);
        }
        assertThat(MlflowOperation.classify(HttpMethod.GET, "/api/2.0/mlflow/metrics/get-history").kind())
                .isEqualTo(MlflowOperation.Kind.RUN_QUERY);
        assertThat(MlflowOperation.classify(HttpMethod.POST, "/api/2.0/mlflow/experiments/delete").permission())
                .isEqualTo(CommonActions.EXPERIMENT_DELETE);
        MlflowOperation put = MlflowOperation.classify(HttpMethod.PUT, "/api/2.0/mlflow-artifacts/artifacts/3/abc/artifacts/m.pkl");
        assertThat(put.kind()).isEqualTo(MlflowOperation.Kind.ARTIFACT_PATH);
        assertThat(put.detail()).isEqualTo("3/abc/artifacts/m.pkl");
        assertThat(put.permission()).isEqualTo(CommonActions.EXPERIMENT_EDIT);
        MlflowOperation model = MlflowOperation.classify(HttpMethod.PATCH, "/api/2.0/mlflow/logged-models/m-123/tags");
        assertThat(model.kind()).isEqualTo(MlflowOperation.Kind.LOGGED_MODEL_ID);
        assertThat(model.detail()).isEqualTo("m-123");
    }

    @Test
    @DisplayName("what the proxy cannot attach to a project answers 501, with the feature named")
    void everythingElseIsUnsupported() {
        assertThat(MlflowOperation.classify(HttpMethod.POST, "/api/2.0/mlflow/registered-models/unknown").feature())
                .isEqualTo("mlflow.model-registry");
        assertThat(MlflowOperation.classify(HttpMethod.GET, "/api/2.0/mlflow/traces/abc").feature())
                .isEqualTo("mlflow.traces");
        assertThat(MlflowOperation.classify(HttpMethod.GET, "/ajax-api/2.0/mlflow/experiments/search").kind())
                .isEqualTo(MlflowOperation.Kind.UNSUPPORTED);
        // An unexpected method on a known path is not relayed.
        assertThat(MlflowOperation.classify(HttpMethod.DELETE, "/api/2.0/mlflow/experiments/create").kind())
                .isEqualTo(MlflowOperation.Kind.UNSUPPORTED);
    }

    @Test
    @DisplayName("the search filter is restricted to the project, and name comparisons receive its prefix")
    void searchFilterIsScoped() {
        Tenant tenant = new Tenant();
        tenant.setId("t1");
        Project project = new Project();
        project.setId("p1");
        MlflowProxyHandler.Target target = new MlflowProxyHandler.Target(tenant, project);
        String scope = "tags.`graal.tenant` = 't1' AND tags.`graal.project` = 'p1'";
        assertThat(MlflowProxyHandler.scopedFilter(null, target)).isEqualTo(scope);
        assertThat(MlflowProxyHandler.scopedFilter("name = 'demo'", target)).isEqualTo("name = 't1/p1/demo' AND " + scope);
        assertThat(MlflowProxyHandler.scopedFilter("attribute.name LIKE \"d%\" AND tags.name = 'x'", target))
                .isEqualTo("attribute.name LIKE \"t1/p1/d%\" AND tags.name = 'x' AND " + scope);
    }

    @Test
    @DisplayName("the tenant is read in the path /mlflow/<tenant>/<project>/..., and nowhere else")
    void tenantComesFromThePath() {
        assertThat(MlflowTenantHeaderFilter.tenantOf("/mlflow/t1/p1/api/2.0/mlflow/runs/get")).isEqualTo("t1");
        assertThat(MlflowTenantHeaderFilter.tenantOf("/mlflow/t1")).isNull();
        assertThat(MlflowTenantHeaderFilter.tenantOf("/api/v1/mlflow/t1/p1/x")).isNull();
    }

    @org.junit.jupiter.params.ParameterizedTest(name = "{0} {1} → {2} ({3})")
    @org.junit.jupiter.params.provider.CsvSource({
            "POST,registered-models/create,REGISTRY_CREATE,/experiment/edit",
            "GET,registered-models/get,REGISTRY_NAME,/experiment/read",
            "GET,registered-models/search,REGISTRY_SEARCH,/experiment/read",
            "POST,registered-models/rename,REGISTRY_NAME,/experiment/edit",
            "PATCH,registered-models/update,REGISTRY_NAME,/experiment/edit",
            "DELETE,registered-models/delete,REGISTRY_NAME,/experiment/delete",
            "POST,registered-models/get-latest-versions,REGISTRY_NAME,/experiment/read",
            "GET,registered-models/get-latest-versions,REGISTRY_NAME,/experiment/read",
            "POST,registered-models/set-tag,REGISTRY_NAME,/experiment/edit",
            "DELETE,registered-models/delete-tag,REGISTRY_NAME,/experiment/edit",
            "POST,registered-models/alias,REGISTRY_NAME,/experiment/edit",
            "GET,registered-models/alias,REGISTRY_NAME,/experiment/read",
            "DELETE,registered-models/alias,REGISTRY_NAME,/experiment/edit",
            "POST,model-versions/create,VERSION_CREATE,/experiment/edit",
            "GET,model-versions/get,REGISTRY_NAME,/experiment/read",
            "GET,model-versions/search,VERSION_SEARCH,/experiment/read",
            "GET,model-versions/get-download-uri,REGISTRY_NAME,/experiment/read",
            "PATCH,model-versions/update,REGISTRY_NAME,/experiment/edit",
            "DELETE,model-versions/delete,REGISTRY_NAME,/experiment/delete",
            "POST,model-versions/transition-stage,REGISTRY_NAME,/experiment/edit",
            "POST,model-versions/set-tag,REGISTRY_NAME,/experiment/edit",
            "DELETE,model-versions/delete-tag,REGISTRY_NAME,/experiment/edit"})
    @DisplayName("model registry (2026-10-03): the 19 operations of MLflow 3.16.1, under the /experiment/* permissions of the project")
    void modelRegistryIsRelayed(String method, String op, String kind, String permission) {
        MlflowOperation operation = MlflowOperation.classify(HttpMethod.valueOf(method), "/api/2.0/mlflow/" + op);
        assertThat(operation.kind()).isEqualTo(MlflowOperation.Kind.valueOf(kind));
        assertThat(operation.permission()).isEqualTo(permission);
    }
}
