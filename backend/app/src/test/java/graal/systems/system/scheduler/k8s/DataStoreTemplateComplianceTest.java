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
import graal.systems.k8s.NamespaceUtils;
import graal.systems.system.DataStore;
import graal.systems.system.DataStoreReplication;
import graal.systems.system.QdrantDataStoreOptions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Les objets d'un magasin GÉRÉ Qdrant (ADR 0120, lot 3), pour 1 et 3 pairs : StatefulSet PSA restricted en
 * {@code Parallel}, image Harbor non-root, volumes {@code Retain} ; Service ClusterIP sur les seuls ports clients ;
 * Service headless {@code publishNotReadyAddresses} ; NetworkPolicy : ports clients depuis graal-api, les runs du
 * locataire et les pods membres, port p2p entre membres seulement ; aucun Secret ni ServiceAccount dans un gabarit.
 * Le YAML est PARSÉ, pas cherché par chaînes.
 */
class DataStoreTemplateComplianceTest {

    static final String DS_ID = "3c9d1e2f-4a5b-4c6d-8e7f-90a1b2c3d4e5";
    static final String NAMESPACE = "equipe-data";
    static final String IMAGE = "registry.example.com/dockerhub-proxy/qdrant/qdrant:v1.15.5-unprivileged";

    private final FreemarkerRenderer renderer = new FreemarkerRenderer(Optional.empty());

    static KubernetesDataStoreSchedulerAdapter adapter() {
        NamespaceUtils namespaces = new NamespaceUtils();
        namespaces.setRunNamespace("graal-run");
        return new KubernetesDataStoreSchedulerAdapter(null, new FreemarkerRenderer(Optional.empty()), null, null, namespaces,
                TemplateModels.NETWORK_POLICIES, List.of(new QdrantEngine(IMAGE, true)));
    }

    static DataStore qdrant(int replicas) {
        DataStore d = new DataStore();
        d.setId(DS_ID);
        d.setName("vecteurs");
        d.setEngine("qdrant");
        d.setInfrastructureId("infra-1");
        d.setInstanceType(TemplateModels.INSTANCE_TYPE);
        d.setStorageSize("20Gi");
        d.setStorageClass("ceph-rbd");
        d.setReplication(new DataStoreReplication(replicas, Math.min(2, replicas)));
        d.setOptions(new QdrantDataStoreOptions());
        return d;
    }

