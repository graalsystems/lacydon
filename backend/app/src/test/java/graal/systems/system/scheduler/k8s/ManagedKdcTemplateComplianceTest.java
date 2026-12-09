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
import graal.systems.core.Tenant;
import graal.systems.k8s.KubernetesClientFactory;
import graal.systems.k8s.NamespaceUtils;
import graal.systems.system.ManagedKdc;
import graal.systems.system.ManagedKdcPrincipal;
import graal.systems.system.port.InfrastructureManagerInputPort;
import io.fabric8.kubernetes.api.model.apps.Deployment;
import io.fabric8.kubernetes.api.model.apps.DeploymentBuilder;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The templates of the managed KDC (lot KG1): {@code kdc.deployment.yaml.ftl} (PSA restricted, read-only root, database in
 * memory, root key mounted 0440, zero replica, rolling update without outage), {@code kdc.service.yaml.ftl} (88 TCP/UDP)
 * and {@code kdc.network-policy.yaml.ftl} (runs of the tenant, member pods, graal-api; no egress).
 */
class ManagedKdcTemplateComplianceTest {

    static final String NAMESPACE = "tenant-acme";
    static final String KDC_ID = "0c1d2e3f-0000-4000-8000-000000000001";
    private final FreemarkerRenderer renderer = new FreemarkerRenderer(Optional.empty());

    static KubernetesManagedKdcSchedulerAdapter adapter(String runNamespace, RunNetworkPolicies policies) {
        NamespaceUtils namespaces = new NamespaceUtils();
        namespaces.setRunNamespace(runNamespace);
        return new KubernetesManagedKdcSchedulerAdapter(Mockito.mock(KubernetesClientFactory.class), new FreemarkerRenderer(Optional.empty()),
                Mockito.mock(InfrastructureManagerInputPort.class), namespaces, policies, "registry.example.com/graal-runtime/kdc:1.21.3");
    }

    static Tenant tenant() {
        Tenant tenant = new Tenant();
        tenant.setId("acme");
        return tenant;
    }

    static ManagedKdc kdc() {
        ManagedKdc kdc = new ManagedKdc();
        kdc.setId(KDC_ID);
        kdc.setTenantId("acme");
        kdc.setRealm("ACME.GRAAL");
        kdc.setInfrastructureId("infra");
        return kdc;
    }

    static List<ManagedKdcPrincipal> principals() {
        ManagedKdcPrincipal run = new ManagedKdcPrincipal();
        run.setName("run/p1");
        run.setKind(ManagedKdcPrincipal.RUN);
        ManagedKdcPrincipal service = new ManagedKdcPrincipal();
        service.setName("hive/hms.acme.svc.cluster.local");
        service.setKind(ManagedKdcPrincipal.SERVICE);
        service.setKvno(3);
        return List.of(service, run);
    }

