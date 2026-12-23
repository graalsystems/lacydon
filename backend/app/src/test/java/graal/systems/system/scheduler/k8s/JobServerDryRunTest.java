package graal.systems.system.scheduler.k8s;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.system.PythonOptions;
import graal.systems.common.FreemarkerRenderer;
import org.apache.commons.io.IOUtils;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The proof that counts: the YAML <strong>rendered by the template</strong> is submitted to the REAL apiserver
 * ({@code kubectl create --dry-run=server}), with the REAL kubeconfig of the {@code graal-api} ServiceAccount
 * ({@code dev/k3d/graal-api.kubeconfig}, {@code graal-scheduler} Role bounded to {@code graal-run}) — so real
 * PSA {@code restricted} and RBAC, not a template test.
 *
 * <p>⚠️ For a {@code Job}, PSA does not <em>refuse</em> at creation: it <strong>warns</strong>
 * ({@code Warning: would violate PodSecurity "restricted:latest"}) and it is the <em>pod</em> created by
 * the controller that is refused — silently, the Job staying without a pod. So this test fails on
 * the warning, not only on the exit code.</p>
 *
 * <p>Without a cluster (CI, workstation without k3d), the test is <strong>skipped</strong>, not green: a
 * JUnit assumption says so.</p>
 */
class JobServerDryRunTest {

    private final FreemarkerRenderer renderer = new FreemarkerRenderer(Optional.empty());

    @Test
    @DisplayName("a minimal python job rendered by the template is admitted by the k3d apiserver (PSA restricted, RBAC graal-api)")
    void aMinimalPythonJobIsAdmittedByTheRealApiserver() throws Exception {
        Path kubeconfig = kubeconfig().orElse(null);
        Assumptions.assumeTrue(kubeconfig != null, "dev/k3d/graal-api.kubeconfig absent: dev/k3d/up.sh");
        Assumptions.assumeTrue(kubectlWorks(kubeconfig), "kubectl unreachable or k3d cluster stopped");

        PythonOptions options = new PythonOptions();
        options.setInstanceType("Standard_General_G4_v1");
        options.setFile("main.py");
        // `jobType` is set by run() (TemplateTypes): without it, job.yaml.ftl does not render. This
        // test only runs with a reachable k3d, hence its absence from the ratchet until 2026-09-28.
        Map<String, Object> root = TemplateTypes.withJobType(TemplateComplianceTest.model(options));

        // 1. the run.sh (ConfigMap) then the Job — the two objects that `prePython` + `deployJob` create.
        dryRun(kubeconfig, render("python.run.sh.yaml.ftl", root), "configmap/key-run-configmap");
        dryRun(kubeconfig, render("job.yaml.ftl", root), "job.batch/key-job");

        // 1bis. R0.3: with the run's Secret, the identity arrives by secretKeyRef — still admitted.
        root.put("runCredentialsSecret", "key-run-credentials");
        dryRun(kubeconfig, render("job.yaml.ftl", root), "job.batch/key-job");

        // 1ter. ADR 0114, K1: a Kerberos ticket — kinit init container, NATIVE krb5-renew sidecar (restartPolicy:
        //       Always, startupProbe), read-only cache, podFailurePolicy on the kinit init container: admitted.
        root.put(KerberosConnections.MODEL, Map.of("principal", "run/project@ACME.GRAAL",
                "krb5Conf", KerberosConnections.krb5Conf("ACME.GRAAL", java.util.List.of("kdc-x.team-data.svc.cluster.local:88"))));
        String kerberized = render("job.yaml.ftl", root);
        assertThat(kerberized).contains("restartPolicy: Always", "containerName: kinit");
        dryRun(kubeconfig, kerberized, "job.batch/key-job");
        // 1quater. ADR 0114, K2 (PR 3): a `password` identity — GRAAL_KRB5_PASSWORD by secretKeyRef in kinit only: admitted.
        Map<String, Object> password = new java.util.LinkedHashMap<>();
        password.put("principal", "svc-graal@AD.ACME.FR");
        password.put("krb5Conf", KerberosConnections.krb5Conf("AD.ACME.FR", java.util.List.of("dc1.ad.acme.fr")));
        password.put("password", true);
        root.put(KerberosConnections.MODEL, password);
        String withPassword = render("job.yaml.ftl", root);
        assertThat(withPassword).contains("key: \"GRAAL_KRB5_PASSWORD\"").doesNotContain("key: \"GRAAL_KRB5_KEYTAB\"");
        dryRun(kubeconfig, withPassword, "job.batch/key-job");
        root.remove(KerberosConnections.MODEL);
        root.remove("runCredentialsSecret");

        // 2. the same job WITHOUT identity: no init container calling back to the API, and still admitted.
        root.remove("identity");
        dryRun(kubeconfig, render("job.yaml.ftl", root), "job.batch/key-job");

        // 3. ADR 0019: the run's NetworkPolicy, BEFORE the Job — admitted by the apiserver and by the Role
        //    (`networkpolicies` create, PR infra #756; dev/k3d/manifests/20-role-graal-scheduler.yaml).
        Map<String, Object> policy = new java.util.HashMap<>(root);
        policy.put("networkPolicy", TemplateModels.NETWORK_POLICIES.model(RunNetworkPolicies.bootName("key"), null));
        dryRun(kubeconfig, render(RunNetworkPolicies.TEMPLATE, policy), "networkpolicy.networking.k8s.io/key-run-network-boot");
    }