    private Map<String, Object> model(int replicas) {
        return adapter().modelFor(TemplateModels.tenant(), qdrant(replicas), TemplateModels.instanceTypes().get(TemplateModels.INSTANCE_TYPE),
                NAMESPACE, replicas);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> load(String yaml) {
        return (Map<String, Object>) new Yaml(new SafeConstructor(new LoaderOptions())).load(yaml);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> at(Map<String, Object> map, String... path) {
        Map<String, Object> current = map;
        for (String key : path) {
            current = (Map<String, Object>) current.get(key);
        }
        return current;
    }

    private Map<String, Object> render(String template, int replicas) {
        return load(this.renderer.renderFromTemplateAsString(template, model(replicas)));
    }

    @ParameterizedTest(name = "{0} pair(s) : StatefulSet Parallel, PSA restricted, image Harbor non-root, Retain, aucun jeton")
    @ValueSource(ints = {1, 3})
    @SuppressWarnings("unchecked")
    void theStatefulSetIsRestricted(int replicas) {
        Map<String, Object> sts = render("datastore.qdrant.statefulset.yaml.ftl", replicas);
        assertThat(sts.get("kind")).isEqualTo("StatefulSet");
        assertThat(at(sts, "metadata")).containsEntry("namespace", NAMESPACE)
                .containsEntry("name", KubernetesDataStoreSchedulerAdapter.resourceName(DS_ID));
        Map<String, Object> spec = at(sts, "spec");
        assertThat(spec).containsEntry("replicas", replicas)
                .containsEntry("podManagementPolicy", "Parallel")
                .containsEntry("serviceName", KubernetesDataStoreSchedulerAdapter.headlessName(DS_ID));
        assertThat(at(sts, "spec", "persistentVolumeClaimRetentionPolicy")).containsEntry("whenDeleted", "Retain").containsEntry("whenScaled", "Retain");

        Map<String, Object> pod = at(sts, "spec", "template", "spec");
        assertThat(pod).containsEntry("automountServiceAccountToken", false).containsEntry("enableServiceLinks", false)
                .doesNotContainKey("imagePullSecrets").doesNotContainKey("hostNetwork").doesNotContainKey("hostPID")
                .doesNotContainKey("serviceAccountName");
        Map<String, Object> podSecurity = (Map<String, Object>) pod.get("securityContext");
        assertThat(podSecurity).containsEntry("runAsNonRoot", true).containsEntry("fsGroup", 1000);
        assertThat((Map<String, Object>) podSecurity.get("seccompProfile")).containsEntry("type", "RuntimeDefault");

        List<Map<String, Object>> volumes = (List<Map<String, Object>>) pod.get("volumes");
        assertThat(volumes).allSatisfy(v -> assertThat(v).doesNotContainKey("hostPath").doesNotContainKey("configMap"));
        assertThat(volumes).filteredOn(v -> v.containsKey("secret")).singleElement().satisfies(v -> {
            Map<String, Object> secret = (Map<String, Object>) v.get("secret");
            assertThat(secret).containsEntry("secretName", KubernetesDataStoreSchedulerAdapter.tlsSecretName(DS_ID)).containsEntry("defaultMode", 0440);
        });

        List<Map<String, Object>> containers = (List<Map<String, Object>>) pod.get("containers");
        assertThat(containers).singleElement().satisfies(c -> {
            assertThat(c.get("image")).isEqualTo(IMAGE);
            Map<String, Object> security = (Map<String, Object>) c.get("securityContext");
            assertThat(security).containsEntry("allowPrivilegeEscalation", false).containsEntry("privileged", false)
                    .containsEntry("readOnlyRootFilesystem", true).containsEntry("runAsNonRoot", true).containsEntry("runAsUser", 1000);
            assertThat((Map<String, Object>) security.get("capabilities")).containsEntry("drop", List.of("ALL"));
            assertThat((Map<String, Object>) security.get("seccompProfile")).containsEntry("type", "RuntimeDefault");
            Map<String, Object> resources = (Map<String, Object>) c.get("resources");
            assertThat((Map<String, Object>) resources.get("limits")).isEqualTo(resources.get("requests"));
            // Les clés d'API viennent d'un secretKeyRef, jamais d'une valeur littérale.
            List<Map<String, Object>> env = (List<Map<String, Object>>) c.get("env");
            assertThat(env).filteredOn(e -> String.valueOf(e.get("name")).endsWith("API_KEY")).hasSize(2)
                    .allSatisfy(e -> assertThat(e).doesNotContainKey("value").containsKey("valueFrom"));
            assertThat(env).filteredOn(e -> "QDRANT__CLUSTER__ENABLED".equals(e.get("name"))).singleElement()
                    .satisfies(e -> assertThat(e.get("value")).isEqualTo("true"));
            assertThat(env).filteredOn(e -> "QDRANT__CLUSTER__P2P__ENABLE_TLS".equals(e.get("name"))).singleElement()
                    .satisfies(e -> assertThat(e.get("value")).isEqualTo("true"));
            // replication.copies = le facteur de réplication PAR DÉFAUT des collections (contrat de DataStoreReplication). Mesuré
            // le 2026-11-14 sur k3s (datastores-bout-en-bout.sh) : un magasin à 2 copies, une collection créée par le low-code
            // sans replication_factor (« default: the store's ») → replication_factor 1 ; Qdrant le lit dans sa configuration.
            assertThat(env).filteredOn(e -> "QDRANT__STORAGE__COLLECTION__REPLICATION_FACTOR".equals(e.get("name"))).singleElement()
                    .satisfies(e -> assertThat(e.get("value")).isEqualTo(Integer.toString(Math.min(2, replicas))));
            assertThat(env).filteredOn(e -> "GRAAL_PEERS_DOMAIN".equals(e.get("name"))).singleElement()
                    .satisfies(e -> assertThat(e.get("value")).isEqualTo(KubernetesDataStoreSchedulerAdapter.headlessName(DS_ID) + "." + NAMESPACE + ".svc"));
            // Le script de démarrage : pod 0 en --uri, les autres en --bootstrap vers le pod 0 ; aucune valeur de l'utilisateur.
            assertThat((List<String>) c.get("command")).containsExactly("/bin/sh", "-c");
            String script = ((List<String>) c.get("args")).get(0);
            assertThat(script).isEqualTo(QdrantEngine.START_SCRIPT).contains("--bootstrap").contains("--uri").contains("${HOSTNAME##*-}");
            // Sondes sans clé, en HTTPS.
            assertThat(at(c, "readinessProbe", "httpGet")).containsEntry("path", "/readyz").containsEntry("scheme", "HTTPS");
        });
        List<Map<String, Object>> claims = (List<Map<String, Object>>) spec.get("volumeClaimTemplates");
        assertThat(claims).singleElement().satisfies(claim -> {
            assertThat(at(claim, "spec")).containsEntry("storageClassName", "ceph-rbd");
            assertThat(at(claim, "spec", "resources", "requests")).containsEntry("storage", "20Gi");
        });
    }

    @ParameterizedTest(name = "{0} pair(s) : Service ClusterIP sur les ports clients seulement, headless publishNotReadyAddresses")
    @ValueSource(ints = {1, 3})
    @SuppressWarnings("unchecked")
    void theServices(int replicas) {
        Map<String, Object> service = render("datastore.service.yaml.ftl", replicas);
        assertThat(service.get("kind")).isEqualTo("Service");
        assertThat(at(service, "spec")).containsEntry("type", "ClusterIP");
        assertThat((List<Map<String, Object>>) at(service, "spec").get("ports")).extracting(p -> p.get("port")).containsExactly(6333, 6334);

        Map<String, Object> headless = render("datastore.headless.yaml.ftl", replicas);
        assertThat(at(headless, "metadata")).containsEntry("name", KubernetesDataStoreSchedulerAdapter.headlessName(DS_ID));
        assertThat(at(headless, "spec")).containsEntry("clusterIP", "None").containsEntry("publishNotReadyAddresses", true);
        assertThat((List<Map<String, Object>>) at(headless, "spec").get("ports")).extracting(p -> p.get("port")).containsExactly(6333, 6334, 6335);
    }

    @ParameterizedTest(name = "{0} pair(s) : NetworkPolicy — clients depuis graal-api, les runs, les membres ; p2p entre membres seulement")
    @ValueSource(ints = {1, 3})
    @SuppressWarnings("unchecked")
    void theNetworkPolicy(int replicas) {
        Map<String, Object> policy = render("datastore.network-policy.yaml.ftl", replicas);
        String name = KubernetesDataStoreSchedulerAdapter.resourceName(DS_ID);
        assertThat(policy.get("kind")).isEqualTo("NetworkPolicy");
        assertThat(at(policy, "spec", "podSelector", "matchLabels")).containsExactly(Map.entry("app", name));
        assertThat((List<String>) at(policy, "spec").get("policyTypes")).containsExactly("Ingress", "Egress");

        List<Map<String, Object>> ingress = (List<Map<String, Object>>) at(policy, "spec").get("ingress");
        assertThat(ingress).hasSize(2);
        Map<String, Object> clients = ingress.get(0);
        assertThat((List<Map<String, Object>>) clients.get("ports")).extracting(p -> p.get("port")).containsExactly(6333, 6334);
        List<Map<String, Object>> from = (List<Map<String, Object>>) clients.get("from");
        // graal-api (namespace de la plateforme + ses labels), les runs du locataire (namespace des runs), les membres.
        assertThat(from).anySatisfy(f -> assertThat(at(f, "namespaceSelector", "matchLabels"))
                .containsEntry("kubernetes.io/metadata.name", "graal"));
        assertThat(from).anySatisfy(f -> {
            assertThat(at(f, "namespaceSelector", "matchLabels")).containsEntry("kubernetes.io/metadata.name", "graal-run");
            assertThat(at(f, "podSelector", "matchLabels")).containsEntry("tenant_id", TemplateModels.tenant().getId());
        });
        assertThat(from).anySatisfy(f -> assertThat(f).doesNotContainKey("namespaceSelector")
                .satisfies(x -> assertThat(at(x, "podSelector", "matchLabels"))
                        .containsEntry(KubernetesDataStoreSchedulerAdapter.CLIENT_LABEL, name)
                        .containsEntry("tenant_id", TemplateModels.tenant().getId())));
        assertThat(from).allSatisfy(f -> assertThat(f).containsKey("podSelector"));

        // Revue du 2026-11-14 : les pairs se reconnaissent à app, tenant_id ET datastore_id (app seul s'imitait).
        Map<String, Object> peerLabels = Map.of("app", name, "tenant_id", TemplateModels.tenant().getId(), "datastore_id", DS_ID);
        Map<String, Object> peers = ingress.get(1);
        assertThat((List<Map<String, Object>>) peers.get("ports")).extracting(p -> p.get("port")).containsExactly(6335);
        assertThat((List<Map<String, Object>>) peers.get("from")).singleElement()
                .satisfies(f -> assertThat(f).containsOnlyKeys("podSelector")
                        .satisfies(x -> assertThat(at(x, "podSelector", "matchLabels")).containsExactlyInAnyOrderEntriesOf(peerLabels)));

        List<Map<String, Object>> egress = (List<Map<String, Object>>) at(policy, "spec").get("egress");
        assertThat(egress).hasSize(2);
        assertThat((List<Map<String, Object>>) egress.get(0).get("ports")).extracting(p -> p.get("port")).containsOnly(53);
        assertThat((List<Map<String, Object>>) egress.get(1).get("ports")).extracting(p -> p.get("port")).containsExactly(6335);
        assertThat((List<Map<String, Object>>) egress.get(1).get("to")).singleElement()
                .satisfies(t -> assertThat(at(t, "podSelector", "matchLabels")).containsExactlyInAnyOrderEntriesOf(peerLabels));
        // Les pods du StatefulSet portent bien ces trois labels : la règle des pairs les sélectionne, et eux seuls.
        Map<String, Object> sts = render("datastore.qdrant.statefulset.yaml.ftl", replicas);
        assertThat(at(sts, "spec", "template", "metadata", "labels")).containsAllEntriesOf(peerLabels);
    }

    @Test
    @DisplayName("aucun gabarit de magasin ne rend un Secret ni un ServiceAccount (les secrets sont posés par le code, possédés par le StatefulSet)")
    void noTemplateRendersASecret() throws IOException {
        Path templates = Path.of("src/main/resources/templates");
        List<Path> files;
        try (Stream<Path> list = Files.list(templates)) {
            files = list.filter(p -> p.getFileName().toString().startsWith("datastore.")).sorted().toList();
        }
        assertThat(files).extracting(p -> p.getFileName().toString()).contains("datastore.service.yaml.ftl", "datastore.headless.yaml.ftl",
                "datastore.network-policy.yaml.ftl", "datastore.qdrant.statefulset.yaml.ftl");
        for (Path file : files) {
            String fileName = file.getFileName().toString();
            if (fileName.endsWith(".statefulset.yaml.ftl") && !fileName.equals("datastore.qdrant.statefulset.yaml.ftl")) {
                // Les gabarits des autres moteurs : DataStoreEnginesComplianceTest, avec le modèle de leur moteur.
                continue;
            }
            for (int replicas : new int[]{1, 3}) {
                String rendered = this.renderer.renderFromTemplateAsString(file.getFileName().toString(), model(replicas));
                for (Object document : new Yaml(new SafeConstructor(new LoaderOptions())).loadAll(rendered)) {
                    if (document instanceof Map<?, ?> map) {
                        assertThat(map.get("kind")).as(file.getFileName().toString()).isNotIn("Secret", "ServiceAccount", "Role", "RoleBinding");
                    }
                }
                assertThat(rendered).as("aucune valeur de secret").doesNotContain("api-key:");
            }
        }
        assertThat(Files.readString(templates.resolve("datastore.qdrant.statefulset.yaml.ftl"), StandardCharsets.UTF_8)).doesNotContain("privileged: true");
    }

    @Test
    @DisplayName("le certificat nomme le Service, le headless et chaque membre (*.<headless>.<ns>.svc)")
    void theCertificateNamesEveryMember() {
        assertThat(KubernetesDataStoreSchedulerAdapter.dnsNames(DS_ID, NAMESPACE)).startsWith(KubernetesDataStoreSchedulerAdapter.host(DS_ID, NAMESPACE))
                .contains("*." + KubernetesDataStoreSchedulerAdapter.headlessName(DS_ID) + "." + NAMESPACE + ".svc");
    }
}
