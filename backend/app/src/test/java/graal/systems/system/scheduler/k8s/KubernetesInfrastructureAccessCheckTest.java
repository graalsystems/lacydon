package graal.systems.system.scheduler.k8s;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.InternalException;
import graal.systems.core.KubernetesTarget;
import graal.systems.core.Tenant;
import graal.systems.k8s.KubernetesClientFactory;
import graal.systems.k8s.NamespaceUtils;
import graal.systems.system.InfrastructureCheck;
import io.fabric8.kubernetes.api.model.ServiceAccountBuilder;
import io.fabric8.kubernetes.api.model.authorization.v1.ResourceAttributes;
import io.fabric8.kubernetes.api.model.authorization.v1.SelfSubjectAccessReview;
import io.fabric8.kubernetes.api.model.authorization.v1.SubjectAccessReviewStatusBuilder;
import io.fabric8.kubernetes.client.ConfigBuilder;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientBuilder;
import io.fabric8.kubernetes.client.server.mock.KubernetesMockServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;
import java.util.function.Predicate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@code POST /infrastructures/{id}/check} on the Kubernetes side (2026-10-23): one
 * {@code SelfSubjectAccessReview} per permission, IN the target's namespace, and a real {@code GET} of the
 * runs' ServiceAccount. The mock apiserver answers "granted" according to a predicate on the requested
 * attributes, and records what it was asked.
 */
class KubernetesInfrastructureAccessCheckTest {

    private static final String NAMESPACE = "team-data";

    private final KubernetesMockServer server = new KubernetesMockServer(false);
    private KubernetesClient client;
    private final List<ResourceAttributes> asked = new ArrayList<>();
    private Predicate<ResourceAttributes> granted = a -> true;
    private KubernetesInfrastructureAccessCheck check;
    private KubernetesTarget target;

    @BeforeEach
    void start() {
        this.server.init();
        this.client = this.server.createClient();
        this.server.expect().post().withPath("/apis/authorization.k8s.io/v1/selfsubjectaccessreviews")
                .andReply(201, request -> {
                    SelfSubjectAccessReview review = this.client.getKubernetesSerialization()
                            .unmarshal(request.getUtf8Body(), SelfSubjectAccessReview.class);
                    ResourceAttributes attributes = review.getSpec().getResourceAttributes();
                    this.asked.add(attributes);
                    boolean allowed = this.granted.test(attributes);
                    review.setStatus(new SubjectAccessReviewStatusBuilder().withAllowed(allowed)
                            .withReason(allowed ? null : "no RBAC policy matched").build());
                    return review;
                }).always();
        NamespaceUtils namespaces = new NamespaceUtils();
        namespaces.setRunNamespace("graal-run");
        this.check = new KubernetesInfrastructureAccessCheck(factory(this.client), namespaces, "graal-runner");
        this.target = new KubernetesTarget();
        this.target.setNamespace(NAMESPACE);
    }

    @AfterEach
    void stop() {
        this.client.close();
        this.server.destroy();
    }

    private static KubernetesClientFactory factory(KubernetesClient client) {
        return new KubernetesClientFactory() {
            @Override
            public <T> Mono<T> usingKubeClientWhen(KubernetesTarget target, Function<KubernetesClient, Mono<T>> toExecute) {
                return Mono.defer(() -> toExecute.apply(client));
            }

            @Override
            public <T> Mono<T> usingKubeClient(KubernetesTarget target, Function<KubernetesClient, T> toExecute) {
                return Mono.fromCallable(() -> toExecute.apply(client));
            }

            @Override
            public Mono<KubernetesClient> getKubernetesClientFromCache(KubernetesTarget target) {
                return Mono.just(client);
            }
        };
    }

    private void serviceAccountExists() {
        this.server.expect().get().withPath("/api/v1/namespaces/" + NAMESPACE + "/serviceaccounts/graal-runner")
                .andReturn(200, new ServiceAccountBuilder().withNewMetadata().withName("graal-runner").withNamespace(NAMESPACE).endMetadata().build())
                .always();
    }

    private InfrastructureCheck run() {
        return this.check.check(new Tenant(), this.target).block(Duration.ofSeconds(30));
    }