    /**
     * 2026-11-25 (defect found by #931): the Deployment of a CONTINUOUS docker job was refused by PSA restricted
     * (container without securityContext, no runAsNonRoot) — a Deployment's "would violate PodSecurity" warning,
     * then no pod. Rendered by the production model, with and without identity, then its Service.
     */
    @Test
    @DisplayName("a continuous docker job (Deployment + Service) rendered by the template is admitted by the k3d apiserver (PSA restricted, RBAC graal-api)")
    void aContinuousDockerJobIsAdmittedByTheRealApiserver() throws Exception {
        Path kubeconfig = kubeconfig().orElse(null);
        Assumptions.assumeTrue(kubeconfig != null, "dev/k3d/graal-api.kubeconfig absent: dev/k3d/up.sh");
        Assumptions.assumeTrue(kubectlWorks(kubeconfig), "kubectl unreachable or k3d cluster stopped");

        Map<String, Object> root = TemplateModels.prepared(TemplateModels.continuous(TemplateModels.options("docker")));
        // The shared model carries a hand-written library init container, without securityContext (the
        // production one, getInitContainers, has one): it is not the subject of this test.
        root.remove("initContainers");
        root.put("namespace", "graal-run");
        dryRun(kubeconfig, render("continuous.job.deployment.yaml.ftl", root), "deployment.apps/runkey-continuous-job");
        dryRun(kubeconfig, render("continuous.job.service.yaml.ftl", root), "service/continuous-job-job-id");
        root.remove("identity");
        dryRun(kubeconfig, render("continuous.job.deployment.yaml.ftl", root), "deployment.apps/runkey-continuous-job");
    }

    private void dryRun(Path kubeconfig, String manifest, String expected) throws Exception {
        Process process = new ProcessBuilder("kubectl", "--kubeconfig", kubeconfig.toString(),
                "-n", "graal-run", "create", "--dry-run=server", "-o", "name", "-f", "-")
                .start();
        try (var stdin = process.getOutputStream()) {
            stdin.write(manifest.getBytes(StandardCharsets.UTF_8));
        }
        String out = IOUtils.toString(process.getInputStream(), StandardCharsets.UTF_8);
        String err = IOUtils.toString(process.getErrorStream(), StandardCharsets.UTF_8);
        assertThat(process.waitFor(60, TimeUnit.SECONDS)).as("kubectl answers in under a minute").isTrue();

        assertThat(process.exitValue()).as("kubectl create --dry-run=server\n%s\n%s", err, manifest).isZero();
        assertThat(err).as("PSA restricted emits no warning on\n%s", manifest).doesNotContain("PodSecurity");
        assertThat(out.trim()).isEqualTo(expected);
    }

    private String render(String template, Map<String, Object> root) throws IOException {
        return IOUtils.toString(this.renderer.renderFromTemplate(template, root), StandardCharsets.UTF_8);
    }

    /** {@code $GRAAL_K3D_KUBECONFIG}, otherwise {@code dev/k3d/graal-api.kubeconfig} walking up from the module. */
    private static Optional<Path> kubeconfig() {
        String fromEnv = System.getenv("GRAAL_K3D_KUBECONFIG");
        if (fromEnv != null && !fromEnv.isBlank()) {
            Path p = Paths.get(fromEnv);
            return Files.isReadable(p) ? Optional.of(p) : Optional.empty();
        }
        Path dir = Paths.get("").toAbsolutePath();
        while (dir != null) {
            Path candidate = dir.resolve("dev/k3d/graal-api.kubeconfig");
            if (Files.isReadable(candidate)) {
                return Optional.of(candidate);
            }
            dir = dir.getParent();
        }
        return Optional.empty();
    }

    private static boolean kubectlWorks(Path kubeconfig) {
        try {
            Process p = new ProcessBuilder("kubectl", "--kubeconfig", kubeconfig.toString(), "-n", "graal-run",
                    "auth", "can-i", "create", "jobs.batch").redirectErrorStream(true).start();
            String out = IOUtils.toString(p.getInputStream(), StandardCharsets.UTF_8);
            return p.waitFor(30, TimeUnit.SECONDS) && p.exitValue() == 0 && out.trim().startsWith("yes");
        } catch (Exception e) {
            return false;
        }
    }
}
