package graal.systems.system.scheduler.k8s;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.common.FreemarkerRenderer;
import io.fabric8.kubernetes.api.model.HasMetadata;
import io.fabric8.kubernetes.api.model.Status;
import io.fabric8.kubernetes.api.model.StatusBuilder;
import io.fabric8.kubernetes.api.model.batch.v1.JobBuilder;
import io.fabric8.kubernetes.api.model.networking.v1.NetworkPolicy;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientException;
import io.fabric8.kubernetes.client.server.mock.KubernetesMockServer;
import io.fabric8.kubernetes.client.utils.Serialization;
import io.fabric8.mockwebserver.http.RecordedRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The ORDER of the gestures of {@link RunNetworkPolicies#deploy} (ADR 0019), read back request by request on a
 * mock apiserver: the policy exists BEFORE the Job, the final policy belongs to the Job, and only
 * the verbs {@code create} and {@code delete} are used on NetworkPolicy (the Role of PR
 * infra #756 grants neither {@code update} nor {@code patch}).
 */
class RunNetworkPoliciesTest {

    private static final String NS = "graal-run";
    private static final String POLICIES = "/apis/networking.k8s.io/v1/namespaces/" + NS + "/networkpolicies";
    private static final String JOBS = "/apis/batch/v1/namespaces/" + NS + "/jobs";

    private final KubernetesMockServer server = new KubernetesMockServer(false);
    private final FreemarkerRenderer renderer = new FreemarkerRenderer(Optional.empty());
    private final RunNetworkPolicies policies = TemplateModels.NETWORK_POLICIES;
    private KubernetesClient client;

    @BeforeEach
    void start() {
        this.server.init();
        this.client = this.server.createClient();
    }

    @AfterEach
    void stop() {
        this.client.close();
        this.server.destroy();
    }

    @Test
    @DisplayName("low-code egress: the destination of a handed-over secret is opened as /32 on ITS port, and nothing more; without a secret, nothing")
    @SuppressWarnings("unchecked")
    void lowCodeDestinationIsTheOnlyExtraEgress() {
        Map<String, Object> base = model();
        NetworkPolicy without = this.policies.render(this.renderer, base, "sans", null);

        Map<String, Object> root = new java.util.HashMap<>(base);
        root.put(RunNetworkPolicies.EXTRA_EGRESS, LowCodeEgress.resolve(java.util.Set.of("192.168.48.6:5432")));
        NetworkPolicy with = this.policies.render(this.renderer, root, "with", null);

        List<io.fabric8.kubernetes.api.model.networking.v1.NetworkPolicyEgressRule> added = new java.util.ArrayList<>(with.getSpec().getEgress());
        added.removeAll(without.getSpec().getEgress());
        assertThat(added).singleElement().satisfies(rule -> {
            assertThat(rule.getTo()).singleElement().satisfies(peer -> assertThat(peer.getIpBlock().getCidr()).isEqualTo("192.168.48.6/32"));
            assertThat(rule.getPorts()).singleElement().satisfies(port -> assertThat(port.getPort().getIntVal()).isEqualTo(5432));
        });
    }

    @Test
    @DisplayName("low-code egress: loopback, link-local (169.254.169.254 metadata) refused even when bound to a secret; host not found refused")
    void refusedDestinations() {
        for (String destination : List.of("127.0.0.1:5432", "169.254.169.254:80", "0.0.0.0:5432", "host-notfound.invalid:5432")) {
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> LowCodeEgress.resolve(java.util.Set.of(destination)))
                    .as(destination).hasMessageContaining("LOWCODE_SECRET");
        }
    }

    @Test
    @DisplayName("bootstrap, THEN Job, THEN policy owned by the Job, THEN deletion of the bootstrap — create and delete only")
    void thePolicyExistsBeforeTheJobAndEndsOwnedByIt() throws Exception {
        this.server.expect().post().withPath(POLICIES).andReturn(201, new NetworkPolicy()).always();
        this.server.expect().post().withPath(JOBS).andReturn(201, createdJob()).once();
        this.server.expect().delete().withPath(POLICIES + "/" + RunNetworkPolicies.bootName(TemplateModels.KEY))
                .andReturn(200, success()).once();

        HasMetadata owner = this.policies.deploy(this.client, this.renderer, model(), NS, TemplateModels.KEY, null,
                () -> this.client.batch().v1().jobs().inNamespace(NS).resource(new JobBuilder()
                        .withNewMetadata().withName(TemplateModels.KEY + "-job").endMetadata().build()).create());

        assertThat(owner.getMetadata().getUid()).isEqualTo("job-uid");
        List<RecordedRequest> requests = requests();
        assertThat(requests).extracting(r -> r.getMethod() + " " + r.getPath()).containsExactly(
                "POST " + POLICIES,
                "POST " + JOBS,
                "POST " + POLICIES,
                "DELETE " + POLICIES + "/" + RunNetworkPolicies.bootName(TemplateModels.KEY));

        NetworkPolicy boot = Serialization.unmarshal(requests.get(0).getUtf8Body(), NetworkPolicy.class);
        assertThat(boot.getMetadata().getName()).isEqualTo(TemplateModels.KEY + "-run-network-boot");
        assertThat(boot.getMetadata().getOwnerReferences()).isNullOrEmpty();

        NetworkPolicy owned = Serialization.unmarshal(requests.get(2).getUtf8Body(), NetworkPolicy.class);
        assertThat(owned.getMetadata().getName()).isEqualTo(TemplateModels.KEY + "-run-network");
        assertThat(owned.getMetadata().getOwnerReferences()).singleElement().satisfies(ref -> {
            assertThat(ref.getApiVersion()).isEqualTo("batch/v1");
            assertThat(ref.getKind()).isEqualTo("Job");
            assertThat(ref.getName()).isEqualTo(TemplateModels.KEY + "-job");
            assertThat(ref.getUid()).isEqualTo("job-uid");
            // blockOwnerDeletion would require a permission on jobs/finalizers: the GC does not need it.
            assertThat(ref.getBlockOwnerDeletion()).isNull();
        });
        // The same isolation under both names: between step 2 and step 4, nothing opens.
        assertThat(owned.getSpec()).isEqualTo(boot.getSpec());
        assertThat(owned.getMetadata().getLabels()).isEqualTo(boot.getMetadata().getLabels());
    }

    @Test
    @DisplayName("L1: with the Cilium flag and an FQDN, the CNP follows the NetworkPolicy cycle (bootstrap, Job, owned, bootstrap deletion); without the flag, no CNP")
    void ciliumPolicyFollowsTheNetworkPolicyLifecycle() throws Exception {
        String cnps = "/apis/cilium.io/v2/namespaces/" + NS + "/ciliumnetworkpolicies";
        this.server.expect().post().withPath(POLICIES).andReturn(201, new NetworkPolicy()).always();
        this.server.expect().post().withPath(cnps).andReturn(201, "{}").always();
        this.server.expect().post().withPath(JOBS).andReturn(201, createdJob()).once();
        this.server.expect().delete().withPath(POLICIES + "/" + RunNetworkPolicies.bootName(TemplateModels.KEY)).andReturn(200, success()).once();
        this.server.expect().delete().withPath(cnps + "/" + RunNetworkPolicies.ciliumBootName(TemplateModels.KEY)).andReturn(200, success()).once();

        RunNetworkPolicies withCilium = new RunNetworkPolicies(true, "kube-system", "graal", "8080", "", "app=graal-api");
        withCilium.setCilium(true);
        Map<String, Object> root = model();
        root.put(RunNetworkPolicies.EXTRA_FQDNS, List.of("api.example.fr"));
        withCilium.deploy(this.client, this.renderer, root, NS, TemplateModels.KEY, null,
                () -> this.client.batch().v1().jobs().inNamespace(NS).resource(new JobBuilder()
                        .withNewMetadata().withName(TemplateModels.KEY + "-job").endMetadata().build()).create());

        assertThat(requests()).extracting(r -> r.getMethod() + " " + r.getPath()).containsExactly(
                "POST " + POLICIES, "POST " + cnps, "POST " + JOBS, "POST " + POLICIES, "POST " + cnps,
                "DELETE " + cnps + "/" + RunNetworkPolicies.ciliumBootName(TemplateModels.KEY),
                "DELETE " + POLICIES + "/" + RunNetworkPolicies.bootName(TemplateModels.KEY));
    }

    @Test
    @DisplayName("L1: Cilium flag false, no CiliumNetworkPolicy is set even with an FQDN")
    void noCiliumPolicyWithoutTheFlag() throws Exception {
        this.server.expect().post().withPath(POLICIES).andReturn(201, new NetworkPolicy()).always();
        this.server.expect().post().withPath(JOBS).andReturn(201, createdJob()).once();
        this.server.expect().delete().withPath(POLICIES + "/" + RunNetworkPolicies.bootName(TemplateModels.KEY)).andReturn(200, success()).once();
        Map<String, Object> root = model();
        root.put(RunNetworkPolicies.EXTRA_FQDNS, List.of("api.example.fr"));
        this.policies.deploy(this.client, this.renderer, root, NS, TemplateModels.KEY, null,
                () -> this.client.batch().v1().jobs().inNamespace(NS).resource(new JobBuilder()
                        .withNewMetadata().withName(TemplateModels.KEY + "-job").endMetadata().build()).create());
        assertThat(requests()).extracting(RecordedRequest::getPath).noneMatch(p -> p.contains("cilium"));
    }

    @Test
    @DisplayName("lot KG1: egress to the managed KDC targets ITS pods (namespace + app) on 8888; a namespace rule from before stays without podSelector")
    void managedKdcEgressTargetsItsPods() {
        Map<String, Object> root = model();
        root.put(RunNetworkPolicies.EXTRA_NAMESPACES, List.of(
                Map.of("namespace", "dw-demo", "ports", List.of(5432)),
                KerberosConnections.managedEgress("kdc-abc." + NS + ".svc.cluster.local:88")));
        NetworkPolicy np = this.policies.render(this.renderer, root, "k-run-network", null);
        var kdc = np.getSpec().getEgress().stream()
                .filter(rule -> rule.getTo() != null && rule.getTo().size() == 1 && rule.getTo().getFirst().getNamespaceSelector() != null
                        && NS.equals(rule.getTo().getFirst().getNamespaceSelector().getMatchLabels().get("kubernetes.io/metadata.name"))
                        && rule.getTo().getFirst().getPodSelector() != null)
                .toList();
        assertThat(kdc).singleElement().satisfies(rule -> {
            assertThat(rule.getTo().getFirst().getPodSelector().getMatchLabels()).isEqualTo(Map.of("app", "kdc-abc"));
            assertThat(rule.getPorts()).singleElement().satisfies(p -> {
                assertThat(p.getProtocol()).isEqualTo("TCP");
                assertThat(p.getPort().getIntVal()).isEqualTo(8888);
            });
        });
        assertThat(np.getSpec().getEgress()).anyMatch(rule -> rule.getTo() != null && rule.getTo().size() == 1
                && rule.getTo().getFirst().getNamespaceSelector() != null
                && "dw-demo".equals(rule.getTo().getFirst().getNamespaceSelector().getMatchLabels().get("kubernetes.io/metadata.name"))
                && rule.getTo().getFirst().getPodSelector() == null);
    }

    @Test
    @DisplayName("DNS (exfiltration channel, 2026-11-02): with Cilium, the NetworkPolicy opens NO port 53 and the CNP carries exact FQDNs + cluster names; without Cilium, 53 stays in the NetworkPolicy")
    @SuppressWarnings("unchecked")
    void withCiliumDnsLivesOnlyInTheCiliumPolicy() {
        RunNetworkPolicies withCilium = new RunNetworkPolicies(true, "kube-system", "graal", "8080", "10.0.40.1/32:80", "app=graal-api",
                "cluster.local", "*.rgw.example.fr");
        withCilium.setCilium(true);
        withCilium.setDnsRestricted(true);
        Map<String, Object> root = model();
        root.put(RunNetworkPolicies.EXTRA_FQDNS, List.of("api.example.fr"));
        root.put(RunNetworkPolicies.EXTRA_NAMESPACES, List.of(Map.of("namespace", "dw-demo", "ports", List.of(5432))));

        NetworkPolicy np = withCilium.render(this.renderer, root, "k-run-network", null);
        assertThat(np.getSpec().getEgress()).allSatisfy(rule -> {
            if (rule.getPorts() != null) {
                assertThat(rule.getPorts()).noneMatch(p -> p.getPort() != null && Integer.valueOf(53).equals(p.getPort().getIntVal()));
            }
            assertThat(rule.getTo()).noneMatch(peer -> peer.getPodSelector() != null
                    && peer.getPodSelector().getMatchLabels() != null
                    && "kube-dns".equals(peer.getPodSelector().getMatchLabels().get("k8s-app")));
        });

        Map<String, Object> cnp = (Map<String, Object>) Serialization.unmarshal(
                Serialization.asYaml(withCilium.renderCilium(this.renderer, root, "k-run-fqdn", NS)), Map.class);
        List<Map<String, Object>> egress = (List<Map<String, Object>>) ((Map<String, Object>) cnp.get("spec")).get("egress");
        Map<String, Object> dnsPorts = ((List<Map<String, Object>>) egress.get(0).get("toPorts")).get(0);
        List<Map<String, String>> dns = (List<Map<String, String>>) ((Map<String, Object>) dnsPorts.get("rules")).get("dns");
        assertThat(dns).contains(Map.of("matchName", "api.example.fr"),
                Map.of("matchPattern", "*." + NS + ".svc.cluster.local"), Map.of("matchPattern", "*.*." + NS + ".svc.cluster.local"),
                Map.of("matchPattern", "*.graal.svc.cluster.local"), Map.of("matchPattern", "*.dw-demo.svc.cluster.local"),
                Map.of("matchPattern", "*.rgw.example.fr"));
        assertThat(dns).noneMatch(d -> "*".equals(d.get("matchPattern")));
        assertThat(egress).hasSize(2);

        // Without Cilium (vanilla installation): port 53 stays in the NetworkPolicy.
        NetworkPolicy vanilla = this.policies.render(this.renderer, root, "k-run-network", null);
        assertThat(vanilla.getSpec().getEgress()).anyMatch(rule -> rule.getPorts() != null
                && rule.getPorts().stream().anyMatch(p -> Integer.valueOf(53).equals(p.getPort().getIntVal())));
    }

    @Test
    @DisplayName("DNS: with Cilium and WITHOUT an FQDN, the CNP is set anyway (DNS only, no toFQDNs) and follows the NetworkPolicy cycle")
    void ciliumPolicyIsPostedEvenWithoutFqdn() throws Exception {
        String cnps = "/apis/cilium.io/v2/namespaces/" + NS + "/ciliumnetworkpolicies";
        this.server.expect().post().withPath(POLICIES).andReturn(201, new NetworkPolicy()).always();
        this.server.expect().post().withPath(cnps).andReturn(201, "{}").always();
        this.server.expect().post().withPath(JOBS).andReturn(201, createdJob()).once();
        this.server.expect().delete().withPath(POLICIES + "/" + RunNetworkPolicies.bootName(TemplateModels.KEY)).andReturn(200, success()).once();
        this.server.expect().delete().withPath(cnps + "/" + RunNetworkPolicies.ciliumBootName(TemplateModels.KEY)).andReturn(200, success()).once();
        RunNetworkPolicies withCilium = new RunNetworkPolicies(true, "kube-system", "graal", "8080", "", "app=graal-api");
        withCilium.setCilium(true);
        withCilium.setDnsRestricted(true);
        withCilium.deploy(this.client, this.renderer, model(), NS, TemplateModels.KEY, null,
                () -> this.client.batch().v1().jobs().inNamespace(NS).resource(new JobBuilder()
                        .withNewMetadata().withName(TemplateModels.KEY + "-job").endMetadata().build()).create());
        assertThat(requests()).extracting(r -> r.getMethod() + " " + r.getPath()).containsExactly(
                "POST " + POLICIES, "POST " + cnps, "POST " + JOBS, "POST " + POLICIES, "POST " + cnps,
                "DELETE " + cnps + "/" + RunNetworkPolicies.ciliumBootName(TemplateModels.KEY),
                "DELETE " + POLICIES + "/" + RunNetworkPolicies.bootName(TemplateModels.KEY));
        String rendered = Serialization.asYaml(withCilium.renderCilium(this.renderer, model(), "k-run-fqdn", NS));
        assertThat(rendered).doesNotContain("toFQDNs").contains("matchPattern");
    }

    @Test
    @DisplayName("DNS disarmed (dns-restricted=false, default): rendering EXACTLY as before, even with Cilium — 53 in the NetworkPolicy, CNP only with an FQDN, DNS rule = matchName only")
    @SuppressWarnings("unchecked")
    void withoutDnsRestrictedTheRenderIsUnchanged() throws Exception {
        RunNetworkPolicies armedCilium = new RunNetworkPolicies(true, "kube-system", "graal", "8080", "", "app=graal-api");
        armedCilium.setCilium(true);
        Map<String, Object> root = model();
        root.put(RunNetworkPolicies.EXTRA_FQDNS, List.of("api.example.fr"));
        root.put(RunNetworkPolicies.EXTRA_NAMESPACES, List.of(Map.of("namespace", "dw-demo", "ports", List.of(5432))));

        // NetworkPolicy: identical to that of an installation without Cilium (same settings), 53 included.
        assertThat(armedCilium.render(this.renderer, root, "k-run-network", null))
                .isEqualTo(new RunNetworkPolicies(true, "kube-system", "graal", "8080", "", "app=graal-api")
                        .render(this.renderer, root, "k-run-network", null));

        // CNP: the old rendering, to the character (matchName only, then toFQDNs 443/TCP).
        String yaml = Serialization.asYaml(armedCilium.renderCilium(this.renderer, root, "k-run-fqdn", NS));
        assertThat(yaml).doesNotContain("matchPattern");
        Map<String, Object> cnp = (Map<String, Object>) Serialization.unmarshal(yaml, Map.class);
        List<Map<String, Object>> egress = (List<Map<String, Object>>) ((Map<String, Object>) cnp.get("spec")).get("egress");
        assertThat(egress).hasSize(2);
        Map<String, Object> dnsPorts = ((List<Map<String, Object>>) egress.get(0).get("toPorts")).get(0);
        assertThat(((Map<String, Object>) dnsPorts.get("rules")).get("dns")).isEqualTo(List.of(Map.of("matchName", "api.example.fr")));
        assertThat(egress.get(1).get("toFQDNs")).isEqualTo(List.of(Map.of("matchName", "api.example.fr")));

        // Lifecycle: without FQDN, no CNP even with Cilium.
        this.server.expect().post().withPath(POLICIES).andReturn(201, new NetworkPolicy()).always();
        this.server.expect().post().withPath(JOBS).andReturn(201, createdJob()).once();
        this.server.expect().delete().withPath(POLICIES + "/" + RunNetworkPolicies.bootName(TemplateModels.KEY)).andReturn(200, success()).once();
        armedCilium.deploy(this.client, this.renderer, model(), NS, TemplateModels.KEY, null,
                () -> this.client.batch().v1().jobs().inNamespace(NS).resource(new JobBuilder()
                        .withNewMetadata().withName(TemplateModels.KEY + "-job").endMetadata().build()).create());
        assertThat(requests()).extracting(RecordedRequest::getPath).noneMatch(p -> p.contains("cilium"));
    }

    @Test
    @DisplayName("DNS: a pattern that is too broad or an invalid domain is refused at startup")
    void tooWideDnsPatternsAreRefused() {
        assertThatThrownBy(() -> RunNetworkPolicies.parseDnsPatterns("*")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> RunNetworkPolicies.parseDnsPatterns("**.example.fr")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RunNetworkPolicies(true, "kube-system", "graal", "8080", "", "", "bad domain!", ""))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("bootstrap refused (403, Role without networkpolicies): no Job is created, the run fails")
    void aRefusedPolicyStopsTheRunBeforeItsJob() {
        this.server.expect().post().withPath(POLICIES).andReturn(403, new StatusBuilder().withCode(403)
                .withReason("Forbidden").withMessage("networkpolicies.networking.k8s.io is forbidden").build()).once();
        AtomicBoolean deployed = new AtomicBoolean();

        assertThatThrownBy(() -> this.policies.deploy(this.client, this.renderer, model(), NS, TemplateModels.KEY, null,
                () -> {
                    deployed.set(true);
                    return createdJob();
                }))
                .isInstanceOf(KubernetesClientException.class);

        assertThat(deployed).isFalse();
        assertThat(this.server.getRequestCount()).isEqualTo(1);
    }

    @Test
    @DisplayName("Job refused: the bootstrap is deleted, the error propagates")
    void aRefusedJobRemovesTheBootPolicy() throws Exception {
        this.server.expect().post().withPath(POLICIES).andReturn(201, new NetworkPolicy()).once();
        this.server.expect().delete().withPath(POLICIES + "/" + RunNetworkPolicies.bootName(TemplateModels.KEY))
                .andReturn(200, success()).once();

        assertThatThrownBy(() -> this.policies.deploy(this.client, this.renderer, model(), NS, TemplateModels.KEY, null,
                () -> {
                    throw new IllegalStateException("quota");
                }))
                .hasMessage("quota");

        assertThat(requests()).extracting(r -> r.getMethod() + " " + r.getPath())
                .containsExactly("POST " + POLICIES, "DELETE " + POLICIES + "/" + RunNetworkPolicies.bootName(TemplateModels.KEY));
    }

    @Test
    @DisplayName("final policy refused: the Job is deleted with its pods, then the bootstrap")
    void aRefusedOwnedPolicyRemovesTheJob() throws Exception {
        this.server.expect().post().withPath(POLICIES).andReturn(201, new NetworkPolicy()).once();
        this.server.expect().post().withPath(POLICIES).andReturn(422, new StatusBuilder().withCode(422).build()).once();
        this.server.expect().delete().withPath(JOBS + "/" + TemplateModels.KEY + "-job").andReturn(200, success()).once();
        this.server.expect().delete().withPath(POLICIES + "/" + RunNetworkPolicies.bootName(TemplateModels.KEY))
                .andReturn(200, success()).once();

        assertThatThrownBy(() -> this.policies.deploy(this.client, this.renderer, model(), NS, TemplateModels.KEY, null,
                RunNetworkPoliciesTest::createdJob))
                .isInstanceOf(KubernetesClientException.class);

        List<RecordedRequest> requests = requests();
        assertThat(requests).extracting(r -> r.getMethod() + " " + r.getPath()).containsExactly(
                "POST " + POLICIES,
                "POST " + POLICIES,
                "DELETE " + JOBS + "/" + TemplateModels.KEY + "-job",
                "DELETE " + POLICIES + "/" + RunNetworkPolicies.bootName(TemplateModels.KEY));
        assertThat(requests.get(2).getUtf8Body()).contains("\"propagationPolicy\":\"Background\"");
    }

    @Test
    @DisplayName("turned off by its flag: the Job alone, no request on NetworkPolicies")
    void disabledCreatesOnlyTheJob() {
        RunNetworkPolicies off = new RunNetworkPolicies(false, "kube-system", "graal", "8080", "", "app=graal-api");
        HasMetadata owner = off.deploy(this.client, this.renderer, model(), NS, TemplateModels.KEY, null, RunNetworkPoliciesTest::createdJob);
        assertThat(owner.getMetadata().getUid()).isEqualTo("job-uid");
        assertThat(this.server.getRequestCount()).isZero();
    }

    @Test
    @DisplayName("the label-based cleanup of a run deletes its bootstrap by NAME: never a deletecollection on NetworkPolicies")
    void labelCleanupDeletesPoliciesByName() throws Exception {
        String boot = RunNetworkPolicies.bootName(TemplateModels.KEY);
        this.server.expect().get().withPath(POLICIES + "?labelSelector=job_id%3Djob-id%2Crun_id%3Drun-id")
                .andReturn(200, new io.fabric8.kubernetes.api.model.networking.v1.NetworkPolicyListBuilder()
                        .addNewItem().withNewMetadata().withName(boot).endMetadata().endItem().build()).once();
        this.server.expect().delete().withPath(POLICIES + "/" + boot).andReturn(200, success()).once();

        new graal.systems.k8s.KubernetesUtils().deleteResourcesWithLabels(this.client, NS,
                new java.util.TreeMap<>(Map.of("job_id", "job-id", "run_id", "run-id"))).block();

        List<String> policyRequests = requests().stream().map(r -> r.getMethod() + " " + r.getPath())
                .filter(r -> r.contains("/networkpolicies")).toList();
        assertThat(policyRequests).containsExactlyInAnyOrder(
                "GET " + POLICIES + "?labelSelector=job_id%3Djob-id%2Crun_id%3Drun-id",
                "DELETE " + POLICIES + "/" + boot);
    }

    @Test
    @DisplayName("egress-cidrs: <cidr>:<port>[+<port>], an entry without a port is refused")
    void cidrsAreParsedStrictly() {
        assertThat(RunNetworkPolicies.parseCidrs("10.0.40.1/32:80+443, 10.0.40.10/32:7480"))
                .containsExactly(new RunNetworkPolicies.EgressCidr("10.0.40.1/32", List.of(80, 443)),
                        new RunNetworkPolicies.EgressCidr("10.0.40.10/32", List.of(7480)));
        assertThat(RunNetworkPolicies.parseCidrs("")).isEmpty();
        assertThatThrownBy(() -> RunNetworkPolicies.parseCidrs("10.0.40.1/32")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> RunNetworkPolicies.parseCidrs("0.0.0.0:443")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> RunNetworkPolicies.parseCidrs("10.0.0.1/32:70000")).isInstanceOf(IllegalArgumentException.class);
    }

    private static Map<String, Object> model() {
        return TemplateModels.prepared(TemplateModels.job(TemplateModels.options("python")));
    }

    private static io.fabric8.kubernetes.api.model.batch.v1.Job createdJob() {
        return new JobBuilder().withNewMetadata().withName(TemplateModels.KEY + "-job").withNamespace(NS)
                .withUid("job-uid").endMetadata().build();
    }

    private static Status success() {
        return new StatusBuilder().withStatus("Success").build();
    }

    private List<RecordedRequest> requests() throws InterruptedException {
        List<RecordedRequest> requests = new ArrayList<>();
        int count = this.server.getRequestCount();
        for (int i = 0; i < count; i++) {
            requests.add(this.server.takeRequest());
        }
        return requests;
    }
}
