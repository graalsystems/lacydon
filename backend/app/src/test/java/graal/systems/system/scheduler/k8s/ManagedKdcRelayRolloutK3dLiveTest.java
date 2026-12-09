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
import graal.systems.core.KubernetesTarget;
import graal.systems.core.Tenant;
import graal.systems.k8s.KubernetesClientFactory;
import graal.systems.k8s.NamespaceUtils;
import graal.systems.system.Infrastructure;
import graal.systems.system.ManagedKdc;
import graal.systems.system.ManagedKdcPrincipal;
import io.fabric8.kubernetes.api.model.ConfigMapBuilder;
import io.fabric8.kubernetes.api.model.Pod;
import io.fabric8.kubernetes.api.model.PodBuilder;
import io.fabric8.kubernetes.api.model.Quantity;
import io.fabric8.kubernetes.client.Config;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientBuilder;
import lombok.extern.slf4j.Slf4j;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.mockito.ArgumentMatchers;
import org.mockito.Mockito;
import reactor.core.publisher.Mono;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 2026-11-26 — the KKDCP relay during ROLLOUTS of the managed KDC, on a REAL cluster (k3d): a pod {@code app: graal-api} of
 * the simulated platform namespace (image of graal-api, {@link TcpManagedKdcRelayAdapter} of THIS branch and
 * {@link KdcRelayRolloutProbe} first on its classpath) sends AS-REQs to the Service of the KDC in a loop — by one raw TCP
 * attempt (the relay before the fix) and by the relay of the branch — while the KDC is rolled out twice exactly as
 * {@code PATCH /kerberos/kdc {sso_users: true}} does it (PKINIT in the pod), then by a principal added. The relay of the
 * branch must not fail once; the raw attempts are counted (they say whether the cluster shows the window at all).
 *
 * <p>SKIPPED without {@code GRAAL_TEST_K3D_KDC_RELAY_IMAGE} (an image of graal-api imported in the cluster) and the
 * variables of {@code dev/smoke/kdc-gere-k3d.sh}, which runs it: {@code GRAAL_TEST_K3D_KDC_TESTS=ManagedKdcRelayRolloutK3dLiveTest}.</p>
 */
@Slf4j
@EnabledIfEnvironmentVariable(named = "GRAAL_TEST_K3D_KDC_SCHEDULER_KUBECONFIG", matches = ".+")
@EnabledIfEnvironmentVariable(named = "GRAAL_TEST_K3D_KDC_RELAY_IMAGE", matches = ".+")
class ManagedKdcRelayRolloutK3dLiveTest {

    private static final String REALM = "KDC-RELAIS.GRAAL";
    private static final String PACKAGE_PATH = "graal/systems/system/scheduler/k8s/";
    private static final Pattern SUMMARY = Pattern.compile("PROBE SUMMARY end=(\\d+) raw_ok=(\\d+) raw_ko=(\\d+) relay_ok=(\\d+) relay_ko=(\\d+)");

    private static String env(String name) {
        return System.getenv(name);
    }

    private static KubernetesClient client(String variable) throws Exception {
        return new KubernetesClientBuilder().withConfig(Config.fromKubeconfig(Files.readString(Path.of(env(variable)), StandardCharsets.UTF_8))).build();
    }

    private static ManagedKdcPrincipal principal(String name, String kind) {
        ManagedKdcPrincipal p = new ManagedKdcPrincipal();
        p.setName(name);
        p.setKvno(1);
        p.setKind(kind);
        return p;
    }

