package graal.systems.system.sql;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.common.FreemarkerRenderer;
import graal.systems.core.KubernetesTarget;
import graal.systems.core.Secret;
import graal.systems.core.Tenant;
import graal.systems.k8s.KubernetesClientFactory;
import graal.systems.k8s.NamespaceUtils;
import graal.systems.system.DataWarehouse;
import graal.systems.system.Infrastructure;
import graal.systems.system.InstanceType;
import graal.systems.system.ManagedDataWarehouseOptions;
import graal.systems.system.TrinoOptions;
import graal.systems.system.port.InfrastructureManagerInputPort;
import graal.systems.system.port.InstanceTypeManagerInputPort;
import graal.systems.system.scheduler.k8s.KubernetesManagedSqlEngineSchedulerAdapter;
import graal.systems.system.scheduler.k8s.RunNetworkPolicies;
import io.fabric8.kubernetes.api.model.Pod;
import io.fabric8.kubernetes.api.model.PodBuilder;
import io.fabric8.kubernetes.client.Config;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientBuilder;
import io.fabric8.kubernetes.client.LocalPortForward;
import lombok.extern.slf4j.Slf4j;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.mockito.ArgumentMatchers;
import org.mockito.Mockito;
import org.springframework.util.unit.DataSize;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * ADR 0100, lot 2, on a REAL cluster (k3d, namespace PSA restricted): a dedicated Trino deployed by the real adapter
 * under the {@code graal-scheduler} Role ONLY (token of a ServiceAccount bound to it in the namespace), then
 * {@code SELECT 1} through graal-api's JDBC path — HTTPS, certificate pinned (chain and name), password of the
 * NON-administrator account {@code graal_ro} — and the NetworkPolicy measured from pods: a member pod reaches HTTPS, an
 * unlabelled pod reaches nothing, HTTP 8080 is closed to a member, then teardown.
 *
 * <p>SKIPPED without {@code GRAAL_TEST_K3D_SCHEDULER_KUBECONFIG}: run by {@code dev/smoke/trino-dedie-k3d.sh}, which
 * creates the namespace, the Role, the token, and deletes everything afterwards.</p>
 */
@Slf4j
@EnabledIfEnvironmentVariable(named = "GRAAL_TEST_K3D_SCHEDULER_KUBECONFIG", matches = ".+")
class DedicatedTrinoK3dLiveTest {

    private static final String CHART_IMAGE = "registry.example.com/graal-runtime/trino:feb0d76c4371fd612afe52edffdaf33c3107efeb"
            + "@sha256:a9e76033629e7013c9d03f0385fbe3ef13a263801c7b7343eaa27833a6c59715";

    /**
     * The engine's image, also used by the probe pods (it carries curl). The chart's by default; a node that cannot reach
     * Harbor (k3d on this workstation: DNS of the node) gets the image imported by TAG — an imported tarball loses the
     * registry's manifest digest — so the smoke script passes the tag after checking the digest with crane.
     */
    private static String image() {
        return System.getenv().getOrDefault("GRAAL_TEST_K3D_TRINO_IMAGE", CHART_IMAGE);
    }

    private static KubernetesClient client(String env) throws Exception {
        String kubeconfig = Files.readString(Path.of(System.getenv(env)), StandardCharsets.UTF_8);
        return new KubernetesClientBuilder().withConfig(Config.fromKubeconfig(kubeconfig)).build();
    }

