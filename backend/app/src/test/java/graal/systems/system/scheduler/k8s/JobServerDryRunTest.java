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
 * La preuve qui compte : le YAML <strong>rendu par le gabarit</strong> est soumis au VRAI apiserver
 * ({@code kubectl create --dry-run=server}), avec le VRAI kubeconfig du ServiceAccount {@code graal-api}
 * ({@code dev/k3d/graal-api.kubeconfig}, Role {@code graal-scheduler} borné à {@code graal-run}) — donc
 * PSA {@code restricted} et RBAC réels, pas un test de gabarit.
 *
 * <p>⚠️ Pour un {@code Job}, PSA ne <em>refuse</em> pas à la création : il <strong>avertit</strong>
 * ({@code Warning: would violate PodSecurity "restricted:latest"}) et c'est le <em>pod</em> créé par
 * le contrôleur qui est refusé — silencieusement, le Job restant sans pod. Ce test échoue donc sur
 * l'avertissement, pas seulement sur le code de sortie.</p>
 *
 * <p>Sans cluster (CI, poste sans k3d), le test est <strong>ignoré</strong>, pas vert : une
 * hypothèse JUnit le dit.</p>
 */
class JobServerDryRunTest {

    private final FreemarkerRenderer renderer = new FreemarkerRenderer(Optional.empty());

    @Test
    @DisplayName("un job python minimal rendu par le gabarit est admis par l'apiserver de k3d (PSA restricted, RBAC graal-api)")
    void aMinimalPythonJobIsAdmittedByTheRealApiserver() throws Exception {
        Path kubeconfig = kubeconfig().orElse(null);
        Assumptions.assumeTrue(kubeconfig != null, "dev/k3d/graal-api.kubeconfig absent : dev/k3d/up.sh");
        Assumptions.assumeTrue(kubectlWorks(kubeconfig), "kubectl injoignable ou cluster k3d arrêté");

        PythonOptions options = new PythonOptions();
        options.setInstanceType("Standard_General_G4_v1");
        options.setFile("main.py");
        // `jobType` est posé par run() (TemplateTypes) : sans lui, job.yaml.ftl ne se rend pas. Ce
        // test ne tourne qu'avec un k3d joignable, d'où son absence du cliquet jusqu'au 2026-09-28.
        Map<String, Object> root = TemplateTypes.withJobType(TemplateComplianceTest.model(options));

        // 1. le run.sh (ConfigMap) puis le Job — les deux objets que `prePython` + `deployJob` créent.
        dryRun(kubeconfig, render("python.run.sh.yaml.ftl", root), "configmap/key-run-configmap");
        dryRun(kubeconfig, render("job.yaml.ftl", root), "job.batch/key-job");

        // 1bis. R0.3 : avec le Secret du run, l'identité arrive par secretKeyRef — toujours admis.
        root.put("runCredentialsSecret", "key-run-credentials");
        dryRun(kubeconfig, render("job.yaml.ftl", root), "job.batch/key-job");

        // 1ter. ADR 0114, K1 : un ticket Kerberos — init-container kinit, sidecar NATIF krb5-renew (restartPolicy:
        //       Always, startupProbe), cache en lecture seule, podFailurePolicy sur l'init-container kinit : admis.
        root.put(KerberosConnections.MODEL, Map.of("principal", "run/projet@ACME.GRAAL",
                "krb5Conf", KerberosConnections.krb5Conf("ACME.GRAAL", java.util.List.of("kdc-x.equipe-data.svc.cluster.local:88"))));
        String kerberized = render("job.yaml.ftl", root);
        assertThat(kerberized).contains("restartPolicy: Always", "containerName: kinit");
        dryRun(kubeconfig, kerberized, "job.batch/key-job");
        // 1quater. ADR 0114, K2 (PR 3) : une identité `password` — GRAAL_KRB5_PASSWORD par secretKeyRef dans kinit seul : admis.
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

        // 2. le même job SANS identité : aucun init-container qui rappelle l'API, et toujours admis.
        root.remove("identity");
        dryRun(kubeconfig, render("job.yaml.ftl", root), "job.batch/key-job");

        // 3. ADR 0019 : la NetworkPolicy du run, AVANT le Job — admise par l'apiserver et par le Role
        //    (`networkpolicies` create, PR infra #756 ; dev/k3d/manifests/20-role-graal-scheduler.yaml).
        Map<String, Object> policy = new java.util.HashMap<>(root);
        policy.put("networkPolicy", TemplateModels.NETWORK_POLICIES.model(RunNetworkPolicies.bootName("key"), null));
        dryRun(kubeconfig, render(RunNetworkPolicies.TEMPLATE, policy), "networkpolicy.networking.k8s.io/key-run-network-boot");
    }

    /**
     * 2026-11-25 (défaut trouvé par #931) : le Deployment d'un job docker CONTINU était refusé par PSA restricted
     * (conteneur sans securityContext, aucun runAsNonRoot) — l'avertissement « would violate PodSecurity » d'un
     * Deployment, puis aucun pod. Rendu par le modèle de production, avec et sans identité, puis son Service.
     */
    @Test
    @DisplayName("un job docker continu (Deployment + Service) rendu par le gabarit est admis par l'apiserver de k3d (PSA restricted, RBAC graal-api)")
    void aContinuousDockerJobIsAdmittedByTheRealApiserver() throws Exception {
        Path kubeconfig = kubeconfig().orElse(null);
        Assumptions.assumeTrue(kubeconfig != null, "dev/k3d/graal-api.kubeconfig absent : dev/k3d/up.sh");
        Assumptions.assumeTrue(kubectlWorks(kubeconfig), "kubectl injoignable ou cluster k3d arrêté");

        Map<String, Object> root = TemplateModels.prepared(TemplateModels.continuous(TemplateModels.options("docker")));
        // Le modèle commun porte un init-container de bibliothèque écrit à la main, sans securityContext (celui de
        // production, getInitContainers, en a un) : il n'est pas l'objet de ce test.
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
        assertThat(process.waitFor(60, TimeUnit.SECONDS)).as("kubectl répond en moins d'une minute").isTrue();

        assertThat(process.exitValue()).as("kubectl create --dry-run=server\n%s\n%s", err, manifest).isZero();
        assertThat(err).as("PSA restricted n'émet aucun avertissement sur\n%s", manifest).doesNotContain("PodSecurity");
        assertThat(out.trim()).isEqualTo(expected);
    }

    private String render(String template, Map<String, Object> root) throws IOException {
        return IOUtils.toString(this.renderer.renderFromTemplate(template, root), StandardCharsets.UTF_8);
    }

    /** {@code $GRAAL_K3D_KUBECONFIG}, sinon {@code dev/k3d/graal-api.kubeconfig} en remontant depuis le module. */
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