    @Test
    @DisplayName("k3d : AS-REQ en boucle par le relais pendant le rollout de sso_users puis d'un principal ajouté → 0 échec du relais")
    @SuppressWarnings("unchecked")
    void relayDuringRollouts() throws Exception {
        String namespace = env("GRAAL_TEST_K3D_KDC_NAMESPACE");
        String runNamespace = env("GRAAL_TEST_K3D_KDC_RUN_NAMESPACE");
        String kdcImage = System.getenv().getOrDefault("GRAAL_TEST_K3D_KDC_IMAGE", "graal-rt-test/kdc:1.21.3");
        int rounds = Integer.parseInt(System.getenv().getOrDefault("GRAAL_TEST_K3D_KDC_RELAY_ROUNDS", "2"));
        try (KubernetesClient scheduler = client("GRAAL_TEST_K3D_KDC_SCHEDULER_KUBECONFIG");
             KubernetesClient admin = client("GRAAL_TEST_K3D_KDC_ADMIN_KUBECONFIG")) {
            KubernetesClientFactory factory = Mockito.mock(KubernetesClientFactory.class);
            Mockito.when(factory.usingKubeClient(ArgumentMatchers.any(), ArgumentMatchers.any())).thenAnswer(inv ->
                    Mono.fromCallable(() -> ((Function<KubernetesClient, Object>) inv.getArgument(1)).apply(scheduler)));
            Mockito.when(factory.isPlatformCluster(ArgumentMatchers.any())).thenReturn(true);
            KubernetesTarget target = new KubernetesTarget();
            target.setNamespace(namespace);
            Infrastructure infrastructure = new Infrastructure();
            infrastructure.setId("k3d-kdc");
            infrastructure.setType("private");
            infrastructure.setTrusted(true);
            infrastructure.setTarget(target);
            graal.systems.system.port.InfrastructureManagerInputPort infrastructures = Mockito.mock(graal.systems.system.port.InfrastructureManagerInputPort.class);
            Mockito.when(infrastructures.findInfrastructureById(ArgumentMatchers.any(), ArgumentMatchers.eq("k3d-kdc"))).thenReturn(Mono.just(infrastructure));
            NamespaceUtils namespaces = new NamespaceUtils();
            namespaces.setRunNamespace(runNamespace);
            KubernetesManagedKdcSchedulerAdapter adapter = new KubernetesManagedKdcSchedulerAdapter(factory,
                    new FreemarkerRenderer(java.util.Optional.empty()), infrastructures, namespaces,
                    new RunNetworkPolicies(true, "kube-system", runNamespace, "8080", "", "app=graal-api"), kdcImage);

            Tenant tenant = new Tenant();
            tenant.setId("k3d-kdc-relais");
            ManagedKdc kdc = new ManagedKdc();
            kdc.setId(UUID.randomUUID().toString());
            kdc.setTenantId(tenant.getId());
            kdc.setInfrastructureId("k3d-kdc");
            kdc.setRealm(REALM);
            byte[] random = new byte[32];
            new SecureRandom().nextBytes(random);
            String root = HexFormat.of().formatHex(random);
            List<ManagedKdcPrincipal> principals = new ArrayList<>(List.of(
                    principal("run/" + UUID.randomUUID(), ManagedKdcPrincipal.RUN),
                    principal("hive/hms.relais.svc.cluster.local", ManagedKdcPrincipal.SERVICE)));

            adapter.prepare(tenant, kdc).block(Duration.ofSeconds(30));
            adapter.create(tenant, kdc, root, principals).block(Duration.ofMinutes(1));
            String name = KubernetesManagedKdcSchedulerAdapter.resourceName(kdc.getId());
            String host = kdc.getHost();
            String probe = "kdc-relais-sonde";
            String classes = "kdc-relais-sonde-classes";
            try {
                assertThat(adapter.awaitPrincipals(tenant, kdc, principals, Duration.ofMinutes(3)).block(Duration.ofMinutes(4))).isTrue();
                // The address the relay uses (ManagedKdcManager#relay): the Service of the KDC, port 88.
                assertThat(adapter.relayAddress(tenant, kdc).block(Duration.ofSeconds(30)))
                        .isEqualTo(new graal.systems.system.adapter.ManagedKdcSchedulerAdapter.KdcAddress(host, 88));

                // The classes of THIS branch, ahead of the image's graal-api.jar on the probe's classpath.
                Map<String, String> binary = new LinkedHashMap<>();
                List<io.fabric8.kubernetes.api.model.KeyToPath> items = new ArrayList<>();
                for (String simple : List.of("TcpManagedKdcRelayAdapter", "TcpManagedKdcRelayAdapter$Progress", "KdcRelayRolloutProbe")) {
                    try (InputStream in = KdcRelayRolloutProbe.class.getResourceAsStream("/" + PACKAGE_PATH + simple + ".class")) {
                        assertThat(in).as(simple).isNotNull();
                        String key = simple.replace('$', '-') + ".class";
                        binary.put(key, Base64.getEncoder().encodeToString(in.readAllBytes()));
                        items.add(new io.fabric8.kubernetes.api.model.KeyToPathBuilder().withKey(key).withPath(PACKAGE_PATH + simple + ".class").build());
                    }
                }
                admin.configMaps().inNamespace(runNamespace).resource(new ConfigMapBuilder()
                        .withNewMetadata().withName(classes).withNamespace(runNamespace).endMetadata()
                        .withBinaryData(binary).build()).create();
                long maxSeconds = 120L + 60L * rounds;
                Pod pod = new PodBuilder()
                        .withNewMetadata().withName(probe).withNamespace(runNamespace).withLabels(Map.of("app", "graal-api")).endMetadata()
                        .withNewSpec()
                        .withRestartPolicy("Never")
                        .withAutomountServiceAccountToken(false)
                        .withEnableServiceLinks(false)
                        .withTerminationGracePeriodSeconds(1L)
                        .withNewSecurityContext().withRunAsNonRoot(true).withRunAsUser(10001L).withNewSeccompProfile().withType("RuntimeDefault").endSeccompProfile().endSecurityContext()
                        .addNewContainer().withName("sonde").withImage(env("GRAAL_TEST_K3D_KDC_RELAY_IMAGE")).withImagePullPolicy("IfNotPresent")
                        .withCommand("java", "-XX:-UsePerfData", "-Xmx128m", "-Djava.io.tmpdir=/tmp",
                                "-cp", "/probe:/app/graal-api.jar:/app/lib/*", "graal.systems.system.scheduler.k8s.KdcRelayRolloutProbe",
                                host, "88", REALM, Long.toString(maxSeconds))
                        .addNewEnv().withName("JAVA_TOOL_OPTIONS").withValue("").endEnv()
                        .withNewSecurityContext().withAllowPrivilegeEscalation(false).withReadOnlyRootFilesystem(true)
                        .withNewCapabilities().withDrop("ALL").endCapabilities().endSecurityContext()
                        .withNewResources().addToLimits("cpu", new Quantity("500m")).addToLimits("memory", new Quantity("256Mi")).endResources()
                        .addNewVolumeMount().withName("classes").withMountPath("/probe").withReadOnly(true).endVolumeMount()
                        .addNewVolumeMount().withName("tmp").withMountPath("/tmp").endVolumeMount()
                        .endContainer()
                        .addNewVolume().withName("classes").withNewConfigMap().withName(classes).withItems(items).endConfigMap().endVolume()
                        .addNewVolume().withName("tmp").withNewEmptyDir().withMedium("Memory").endEmptyDir().endVolume()
                        .endSpec()
                        .build();
                admin.pods().inNamespace(runNamespace).resource(pod).create();
                awaitLog(admin, runNamespace, probe, "PROBE READY", Duration.ofMinutes(3));
                log.info("k3d : sonde du relais prête dans {} (pod app=graal-api, image {})", runNamespace, env("GRAAL_TEST_K3D_KDC_RELAY_IMAGE"));

                // The rollouts of PATCH /kerberos/kdc {sso_users: true}, then of a principal added — `rounds` times
                // (sso_users off and on again in between: each change of the pod template is a rollout).
                Instant first = Instant.now();
                List<String> rollouts = new ArrayList<>();
                for (int round = 0; round < rounds; round++) {
                    for (String step : List.of("sso_users", "principal")) {
                        if ("sso_users".equals(step)) {
                            kdc.setSsoUsers(!kdc.isSsoUsers());
                        } else {
                            principals.add(principal("HTTP/r" + round + ".relais.svc.cluster.local", ManagedKdcPrincipal.SERVICE));
                        }
                        Instant patched = Instant.now();
                        adapter.updatePrincipals(tenant, kdc, principals).block(Duration.ofSeconds(30));
                        assertThat(adapter.awaitPrincipals(tenant, kdc, principals, Duration.ofSeconds(90)).block(Duration.ofSeconds(120)))
                                .as(step).isTrue();
                        awaitSingleReplicaSet(admin, namespace, name, Duration.ofSeconds(60));
                        rollouts.add(step + " (sso_users=" + kdc.isSsoUsers() + ") " + Duration.between(patched, Instant.now()).toSeconds() + " s");
                    }
                }
                // The old pod answers through its preStop (5 s) then stops: the loop covers that too.
                TimeUnit.SECONDS.sleep(12);
                runKubectl("-n", runNamespace, "exec", probe, "--", "sh", "-c", "echo > /tmp/stop");
                String logs = awaitLog(admin, runNamespace, probe, "PROBE SUMMARY", Duration.ofMinutes(2));
                Matcher m = SUMMARY.matcher(logs);
                assertThat(m.find()).as(logs).isTrue();
                long end = Long.parseLong(m.group(1));
                int rawOk = Integer.parseInt(m.group(2));
                int rawKo = Integer.parseInt(m.group(3));
                int relayOk = Integer.parseInt(m.group(4));
                int relayKo = Integer.parseInt(m.group(5));
                long retries = logs.lines().filter(l -> l.contains("nouvel essai")).count();
                log.info("k3d : rollouts {} en {} s ; AS-REQ : brut {} ok / {} échec(s), relais {} ok / {} échec(s), nouveaux essais du relais {}",
                        rollouts, Duration.between(first, Instant.now()).toSeconds(), rawOk, rawKo, relayOk, relayKo, retries);
                logs.lines().filter(l -> l.startsWith("PROBE RAW_KO") || l.startsWith("PROBE RELAY_KO") || l.contains("nouvel essai"))
                        .limit(40).forEach(l -> log.info("k3d : sonde : {}", l));
                assertThat(end).as("la boucle a couvert les rollouts").isGreaterThan(first.toEpochMilli());
                assertThat(relayOk).as("échanges du relais").isGreaterThan(50 * rounds);
                assertThat(relayKo).as("502 du relais pendant les rollouts").isZero();
            } finally {
                admin.pods().inNamespace(runNamespace).withName(probe).delete();
                admin.configMaps().inNamespace(runNamespace).withName(classes).delete();
                adapter.delete(tenant, kdc).block(Duration.ofMinutes(1));
            }
        }
    }