    @Test
    @DisplayName("k3d : Trino dédié PSA restricted sous le Role graal-scheduler, SELECT 1 par graal_ro en HTTPS épinglé, NetworkPolicy mesurée, démontage")
    @SuppressWarnings("unchecked")
    void dedicatedTrinoOnK3d() throws Exception {
        String namespace = System.getenv("GRAAL_TEST_K3D_NAMESPACE");
        String workers = System.getenv().getOrDefault("GRAAL_TEST_K3D_WORKERS", "1");
        try (KubernetesClient scheduler = client("GRAAL_TEST_K3D_SCHEDULER_KUBECONFIG");
             KubernetesClient admin = client("GRAAL_TEST_K3D_ADMIN_KUBECONFIG")) {
            KubernetesClientFactory factory = Mockito.mock(KubernetesClientFactory.class);
            Mockito.when(factory.usingKubeClient(ArgumentMatchers.any(), ArgumentMatchers.any())).thenAnswer(inv ->
                    Mono.fromCallable(() -> ((Function<KubernetesClient, Object>) inv.getArgument(1)).apply(scheduler)));
            KubernetesTarget target = new KubernetesTarget();
            target.setNamespace(namespace);
            Infrastructure infrastructure = new Infrastructure();
            infrastructure.setId("k3d-preuve");
            infrastructure.setType("private");
            infrastructure.setTarget(target);
            InfrastructureManagerInputPort infrastructures = Mockito.mock(InfrastructureManagerInputPort.class);
            Mockito.when(infrastructures.findInfrastructureById(ArgumentMatchers.any(), ArgumentMatchers.eq("k3d-preuve"))).thenReturn(Mono.just(infrastructure));
            InstanceType small = new InstanceType();
            small.setId("k3d-small");
            small.setCpus(1);
            small.setMemory(DataSize.ofMegabytes(1536));
            InstanceTypeManagerInputPort instanceTypes = Mockito.mock(InstanceTypeManagerInputPort.class);
            Mockito.when(instanceTypes.findInstanceTypes(ArgumentMatchers.any())).thenReturn(Flux.just(small));
            NamespaceUtils namespaces = new NamespaceUtils();
            namespaces.setRunNamespace("graal-run");
            KubernetesManagedSqlEngineSchedulerAdapter adapter = new KubernetesManagedSqlEngineSchedulerAdapter(factory,
                    new FreemarkerRenderer(java.util.Optional.empty()), infrastructures, instanceTypes, namespaces, RunNetworkPolicies.defaults(),
                    image(), "483", 4, "", "");

            Tenant tenant = new Tenant();
            tenant.setId("k3d-preuve");
            DataWarehouse dw = new DataWarehouse();
            dw.setId(UUID.randomUUID().toString());
            dw.setName("trino-dedie-k3d");
            dw.setType("managed");
            dw.setInfrastructureId("k3d-preuve");
            TrinoOptions options = new TrinoOptions();
            options.setInstanceType("k3d-small");
            options.setNumberWorkers(Integer.parseInt(workers));
            dw.setOptions(options);
            byte[] random = new byte[20];
            new SecureRandom().nextBytes(random);
            String password = HexFormat.of().formatHex(random);
            Secret sealed = new Secret();
            sealed.setData(Base64.getEncoder().encodeToString(password.getBytes(StandardCharsets.UTF_8)));

            adapter.prepare(tenant, dw).block(Duration.ofSeconds(30));
            adapter.create(tenant, dw, password).block(Duration.ofMinutes(2));
            String name = KubernetesManagedSqlEngineSchedulerAdapter.resourceName(dw.getId());
            String host = ((ManagedDataWarehouseOptions) dw.getOptions()).getHost();
            log.info("k3d : moteur {} créé dans {} ({} worker(s)), hôte {}", name, namespace, workers, host);
            try {
                Instant deadline = Instant.now().plus(Duration.ofMinutes(Integer.parseInt(System.getenv().getOrDefault("GRAAL_TEST_K3D_WAIT_MINUTES", "10"))));
                String status = "unknown";
                while (Instant.now().isBefore(deadline)) {
                    status = adapter.findStatus(tenant, dw).block(Duration.ofSeconds(30));
                    if ("running".equals(status) || "failed".equals(status)) {
                        break;
                    }
                    TimeUnit.SECONDS.sleep(5);
                }
                log.info("k3d : état du coordinateur : {}", status);
                assertThat(status).isEqualTo("running");
                if (!"0".equals(workers)) {
                    awaitWorkers(admin, namespace, name, Integer.parseInt(workers));
                }

                // 1. graal-api's JDBC path, through a port-forward: same certificate check (the name of the Service).
                JdbcDataWarehouseSqlAdapter sql = new JdbcDataWarehouseSqlAdapter("", "", "", "iceberg", "", "graal-api", "trino", 60);
                try (LocalPortForward forward = admin.services().inNamespace(namespace).withName(name).portForward(8443)) {
                    try (Connection c = sql.dedicatedConnection(dw, sealed, "127.0.0.1", forward.getLocalPort(), host, 60);
                         Statement s = c.createStatement()) {
                        try (ResultSet rs = s.executeQuery("SELECT 1")) {
                            assertThat(rs.next()).isTrue();
                            assertThat(rs.getInt(1)).isEqualTo(1);
                        }
                        try (ResultSet rs = s.executeQuery("SELECT current_user")) {
                            assertThat(rs.next()).isTrue();
                            assertThat(rs.getString(1)).isEqualTo("graal_ro");
                        }
                        try (ResultSet rs = s.executeQuery("SELECT count(*) FROM tpch.tiny.nation")) {
                            assertThat(rs.next()).isTrue();
                            assertThat(rs.getLong(1)).isEqualTo(25);
                        }
                        // The listing a JDBC client needs (system.jdbc / system.metadata) still works…
                        try (ResultSet rs = c.getMetaData().getTables("tpch", "tiny", "nation", null)) {
                            assertThat(rs.next()).isTrue();
                        }
                        log.info("k3d : SELECT 1, current_user = graal_ro, tpch.tiny.nation = 25, listage JDBC (system.jdbc) : verts");
                        // …but system.runtime (the text of every query, the nodes) is refused to graal_ro (review of #439).
                        // Every outcome is measured and logged FIRST, then asserted: one run says them all.
                        Map<String, String> outcomes = new java.util.LinkedHashMap<>();
                        for (String query : List.of("SELECT * FROM system.runtime.queries", "SELECT count(*) FROM system.runtime.nodes",
                                "SELECT * FROM system.runtime.tasks",
                                "SELECT count(*) FROM system.information_schema.tables WHERE table_schema = 'runtime'",
                                "SELECT count(*) FROM tpch.information_schema.tables")) {
                            outcomes.put(query, outcome(s, query));
                        }
                        outcomes.forEach((query, result) -> log.info("k3d : graal_ro, {} → {}", query, result));
                        assertThat(outcomes.get("SELECT * FROM system.runtime.queries")).startsWith("refus").contains("Access Denied");
                        assertThat(outcomes.get("SELECT count(*) FROM system.runtime.nodes")).startsWith("refus").contains("Access Denied");
                        assertThat(outcomes.get("SELECT * FROM system.runtime.tasks")).startsWith("refus").contains("Access Denied");
                        // information_schema is always readable in Trino, FILTERED by the rules: runtime does not show.
                        assertThat(outcomes.get("SELECT count(*) FROM system.information_schema.tables WHERE table_schema = 'runtime'"))
                                .matches(v -> v.equals("valeur 0") || v.startsWith("refus"), "runtime absent ou refusé");
                        log.info("k3d : system.runtime (queries, nodes, tasks) : Access Denied pour graal_ro");
                        // A catalog the account may not use, and a write: refused by the ENGINE.
                        assertThatThrownBy(() -> s.executeQuery("SET SESSION AUTHORIZATION 'admin'").close()).isInstanceOf(SQLException.class);
                        assertThatThrownBy(() -> s.executeQuery("CREATE SCHEMA tpch.graal_ecriture").close()).isInstanceOf(SQLException.class);
                    }
                    Secret wrong = new Secret();
                    wrong.setData(Base64.getEncoder().encodeToString("mauvais".getBytes(StandardCharsets.UTF_8)));
                    assertThatThrownBy(() -> sql.dedicatedConnection(dw, wrong, "127.0.0.1", forward.getLocalPort(), host, 60)
                            .createStatement().executeQuery("SELECT 1")).isInstanceOf(SQLException.class)
                            .hasMessageContaining("Authentication failed");
                    log.info("k3d : mauvais mot de passe refusé (Authentication failed)");
                }

                // 2. The NetworkPolicy, from pods of the namespace (PSA restricted admits them only if compliant).
                Map<String, String> member = Map.of("tenant_id", tenant.getId(), "graal.systems/datawarehouse-client", name);
                String https = "curl -sk -o /dev/null -w '%{http_code}' --max-time 5 https://" + host + ":8443/v1/info";
                String http = "curl -s -o /dev/null -w '%{http_code}' --max-time 5 -X POST -H 'X-Trino-User: graal_ro' --data 'SELECT 1' http://" + host + ":8080/v1/statement";
                // The NetworkPolicy controller of k3s (kube-router) admits a NEW pod a few seconds after it starts (its
                // address joins the policy's ipset on the next sync): measured on 2026-10-28, a single 8-second try from a
                // fresh member pod gave 000. Each probe therefore retries for ~40 s: a refusal is a refusal on EVERY try.
                String member8443 = probe(admin, namespace, "probe-membre-https", member, https);
                String anonymous8443 = probe(admin, namespace, "probe-anonyme-https", Map.of(), https);
                String member8080 = probe(admin, namespace, "probe-membre-http", member, http);
                assertThat(member8443).as("membre → 8443").startsWith("200 ");
                assertThat(anonymous8443).as("pod sans label → 8443").doesNotStartWith("200 ");
                assertThat(member8080).as("membre → 8080 (X-Trino-User)").doesNotStartWith("200 ");
                log.info("k3d : NetworkPolicy : membre → 8443 200 ; sans label → refusé ; membre → 8080 refusé");
            } finally {
                adapter.delete(tenant, dw).block(Duration.ofMinutes(1));
                awaitGone(admin, namespace, name);
                log.info("k3d : démontage : plus aucun objet {} dans {}", name, namespace);
            }
        }
    }