    /**
     * ADR 0114, lot K3: the Role documented for the customer of an UNTRUSTED infrastructure has neither get, nor list,
     * nor watch on Secrets (the kubelet mounts a cluster-secret identity's keytab, graal does not read it): the
     * infrastructure is ready, {@code get secrets} is only informative there. Trusted: it remains required.
     */
    @Test
    @DisplayName("untrusted: get secrets refused does not prevent ready (indicative); trusted: it is missing")
    void getSecretsIsOptionalOnAnUntrustedTarget() {
        serviceAccountExists();
        this.granted = a -> !("secrets".equals(a.getResource()) && List.of("get", "list", "watch").contains(a.getVerb()));

        this.target.setUntrusted(true);
        InfrastructureCheck untrusted = run();
        assertThat(untrusted.ready()).as(String.valueOf(untrusted.missing())).isTrue();
        assertThat(untrusted.checks()).filteredOn(c -> "secrets".equals(c.resource()) && "get".equals(c.verb())).singleElement()
                .satisfies(c -> {
                    assertThat(c.allowed()).isFalse();
                    assertThat(c.required()).isFalse();
                });
        assertThat(untrusted.checks()).filteredOn(c -> "secrets".equals(c.resource()) && !"get".equals(c.verb()))
                .extracting(c -> c.verb() + ":" + c.required()).containsExactlyInAnyOrder("create:true", "delete:true", "patch:false");

        this.target.setUntrusted(false);
        InfrastructureCheck trusted = run();
        assertThat(trusted.ready()).isFalse();
        assertThat(trusted.missing()).singleElement().asString().contains("get").contains("secrets");
    }

    @Test
    @DisplayName("everything granted and ServiceAccount present: ready, each question asked IN the target's namespace")
    void everythingGrantedIsReady() {
        serviceAccountExists();

        InfrastructureCheck result = run();

        assertThat(result.ready()).isTrue();
        assertThat(result.namespace()).isEqualTo(NAMESPACE);
        assertThat(result.server()).startsWith("http");
        assertThat(result.missing()).isEmpty();
        assertThat(this.asked).hasSize(KubernetesInfrastructureAccessCheck.RIGHTS.size())
                .allSatisfy(a -> assertThat(a.getNamespace()).isEqualTo(NAMESPACE));
        assertThat(this.asked).anySatisfy(a -> {
            assertThat(a.getVerb()).isEqualTo("get");
            assertThat(a.getResource()).isEqualTo("pods");
            assertThat(a.getSubresource()).isEqualTo("log");
        });
        assertThat(result.checks()).anySatisfy(c -> {
            assertThat(c.verb()).isEqualTo("create");
            assertThat(c.resource()).isEqualTo("jobs");
            assertThat(c.group()).isEqualTo("batch");
            assertThat(c.allowed()).isTrue();
            assertThat(c.required()).isTrue();
        });
        assertThat(result.checks()).anySatisfy(c -> {
            assertThat(c.resource()).isEqualTo("serviceaccounts");
            assertThat(c.name()).isEqualTo("graal-runner");
            assertThat(c.allowed()).isTrue();
        });
    }

    @Test
    @DisplayName("a required permission refused: ready = false, and the permission is listed")
    void oneRefusalIsNotReady() {
        serviceAccountExists();
        this.granted = a -> !("create".equals(a.getVerb()) && "networkpolicies".equals(a.getResource()));

        InfrastructureCheck result = run();

        assertThat(result.ready()).isFalse();
        assertThat(result.missing()).singleElement().asString()
                .startsWith("create networkpolicies.networking.k8s.io").contains("no RBAC policy matched");
        assertThat(result.checks()).filteredOn(c -> !c.allowed()).singleElement()
                .satisfies(c -> assertThat(c.reason()).isEqualTo("no RBAC policy matched"));
    }

    @Test
    @DisplayName("ADR 0100: statefulsets, persistentvolumeclaims and secrets (create/get/delete) are requested")
    void managedDatabaseRightsAreAsked() {
        serviceAccountExists();

        InfrastructureCheck result = run();

        assertThat(this.asked).extracting(a -> a.getResource() + ":" + a.getVerb())
                .contains("statefulsets:create", "statefulsets:get", "statefulsets:delete", "statefulsets:patch",
                        "persistentvolumeclaims:get", "persistentvolumeclaims:delete",
                        "secrets:create", "secrets:get", "secrets:delete");
        assertThat(result.checks()).filteredOn(c -> "statefulsets".equals(c.resource()) || "persistentvolumeclaims".equals(c.resource()))
                .isNotEmpty().allSatisfy(c -> assertThat(c.required()).isFalse());
    }

    @Test
    @DisplayName("ADR 0113: patch on secrets (a stopped engine that starts again) and on jobs (a run born suspended) are asked, indicative")
    void theRightToStartAnEngineAgainIsAsked() {
        serviceAccountExists();
        this.granted = a -> !"patch".equals(a.getVerb());

        InfrastructureCheck result = run();

        assertThat(result.ready()).isTrue();
        assertThat(result.checks()).filteredOn(c -> "patch".equals(c.verb()) && !c.allowed())
                .extracting(c -> c.resource() + ":" + c.required())
                .contains("secrets:false", "jobs:false");
    }