    /** Until the Deployment has one ReplicaSet with pods: the old pod gone (its preStop and its stop included). */
    private static void awaitSingleReplicaSet(KubernetesClient admin, String namespace, String name, Duration timeout) throws InterruptedException {
        Instant deadline = Instant.now().plus(timeout);
        while (Instant.now().isBefore(deadline)) {
            List<Pod> pods = admin.pods().inNamespace(namespace).withLabel("app", name).list().getItems();
            if (pods.size() == 1 && pods.getFirst().getMetadata().getDeletionTimestamp() == null) {
                return;
            }
            TimeUnit.SECONDS.sleep(1);
        }
        throw new AssertionError("the old pod of " + name + " is still there");
    }

    private static String awaitLog(KubernetesClient admin, String namespace, String pod, String marker, Duration timeout) throws Exception {
        Instant deadline = Instant.now().plus(timeout);
        String logs = "";
        while (Instant.now().isBefore(deadline)) {
            Pod p = admin.pods().inNamespace(namespace).withName(pod).get();
            String phase = p == null || p.getStatus() == null ? "" : p.getStatus().getPhase();
            if ("Running".equals(phase) || "Succeeded".equals(phase) || "Failed".equals(phase)) {
                logs = admin.pods().inNamespace(namespace).withName(pod).getLog();
                if (logs.contains(marker)) {
                    return logs;
                }
                if ("Failed".equals(phase) || logs.contains("PROBE NEVER_READY")) {
                    break;
                }
            }
            TimeUnit.SECONDS.sleep(2);
        }
        throw new AssertionError("no « " + marker + " » from " + pod + ": " + logs.lines().filter(l -> l.startsWith("PROBE") || l.contains("Exception")).limit(30).toList()
                + " " + runKubectl("-n", namespace, "describe", "pod", pod));
    }

    private static String runKubectl(String... args) throws Exception {
        List<String> command = new ArrayList<>(List.of("kubectl", "--kubeconfig", env("GRAAL_TEST_K3D_KDC_ADMIN_KUBECONFIG")));
        command.addAll(List.of(args));
        Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
        process.getOutputStream().close();
        String out = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        if (!process.waitFor(60, TimeUnit.SECONDS)) {
            process.destroyForcibly();
        }
        return out;
    }
}
