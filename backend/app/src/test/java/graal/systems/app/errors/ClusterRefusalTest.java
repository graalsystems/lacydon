package graal.systems.app.errors;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.SharedErrorCodes;
import io.fabric8.kubernetes.client.KubernetesClientException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class ClusterRefusalTest {

    /** The sentence k3s 1.35 wrote on 2026-12-25, wrapped the way the engine adapter wraps it. */
    private static final String RBAC = "Failure executing: PATCH at: https://10.43.0.1:443/api/v1/namespaces/runs/secrets/dw-a663?fieldManager=fabric8. "
            + "Message: secrets \"dw-a663\" is forbidden: User \"system:serviceaccount:graal:graal-api\" cannot patch resource \"secrets\" in API group \"\" "
            + "in the namespace \"runs\".";

    private static String messageOf(int code, String said) {
        return ClusterRefusal.of(new IllegalStateException("wrapped", new KubernetesClientException(said, code, null)))
                .map(v -> {
                    assertThat(v.error().getCode()).isEqualTo(SharedErrorCodes.INFRASTRUCTURE_CONFIGURATION_ERROR.getCode());
                    assertThat(v.detail()).isEqualTo(said);
                    return v.error().getMessage();
                }).orElse(null);
    }

    @Test
    @DisplayName("a right missing on the cluster is named, without the account nor the address of the apiserver")
    void aMissingRightIsNamed() {
        assertThat(messageOf(403, RBAC)).isEqualTo("Infrastructure is misconfigured: the platform may not patch secrets in the namespace runs of its "
                + "cluster (POST /infrastructures/{id}/check lists the rights that are missing)");
        assertThat(messageOf(403, "statefulsets.apps is forbidden: User \"u\" cannot create resource \"statefulsets\" in API group \"apps\" in the "
                + "namespace \"runs\"")).contains("may not create statefulsets.apps in the namespace runs ");
        assertThat(messageOf(403, "nodes is forbidden: User \"u\" cannot list resource \"nodes\" in API group \"\" at the cluster scope"))
                .contains("may not list nodes of its cluster");
    }

    @Test
    @DisplayName("quota, admission rule, refused credentials: said in general terms, the detail is for the log")
    void theRestIsSaidWithoutItsDetail() {
        assertThat(messageOf(403, "pods \"x\" is forbidden: exceeded quota: runs, requested: limits.cpu=8, used: limits.cpu=60, limited: limits.cpu=64"))
                .endsWith("the quota of the namespace on its cluster is reached");
        assertThat(messageOf(403, "admission webhook \"validate.example.svc\" denied the request: image registry.internal/x is not signed"))
                .endsWith("its cluster refused the request (a rule of the cluster, not a missing right)").doesNotContain("registry.internal");
        assertThat(messageOf(401, "Unauthorized")).endsWith("its cluster does not accept the credentials of the platform");
    }

    @Test
    @DisplayName("what a retry may change, or what does not come from a cluster, is left alone")
    void theRestIsNotReclassified() {
        assertThat(messageOf(500, "etcdserver: request timed out")).isNull();
        assertThat(messageOf(404, "not found")).isNull();
        assertThat(ClusterRefusal.of(new KubernetesClientException("connection refused"))).isEmpty();
        assertThat(ClusterRefusal.of(new IllegalStateException("cannot patch resource \"secrets\""))).isEmpty();
    }
}