    @Test
    @DisplayName("an INDICATIVE permission refused (deployments) does not remove ready")
    void anInformativeRefusalKeepsReady() {
        serviceAccountExists();
        this.granted = a -> !"deployments".equals(a.getResource());

        InfrastructureCheck result = run();

        assertThat(result.ready()).isTrue();
        assertThat(result.checks()).filteredOn(c -> "deployments".equals(c.resource()))
                .isNotEmpty().allSatisfy(c -> {
                    assertThat(c.allowed()).isFalse();
                    assertThat(c.required()).isFalse();
                });
    }

    @Test
    @DisplayName("run ServiceAccount absent (404): red check, ready = false")
    void aMissingServiceAccountIsRed() {
        // No expectation on the GET: the mock server answers 404.
        InfrastructureCheck result = run();

        assertThat(result.ready()).isFalse();
        assertThat(result.missing()).singleElement().asString().isEqualTo("get serviceaccounts graal-runner (absent)");
    }

    @Test
    @DisplayName("without its own namespace: graal.run.namespace")
    void withoutNamespaceThePlatformNamespaceIsChecked() {
        this.target.setNamespace(null);

        InfrastructureCheck result = run();

        assertThat(result.namespace()).isEqualTo("graal-run");
        assertThat(this.asked).allSatisfy(a -> assertThat(a.getNamespace()).isEqualTo("graal-run"));
    }

    @Test
    @DisplayName("apiserver unreachable: 400 KUBECONFIG_UNREACHABLE, with the address, never the kubeconfig")
    void anUnreachableServerIsANamed400() {
        KubernetesClient unreachable = new KubernetesClientBuilder().withConfig(new ConfigBuilder()
                .withMasterUrl("https://127.0.0.1:1").withConnectionTimeout(500).withRequestTimeout(500)
                .withRequestRetryBackoffLimit(0).withOauthToken("token-secret").build()).build();
        try {
            NamespaceUtils namespaces = new NamespaceUtils();
            namespaces.setRunNamespace("graal-run");
            KubernetesInfrastructureAccessCheck offline = new KubernetesInfrastructureAccessCheck(factory(unreachable), namespaces, "graal-runner");

            assertThatThrownBy(() -> offline.check(new Tenant(), this.target).block(Duration.ofSeconds(30)))
                    .isInstanceOfSatisfying(InternalException.class, e -> {
                        assertThat(e.getError().getCode()).isEqualTo("KUBECONFIG_UNREACHABLE");
                        assertThat(e.getError().getMessage()).contains("127.0.0.1:1").endsWith(": unreachable").doesNotContain("token-secret");
                    });
        } finally {
            unreachable.close();
        }
    }

    @Test
    @DisplayName("reason returned: a FIXED code (unreachable, tls, http_<code>, server_not_allowed), never the message; the log detail does not copy a parsing error")
    void theReasonIsFixedAndTheDetailNeverQuotesItsSource() {
        RuntimeException parse = new RuntimeException(new IllegalStateException("Unexpected token at [Source: token: token-secret]"));
        assertThat(KubernetesInfrastructureAccessCheck.reason(parse)).isEqualTo("unreachable");
        assertThat(KubernetesInfrastructureAccessCheck.detail(parse)).isEqualTo("IllegalStateException").doesNotContain("token-secret");
        assertThat(KubernetesInfrastructureAccessCheck.reason(new RuntimeException(new javax.net.ssl.SSLHandshakeException("PKIX path building failed: CN=internal"))))
                .isEqualTo("tls");
        assertThat(KubernetesInfrastructureAccessCheck.reason(new io.fabric8.kubernetes.client.KubernetesClientException("Unauthorized: token token-secret", 401, null)))
                .isEqualTo("http_401");
        assertThat(KubernetesInfrastructureAccessCheck.reason(new RuntimeException(new graal.systems.k8s.KubeconfigServerPolicy.RefusedServerException("host is not allowed"))))
                .isEqualTo("server_not_allowed");
        RuntimeException refused = new RuntimeException(new IllegalArgumentException("Kubeconfig refused: field 'exec' is forbidden"));
        assertThat(KubernetesInfrastructureAccessCheck.reason(refused)).isEqualTo("invalid_kubeconfig");
        assertThat(KubernetesInfrastructureAccessCheck.detail(refused)).contains("field 'exec' is forbidden");
    }
}