    static Map<String, Object> model(String runNamespace) {
        return adapter(runNamespace, RunNetworkPolicies.defaults()).model(tenant(), kdc(), NAMESPACE, principals());
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> load(String yaml) {
        return (Map<String, Object>) new Yaml(new SafeConstructor(new LoaderOptions())).load(yaml);
    }

    @SuppressWarnings("unchecked")
    static <T> T at(Object node, Object... path) {
        Object current = node;
        for (Object key : path) {
            current = key instanceof Integer i ? ((List<Object>) current).get(i) : ((Map<String, Object>) current).get(key);
        }
        return (T) current;
    }

    @Test
    @DisplayName("Deployment : PSA restricted, uid 10001, racine en lecture seule, base en mémoire, clé racine 0440, zéro réplique, sans coupure")
    void theDeploymentIsRestricted() {
        Map<String, Object> d = load(this.renderer.renderFromTemplateAsString("kdc.deployment.yaml.ftl", model("graal-run")));
        String name = KubernetesManagedKdcSchedulerAdapter.resourceName(KDC_ID);
        assertThat(name).startsWith("kdc-").matches("[a-z]([-a-z0-9]{0,61}[a-z0-9])?");
        assertThat((Object) at(d, "kind")).isEqualTo("Deployment");
        assertThat((Object) at(d, "metadata", "name")).isEqualTo(name);
        assertThat((Object) at(d, "metadata", "namespace")).isEqualTo(NAMESPACE);
        assertThat((Object) at(d, "spec", "replicas")).isEqualTo(0);
        assertThat((Object) at(d, "spec", "strategy", "rollingUpdate", "maxUnavailable")).isEqualTo(0);
        assertThat((Object) at(d, "spec", "strategy", "rollingUpdate", "maxSurge")).isEqualTo(1);
        Map<String, Object> labels = at(d, "spec", "template", "metadata", "labels");
        assertThat(labels).containsEntry("tenant_id", "acme").containsEntry("kerberos_kdc_id", KDC_ID).containsEntry("app", name);
        Map<String, Object> spec = at(d, "spec", "template", "spec");
        assertThat(spec).containsEntry("automountServiceAccountToken", false).containsEntry("enableServiceLinks", false);
        Map<String, Object> pod = at(spec, "securityContext");
        assertThat(pod).containsEntry("runAsNonRoot", true).containsEntry("runAsUser", 10001).containsEntry("fsGroup", 10001);
        assertThat((Object) at(pod, "seccompProfile", "type")).isEqualTo("RuntimeDefault");
        List<Map<String, Object>> containers = at(spec, "containers");
        assertThat(containers).hasSize(1);
        assertThat(spec).doesNotContainKey("initContainers");
        Map<String, Object> c = containers.getFirst();
        assertThat(c).containsEntry("image", "registry.example.com/graal-runtime/kdc:1.21.3");
        Map<String, Object> security = at(c, "securityContext");
        assertThat(security).containsEntry("allowPrivilegeEscalation", false).containsEntry("readOnlyRootFilesystem", true)
                .containsEntry("runAsUser", 10001).containsEntry("runAsNonRoot", true);
        assertThat((Object) at(security, "capabilities", "drop")).isEqualTo(List.of("ALL"));
        assertThat((Object) at(c, "readinessProbe", "tcpSocket", "port")).isEqualTo(8888);
        assertThat((Object) at(c, "resources", "requests", "cpu")).isEqualTo("10m");
        assertThat((Object) at(c, "resources", "limits", "memory")).isEqualTo("64Mi");
        List<Map<String, Object>> env = at(c, "env");
        assertThat(env).anySatisfy(e -> assertThat(e).containsEntry("name", "GRAAL_KDC_REALM").containsEntry("value", "ACME.GRAAL"));
        // sorted: the same list always gives the same template
        assertThat(env).anySatisfy(e -> assertThat(e).containsEntry("name", "GRAAL_KDC_PRINCIPALS")
                .containsEntry("value", "hive/hms.acme.svc.cluster.local:3 run/p1:1"));
        assertThat(env).noneSatisfy(e -> assertThat(e).containsKey("valueFrom"));
        List<Map<String, Object>> volumes = at(spec, "volumes");
        assertThat(volumes).anySatisfy(v -> {
            assertThat(v).containsEntry("name", "root");
            assertThat((Object) at(v, "secret", "secretName")).isEqualTo(name + "-root");
            assertThat((Object) at(v, "secret", "defaultMode")).isEqualTo(288);
            assertThat((Object) at(v, "secret", "items")).isEqualTo(List.of(Map.of("key", "root", "path", "root")));
        });
        assertThat(volumes).anySatisfy(v -> {
            assertThat(v).containsEntry("name", "database");
            assertThat((Object) at(v, "emptyDir", "medium")).isEqualTo("Memory");
            assertThat((Object) at(v, "emptyDir", "sizeLimit")).isEqualTo("32Mi");
        });
        assertThat((Object) at(d, "spec", "template", "metadata", "annotations", KubernetesManagedKdcSchedulerAdapter.GENERATION_ANNOTATION))
                .isEqualTo(KubernetesManagedKdcSchedulerAdapter.generation("ACME.GRAAL", "hive/hms.acme.svc.cluster.local:3 run/p1:1"));
    }

    @Test
    @DisplayName("la génération change avec la liste ou le kvno, pas avec l'ordre")
    void theGenerationFollowsTheList() {
        String a = KubernetesManagedKdcSchedulerAdapter.principals(principals());
        assertThat(KubernetesManagedKdcSchedulerAdapter.principals(principals().reversed())).isEqualTo(a);
        List<ManagedKdcPrincipal> rotated = principals();
        rotated.get(0).setKvno(4);
        assertThat(KubernetesManagedKdcSchedulerAdapter.generation("ACME.GRAAL", KubernetesManagedKdcSchedulerAdapter.principals(rotated)))
                .isNotEqualTo(KubernetesManagedKdcSchedulerAdapter.generation("ACME.GRAAL", a));
    }

    @Test
    @DisplayName("PKINIT (KG2a) : sso_users pose GRAAL_KDC_PKINIT=1 et change la génération ; sans lui, gabarit et génération de KG1 ; le Secret reste la seule clé racine")
    void pkinitFollowsSsoUsers() {
        Map<String, Object> off = load(this.renderer.renderFromTemplateAsString("kdc.deployment.yaml.ftl", model("graal-run")));
        List<Map<String, Object>> offEnv = at(off, "spec", "template", "spec", "containers", 0, "env");
        assertThat(offEnv).noneSatisfy(e -> assertThat(e).containsEntry("name", "GRAAL_KDC_PKINIT"));
        String list = "hive/hms.acme.svc.cluster.local:3 run/p1:1";
        assertThat(KubernetesManagedKdcSchedulerAdapter.generation("ACME.GRAAL", list, false))
                .isEqualTo(KubernetesManagedKdcSchedulerAdapter.generation("ACME.GRAAL", list));

        ManagedKdc kdc = kdc();
        kdc.setSsoUsers(true);
        ManagedKdcPrincipal user = new ManagedKdcPrincipal();
        user.setName("alice");
        user.setKind(ManagedKdcPrincipal.USER);
        List<ManagedKdcPrincipal> principals = new java.util.ArrayList<>(principals());
        principals.add(user);
        Map<String, Object> on = load(this.renderer.renderFromTemplateAsString("kdc.deployment.yaml.ftl",
                adapter("graal-run", RunNetworkPolicies.defaults()).model(tenant(), kdc, NAMESPACE, principals)));
        Map<String, Object> c = at(on, "spec", "template", "spec", "containers", 0);
        List<Map<String, Object>> env = at(c, "env");
        assertThat(env).anySatisfy(e -> assertThat(e).containsEntry("name", "GRAAL_KDC_PKINIT").containsEntry("value", "1"));
        assertThat(env).anySatisfy(e -> assertThat(e).containsEntry("name", "GRAAL_KDC_PRINCIPALS")
                .containsEntry("value", "alice:1:sso hive/hms.acme.svc.cluster.local:3 run/p1:1"));
        assertThat(env).noneSatisfy(e -> assertThat(e).containsKey("valueFrom"));
        String withUser = "alice:1:sso " + list;
        assertThat((Object) at(on, "spec", "template", "metadata", "annotations", KubernetesManagedKdcSchedulerAdapter.GENERATION_ANNOTATION))
                .isEqualTo(KubernetesManagedKdcSchedulerAdapter.generation("ACME.GRAAL", withUser, true))
                .isNotEqualTo(KubernetesManagedKdcSchedulerAdapter.generation("ACME.GRAAL", withUser, false));
        List<Map<String, Object>> volumes = at(on, "spec", "template", "spec", "volumes");
        assertThat(volumes).anySatisfy(v -> assertThat((Object) at(v, "secret", "items")).isEqualTo(List.of(Map.of("key", "root", "path", "root"))));
        assertThat((Object) at(c, "securityContext", "readOnlyRootFilesystem")).isEqualTo(true);
    }

    @Test
    @DisplayName("revue de DK1 : la durée maximale des tickets d'utilisateur — 8 h (défaut) : ni variable ni changement de génération (aucun rollout à la montée de version) ; PT1H : GRAAL_KDC_USER_MAXLIFE=1h et génération changée ; hors de 5 min..10 h ou minutes non entières : refus de démarrer")
    void userMaxLife() {
        String list = "hive/hms.acme.svc.cluster.local:3 run/p1:1";
        KubernetesManagedKdcSchedulerAdapter adapter = adapter("graal-run", RunNetworkPolicies.defaults());
        adapter.setUserMaxLife(java.time.Duration.ofHours(8));
        Map<String, Object> standard = load(this.renderer.renderFromTemplateAsString("kdc.deployment.yaml.ftl", adapter.model(tenant(), kdc(), NAMESPACE, principals())));
        List<Map<String, Object>> standardEnv = at(standard, "spec", "template", "spec", "containers", 0, "env");
        assertThat(standardEnv).noneSatisfy(e -> assertThat(e).containsEntry("name", "GRAAL_KDC_USER_MAXLIFE"));
        assertThat((Object) at(standard, "spec", "template", "metadata", "annotations", KubernetesManagedKdcSchedulerAdapter.GENERATION_ANNOTATION))
                .isEqualTo(KubernetesManagedKdcSchedulerAdapter.generation("ACME.GRAAL", list, false));

        adapter.setUserMaxLife(java.time.Duration.ofHours(1));
        Map<String, Object> shorter = load(this.renderer.renderFromTemplateAsString("kdc.deployment.yaml.ftl", adapter.model(tenant(), kdc(), NAMESPACE, principals())));
        List<Map<String, Object>> env = at(shorter, "spec", "template", "spec", "containers", 0, "env");
        assertThat(env).anySatisfy(e -> assertThat(e).containsEntry("name", "GRAAL_KDC_USER_MAXLIFE").containsEntry("value", "1h"));
        assertThat((Object) at(shorter, "spec", "template", "metadata", "annotations", KubernetesManagedKdcSchedulerAdapter.GENERATION_ANNOTATION))
                .isEqualTo(KubernetesManagedKdcSchedulerAdapter.generation("ACME.GRAAL", list, false, "", "1h"))
                .isNotEqualTo(KubernetesManagedKdcSchedulerAdapter.generation("ACME.GRAAL", list, false));

        assertThat(KubernetesManagedKdcSchedulerAdapter.userMaxLife(java.time.Duration.ofMinutes(90))).isEqualTo("90m");
        assertThat(KubernetesManagedKdcSchedulerAdapter.userMaxLife(java.time.Duration.ofMinutes(5))).isEqualTo("5m");
        assertThat(KubernetesManagedKdcSchedulerAdapter.userMaxLife(java.time.Duration.ofHours(10))).isEqualTo("10h");
        assertThat(KubernetesManagedKdcSchedulerAdapter.userMaxLife(null)).isEmpty();
        for (java.time.Duration refused : List.of(java.time.Duration.ofMinutes(4), java.time.Duration.ofMinutes(601), java.time.Duration.ofSeconds(3601),
                java.time.Duration.ZERO, java.time.Duration.ofHours(-1))) {
            assertThatThrownBy(() -> KubernetesManagedKdcSchedulerAdapter.userMaxLife(refused)).as(refused.toString())
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    @DisplayName("confiances (KG3) : GRAAL_KDC_TRUSTS triée, sans secret, génération changée ; sans confiance, gabarit et génération de KG2 ; entrée que l'image refuserait : refusée avant tout patch")
    void trustsFollowTheRow() {
        String list = "hive/hms.acme.svc.cluster.local:3 run/p1:1";
        Map<String, Object> none = load(this.renderer.renderFromTemplateAsString("kdc.deployment.yaml.ftl", model("graal-run")));
        List<Map<String, Object>> noneEnv = at(none, "spec", "template", "spec", "containers", 0, "env");
        assertThat(noneEnv).noneSatisfy(e -> assertThat(e).containsEntry("name", "GRAAL_KDC_TRUSTS"));
        assertThat((Object) at(none, "spec", "template", "metadata", "annotations", KubernetesManagedKdcSchedulerAdapter.GENERATION_ANNOTATION))
                .isEqualTo(KubernetesManagedKdcSchedulerAdapter.generation("ACME.GRAAL", list, false));

        ManagedKdc kdc = kdc();
        kdc.setTrustEntries("CORP.ACME.FR:in:3:2 AD.ACME.FR:in:1");
        Map<String, Object> root = adapter("graal-run", RunNetworkPolicies.defaults()).model(tenant(), kdc, NAMESPACE, principals());
        Map<String, Object> with = load(this.renderer.renderFromTemplateAsString("kdc.deployment.yaml.ftl", root));
        List<Map<String, Object>> env = at(with, "spec", "template", "spec", "containers", 0, "env");
        assertThat(env).anySatisfy(e -> assertThat(e).containsEntry("name", "GRAAL_KDC_TRUSTS")
                .containsEntry("value", "AD.ACME.FR:in:1 CORP.ACME.FR:in:3:2"));
        assertThat(env).noneSatisfy(e -> assertThat(e).containsKey("valueFrom"));
        String generation = at(with, "spec", "template", "metadata", "annotations", KubernetesManagedKdcSchedulerAdapter.GENERATION_ANNOTATION);
        assertThat(generation).isEqualTo(KubernetesManagedKdcSchedulerAdapter.generation("ACME.GRAAL", list, false, "AD.ACME.FR:in:1 CORP.ACME.FR:in:3:2"))
                .isNotEqualTo(KubernetesManagedKdcSchedulerAdapter.generation("ACME.GRAAL", list, false));
        // A rotation (kvno) changes the template, hence a rollout.
        kdc.setTrustEntries("AD.ACME.FR:in:2:1 CORP.ACME.FR:in:3:2");
        assertThat(KubernetesManagedKdcSchedulerAdapter.generation("ACME.GRAAL", list, false, KubernetesManagedKdcSchedulerAdapter.trusts(kdc)))
                .isNotEqualTo(generation);
        // The Secret is still the root key alone: no trust password reaches the cluster.
        List<Map<String, Object>> volumes = at(with, "spec", "template", "spec", "volumes");
        assertThat(volumes).anySatisfy(v -> assertThat((Object) at(v, "secret", "items")).isEqualTo(List.of(Map.of("key", "root", "path", "root"))));

        for (String refused : List.of("AD.ACME.FR:out:1", "AD.ACME.FR:both:1", "ad.acme.fr:in:1", "AD.ACME.FR:in:0", "ACME.GRAAL:in:1",
                "AD.ACME.FR:in:1:x", "AD.ACME.FR:in:1 B:in:1 C:in:1 D:in:1 E:in:1 F:in:1", "AD.ACME.FR:in:1\nX",
                "OTHER.GRAAL:in:1", "AD..ACME.FR:in:1", "AD.ACME.FR:in:1 AD.ACME.FR:in:2", "AD.ACME.FR:in:3:1")) {
            kdc.setTrustEntries(refused);
            assertThatThrownBy(() -> KubernetesManagedKdcSchedulerAdapter.trusts(kdc)).as(refused).isInstanceOf(RuntimeException.class);
        }
    }

    @Test
    @DisplayName("Service : 88 TCP et UDP vers 8888")
    void theService() {
        Map<String, Object> s = load(this.renderer.renderFromTemplateAsString("kdc.service.yaml.ftl", model("graal-run")));
        assertThat((Object) at(s, "spec", "type")).isEqualTo("ClusterIP");
        assertThat((Object) at(s, "spec", "selector")).isEqualTo(Map.of("app", KubernetesManagedKdcSchedulerAdapter.resourceName(KDC_ID)));
        List<Map<String, Object>> ports = at(s, "spec", "ports");
        assertThat(ports).extracting(p -> p.get("protocol")).containsExactly("TCP", "UDP");
        assertThat(ports).allSatisfy(p -> assertThat(p).containsEntry("port", 88).containsEntry("targetPort", 8888));
    }

    @Test
    @DisplayName("NetworkPolicy : runs du locataire (namespace des runs ET ce namespace avec graal.systems/run-id), membres, graal-api ; aucune sortie")
    void theNetworkPolicy() {
        String name = KubernetesManagedKdcSchedulerAdapter.resourceName(KDC_ID);
        Map<String, Object> p = load(this.renderer.renderFromTemplateAsString("kdc.network-policy.yaml.ftl", model("graal-run")));
        assertThat((Object) at(p, "spec", "podSelector", "matchLabels")).isEqualTo(Map.of("app", name));
        assertThat((Object) at(p, "spec", "policyTypes")).isEqualTo(List.of("Ingress", "Egress"));
        assertThat((Object) at(p, "spec", "egress")).isEqualTo(List.of());
        List<Map<String, Object>> ingress = at(p, "spec", "ingress");
        assertThat(ingress).hasSize(1);
        assertThat((Object) at(ingress.getFirst(), "ports")).isEqualTo(List.of(Map.of("protocol", "TCP", "port", 8888), Map.of("protocol", "UDP", "port", 8888)));
        List<Map<String, Object>> from = at(ingress.getFirst(), "from");
        assertThat(from).contains(Map.of(
                "namespaceSelector", Map.of("matchLabels", Map.of("kubernetes.io/metadata.name", "graal-run")),
                "podSelector", Map.of("matchLabels", Map.of("tenant_id", "acme"))));
        assertThat(from).contains(Map.of("podSelector", Map.of("matchLabels", Map.of("tenant_id", "acme"),
                "matchExpressions", List.of(Map.of("key", "graal.systems/run-id", "operator", "Exists")))));
        assertThat(from).contains(Map.of("podSelector", Map.of("matchLabels", Map.of("tenant_id", "acme", "graal.systems/kerberos-client", name))));
        assertThat(from).contains(Map.of(
                "namespaceSelector", Map.of("matchLabels", Map.of("kubernetes.io/metadata.name", "graal")),
                "podSelector", Map.of("matchLabels", Map.of("app", "graal-api"))));
        // Never a bare podSelector: every same-namespace rule names the tenant.
        assertThat(from).allSatisfy(f -> {
            if (!f.containsKey("namespaceSelector")) {
                assertThat((Object) at(f, "podSelector", "matchLabels", "tenant_id")).isEqualTo("acme");
            }
        });
        assertThat(from).hasSize(4);
    }

    @Test
    @DisplayName("NetworkPolicy : runs dans le namespace du KDC — pas de règle de namespace des runs, la règle run-id reste ; sans labels de l'API, pas de règle vide")
    void theNetworkPolicyWhenRunsExecuteHere() {
        RunNetworkPolicies noApiLabels = new RunNetworkPolicies(true, "kube-system", "graal", "", "", "");
        Map<String, Object> root = adapter(NAMESPACE, noApiLabels).model(tenant(), kdc(), NAMESPACE, principals());
        Map<String, Object> p = load(this.renderer.renderFromTemplateAsString("kdc.network-policy.yaml.ftl", root));
        List<Map<String, Object>> from = at(p, "spec", "ingress", 0, "from");
        assertThat(from).noneSatisfy(f -> assertThat(f).containsKey("namespaceSelector"));
        assertThat(from).hasSize(2);
        assertThat(from).contains(Map.of("podSelector", Map.of("matchLabels", Map.of("tenant_id", "acme"),
                "matchExpressions", List.of(Map.of("key", "graal.systems/run-id", "operator", "Exists")))));
    }

    @Test
    @DisplayName("déployé seulement quand rollout fini : génération, réplicas à jour et disponibles, plus aucun ancien pod")
    void rolledOut() {
        String g = "abc";
        Deployment d = new DeploymentBuilder()
                .withNewMetadata().withGeneration(3L).endMetadata()
                .withNewSpec().withReplicas(1).withNewTemplate().withNewMetadata()
                .addToAnnotations(KubernetesManagedKdcSchedulerAdapter.GENERATION_ANNOTATION, g).endMetadata().endTemplate().endSpec()
                .withNewStatus().withObservedGeneration(3L).withUpdatedReplicas(1).withAvailableReplicas(1).withReplicas(1).endStatus()
                .build();
        assertThat(KubernetesManagedKdcSchedulerAdapter.rolledOut(d, g)).isTrue();
        assertThat(KubernetesManagedKdcSchedulerAdapter.rolledOut(d, "other")).isFalse();
        d.getStatus().setReplicas(2);
        assertThat(KubernetesManagedKdcSchedulerAdapter.rolledOut(d, g)).as("old pod still there").isFalse();
        d.getStatus().setReplicas(1);
        d.getStatus().setObservedGeneration(2L);
        assertThat(KubernetesManagedKdcSchedulerAdapter.rolledOut(d, g)).as("not observed").isFalse();
        assertThat(KubernetesManagedKdcSchedulerAdapter.rolledOut(null, g)).isFalse();
    }

    @Test
    @DisplayName("lot KG2c, relayAddress : le Service de CE KDC (nom calculé, port 88) ; infrastructure refusée, autre cluster ou fonction coupée : rien")
    void relayAddress() {
        KubernetesClientFactory factory = Mockito.mock(KubernetesClientFactory.class);
        InfrastructureManagerInputPort infrastructures = Mockito.mock(InfrastructureManagerInputPort.class);
        NamespaceUtils namespaces = new NamespaceUtils();
        namespaces.setRunNamespace("graal-run");
        KubernetesManagedKdcSchedulerAdapter adapter = new KubernetesManagedKdcSchedulerAdapter(factory, this.renderer, infrastructures, namespaces,
                RunNetworkPolicies.defaults(), "registry.example.com/graal-runtime/kdc:1.21.3");
        graal.systems.core.KubernetesTarget target = new graal.systems.core.KubernetesTarget();
        target.setNamespace(NAMESPACE);
        graal.systems.system.Infrastructure infrastructure = new graal.systems.system.Infrastructure();
        infrastructure.setId("infra");
        infrastructure.setType("private");
        infrastructure.setTrusted(true);
        infrastructure.setTarget(target);
        Mockito.when(infrastructures.findInfrastructureById(Mockito.any(), Mockito.eq("infra"))).thenReturn(reactor.core.publisher.Mono.just(infrastructure));
        Mockito.when(factory.isPlatformCluster(Mockito.any())).thenReturn(true);

        assertThat(adapter.relayAddress(tenant(), kdc()).block()).isEqualTo(new graal.systems.system.adapter.ManagedKdcSchedulerAdapter.KdcAddress(
                KubernetesManagedKdcSchedulerAdapter.resourceName(KDC_ID) + "." + NAMESPACE + ".svc.cluster.local", 88));
        // Another cluster than graal-api's: its DNS would resolve the name elsewhere.
        Mockito.when(factory.isPlatformCluster(Mockito.any())).thenReturn(false);
        assertThat(adapter.relayAddress(tenant(), kdc()).blockOptional()).isEmpty();
        Mockito.when(factory.isPlatformCluster(Mockito.any())).thenReturn(true);
        // The infrastructure became untrusted, or points at the run namespace: refused by the rule of the creation.
        infrastructure.setTrusted(false);
        assertThat(adapter.relayAddress(tenant(), kdc()).blockOptional()).isEmpty();
        infrastructure.setTrusted(true);
        target.setNamespace("graal-run");
        assertThat(adapter.relayAddress(tenant(), kdc()).blockOptional()).isEmpty();
        target.setNamespace(NAMESPACE);
        // The infrastructure is gone.
        Mockito.when(infrastructures.findInfrastructureById(Mockito.any(), Mockito.eq("infra")))
                .thenReturn(reactor.core.publisher.Mono.error(new graal.systems.core.InternalException(new graal.systems.core.Error())));
        assertThat(adapter.relayAddress(tenant(), kdc()).blockOptional()).isEmpty();
        // The feature cut (no image).
        assertThat(new KubernetesManagedKdcSchedulerAdapter(factory, this.renderer, infrastructures, namespaces, RunNetworkPolicies.defaults(), "")
                .relayAddress(tenant(), kdc()).blockOptional()).isEmpty();
    }

    @Test
    @DisplayName("501 kerberos.kdc sans image, ou sans NetworkPolicy")
    void unavailable() {
        NamespaceUtils namespaces = new NamespaceUtils();
        namespaces.setRunNamespace("graal-run");
        assertThat(new KubernetesManagedKdcSchedulerAdapter(Mockito.mock(KubernetesClientFactory.class), this.renderer,
                Mockito.mock(InfrastructureManagerInputPort.class), namespaces, RunNetworkPolicies.defaults(), " ").unavailable())
                .contains("graal.kerberos.kdc.image");
        assertThat(adapter("graal-run", new RunNetworkPolicies(false, "kube-system", "graal", "", "", "app=graal-api")).unavailable())
                .contains("network-policy");
        assertThat(adapter("graal-run", RunNetworkPolicies.defaults()).unavailable()).isNull();
    }
}