    /** "refus: <message>", "valeur <first column of the first row>" for a single value, or "lignes <n>". */
    private static String outcome(Statement s, String query) {
        try (ResultSet rs = s.executeQuery(query)) {
            if (rs.getMetaData().getColumnCount() == 1 && query.contains("count(*)")) {
                return rs.next() ? "valeur " + rs.getLong(1) : "valeur absente";
            }
            int rows = 0;
            while (rs.next()) {
                rows++;
            }
            return "lignes " + rows;
        } catch (SQLException e) {
            return "refus: " + e.getMessage();
        }
    }

    private static void awaitWorkers(KubernetesClient admin, String namespace, String name, int workers) throws InterruptedException {
        Instant deadline = Instant.now().plus(Duration.ofMinutes(5));
        while (Instant.now().isBefore(deadline)) {
            var d = admin.apps().deployments().inNamespace(namespace).withName(name + "-worker").get();
            if (d != null && d.getStatus() != null && d.getStatus().getReadyReplicas() != null && d.getStatus().getReadyReplicas() >= workers) {
                // A worker announces itself to the coordinator a few seconds after being ready.
                TimeUnit.SECONDS.sleep(10);
                return;
            }
            TimeUnit.SECONDS.sleep(5);
        }
        throw new AssertionError("workers not ready");
    }

    /** {@code script} (prints an HTTP code) tried up to 8 times until 200; prints "<last code> <curl exit code>". */
    private static String retried(String script) {
        return "i=0; while :; do c=$(" + script + "); e=$?; if [ \"$c\" = 200 ] || [ $i -ge 7 ]; then break; fi; "
                + "i=$((i+1)); sleep 3; done; echo \"$c $e\"";
    }

    /** One pod, PSA restricted, runs {@code script} and returns its last line ("<HTTP code> <curl exit code>": 000 28 = timeout, 000 7 = refused). */
    private static String probe(KubernetesClient admin, String namespace, String podName, Map<String, String> labels, String script) throws InterruptedException {
        Pod pod = new PodBuilder()
                .withNewMetadata().withName(podName).withNamespace(namespace).withLabels(labels).endMetadata()
                .withNewSpec()
                .withRestartPolicy("Never")
                .withAutomountServiceAccountToken(false)
                .withNewSecurityContext().withRunAsNonRoot(true).withRunAsUser(1000L).withNewSeccompProfile().withType("RuntimeDefault").endSeccompProfile().endSecurityContext()
                .addNewContainer().withName("probe").withImage(image()).withCommand("sh", "-c", retried(script))
                .withNewSecurityContext().withAllowPrivilegeEscalation(false).withNewCapabilities().withDrop("ALL").endCapabilities().endSecurityContext()
                .withNewResources().addToLimits("cpu", new io.fabric8.kubernetes.api.model.Quantity("100m"))
                .addToLimits("memory", new io.fabric8.kubernetes.api.model.Quantity("64Mi")).endResources()
                .endContainer()
                .endSpec().build();
        admin.pods().inNamespace(namespace).resource(pod).create();
        try {
            Instant deadline = Instant.now().plus(Duration.ofMinutes(3));
            while (Instant.now().isBefore(deadline)) {
                Pod p = admin.pods().inNamespace(namespace).withName(podName).get();
                String phase = p == null || p.getStatus() == null ? null : p.getStatus().getPhase();
                if ("Succeeded".equals(phase) || "Failed".equals(phase)) {
                    String out = admin.pods().inNamespace(namespace).withName(podName).getLog().trim();
                    String last = out.isEmpty() ? "" : out.lines().reduce((a, b) -> b).orElse("");
                    log.info("k3d : sonde {} → {}", podName, last);
                    return last;
                }
                TimeUnit.SECONDS.sleep(2);
            }
            throw new AssertionError("probe " + podName + " did not finish");
        } finally {
            admin.pods().inNamespace(namespace).withName(podName).delete();
        }
    }

    private static void awaitGone(KubernetesClient admin, String namespace, String name) throws InterruptedException {
        Instant deadline = Instant.now().plus(Duration.ofMinutes(2));
        while (Instant.now().isBefore(deadline)) {
            boolean gone = admin.apps().deployments().inNamespace(namespace).list().getItems().stream().noneMatch(d -> d.getMetadata().getName().startsWith(name))
                    && admin.services().inNamespace(namespace).withName(name).get() == null
                    && admin.network().v1().networkPolicies().inNamespace(namespace).withName(name).get() == null
                    && admin.configMaps().inNamespace(namespace).list().getItems().stream().noneMatch(c -> c.getMetadata().getName().startsWith(name))
                    && admin.secrets().inNamespace(namespace).list().getItems().stream().noneMatch(s -> s.getMetadata().getName().startsWith(name))
                    && admin.pods().inNamespace(namespace).list().getItems().stream().noneMatch(p -> p.getMetadata().getName().startsWith(name));
            if (gone) {
                return;
            }
            TimeUnit.SECONDS.sleep(3);
        }
        throw new AssertionError("objects of " + name + " still present");
    }
}
