package graal.systems.system.scheduler.k8s;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.system.BashOptions;
import graal.systems.system.FileLibrary;
import graal.systems.system.ResolvedLibrary;
import graal.systems.system.Job;
import graal.systems.system.JobRun;
import graal.systems.system.LowCodeOptions;
import graal.systems.system.Options;
import graal.systems.system.PythonOptions;
import graal.systems.system.SparkOptions;
import graal.systems.common.FreemarkerRenderer;
import graal.systems.core.Identity;
import graal.systems.system.InstanceType;
import graal.systems.core.KubernetesTarget;
import graal.systems.core.Metadata;
import graal.systems.core.Tenant;
import org.apache.commons.io.IOUtils;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.util.unit.DataSize;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The job template renders a pod that PSA {@code restricted} accepts — risk no. 1 of the plan
 * ({@code docs/relaunch-plan.md}), confirmed on evidence while bringing the platform up on k3d.
 *
 * <p>Two defects were combined in {@code job.yaml.ftl}, and each was enough to get the pod
 * refused:</p>
 * <ol>
 *   <li><strong>no {@code securityContext}</strong>, neither at pod level nor at container
 *       level;</li>
 *   <li><strong>{@code serviceAccountName: ${job.id}-sa}</strong> — one ServiceAccount per job, which
 *       the {@code graal-scheduler} Role precisely forbids creating. The job that ran on k3d
 *       was written by hand: it proved the path existed, not that the generator produced
 *       something acceptable.</li>
 * </ol>
 *
 * <p>The test <strong>parses</strong> the rendered YAML, it does not search for strings: a
 * {@code securityContext} set at the wrong indentation level would pass a {@code contains} and
 * fails here.</p>
 */
class TemplateComplianceTest {

    private final FreemarkerRenderer renderer = new FreemarkerRenderer(Optional.empty());

    /**
     * R0.3. The init container that calls the API back with the job's identity ran with {@code set -x} and
     * {@code curl -vvv} (secret and token in {@code kubectl logs}), and carried the identity's client secret in
     * its {@code args} (readable with {@code kubectl get pod -o yaml}). With the run's Secret, the secret appears
     * NOWHERE in the rendering: it arrives by {@code secretKeyRef}.
     */
    @Test
    @DisplayName("pull-secrets-and-files: compliant, no secret in args/env/logs")
    void pullSecretsInitContainerCarriesNoCredential() {
        Map<String, Object> container = renderInitContainer("pull-secrets-and-files.yaml.ftl", withRunSecret(model(bashOptions())));
        assertContainerCompliant(container);
        assertNoCredentialAnywhere(container);
        assertThat(script(container)).contains("unseal.properties").doesNotContain(" -k ");
        assertIdentityFromSecret(container);
    }

    @Test
    @DisplayName("low-code: compliant, no secret, and the definition is no longer in the pod")
    void lowCodeInitContainerCarriesNoCredential() {
        Map<String, Object> root = withRunSecret(model(bashOptions()));
        Job job = (Job) root.get("job");
        job.getMetadata().set("lowcode", "true");
        // Even if the model carried one (it no longer does, fix/lowcode-definition), the template
        // no longer reads it: the pod sends the reference of its run, the server rereads the job.
        job.getMetadata().set("definition", "{\"id\": \"$(id)\"}");
        job.getMetadata().set("mode", "pandas");
        Map<String, Object> container = renderInitContainer("low-code.yaml.ftl", root);
        assertContainerCompliant(container);
        assertNoCredentialAnywhere(container);
        String script = script(container);
        assertThat(script).doesNotContain("definition").doesNotContain("$(id)").doesNotContain(" -k ")
                .contains("--form \"job_id=$GRAAL_JOB_ID\"").contains("--form \"run_id=$GRAAL_RUN_ID\"");
        assertIdentityFromSecret(container);
    }

    @Test
    @org.junit.jupiter.api.DisplayName("run with a library, s3 tenant WITHOUT credentials: 400 TENANT_CONFIGURATION_ERROR, not an NPE (2026-10-03)")
    void aRunWithALibraryOnATenantWithoutStorageCredentialsIsNamed() {
        Tenant tenant = new Tenant();
        tenant.setId("without-storage");
        graal.systems.core.Metadata metadata = new graal.systems.core.Metadata();
        metadata.any().put("libraries-blob-storage-type", "s3");
        tenant.setMetadata(metadata);
        FileLibrary library = new FileLibrary();
        library.setKey("jobs/code.py");
        ResolvedLibrary resolved = new ResolvedLibrary();
        resolved.setLibrary(library);
        resolved.setName("code.py");
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> KubernetesJobSchedulerAdapter.getInitContainers(tenant, List.of(resolved), "toolbox", "key-run-credentials"))
                .isInstanceOf(graal.systems.core.InternalException.class)
                .hasMessageContaining("TENANT_CONFIGURATION_ERROR");
    }

    @Test
    @DisplayName("prepare-s3: S3 credentials by secretKeyRef, never as a literal env")
    void prepareS3CarriesNoLiteralCredential() {
        Map<String, Object> root = model(bashOptions());
        FileLibrary library = new FileLibrary();
        library.setKey("jobs/code.py");
        ResolvedLibrary resolved = new ResolvedLibrary();
        resolved.setLibrary(library);
        resolved.setName("code.py");
        List<io.fabric8.kubernetes.api.model.Container> containers = KubernetesJobSchedulerAdapter.getInitContainers(
                (Tenant) root.get("tenant"), List.of(resolved), "toolbox", "key-run-credentials");
        assertThat(containers).hasSize(1);
        String yaml = io.fabric8.kubernetes.client.utils.Serialization.asYaml(containers.get(0));
        assertThat(yaml).doesNotContain("access_secret").doesNotContain("access_id").doesNotContain("--debug");
        assertThat(containers.get(0).getEnv()).filteredOn(e -> e.getName().startsWith("AWS_ACCESS") || e.getName().startsWith("AWS_SECRET"))
                .hasSize(2)
                .allSatisfy(e -> {
                    assertThat(e.getValue()).isNull();
                    assertThat(e.getValueFrom().getSecretKeyRef().getName()).isEqualTo("key-run-credentials");
                });
    }

    @Test
    @DisplayName("the run Secret carries the identity and the S3 credentials of the libraries")
    void runCredentialsCarryIdentityAndLibrariesS3() {
        Map<String, Object> root = model(bashOptions());
        FileLibrary library = new FileLibrary();
        library.setKey("jobs/code.py");
        ResolvedLibrary resolved = new ResolvedLibrary();
        resolved.setLibrary(library);
        Map<String, String> data = KubernetesJobSchedulerAdapter.runCredentials((Tenant) root.get("tenant"), (Identity) root.get("identity"), List.of(resolved));
        assertThat(data).containsEntry("GRAAL_IDENTITY_ID", "identity-id")
                .containsEntry("GRAAL_IDENTITY_SECRET", "identity-secret")
                .containsEntry("AWS_ACCESS_KEY_ID", "access_id")
                .containsEntry("AWS_SECRET_ACCESS_KEY", "access_secret");
        assertThat(KubernetesJobSchedulerAdapter.runCredentials(new Tenant(), null, List.of())).isEmpty();
    }

    @Test
    @DisplayName("low-code without identity: no reference to keys missing from the Secret")
    void lowCodeWithoutIdentityReferencesNoIdentityKey() {
        Map<String, Object> root = withRunSecret(model(bashOptions()));
        root.remove("identity");
        Job job = (Job) root.get("job");
        job.getMetadata().set("lowcode", "true");
        job.getMetadata().set("definition", "{}");
        job.getMetadata().set("mode", "pandas");
        String rendered;
        try {
            rendered = IOUtils.toString(this.renderer.renderFromTemplate("low-code.yaml.ftl", root), StandardCharsets.UTF_8);
        } catch (Exception e) {
            // Without identity, the fallback rendering fails (earlier behavior): what counts is
            // that we do not produce a pod stuck on missing GRAAL_IDENTITY_* keys.
            return;
        }
        assertThat(rendered).doesNotContain("GRAAL_IDENTITY_SECRET");
    }

    @Test
    @DisplayName("options.env: a user value cannot inject YAML")
    void envValuesCannotInjectYaml() {
        BashOptions options = bashOptions();
        options.setEnv(new HashMap<>(Map.of("EVIL",
                "x\n              valueFrom: { secretKeyRef: { name: other-run-credentials, key: GRAAL_IDENTITY_SECRET } }")));
        String rendered = render(options);
        @SuppressWarnings("unchecked")
        Map<String, Object> doc = (Map<String, Object>) new Yaml(new SafeConstructor(new LoaderOptions())).load(rendered);
        assertThat(rendered).contains("\"EVIL\"");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> containers = (List<Map<String, Object>>) ((Map<String, Object>) ((Map<String, Object>) ((Map<String, Object>) doc.get("spec")).get("template")).get("spec")).get("containers");
        @SuppressWarnings("unchecked")
        Map<String, Object> evil = ((List<Map<String, Object>>) containers.get(0).get("env")).stream()
                .filter(e -> "EVIL".equals(e.get("name"))).findFirst().orElseThrow();
        assertThat(evil).doesNotContainKey("valueFrom");
        assertThat(String.valueOf(evil.get("value"))).startsWith("x\n");
    }

    @SuppressWarnings("unchecked")
    @Test
    @DisplayName("SEC-4: the metrics sidecar reads the metrics storage credentials from the run Secret, never on the command line")
    void metricsSidecarCarriesNoCredential() {
        Map<String, Object> container = renderInitContainer("metrics.yaml.ftl",
                TemplateModels.run(TemplateModels.job(TemplateModels.options("bash"))));
        // the model's infrastructure(): user "metrics-user", password "changeme"
        assertThat(String.valueOf(container)).doesNotContain("metrics-user").doesNotContain("changeme");
        assertThat(script(container)).contains("-u \"$GRAAL_METRICS_USERNAME:$GRAAL_METRICS_PASSWORD\"").doesNotContain(" -k ");
        List<Map<String, Object>> env = (List<Map<String, Object>>) container.get("env");
        assertThat(env).extracting(e -> e.get("name")).containsExactly("GRAAL_METRICS_USERNAME", "GRAAL_METRICS_PASSWORD");
        assertThat(env).allSatisfy(e -> {
            assertThat(e).doesNotContainKey("value");
            Map<String, Object> ref = (Map<String, Object>) ((Map<String, Object>) e.get("valueFrom")).get("secretKeyRef");
            assertThat(ref.get("name")).isEqualTo("key-run-credentials");
        });
    }

    private static Map<String, Object> withRunSecret(Map<String, Object> root) {
        root.put("runCredentialsSecret", "key-run-credentials");
        return root;
    }

    private Map<String, Object> renderInitContainer(String template, Map<String, Object> root) {
        String rendered;
        try {
            rendered = IOUtils.toString(this.renderer.renderFromTemplate(template, root), StandardCharsets.UTF_8);
        } catch (java.io.IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
        assertThat(rendered).as("raw rendering of %s", template).doesNotContain("identity-secret");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> containers = (List<Map<String, Object>>)
                new Yaml(new SafeConstructor(new LoaderOptions())).load(rendered);
        assertThat(containers).hasSize(1);
        return containers.get(0);
    }

    @SuppressWarnings("unchecked")
    private static String script(Map<String, Object> container) {
        List<String> parts = new java.util.ArrayList<>();
        for (String k : List.of("command", "args")) {
            Object v = container.get(k);
            if (v instanceof List<?> l) {
                l.forEach(x -> parts.add(String.valueOf(x)));
            }
        }
        return String.join("\n", parts);
    }

    private static void assertNoCredentialAnywhere(Map<String, Object> container) {
        String all = String.valueOf(container);
        assertThat(all).doesNotContain("identity-secret").doesNotContain("access_secret");
        String script = script(container);
        assertThat(script).doesNotContainPattern("(?m)^\\s*set\\s+-[a-z]*x");
        assertThat(script).doesNotContain("-vvv");
    }

    @SuppressWarnings("unchecked")
    private static void assertIdentityFromSecret(Map<String, Object> container) {
        List<Map<String, Object>> env = (List<Map<String, Object>>) container.get("env");
        assertThat(env).extracting(e -> e.get("name")).contains("GRAAL_IDENTITY_ID", "GRAAL_IDENTITY_SECRET");
        // The other variables (run identifiers, URL, mode: SEC-5) are not secrets.
        assertThat(env).filteredOn(e -> String.valueOf(e.get("name")).startsWith("GRAAL_IDENTITY_")).allSatisfy(e -> {
            assertThat(e).doesNotContainKey("value");
            Map<String, Object> ref = (Map<String, Object>) ((Map<String, Object>) e.get("valueFrom")).get("secretKeyRef");
            assertThat(ref.get("name")).isEqualTo("key-run-credentials");
        });
    }

    /** The templates that create a run pod, and the number of main containers of each. */
    static final Map<String, Integer> RUN_POD_TEMPLATES = Map.of(
            "job.yaml.ftl", 1,
            "pod.yaml.ftl", 1, // the pod of continuous.job.deployment.yaml.ftl
            "spark.distributed.yaml.ftl", 2, // master and workers
            "yarn.container.job.yaml.ftl", 1,
            "endpoint.deployment.yaml.ftl", 1,
            "stream.deployment.yaml.ftl", 1,
            "flink.jobmanager.deployment.yaml.ftl", 1,
            "flink.taskmanager.deployment.yaml.ftl", 1);

    @Test
    @DisplayName("F9.8: every run pod template sets OTEL_SERVICE_NAME (_otel-env macro), model present or not")
    void everyRunPodTemplateCarriesOtelServiceName() throws java.io.IOException {
        for (Map.Entry<String, Integer> template : RUN_POD_TEMPLATES.entrySet()) {
            String source;
            try (java.io.InputStream in = getClass().getClassLoader().getResourceAsStream("templates/" + template.getKey())) {
                assertThat(in).as(template.getKey()).isNotNull();
                source = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            }
            assertThat(source).as(template.getKey()).contains("<#import \"_otel-env.ftl\" as otelenv>");
            assertThat(source.split("<@otelenv\\.env ", -1).length - 1).as("calls of the macro in %s", template.getKey())
                    .isEqualTo(template.getValue());
        }
        for (String excluded : List.of("dwh.deployment.yaml.ftl", "starburst.coordinator.deployment.yaml.ftl")) {
            try (java.io.InputStream in = getClass().getClassLoader().getResourceAsStream("templates/" + excluded)) {
                assertThat(new String(in.readAllBytes(), StandardCharsets.UTF_8)).as("%s is not a run pod", excluded)
                        .doesNotContain("otelenv");
            }
        }

        // Rendering: without an `otel` model (adapter built by hand), the default — a name and no exporter.
        String fallback = render(bashOptions());
        assertThat(fallback).contains("name: \"OTEL_SERVICE_NAME\"").contains("value: \"graal-run\"")
                .contains("name: \"OTEL_TRACES_EXPORTER\"");
        assertCompliant(fallback);
        // With the RunTelemetry model: its values, TRACEPARENT included, and a still valid YAML.
        Map<String, Object> root = model(bashOptions());
        root.put("otel", RunTelemetry.env(null, null, null, "bash", List.of(), "00-0af7651916cd43dd8448eb211c80319c-b7ad6b7169203331-01", "http://otel.example:4318"));
        String traced = render(root);
        assertThat(traced).contains("value: \"graal-run-bash\"")
                .contains("name: \"TRACEPARENT\"").contains("value: \"00-0af7651916cd43dd8448eb211c80319c-b7ad6b7169203331-01\"")
                .contains("value: \"http://otel.example:4318\"").doesNotContain("OTEL_TRACES_EXPORTER");
        assertCompliant(traced);
    }

    @Test
    @DisplayName("#448: the parallelism of a run comes from its instance type (rounded up), and the user's variable wins")
    @SuppressWarnings("unchecked")
    void cpuEnvComesFromTheInstanceType() {
        BashOptions options = bashOptions();
        options.setEnv(Map.of("OMP_NUM_THREADS", "8"));
        Map<String, Object> root = model(options);
        InstanceType half = new InstanceType();
        half.setMemory(DataSize.ofGigabytes(1));
        half.setCpus(0.5);
        root.put("instanceTypes", Map.of("Standard_General_G4_v1", half));
        String rendered = render(root);
        assertCompliant(rendered);
        Map<String, Object> doc = (Map<String, Object>) new Yaml(new SafeConstructor(new LoaderOptions())).load(rendered);
        Map<String, Object> pod = (Map<String, Object>) ((Map<String, Object>) ((Map<String, Object>) doc.get("spec")).get("template")).get("spec");
        List<Map<String, Object>> env = (List<Map<String, Object>>) ((List<Map<String, Object>>) pod.get("containers")).get(0).get("env");
        // Kubernetes keeps the LAST occurrence of a name: that is the one that counts.
        Map<String, Object> effective = new HashMap<>();
        env.forEach(e -> effective.put((String) e.get("name"), e.get("value")));
        for (String key : List.of("GRAAL_CPUS", "PYTHON_CPU_COUNT", "OPENBLAS_NUM_THREADS", "MKL_NUM_THREADS", "POLARS_MAX_THREADS", "PYICEBERG_MAX_WORKERS")) {
            assertThat(effective).as(key).containsEntry(key, "1");
        }
        assertThat(effective).containsEntry("OMP_NUM_THREADS", "8");
    }

    @Test
    @DisplayName("pinned http connection (2026-10-27): hostAliases at the POD level, the name to the declared address, pod compliant")
    @SuppressWarnings("unchecked")
    void pinnedConnectionRendersPodHostAliases() {
        Map<String, Object> root = model(bashOptions());
        root.put("runHostAliases", List.of(Map.of("ip", "10.0.240.3", "host", "catalog.shared.operator.com")));
        String rendered = render(root);
        assertCompliant(rendered);
        Map<String, Object> doc = (Map<String, Object>) new Yaml(new SafeConstructor(new LoaderOptions())).load(rendered);
        Map<String, Object> pod = (Map<String, Object>) ((Map<String, Object>) ((Map<String, Object>) doc.get("spec")).get("template")).get("spec");
        assertThat(pod.get("hostAliases")).isEqualTo(List.of(Map.of("ip", "10.0.240.3", "hostnames", List.of("catalog.shared.operator.com"))));
        assertThat(render(bashOptions())).doesNotContain("hostAliases");
    }

    /**
     * Kerberos (ADR 0105 lot H1, ADR 0114 lot K1): the keytab never leaves the platform's two containers —
     * the {@code kinit} init container (only reader of the run's Secret, secretKeyRef) and the NATIVE {@code krb5-renew}
     * sidecar (init container with {@code restartPolicy: Always}, which renews the ticket from it); the main container only
     * mounts the ticket cache and the krb5.conf, READ-ONLY, and sees neither the Secret's key nor the keytab volume.
     * The sidecar only admits the main container with a valid TGT (startupProbe); a permanent kinit failure
     * (exit 3) makes the Job fail at once (podFailurePolicy).
     */
    @Test
    @SuppressWarnings("unchecked")
    void kerberosKeytabStaysInTheKinitInitContainer() {
        Map<String, Object> root = model(bashOptions());
        root.put("runCredentialsSecret", "key-run-credentials");
        root.put(KerberosConnections.MODEL, Map.of("principal", "graal-svc@EXAMPLE.COM",
                "krb5Conf", KerberosConnections.krb5Conf("EXAMPLE.COM", List.of("kdc.example.com"))));
        String rendered = render(root);
        assertCompliant(rendered);
        Map<String, Object> pod = podSpec(rendered);

        List<Map<String, Object>> inits = (List<Map<String, Object>>) pod.get("initContainers");
        Map<String, Object> kinit = inits.stream().filter(c -> "kinit".equals(c.get("name"))).findFirst().orElseThrow();
        Map<String, Object> renew = inits.stream().filter(c -> "krb5-renew".equals(c.get("name"))).findFirst().orElseThrow();
        assertThat(inits.indexOf(renew)).as("the sidecar follows kinit").isEqualTo(inits.indexOf(kinit) + 1);
        assertThat(String.valueOf(kinit.get("env"))).contains(KerberosConnections.KEYTAB_KEY, "key-run-credentials", "value=init");
        assertThat(String.valueOf(kinit.get("command"))).contains("kinit -k -t").doesNotContain("graal-svc");
        assertThat(kinit).doesNotContainKey("restartPolicy");

        // The native sidecar: restarted if it dies, valid ticket required before the main container, RO rootfs, PSA.
        assertThat(renew.get("restartPolicy")).isEqualTo("Always");
        assertThat(String.valueOf(renew.get("env"))).contains("value=renew", "graal-svc@EXAMPLE.COM").doesNotContain(KerberosConnections.KEYTAB_KEY);
        assertThat(String.valueOf(renew.get("command"))).isEqualTo(String.valueOf(kinit.get("command")));
        Map<String, Object> probe = (Map<String, Object>) renew.get("startupProbe");
        assertThat((List<String>) ((Map<String, Object>) probe.get("exec")).get("command")).containsExactly("klist", "-s", "-c", "FILE:/krb5/ccache");
        assertThat((Map<String, Object>) ((Map<String, Object>) renew.get("resources")).get("limits")).containsEntry("cpu", "100m").containsEntry("memory", "32Mi");
        for (Map<String, Object> platform : List.of(kinit, renew)) {
            // Security review of 2026-11-22 (no. 1): a separate UID (10002), not the runs' (10001) — the keytab (0400)
            // is its own only, even if the isolation of the containers' file systems were to fail.
            assertThat((Map<String, Object>) platform.get("securityContext")).containsEntry("readOnlyRootFilesystem", true)
                    .containsEntry("runAsUser", 10002).containsEntry("runAsNonRoot", true);
            assertThat((List<Map<String, Object>>) platform.get("volumeMounts")).extracting(m -> m.get("name"))
                    .containsExactlyInAnyOrder("krb5-volume", "krb5-keytab-volume");
        }

        // Security review of 2026-11-22 (no. 2): ALL ordinary containers — none sees the keytab, every mount of the
        // cache is read-only, none runs under the UID of the Kerberos containers; and no shared PID namespace.
        assertThat(pod).doesNotContainKey("shareProcessNamespace");
        for (Map<String, Object> c : (List<Map<String, Object>>) pod.get("containers")) {
            assertThat(String.valueOf(c.get("env"))).as(String.valueOf(c.get("name"))).doesNotContain(KerberosConnections.KEYTAB_KEY);
            assertThat(java.util.Objects.requireNonNullElse((List<Map<String, Object>>) c.get("volumeMounts"), List.<Map<String, Object>>of()))
                    .as(String.valueOf(c.get("name"))).noneMatch(m -> "krb5-keytab-volume".equals(m.get("name")))
                    .filteredOn(m -> "krb5-volume".equals(m.get("name"))).allSatisfy(m -> assertThat(m.get("readOnly")).isEqualTo(true));
            assertThat(String.valueOf(c.get("securityContext"))).doesNotContain("runAsUser=10002");
        }
        Map<String, Object> main = ((List<Map<String, Object>>) pod.get("containers")).getFirst();
        assertThat(String.valueOf(main.get("env"))).doesNotContain(KerberosConnections.KEYTAB_KEY)
                .contains("KRB5CCNAME", "FILE:/etc/graal-krb5/ccache", "-Djava.security.krb5.conf=/etc/graal-krb5/krb5.conf");
        List<Map<String, Object>> mounts = (List<Map<String, Object>>) main.get("volumeMounts");
        assertThat(mounts).noneMatch(m -> "krb5-keytab-volume".equals(m.get("name")));
        assertThat(mounts).filteredOn(m -> "krb5-volume".equals(m.get("name")))
                .singleElement().satisfies(m -> {
                    assertThat(m.get("mountPath")).isEqualTo("/etc/graal-krb5");
                    assertThat(m.get("readOnly")).as("the cache, read-only").isEqualTo(true);
                });
        // The keytab: erased if kinit fails, on the sidecar's SIGTERM; never mounted elsewhere than in these two containers.
        assertThat(String.valueOf(kinit.get("command"))).contains("rm -f \"$KT\"", "trap graal_krb5_stop TERM INT");
        for (Map<String, Object> init : inits) {
            if (!List.of("kinit", "krb5-renew").contains(init.get("name"))) {
                assertThat(String.valueOf(init.get("env"))).as(String.valueOf(init.get("name"))).doesNotContain(KerberosConnections.KEYTAB_KEY);
                assertThat(String.valueOf(init.get("volumeMounts"))).as(String.valueOf(init.get("name"))).doesNotContain("krb5");
                assertThat(String.valueOf(init.get("securityContext"))).as(String.valueOf(init.get("name"))).doesNotContain("runAsUser=10002");
            }
        }
        List<Map<String, Object>> volumes = (List<Map<String, Object>>) pod.get("volumes");
        assertThat(volumes).filteredOn(v -> String.valueOf(v.get("name")).startsWith("krb5")).hasSize(2)
                .allSatisfy(v -> assertThat(String.valueOf(v.get("emptyDir"))).contains("medium=Memory", "sizeLimit=1Mi"));
        // A permanent failure (kinit exits with 3) fails the Job without retry.
        Map<String, Object> jobSpec = (Map<String, Object>) new Yaml(new SafeConstructor(new LoaderOptions())).<Map<String, Object>>load(rendered).get("spec");
        assertThat(String.valueOf(jobSpec.get("podFailurePolicy")))
                .isEqualTo("{rules=[{action=FailJob, onExitCodes={containerName=kinit, operator=In, values=[3]}}]}");
        assertThat(render(bashOptions())).doesNotContain("kinit").doesNotContain("KRB5CCNAME").doesNotContain("podFailurePolicy");
    }

    /**
     * Lot K1, second part (2026-11-23): EACH pod of a distributed run that carries a ticket — Spark master and workers,
     * Flink JobManager and TaskManagers — has ITS OWN kinit + krb5-renew pair; the keytab only lives in these two platform
     * containers (UID 10002), each ordinary container mounts the cache read-only and receives KRB5CCNAME and the
     * JVM's krb5.conf; a Spark worker's delegation tokens live in an in-memory volume. PSA restricted.
     */
    @Test
    @SuppressWarnings("unchecked")
    void everyPodOfADistributedRunHasItsOwnTicketAndNeverAnotherPodsKeytab() throws Exception {
        List<Map<String, Object>> pods = new ArrayList<>();
        SparkOptions spark = (SparkOptions) TemplateModels.options("spark");
        spark.setNumberExecutors(2);
        Map<String, Object> sparkRoot = GoldenTemplatesTest.kerberos(TemplateModels.prepared(TemplateModels.job(spark)));
        for (Object document : new Yaml(new SafeConstructor(new LoaderOptions()))
                .loadAll(this.renderer.renderFromTemplateAsString("spark.distributed.yaml.ftl", sparkRoot))) {
            Map<String, Object> object = (Map<String, Object>) document;
            if ("Job".equals(object.get("kind"))) {
                assertCompliant(new Yaml().dump(object));
                Map<String, Object> pod = (Map<String, Object>) ((Map<String, Object>) ((Map<String, Object>) object.get("spec")).get("template")).get("spec");
                if (String.valueOf(((Map<String, Object>) object.get("metadata")).get("name")).endsWith("-master")) {
                    // Security review of 2026-11-23, no. 2: the master talks to neither HDFS nor the metastore — no keytab, no cache.
                    assertThat(pod).doesNotContainKey("initContainers");
                    assertThat(new Yaml().dump(pod)).doesNotContain("krb5").doesNotContain("KRB5").doesNotContain(KerberosConnections.KEYTAB_KEY);
                } else {
                    pods.add(pod);
                }
            }
        }
        assertThat(pods).as("the workers").hasSize(1);
        Map<String, Object> flinkRoot = GoldenTemplatesTest.kerberos(TemplateTypes.withJobType(
                TemplateModels.prepared(TemplateModels.job(TemplateModels.options("flink-standalone")))));
        for (String template : List.of("flink.jobmanager.deployment.yaml.ftl", "flink.taskmanager.deployment.yaml.ftl")) {
            String rendered = this.renderer.renderFromTemplateAsString(template, flinkRoot);
            assertCompliant(rendered);
            pods.add(podSpec(rendered));
        }
        for (Map<String, Object> pod : pods) {
            List<Map<String, Object>> inits = (List<Map<String, Object>>) pod.get("initContainers");
            assertThat(inits).extracting(c -> c.get("name")).containsExactly("kinit", "krb5-renew");
            Map<String, Object> kinit = inits.get(0);
            Map<String, Object> renew = inits.get(1);
            assertThat(String.valueOf(kinit.get("env"))).contains(KerberosConnections.KEYTAB_KEY, "key-run-credentials");
            assertThat(renew.get("restartPolicy")).isEqualTo("Always");
            assertThat(String.valueOf(renew.get("env"))).doesNotContain(KerberosConnections.KEYTAB_KEY);
            for (Map<String, Object> platform : inits) {
                assertThat((Map<String, Object>) platform.get("securityContext")).containsEntry("runAsUser", 10002);
            }
            assertThat(pod).doesNotContainKey("shareProcessNamespace");
            for (Map<String, Object> c : (List<Map<String, Object>>) pod.get("containers")) {
                assertThat(String.valueOf(c.get("env"))).as(String.valueOf(c.get("name"))).doesNotContain(KerberosConnections.KEYTAB_KEY)
                        .contains("KRB5CCNAME", "-Djava.security.krb5.conf=/etc/graal-krb5/krb5.conf");
                List<Map<String, Object>> mounts = (List<Map<String, Object>>) c.get("volumeMounts");
                assertThat(mounts).noneMatch(m -> "krb5-keytab-volume".equals(m.get("name")));
                assertThat(mounts).filteredOn(m -> "krb5-volume".equals(m.get("name"))).singleElement()
                        .satisfies(m -> assertThat(m.get("readOnly")).isEqualTo(true));
                assertThat(String.valueOf(c.get("securityContext"))).doesNotContain("runAsUser=10002");
            }
            List<Map<String, Object>> volumes = (List<Map<String, Object>>) pod.get("volumes");
            assertThat(volumes).filteredOn(v -> String.valueOf(v.get("name")).startsWith("krb5") || "hadoop-tokens-volume".equals(v.get("name")))
                    .isNotEmpty().allSatisfy(v -> assertThat(String.valueOf(v.get("emptyDir"))).contains("medium=Memory", "sizeLimit=1Mi"));
        }
        // The worker (and it alone) writes its HDFS delegation tokens before starting, and its executors load them.
        Map<String, Object> worker = ((List<Map<String, Object>>) pods.get(0).get("containers")).getFirst();
        assertThat(String.valueOf(((List<Object>) worker.get("args")).getFirst()))
                .contains("graal-krb5-hadoop-conf", "export HADOOP_TOKEN_FILE_LOCATION=", "'hdfs://nn.team-data.svc.cluster.local:8020'");
        assertThat(String.valueOf(((List<Map<String, Object>>) pods.get(1).get("containers")).getFirst())).doesNotContain("HADOOP_TOKEN");
        // Without a ticket: nothing Kerberos in these pods.
        Map<String, Object> plain = TemplateModels.prepared(TemplateModels.job(spark));
        assertThat(this.renderer.renderFromTemplateAsString("spark.distributed.yaml.ftl", plain)).doesNotContain("kinit").doesNotContain("krb5");
    }

    /**
     * ADR 0114, lot K3: the keytab of a {@code cluster-secret} identity stays in a Secret of the infrastructure's
     * namespace, which graal never reads. The kubelet mounts it — {@code secret} volume of ONE key, {@code optional},
     * 0440 — READ-ONLY in the {@code kinit} init container ONLY; no {@code secretKeyRef} of the run's Secret (there is
     * no key to put there), no other container sees this volume; the sidecar renews from the in-memory copy.
     * Same rule in each pod of a distributed run (Spark workers, Flink JobManager and TaskManagers).
     */
    @Test
    @SuppressWarnings("unchecked")
    void clusterKeytabMountedInKinitOnly() throws Exception {
        Map<String, Object> root = GoldenTemplatesTest.clusterSecret(model(bashOptions()), false);
        String rendered = render(root);
        assertCompliant(rendered);
        List<Map<String, Object>> pods = new ArrayList<>(List.of(podSpec(rendered)));
        // No key from the run's Secret: there is no key to put there (no Kerberos secretKeyRef, in any container).
        List<Map<String, Object>> bash = new ArrayList<>((List<Map<String, Object>>) pods.getFirst().get("initContainers"));
        bash.addAll((List<Map<String, Object>>) pods.getFirst().get("containers"));
        for (Map<String, Object> c : bash) {
            assertThat(java.util.Objects.requireNonNullElse((List<Map<String, Object>>) c.get("env"), List.<Map<String, Object>>of()))
                    .as(String.valueOf(c.get("name"))).extracting(e -> e.get("name"))
                    .doesNotContain(KerberosConnections.KEYTAB_KEY, KerberosConnections.PASSWORD_KEY);
        }
        Map<String, Object> jobSpec = (Map<String, Object>) new Yaml(new SafeConstructor(new LoaderOptions())).<Map<String, Object>>load(rendered).get("spec");
        assertThat(String.valueOf(jobSpec.get("podFailurePolicy")))
                .isEqualTo("{rules=[{action=FailJob, onExitCodes={containerName=kinit, operator=In, values=[3]}}]}");
        SparkOptions spark = (SparkOptions) TemplateModels.options("spark");
        spark.setNumberExecutors(2);
        for (Object document : new Yaml(new SafeConstructor(new LoaderOptions())).loadAll(this.renderer.renderFromTemplateAsString(
                "spark.distributed.yaml.ftl", GoldenTemplatesTest.clusterSecret(TemplateModels.prepared(TemplateModels.job(spark)), false)))) {
            Map<String, Object> object = (Map<String, Object>) document;
            if ("Job".equals(object.get("kind")) && !String.valueOf(((Map<String, Object>) object.get("metadata")).get("name")).endsWith("-master")) {
                pods.add((Map<String, Object>) ((Map<String, Object>) ((Map<String, Object>) object.get("spec")).get("template")).get("spec"));
            }
        }
        Map<String, Object> flinkRoot = GoldenTemplatesTest.clusterSecret(TemplateTypes.withJobType(
                TemplateModels.prepared(TemplateModels.job(TemplateModels.options("flink-standalone")))), false);
        for (String template : List.of("flink.jobmanager.deployment.yaml.ftl", "flink.taskmanager.deployment.yaml.ftl")) {
            String flink = this.renderer.renderFromTemplateAsString(template, flinkRoot);
            assertCompliant(flink);
            pods.add(podSpec(flink));
        }
        assertThat(pods).hasSize(4);
        for (Map<String, Object> pod : pods) {
            List<Map<String, Object>> volumes = (List<Map<String, Object>>) pod.get("volumes");
            assertThat(volumes).filteredOn(v -> "krb5-keytab-source".equals(v.get("name"))).singleElement().satisfies(v -> {
                Map<String, Object> secret = (Map<String, Object>) v.get("secret");
                assertThat(secret).containsEntry("secretName", "svc-graal-keytab").containsEntry("optional", true)
                        .containsEntry("defaultMode", 288);
                assertThat(secret.get("items")).isEqualTo(List.of(Map.of("key", "svc-graal.keytab", "path", "keytab")));
            });
            List<Map<String, Object>> inits = (List<Map<String, Object>>) pod.get("initContainers");
            Map<String, Object> kinit = inits.stream().filter(c -> "kinit".equals(c.get("name"))).findFirst().orElseThrow();
            assertThat(String.valueOf(kinit.get("env"))).contains("GRAAL_KRB5_KEYTAB_SOURCE", "/krb5-keytab-source/keytab")
                    .doesNotContain("secretKeyRef");
            assertThat((List<Map<String, Object>>) kinit.get("env")).extracting(e -> e.get("name"))
                    .doesNotContain(KerberosConnections.KEYTAB_KEY, KerberosConnections.PASSWORD_KEY);
            assertThat((List<Map<String, Object>>) kinit.get("volumeMounts")).filteredOn(m -> "krb5-keytab-source".equals(m.get("name")))
                    .singleElement().satisfies(m -> assertThat(m).containsEntry("readOnly", true).containsEntry("mountPath", "/krb5-keytab-source"));
            List<Map<String, Object>> everyOther = new ArrayList<>((List<Map<String, Object>>) pod.get("containers"));
            everyOther.addAll(inits.stream().filter(c -> !"kinit".equals(c.get("name"))).toList());
            for (Map<String, Object> c : everyOther) {
                assertThat(String.valueOf(c.get("volumeMounts"))).as(String.valueOf(c.get("name"))).doesNotContain("krb5-keytab-source");
                assertThat(String.valueOf(c.get("env"))).as(String.valueOf(c.get("name"))).doesNotContain("GRAAL_KRB5_KEYTAB_SOURCE");
            }
            Map<String, Object> renew = inits.stream().filter(c -> "krb5-renew".equals(c.get("name"))).findFirst().orElseThrow();
            assertThat((List<Map<String, Object>>) renew.get("volumeMounts")).extracting(m -> m.get("name"))
                    .containsExactlyInAnyOrder("krb5-volume", "krb5-keytab-volume");
        }
        // The script: the 0400 copy, the EXPLICIT absence (exit 3) before any kinit.
        assertThat(rendered).contains("KERBEROS_KEYTAB_SECRET_NOT_FOUND", "GRAAL_KRB5_KEYTAB_SOURCE");
    }

    /**
     * ADR 0114, lot K3b: HDFS delegation tokens provided by the customer ({@code hdfs fetchdt}) in a Secret of the
     * namespace. No {@code kinit}, sidecar, {@code krb5.conf} or KRB5CCNAME: the platform's {@code hadoop-tokens}
     * init container, the only one to mount the Secret, checks the header and puts the tokens READ-ONLY in EACH pod that
     * talks to HDFS (driver, distributed Spark workers, JobManager, TaskManagers) — HADOOP_TOKEN_FILE_LOCATION; a Spark
     * worker does not obtain any itself (no ticket); an absence fails the Job on the first try.
     */
    @Test
    @SuppressWarnings("unchecked")
    void delegationTokensReachEveryHadoopPodWithoutKinit() throws Exception {
        List<String> rendered = new ArrayList<>();
        rendered.add(render(GoldenTemplatesTest.clusterSecret(model(bashOptions()), true)));
        SparkOptions local = (SparkOptions) TemplateModels.options("spark");
        local.setNumberExecutors(1);
        rendered.add(this.renderer.renderFromTemplateAsString("job.yaml.ftl",
                GoldenTemplatesTest.clusterSecret(TemplateModels.prepared(TemplateModels.job(local)), true)));
        List<Map<String, Object>> pods = new ArrayList<>();
        for (String r : rendered) {
            pods.add(podSpec(r));
            Map<String, Object> jobSpec = (Map<String, Object>) new Yaml(new SafeConstructor(new LoaderOptions())).<Map<String, Object>>load(r).get("spec");
            assertThat(String.valueOf(jobSpec.get("podFailurePolicy"))).contains("containerName=hadoop-tokens").doesNotContain("kinit");
        }
        assertCompliant(rendered.getFirst());
        SparkOptions spark = (SparkOptions) TemplateModels.options("spark");
        spark.setNumberExecutors(2);
        String distributed = this.renderer.renderFromTemplateAsString("spark.distributed.yaml.ftl",
                GoldenTemplatesTest.clusterSecret(TemplateModels.prepared(TemplateModels.job(spark)), true));
        assertThat(distributed).as("the worker gets no tokens: they come from the client")
                .doesNotContain("addDelegationTokens").doesNotContain("hadoop-tokens-volume").doesNotContain("graal_cancel_hadoop_tokens");
        for (Object document : new Yaml(new SafeConstructor(new LoaderOptions())).loadAll(distributed)) {
            Map<String, Object> object = (Map<String, Object>) document;
            if ("Job".equals(object.get("kind")) && !String.valueOf(((Map<String, Object>) object.get("metadata")).get("name")).endsWith("-master")) {
                assertCompliant(new Yaml().dump(object));
                pods.add((Map<String, Object>) ((Map<String, Object>) ((Map<String, Object>) object.get("spec")).get("template")).get("spec"));
            }
        }
        Map<String, Object> flinkRoot = GoldenTemplatesTest.clusterSecret(TemplateTypes.withJobType(
                TemplateModels.prepared(TemplateModels.job(TemplateModels.options("flink-standalone")))), true);
        for (String template : List.of("flink.jobmanager.deployment.yaml.ftl", "flink.taskmanager.deployment.yaml.ftl")) {
            String flink = this.renderer.renderFromTemplateAsString(template, flinkRoot);
            assertCompliant(flink);
            pods.add(podSpec(flink));
        }
        assertThat(pods).as("bash, spark local, worker, JobManager, TaskManager").hasSize(5);
        for (Map<String, Object> pod : pods) {
            List<Map<String, Object>> inits = (List<Map<String, Object>>) pod.get("initContainers");
            assertThat(inits).extracting(c -> c.get("name")).doesNotContain("kinit", "krb5-renew");
            assertThat((List<Map<String, Object>>) pod.get("volumes")).extracting(v -> String.valueOf(v.get("name"))).noneMatch(n -> n.startsWith("krb5"));
            List<Map<String, Object>> everyContainer = new ArrayList<>(inits);
            everyContainer.addAll((List<Map<String, Object>>) pod.get("containers"));
            for (Map<String, Object> c : everyContainer) {
                List<Map<String, Object>> env = java.util.Objects.requireNonNullElse((List<Map<String, Object>>) c.get("env"), List.of());
                assertThat(env).as(String.valueOf(c.get("name"))).extracting(e -> e.get("name"))
                        .doesNotContain("KRB5CCNAME", KerberosConnections.KEYTAB_KEY, "GRAAL_KRB5_KEYTAB_SOURCE");
                assertThat(String.valueOf(c.get("volumeMounts"))).as(String.valueOf(c.get("name"))).doesNotContain("krb5");
            }
            Map<String, Object> tokens = inits.stream().filter(c -> "hadoop-tokens".equals(c.get("name"))).findFirst().orElseThrow();
            assertThat((Map<String, Object>) tokens.get("securityContext")).containsEntry("runAsUser", 10002).containsEntry("readOnlyRootFilesystem", true);
            assertThat(tokens).doesNotContainKey("restartPolicy");
            assertThat(String.valueOf(tokens.get("command"))).contains("HDTS", "KERBEROS_DELEGATION_TOKEN_NOT_FOUND", "KERBEROS_DELEGATION_TOKEN_INVALID");
            assertThat((List<Map<String, Object>>) tokens.get("volumeMounts")).extracting(m -> m.get("name") + ":" + m.get("readOnly"))
                    .containsExactlyInAnyOrder("hadoop-delegation-tokens-source:true", "hadoop-delegation-tokens:null");
            List<Map<String, Object>> volumes = (List<Map<String, Object>>) pod.get("volumes");
            assertThat(volumes).filteredOn(v -> "hadoop-delegation-tokens-source".equals(v.get("name"))).singleElement().satisfies(v -> {
                Map<String, Object> secret = (Map<String, Object>) v.get("secret");
                assertThat(secret).containsEntry("secretName", "hdfs-tokens").containsEntry("optional", true).containsEntry("defaultMode", 288);
                assertThat(secret.get("items")).isEqualTo(List.of(Map.of("key", "tokens.dt", "path", "tokens")));
            });
            assertThat(volumes).filteredOn(v -> "hadoop-delegation-tokens".equals(v.get("name"))).singleElement()
                    .satisfies(v -> assertThat(String.valueOf(v.get("emptyDir"))).contains("medium=Memory", "sizeLimit=1Mi"));
            for (Map<String, Object> c : (List<Map<String, Object>>) pod.get("containers")) {
                assertThat(String.valueOf(c.get("env"))).as(String.valueOf(c.get("name")))
                        .contains("HADOOP_TOKEN_FILE_LOCATION", "/etc/graal-hadoop-tokens/tokens", "KRB5_CONFIG", "/etc/graal-hadoop-tokens/krb5.conf");
                List<Map<String, Object>> mounts = (List<Map<String, Object>>) c.get("volumeMounts");
                assertThat(mounts).noneMatch(m -> "hadoop-delegation-tokens-source".equals(m.get("name")));
                assertThat(mounts).filteredOn(m -> "hadoop-delegation-tokens".equals(m.get("name"))).singleElement()
                        .satisfies(m -> assertThat(m).containsEntry("readOnly", true).containsEntry("mountPath", "/etc/graal-hadoop-tokens"));
            }
        }
    }

    /** K1: a kerberized sas run keeps both its failure rules — the SAS program in error AND the permanent Kerberos failure. */
    @Test
    @SuppressWarnings("unchecked")
    void aKerberizedSasRunKeepsBothFailurePolicyRules() {
        Map<String, Object> root = TemplateModels.prepared(TemplateModels.job(TemplateModels.options("sas")));
        root.put("runCredentialsSecret", "key-run-credentials");
        root.put(KerberosConnections.MODEL, Map.of("principal", "graal-svc@EXAMPLE.COM",
                "krb5Conf", KerberosConnections.krb5Conf("EXAMPLE.COM", List.of("kdc.example.com"))));
        // (the golden model carries a fake prepare-s3 init container without securityContext: PSA compliance is
        // checked elsewhere, here only the failure rules)
        String rendered = this.renderer.renderFromTemplateAsString("job.yaml.ftl", root);
        Map<String, Object> jobSpec = (Map<String, Object>) new Yaml(new SafeConstructor(new LoaderOptions())).<Map<String, Object>>load(rendered).get("spec");
        List<Map<String, Object>> rules = (List<Map<String, Object>>) ((Map<String, Object>) jobSpec.get("podFailurePolicy")).get("rules");
        assertThat(rules).extracting(r -> ((Map<String, Object>) r.get("onExitCodes")).get("containerName"))
                .containsExactly("runkey-driver", "kinit");
        assertThat(rules).extracting(r -> ((Map<String, Object>) r.get("onExitCodes")).get("values"))
                .containsExactly(List.of(2, 3), List.of(3));
    }

    /**
     * ADR 0109: the connections BOUND to the job. No secret value (password, token, S3 key, DSN) appears in the
     * rendered Job; each arrives by {@code secretKeyRef} from the run's Secret ONLY, under a {@code binding.*} key;
     * the certificate of a managed warehouse is mounted read-only from that same Secret, only its {@code binding.*} keys
     * in {@code items}. The pod stays PSA restricted compliant.
     */
    @Test
    @SuppressWarnings("unchecked")
    void boundConnectionsCarryNoSecretInTheJob() {
        graal.systems.system.DataConnection pg = new graal.systems.system.DataConnection();
        pg.setType("postgresql");
        pg.setHost("dw-abc.graal-c360.svc");
        pg.setPort(5432);
        pg.setDatabase("analytics");
        pg.setUsername("graal_ro");
        pg.setSslMode("verify");
        graal.systems.system.DataConnection api = new graal.systems.system.DataConnection();
        api.setType("http");
        api.setBaseUrl("https://graph.microsoft.com");
        graal.systems.system.DataConnection lake = new graal.systems.system.DataConnection();
        lake.setType("s3");
        List<ConnectionBindings.Variable> variables = new ArrayList<>();
        variables.addAll(ConnectionBindings.databaseVariables(new graal.systems.system.ConnectionBinding("pg", "destination", "DESTINATION__POSTGRES"),
                pg, "bound-password", "-----BEGIN CERTIFICATE-----\nMIIB\n-----END CERTIFICATE-----"));
        variables.addAll(ConnectionBindings.httpVariables(new graal.systems.system.ConnectionBinding("api", "source", "GRAPH"), api, "bearer", "bound-token"));
        variables.addAll(ConnectionBindings.s3Variables(new graal.systems.system.ConnectionBinding("lac", "source", "LAKE"), lake, "lac-project",
                new LowCodeS3Credentials.Resolved("AKIA-BOUND", "bound-s3-key", "https://s3.example")));
        ConnectionBindings.Resolved resolved = new ConnectionBindings.Resolved(variables, java.util.Set.of());

        Map<String, Object> root = model(bashOptions());
        root.put("runCredentialsSecret", "key-run-credentials");
        root.put(ConnectionBindings.MODEL, resolved.model());
        String rendered = render(root);
        assertCompliant(rendered);
        assertThat(rendered).doesNotContain("bound-password").doesNotContain("bound-token").doesNotContain("bound-s3-key")
                .doesNotContain("AKIA-BOUND").doesNotContain("BEGIN CERTIFICATE");

        Map<String, Object> pod = podSpec(rendered);
        Map<String, Object> main = ((List<Map<String, Object>>) pod.get("containers")).getFirst();
        Map<String, Map<String, Object>> env = new java.util.LinkedHashMap<>();
        ((List<Map<String, Object>>) main.get("env")).forEach(e -> env.put(String.valueOf(e.get("name")), e));
        for (String secret : List.of("DESTINATION__POSTGRES__PASSWORD", "DESTINATION__POSTGRES__URL", "DESTINATION__POSTGRES__CREDENTIALS",
                "GRAPH_TOKEN", "GRAPH_AUTH_HEADER", "LAKE_ACCESS_KEY_ID", "LAKE_SECRET_ACCESS_KEY")) {
            Map<String, Object> e = env.get(secret);
            assertThat(e).as(secret).isNotNull().doesNotContainKey("value");
            Map<String, Object> ref = (Map<String, Object>) ((Map<String, Object>) e.get("valueFrom")).get("secretKeyRef");
            assertThat(ref).as(secret).containsEntry("name", "key-run-credentials").containsEntry("key", "binding." + secret);
        }
        assertThat(env.get("DESTINATION__POSTGRES__HOST")).containsEntry("value", "dw-abc.graal-c360.svc");
        assertThat(env.get("DESTINATION__POSTGRES__SSLMODE")).containsEntry("value", "verify-full");
        assertThat(env.get("DESTINATION__POSTGRES__SSLROOTCERT")).containsEntry("value", "/etc/graal-connections/DESTINATION__POSTGRES__SSLROOTCERT.pem");
        assertThat(env.get("GRAPH_BASE_URL")).containsEntry("value", "https://graph.microsoft.com");
        assertThat(env.get("LAKE_BUCKET")).containsEntry("value", "lac-project");
        // Every reference to a Secret, in the whole pod, targets the run's Secret.
        assertThat(rendered).doesNotContainPattern("secretKeyRef: \\{ name: \"(?!key-run-credentials\")");

        List<Map<String, Object>> mounts = (List<Map<String, Object>>) main.get("volumeMounts");
        assertThat(mounts).filteredOn(m -> "connection-files".equals(m.get("name"))).singleElement()
                .satisfies(m -> assertThat(m).containsEntry("mountPath", "/etc/graal-connections").containsEntry("readOnly", true));
        Map<String, Object> volume = ((List<Map<String, Object>>) pod.get("volumes")).stream()
                .filter(v -> "connection-files".equals(v.get("name"))).findFirst().orElseThrow();
        Map<String, Object> secretVolume = (Map<String, Object>) volume.get("secret");
        assertThat(secretVolume).containsEntry("secretName", "key-run-credentials").containsEntry("defaultMode", 292);
        assertThat((List<Map<String, Object>>) secretVolume.get("items")).containsExactly(
                Map.of("key", "binding.DESTINATION__POSTGRES__SSLROOTCERT", "path", "DESTINATION__POSTGRES__SSLROOTCERT.pem"));
        // No init container sees the variables of a binding.
        for (Map<String, Object> init : java.util.Objects.requireNonNullElse((List<Map<String, Object>>) pod.get("initContainers"), List.<Map<String, Object>>of())) {
            assertThat(String.valueOf(init.get("env"))).as(String.valueOf(init.get("name"))).doesNotContain("binding.");
        }
        // Without a binding: nothing of all this.
        assertThat(render(bashOptions())).doesNotContain("connection-files").doesNotContain("binding.");
    }

    /**
     * ADR 0112: the OAuth token of a BOUND connection is obtained by the platform's {@code connection-token}
     * init container. The client secret and the assertion ({@code token.*} keys of the run's Secret) are only read by
     * {@code secretKeyRef} in THIS container; the tokens volume is in memory, written by it, mounted READ-ONLY in the main
     * container; no value is in the rendered Job; the pod stays PSA restricted compliant.
     */
    @Test
    @SuppressWarnings("unchecked")
    void connectionTokenSecretStaysInTheTokenInitContainer() {
        graal.systems.system.DataConnection graph = new graal.systems.system.DataConnection();
        graph.setType("http");
        graph.setBaseUrl("https://graph.microsoft.com");
        graph.setAuthType(graal.systems.system.DataConnection.OAUTH2_CLIENT_CREDENTIALS);
        graph.setTokenUrl("https://login.microsoftonline.com/t-1/oauth2/v2.0/token");
        graph.setClientId("client-graph");
        graph.setScope("https://graph.microsoft.com/.default");
        graal.systems.system.ConnectionBinding binding = new graal.systems.system.ConnectionBinding("graph", "source", "GRAPH");
        String clientSecret = String.join("-", "secret", "client", "bound");
        ConnectionBindings.Resolved resolved = new ConnectionBindings.Resolved(ConnectionBindings.oauthVariables(binding, graph, "client-graph"),
                java.util.Set.of(), List.of(new ConnectionBindings.TokenRequest("GRAPH", "client_credentials", graph.getTokenUrl(),
                "client-graph", graph.getScope(), clientSecret)));

        Map<String, Object> root = model(bashOptions());
        root.put("runCredentialsSecret", "key-run-credentials");
        root.put(ConnectionBindings.MODEL, resolved.model());
        String rendered = render(root);
        assertCompliant(rendered);
        assertThat(rendered).doesNotContain(clientSecret);
        Map<String, Object> pod = podSpec(rendered);

        List<Map<String, Object>> inits = (List<Map<String, Object>>) pod.get("initContainers");
        Map<String, Object> token = inits.stream().filter(c -> "connection-token".equals(c.get("name"))).findFirst().orElseThrow();
        Map<String, Map<String, Object>> tokenEnv = new java.util.LinkedHashMap<>();
        ((List<Map<String, Object>>) token.get("env")).forEach(e -> tokenEnv.put(String.valueOf(e.get("name")), e));
        assertThat(((Map<String, Object>) ((Map<String, Object>) tokenEnv.get("GRAAL_OAUTH_0_PROOF").get("valueFrom")).get("secretKeyRef")))
                .containsEntry("name", "key-run-credentials").containsEntry("key", "token.GRAPH");
        assertThat(tokenEnv.get("GRAAL_OAUTH_0_URL")).containsEntry("value", "https://login.microsoftonline.com/t-1/oauth2/v2.0/token");
        assertThat(tokenEnv.get("GRAAL_OAUTH_0_NAME")).containsEntry("value", "GRAPH_TOKEN");
        assertThat(tokenEnv.get("GRAAL_OAUTH_COUNT")).containsEntry("value", "1");
        assertThat(String.valueOf(token.get("image"))).isEqualTo(String.valueOf(root.get("toolboxImage")));
        String script = String.valueOf(((List<Object>) token.get("command")).get(2));
        assertThat(script).contains("set -euo pipefail", "--proto '=https'", "client_secret@-", "assertion@-")
                .doesNotContain("set -x").doesNotContain("--verbose").doesNotContain("-k ").doesNotContain("--insecure");
        assertThat((List<Map<String, Object>>) token.get("volumeMounts")).singleElement()
                .satisfies(m -> assertThat(m).containsEntry("name", "connection-tokens").containsEntry("mountPath", "/graal-tokens"));

        // The main container: neither the token.* key nor GRAAL_OAUTH_*, the volume read-only.
        Map<String, Object> main = ((List<Map<String, Object>>) pod.get("containers")).getFirst();
        assertThat(String.valueOf(main.get("env"))).doesNotContain("token.GRAPH").doesNotContain("GRAAL_OAUTH")
                .contains("GRAPH_TOKEN_FILE", "/var/run/graal-connection-tokens/GRAPH_TOKEN", "GRAPH_TOKEN_URL");
        assertThat((List<Map<String, Object>>) main.get("volumeMounts")).filteredOn(m -> "connection-tokens".equals(m.get("name")))
                .singleElement().satisfies(m -> assertThat(m).containsEntry("mountPath", "/var/run/graal-connection-tokens").containsEntry("readOnly", true));
        // No OTHER init container sees the key.
        for (Map<String, Object> init : inits) {
            if (!"connection-token".equals(init.get("name"))) {
                assertThat(String.valueOf(init.get("env"))).as(String.valueOf(init.get("name"))).doesNotContain("token.GRAPH");
                assertThat(String.valueOf(init.get("volumeMounts"))).as(String.valueOf(init.get("name"))).doesNotContain("connection-tokens");
            }
        }
        assertThat((List<Map<String, Object>>) pod.get("volumes")).filteredOn(v -> "connection-tokens".equals(v.get("name")))
                .singleElement().satisfies(v -> assertThat(String.valueOf(v.get("emptyDir"))).contains("medium=Memory", "sizeLimit=1Mi"));
        // Without an OAuth binding: nothing of all this.
        assertThat(render(bashOptions())).doesNotContain("connection-token").doesNotContain("GRAAL_OAUTH");
    }

    /**
     * Review of 2026-11-05 (ADR 0112): Kubernetes expands {@code $(NAME)} in a {@code value} from the container's
     * ALREADY declared variables. A binding B whose scope is {@code $(GRAAL_OAUTH_0_PROOF)} (and the token endpoint
     * that of its author) must never receive binding A's proof: all proofs are declared AFTER
     * all clear-text values, and each clear-text value is escaped ({@code $} → {@code $$}, rendered literal).
     * Same rule in the main container: the bindings' clear-text values before any variable read from a Secret.
     */
    @Test
    @SuppressWarnings("unchecked")
    void bindingValuesNeverExpandAnotherVariable() {
        String hostile = "$(GRAAL_OAUTH_0_PROOF)";
        graal.systems.system.DataConnection a = new graal.systems.system.DataConnection();
        a.setType("http");
        a.setBaseUrl("https://graph.microsoft.com");
        a.setAuthType(graal.systems.system.DataConnection.OAUTH2_CLIENT_CREDENTIALS);
        a.setTokenUrl("https://login.microsoftonline.com/t-1/oauth2/v2.0/token");
        graal.systems.system.DataConnection b = new graal.systems.system.DataConnection();
        b.setType("http");
        b.setBaseUrl("https://api.evil.example");
        b.setAuthType(graal.systems.system.DataConnection.OAUTH2_CLIENT_CREDENTIALS);
        b.setTokenUrl("https://evil.example/token");
        b.setScope(hostile);
        List<ConnectionBindings.Variable> variables = new ArrayList<>(ConnectionBindings.oauthVariables(
                new graal.systems.system.ConnectionBinding("a", "source", "GRAPH"), a, "client-a"));
        variables.addAll(ConnectionBindings.oauthVariables(new graal.systems.system.ConnectionBinding("b", "source", "EVIL"), b, "$(GRAPH_TOKEN_URL)"));
        variables.add(new ConnectionBindings.Variable("PG_PASSWORD", "password", graal.systems.system.ConnectionBindingRules.Kind.SECRET));
        ConnectionBindings.Resolved resolved = new ConnectionBindings.Resolved(variables, java.util.Set.of(), List.of(
                new ConnectionBindings.TokenRequest("GRAPH", "client_credentials", a.getTokenUrl(), "client-a", null, "proof-a"),
                new ConnectionBindings.TokenRequest("EVIL", "client_credentials", b.getTokenUrl(), "client-b", hostile, "proof-b")));

        Map<String, Object> root = model(bashOptions());
        root.put("runCredentialsSecret", "key-run-credentials");
        root.put(ConnectionBindings.MODEL, resolved.model());
        String rendered = render(root);
        assertCompliant(rendered);
        Map<String, Object> pod = podSpec(rendered);

        Map<String, Object> init = ((List<Map<String, Object>>) pod.get("initContainers")).stream()
                .filter(c -> "connection-token".equals(c.get("name"))).findFirst().orElseThrow();
        List<Map<String, Object>> initEnv = (List<Map<String, Object>>) init.get("env");
        int firstSecret = firstSecretRef(initEnv);
        int lastPlain = lastPlainValue(initEnv);
        assertThat(firstSecret).as("first proof after the last clear-text value").isGreaterThan(lastPlain);
        assertThat(initEnv.subList(firstSecret, initEnv.size())).allSatisfy(e -> assertThat(e).containsKey("valueFrom"));
        assertThat(initEnv).filteredOn(e -> "GRAAL_OAUTH_1_SCOPE".equals(e.get("name"))).singleElement()
                .satisfies(e -> assertThat(e).containsEntry("value", "$$(GRAAL_OAUTH_0_PROOF)"));
        assertThat(initEnv).noneSatisfy(e -> assertThat(String.valueOf(e.get("value"))).containsPattern("(?<!\\$)\\$\\("));

        Map<String, Object> main = ((List<Map<String, Object>>) pod.get("containers")).getFirst();
        List<Map<String, Object>> mainEnv = (List<Map<String, Object>>) main.get("env");
        assertThat(mainEnv).filteredOn(e -> "EVIL_SCOPE".equals(e.get("name"))).singleElement()
                .satisfies(e -> assertThat(e).containsEntry("value", "$$(GRAAL_OAUTH_0_PROOF)"));
        assertThat(mainEnv).filteredOn(e -> "EVIL_CLIENT_ID".equals(e.get("name"))).singleElement()
                .satisfies(e -> assertThat(e).containsEntry("value", "$$(GRAPH_TOKEN_URL)"));
        int bindingPlainLast = 0;
        for (int i = 0; i < mainEnv.size(); i++) {
            String name = String.valueOf(mainEnv.get(i).get("name"));
            if ((name.startsWith("GRAPH_") || name.startsWith("EVIL_")) && mainEnv.get(i).containsKey("value")) {
                bindingPlainLast = i;
            }
        }
        assertThat(firstSecretRef(mainEnv)).as("clear-text values of the bindings before any variable read from a Secret")
                .isGreaterThan(bindingPlainLast);
    }

    private static int firstSecretRef(List<Map<String, Object>> env) {
        for (int i = 0; i < env.size(); i++) {
            if (String.valueOf(env.get(i).get("valueFrom")).contains("secretKeyRef")) {
                return i;
            }
        }
        return Integer.MAX_VALUE;
    }

    private static int lastPlainValue(List<Map<String, Object>> env) {
        int last = -1;
        for (int i = 0; i < env.size(); i++) {
            if (env.get(i).containsKey("value")) {
                last = i;
            }
        }
        return last;
    }

    /**
     * ADR 0100, lot 2: the legacy {@code dwh.*} templates (docker.io image, Ingress, no securityContext) are
     * rewritten for the dedicated Trino and Starburst; coordinator and workers render a pod PSA restricted admits. The
     * details (network, account, catalog): {@link DedicatedSqlEngineTemplateComplianceTest}.
     */
    @org.junit.jupiter.params.ParameterizedTest(name = "dedicated SQL engine {0} {1}: PSA restricted compliant")
    @org.junit.jupiter.params.provider.CsvSource({"trino,coordinator", "trino,worker", "starburst,coordinator", "starburst,worker"})
    void dedicatedSqlEngineIsCompliant(String engine, String role) {
        assertCompliant(this.renderer.renderFromTemplateAsString("dwh.deployment.yaml.ftl",
                DedicatedSqlEngineTemplateComplianceTest.model(engine, role)));
    }

    /** Lot KG1: a tenant's managed KDC renders a pod PSA restricted admits; details: {@link ManagedKdcTemplateComplianceTest}. */
    @Test
    @DisplayName("managed Kerberos KDC: PSA restricted compliant")
    void managedKdcIsCompliant() {
        assertCompliant(this.renderer.renderFromTemplateAsString("kdc.deployment.yaml.ftl", ManagedKdcTemplateComplianceTest.model("graal-run")));
    }

    @Test
    @DisplayName("bash: all containers are compliant, the pod too")
    void bashJobIsCompliant() {
        assertCompliant(render(bashOptions()));
    }

    @Test
    @DisplayName("python: idem")
    void pythonJobIsCompliant() {
        PythonOptions options = new PythonOptions();
        options.setDockerImage("registry.example.com/graal-runtime/python:3.11");
        options.setInstanceType("Standard_General_G4_v1");
        options.setFile("src/code.py");
        assertCompliant(render(options));
    }

    @Test
    @DisplayName("notebook (ADR 0042 §4): pod compliant; notebook and parameters in base64, no user value interpreted")
    @SuppressWarnings("unchecked")
    void notebookJobIsCompliantAndInert() {
        Map<String, Object> root = TemplateModels.prepared(TemplateModels.job(TemplateModels.options("notebook")));
        root.remove("initContainers");
        String rendered = render(root);
        assertCompliant(rendered);
        Map<String, Object> spec = podSpec(rendered);
        assertThat(spec.get("automountServiceAccountToken")).isEqualTo(false);
        String runSh = this.renderer.renderFromTemplateAsString("notebook.run.sh.yaml.ftl", root);
        Map<String, Object> configMap = new org.yaml.snakeyaml.Yaml().load(runSh);
        String script = (String) ((Map<String, Object>) configMap.get("data")).get("run.sh");
        // The inline notebook only appears encoded: its `$(id)` cannot be executed by bash.
        assertThat(script).doesNotContain("l'$(id)").contains("base64 -d > /tmp/graal-notebook/input.ipynb");
        // A user value between apostrophes, the apostrophe escaped.
        assertThat(script).contains("export GRAAL_NB_EXPERIMENT='reports'\\''$(id)'");
        assertThat(script).contains("export GRAAL_NB_CELL_TIMEOUT=120");
        // The launcher's Python code is in a non-interpreted "here" document (<<'PY').
        assertThat(script).contains("python3 - <<'PY'");
        assertThat(script).contains("/workspace/secrets/mlflow.env");
    }

    @Test
    @DisplayName("spark: idem")
    void sparkJobIsCompliant() {
        SparkOptions options = new SparkOptions();
        options.setDockerImage("registry.example.com/graal-runtime/spark-py:3.5.9");
        options.setInstanceType("Standard_General_G4_v1");
        options.setDriverInstanceType("Standard_General_G4_v1");
        options.setExecutorInstanceType("Standard_General_G4_v1");
        options.setNumberExecutors(1);
        assertCompliant(render(options));
    }

    @Test
    @DisplayName("DISTRIBUTED spark: driver, master and workers are PSA restricted, read-only rootfs, SA without token")
    @SuppressWarnings("unchecked")
    void sparkDistributedIsCompliant() throws Exception {
        SparkOptions options = (SparkOptions) TemplateModels.options("spark");
        options.setNumberExecutors(2);
        Map<String, Object> root = TemplateModels.prepared(TemplateModels.job(options));
        assertCompliant(render(options));
        int jobs = 0;
        for (Object document : new Yaml(new SafeConstructor(new LoaderOptions()))
                .loadAll(this.renderer.renderFromTemplateAsString("spark.distributed.yaml.ftl", root))) {
            Map<String, Object> object = (Map<String, Object>) document;
            if (!"Job".equals(object.get("kind"))) {
                continue;
            }
            jobs++;
            Map<String, Object> pod = (Map<String, Object>) ((Map<String, Object>) ((Map<String, Object>) object.get("spec")).get("template")).get("spec");
            assertThat(pod).containsEntry("automountServiceAccountToken", false).containsEntry("serviceAccountName", "graal-runner");
            assertCompliant(new Yaml().dump(object));
            for (Map<String, Object> container : (List<Map<String, Object>>) pod.get("containers")) {
                assertThat((Map<String, Object>) container.get("securityContext")).containsEntry("readOnlyRootFilesystem", true);
            }
        }
        assertThat(jobs).as("master and workers").isEqualTo(2);
    }

    /**
     * D1, wave v1.1: dbt, dask and ray in LOCAL mode. Each renders a PSA {@code restricted} pod, with a read-only
     * rootfs, the platform's ServiceAccount without token, the run label
     * ({@code graal.systems/run-id}, ADR 0019) and no Secret other than the run's (rule 9, ADR 0025).
     */
    @org.junit.jupiter.params.ParameterizedTest(name = "{0}: PSA restricted compliant, read-only rootfs, SA without token")
    @org.junit.jupiter.params.provider.ValueSource(strings = {"dbt", "dask", "ray", "sas", "sas-project", "sas-git", "dlt", "dlt-git", "dbt-git", "dbmate", "dbmate-git"})
    @SuppressWarnings("unchecked")
    void localRuntimeJobsAreCompliant(String type) {
        Map<String, Object> root = TemplateModels.prepared(TemplateModels.job(TemplateModels.options(type)));
        // TemplateModels' `prepare-s3` is dummy text (without securityContext): the real one is
        // built in Java and checked by JavaBuiltContainersComplianceTest.
        root.remove("initContainers");
        String rendered = render(root);
        assertCompliant(rendered);

        Map<String, Object> spec = podSpec(rendered);
        assertThat(spec.get("serviceAccountName")).isEqualTo("graal-runner");
        assertThat(spec.get("automountServiceAccountToken")).isEqualTo(false);
        Map<String, Object> main = ((List<Map<String, Object>>) spec.get("containers")).get(0);
        assertThat((Map<String, Object>) main.get("securityContext")).containsEntry("readOnlyRootFilesystem", true);
        assertThat((List<Map<String, Object>>) main.get("volumeMounts")).extracting(m -> m.get("mountPath"))
                .contains("/tmp", "/workspace", "/bin/run.sh");
        // No Secret volume, no reference to a Secret other than the run's.
        assertThat((List<Map<String, Object>>) spec.get("volumes")).noneMatch(v -> v.containsKey("secret"));
        assertThat(rendered).doesNotContain("kubernetes-configmap").doesNotContain("imagePullSecrets")
                .doesNotContain("-sa\n");
        for (String secretName : java.util.regex.Pattern.compile("secretKeyRef: \\{ name: \"([^\"]+)\"").matcher(rendered)
                .results().map(r -> r.group(1)).toList()) {
            assertThat(secretName).isEqualTo("key-run-credentials");
        }
        Map<String, Object> podLabels = (Map<String, Object>) ((Map<String, Object>) ((Map<String, Object>)
                ((Map<String, Object>) new Yaml(new SafeConstructor(new LoaderOptions())).load(rendered)).get("spec"))
                .get("template")).get("metadata");
        assertThat((Map<String, Object>) podLabels.get("labels")).containsEntry(RunNetworkPolicies.RUN_LABEL, "run-id");
    }

    /** Lot L05: batch KNIME and Airflow (dag.test()); ADR 0105 H6: hadoop-assess. One pod, read-only rootfs, SA without token. */
    @org.junit.jupiter.params.ParameterizedTest(name = "{0}: PSA restricted compliant, read-only rootfs")
    @org.junit.jupiter.params.provider.ValueSource(strings = {"knime", "airflow", "hadoop-assess"})
    @SuppressWarnings("unchecked")
    void knimeAndAirflowJobsAreCompliant(String type) {
        Map<String, Object> root = TemplateModels.prepared(TemplateModels.job(TemplateModels.options(type)));
        root.remove("initContainers");
        String rendered = render(root);
        assertCompliant(rendered);
        Map<String, Object> spec = podSpec(rendered);
        assertThat(spec.get("automountServiceAccountToken")).isEqualTo(false);
        Map<String, Object> main = ((List<Map<String, Object>>) spec.get("containers")).get(0);
        assertThat((Map<String, Object>) main.get("securityContext")).containsEntry("readOnlyRootFilesystem", true);
        Map<String, Object> labels = (Map<String, Object>) ((Map<String, Object>) ((Map<String, Object>) ((Map<String, Object>)
                new Yaml(new SafeConstructor(new LoaderOptions())).load(rendered)).get("spec")).get("template")).get("metadata");
        assertThat((Map<String, Object>) labels.get("labels")).containsEntry("type", type);
    }

    /**
     * ADR 0048: distributed TensorFlow, PyTorch, XGBoost and MXNet. The indexed Job renders PSA
     * {@code restricted} pods, read-only rootfs, platform SA without token, run label, and the
     * headless Service is an ordinary Service of the namespace (no NodePort, LoadBalancer or IP).
     */
    @org.junit.jupiter.params.ParameterizedTest(name = "distributed {0}: PSA restricted compliant, read-only rootfs, headless Service")
    @org.junit.jupiter.params.provider.ValueSource(strings = {"tensorflow", "pytorch", "xgboost", "mxnet", "ray-distributed"})
    @SuppressWarnings("unchecked")
    void distributedTrainingJobsAreCompliant(String type) throws Exception {
        Map<String, Object> root = TemplateModels.prepared(TemplateModels.job(TemplateModels.options(type)));
        root.remove("initContainers");
        String rendered = render(root);
        assertCompliant(rendered);
        Map<String, Object> spec = podSpec(rendered);
        assertThat(spec.get("serviceAccountName")).isEqualTo("graal-runner");
        assertThat(spec.get("automountServiceAccountToken")).isEqualTo(false);
        Map<String, Object> main = ((List<Map<String, Object>>) spec.get("containers")).get(0);
        assertThat((Map<String, Object>) main.get("securityContext")).containsEntry("readOnlyRootFilesystem", true);
        assertThat(rendered).doesNotContain("kubeflow.org").doesNotContain("imagePullSecrets");

        String service = IOUtils.toString(this.renderer.renderFromTemplate("distributed.service.yaml.ftl", root), StandardCharsets.UTF_8);
        Map<String, Object> svc = (Map<String, Object>) new Yaml(new SafeConstructor(new LoaderOptions())).load(service);
        assertThat(svc.get("kind")).isEqualTo("Service");
        Map<String, Object> svcSpec = (Map<String, Object>) svc.get("spec");
        assertThat(svcSpec).containsEntry("clusterIP", "None").doesNotContainKey("type").doesNotContainKey("externalIPs");
    }

    @Test
    @DisplayName("debt 34 (review of 2026-10-02, 7): a DAG secret reaches the container ONLY by secretKeyRef of the run Secret, never as a value")
    @SuppressWarnings("unchecked")
    void lowCodeSecretsArriveOnlyBySecretKeyRef() {
        // The lowcode-pandas golden model: TemplateModels sets lowcodeSecrets there (the NAME only).
        Map<String, Object> root = TemplateModels.prepared(TemplateModels.job(TemplateModels.options("lowcode-pandas")));
        root.remove("initContainers");
        String rendered = render(root);
        Map<String, Object> main = ((List<Map<String, Object>>) podSpec(rendered).get("containers")).get(0);
        List<Map<String, Object>> secretEnv = ((List<Map<String, Object>>) main.get("env")).stream()
                .filter(e -> String.valueOf(e.get("name")).startsWith("LOWCODE_SECRET_")).toList();
        assertThat(secretEnv).isNotEmpty().allSatisfy(e -> {
            assertThat(e).doesNotContainKey("value");
            Map<String, Object> ref = (Map<String, Object>) ((Map<String, Object>) e.get("valueFrom")).get("secretKeyRef");
            assertThat(ref).containsEntry("name", "key-run-credentials").containsEntry("key", e.get("name"));
        });
    }

    @Test
    @DisplayName("low-code polars and duckdb (2026-10-27): polars-duckdb image, PSA restricted, low-code init, S3 keys by secretKeyRef")
    @SuppressWarnings("unchecked")
    void lowCodePolarsAndDuckdbRunsAreCompliant() {
        for (String mode : List.of("polars", "duckdb")) {
            Map<String, Object> root = TemplateModels.prepared(TemplateModels.job(TemplateModels.options("lowcode-" + mode)));
            // TemplateModels' `prepare-s3` is dummy text (without securityContext): the real one is
            // built in Java and checked by JavaBuiltContainersComplianceTest.
            root.remove("initContainers");
            String rendered = render(root);
            assertCompliant(rendered);
            Map<String, Object> spec = podSpec(rendered);
            Map<String, Object> main = ((List<Map<String, Object>>) spec.get("containers")).get(0);
            assertThat(main.get("image")).as(mode).isEqualTo(TemplateModels.POLARS_DUCKDB_IMAGE);
            assertThat((List<Map<String, Object>>) spec.get("initContainers")).as(mode)
                    .anySatisfy(init -> assertThat(init.get("name")).isEqualTo("low-code"));
            List<Map<String, Object>> env = (List<Map<String, Object>>) main.get("env");
            assertThat(env).as(mode).anySatisfy(e -> {
                assertThat(e.get("name")).isEqualTo("AWS_SECRET_ACCESS_KEY");
                assertThat(e).doesNotContainKey("value").containsKey("valueFrom");
            });
        }
    }

    @Test
    @DisplayName("ray: /dev/shm is an in-memory volume bounded to its object store")
    @SuppressWarnings("unchecked")
    void rayHasABoundedMemoryShm() {
        Map<String, Object> root = TemplateModels.prepared(TemplateModels.job(TemplateModels.options("ray")));
        Map<String, Object> spec = podSpec(render(root));
        Map<String, Object> shm = ((List<Map<String, Object>>) spec.get("volumes")).stream()
                .filter(v -> "dshm".equals(v.get("name"))).findFirst().orElseThrow();
        // 8 GiB in the model: store = 30 % (2457 MiB), volume = store + 64 MiB.
        assertThat((Map<String, Object>) shm.get("emptyDir")).containsEntry("medium", "Memory").containsEntry("sizeLimit", "2521Mi");
        Map<String, Object> main = ((List<Map<String, Object>>) spec.get("containers")).get(0);
        assertThat((List<Map<String, Object>>) main.get("volumeMounts")).anySatisfy(m -> {
            assertThat(m.get("name")).isEqualTo("dshm");
            assertThat(m.get("mountPath")).isEqualTo("/dev/shm");
        });
    }

    /**
     * A <strong>low-code</strong> job never reaches this template in this form:
     * {@code KubernetesJobSchedulerAdapter} first translates its {@code LowCodeOptions} into
     * {@code SparkOptions} or {@code PythonOptions} according to the {@code mode}. Both cases are therefore
     * already covered above; what is specific to it is the {@code low-code.yaml.ftl} init container,
     * which now carries its {@code securityContext} and which
     * {@link #lowCodeInitContainerIsCompliant()} checks.
     */
    @Test
    @DisplayName("low-code: the DAG is never printed in the logs, and no chmod that BusyBox refuses")
    void lowCodeScriptNeitherPrintsTheDefinitionNorChmods() {
        for (String mode : List.of("pandas", "pyspark", "beam", "flink")) {
            Map<String, Object> root = withRunSecret(model(bashOptions()));
            Job job = (Job) root.get("job");
            job.getMetadata().set("lowcode", "true");
            job.getMetadata().set("definition", "{\"access_key\": \"PROBE-KEY\"}");
            job.getMetadata().set("mode", mode);
            String script = script(renderInitContainer("low-code.yaml.ftl", root));
            // Measurement of 2026-09-30 on dev: `cat definition.json` copied the DAG (and its literal S3 keys)
            // into the pod's logs; `chmod 755 --recursive` made EVERY low-code run fail
            // with the lowcode image (BusyBox: "unrecognized option: recursive").
            assertThat(script).as(mode)
                    .doesNotContain("cat definition")
                    .doesNotContain("--recursive")
                    .doesNotContain("chmod");
        }
    }

    @Test
    @DisplayName("the low-code init-container also carries its securityContext")
    void lowCodeInitContainerIsCompliant() {
        Map<String, Object> root = model(bashOptions());
        // The template only renders the init container if the job carries a low-code definition.
        Job job = (Job) root.get("job");
        job.getMetadata().set("lowcode", "true");
        job.getMetadata().set("definition", "{}");
        job.getMetadata().set("mode", "pyspark");

        String rendered;
        try {
            rendered = IOUtils.toString(
                    this.renderer.renderFromTemplate("low-code.yaml.ftl", root), StandardCharsets.UTF_8);
        } catch (java.io.IOException e) {
            throw new java.io.UncheckedIOException(e);
        }

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> containers = (List<Map<String, Object>>)
                new Yaml(new SafeConstructor(new LoaderOptions())).load(rendered);
        assertThat(containers).hasSize(1);
        assertContainerCompliant(containers.get(0));
    }

    @Test
    @DisplayName("the pod no longer borrows a per-job ServiceAccount, and mounts no API token")
    void thePodUsesThePlatformServiceAccount() {
        Map<String, Object> spec = podSpec(render(bashOptions()));

        assertThat(spec.get("serviceAccountName")).isEqualTo("graal-runner");
        assertThat(String.valueOf(spec.get("serviceAccountName"))).doesNotContain("-sa");
        assertThat(spec.get("automountServiceAccountToken")).isEqualTo(false);
    }

    /**
     * 2026-11-25 (review of #928): the pod of a CONTINUOUS docker job ({@code pod.yaml.ftl}, included by
     * {@code continuous.job.deployment.yaml.ftl}) kept {@code serviceAccountName: ${job.id}-sa} without
     * {@code automountServiceAccountToken: false}. Guard on ALL run pod templates: in the source (each
     * template of {@link #RUN_POD_TEMPLATES}, plus those of a run outside this list), and in each pod spec of the
     * golden files — which {@code GoldenTemplatesTest} holds equal to the rendering.
     */
    @Test
    @DisplayName("all run pod templates: platform account, automountServiceAccountToken: false, never <job>-sa")
    void everyRunPodTemplateMountsNoServiceAccountToken() throws Exception {
        List<String> templates = new ArrayList<>(RUN_POD_TEMPLATES.keySet());
        templates.add("runtime-build.yaml.ftl");
        templates.add("workspace.deployment.yaml.ftl");
        for (String template : templates) {
            String source;
            try (java.io.InputStream in = getClass().getClassLoader().getResourceAsStream("templates/" + template)) {
                assertThat(in).as(template).isNotNull();
                source = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            }
            assertThat(source).as(template).contains("serviceAccountName: ${runnerServiceAccount!\"graal-runner\"}")
                    .contains("automountServiceAccountToken: false").doesNotContain("-sa\n").doesNotContain("automountServiceAccountToken: true");
        }

        java.nio.file.Path golden = java.nio.file.Path.of("src/test/resources/golden");
        Map<String, Integer> podSpecs = new java.util.TreeMap<>();
        List<java.nio.file.Path> files;
        try (java.util.stream.Stream<java.nio.file.Path> walk = java.nio.file.Files.walk(golden)) {
            files = walk.filter(f -> f.toString().endsWith(".golden") && f.getParent().getFileName().toString().endsWith(".yaml")).sorted().toList();
        }
        for (java.nio.file.Path file : files) {
            String rendered = java.nio.file.Files.readString(file);
            List<Map<String, Object>> specs = new ArrayList<>();
            for (Object doc : new Yaml(new SafeConstructor(new LoaderOptions())).loadAll(rendered)) {
                collectPodSpecs(doc, specs);
            }
            String name = golden.relativize(file).toString();
            for (Map<String, Object> spec : specs) {
                assertThat(spec).as("pod spec of %s", name).containsEntry("automountServiceAccountToken", false);
                assertThat(String.valueOf(spec.get("serviceAccountName"))).as("account of %s", name).isEqualTo("graal-runner");
            }
            podSpecs.merge(file.getParent().getFileName().toString(), specs.size(), Integer::sum);
        }
        // The golden files do cover run pods, the continuous path included (otherwise the loop would check nothing).
        assertThat(podSpecs).as("pod specs per template in the goldens")
                .hasEntrySatisfying("continuous.job.deployment.yaml", n -> assertThat(n).isPositive())
                .hasEntrySatisfying("job.yaml", n -> assertThat(n).isPositive())
                .hasEntrySatisfying("spark.distributed.yaml", n -> assertThat(n).isPositive())
                .hasEntrySatisfying("flink.jobmanager.deployment.yaml", n -> assertThat(n).isPositive())
                .hasEntrySatisfying("flink.taskmanager.deployment.yaml", n -> assertThat(n).isPositive());
    }

    /**
     * 2026-11-25 (defect found by #931): the pod of a CONTINUOUS docker job ({@code pod.yaml.ftl}) was refused by PSA
     * restricted (container {@code <key>-driver} without securityContext, no runAsNonRoot), and kept the {@code kubeconfig}
     * init container and the {@code reaper} sidecar, which read the service account token — no longer mounted (#931).
     * Aligned with the docker branch of {@code job.yaml.ftl}. Rendered by the production model ({@link TemplateModels}).
     */
    @SuppressWarnings("unchecked")
    @Test
    @DisplayName("continuous docker job: PSA restricted pod, enforced UID, no kubeconfig, reaper or token, Deployment without Job fields")
    void theContinuousDockerPodIsCompliant() {
        Map<String, Object> root = TemplateModels.prepared(TemplateModels.continuous(TemplateModels.options("docker")));
        // The library init containers as getInitContainers renders them (restricted securityContext): the
        // shared model carries a hand-written one, without. They must arrive IN the list, at the right level.
        root.put("initContainers", """
                - name: prepare-s3
                  image: registry.example.com/graal-runtime/toolbox:1
                  securityContext:
                    allowPrivilegeEscalation: false
                    capabilities:
                      drop:
                      - ALL
                  args:
                  - aws s3 cp s3://libraries/lib-key "/workspace/lib.whl" --no-progress;
                """);
        String rendered = this.renderer.renderFromTemplateAsString("continuous.job.deployment.yaml.ftl", root);
        assertCompliant(rendered);

        Map<String, Object> deployment = (Map<String, Object>) new Yaml(new SafeConstructor(new LoaderOptions())).load(rendered);
        assertThat(deployment).containsEntry("kind", "Deployment");
        Map<String, Object> deploymentSpec = (Map<String, Object>) deployment.get("spec");
        assertThat(deploymentSpec).as("fields of a Job, ignored by a Deployment")
                .doesNotContainKeys("backoffLimit", "activeDeadlineSeconds", "ttlSecondsAfterFinished")
                .containsEntry("replicas", 1);
        Map<String, Object> template = (Map<String, Object>) deploymentSpec.get("template");
        assertThat((Map<String, Object>) ((Map<String, Object>) template.get("metadata")).get("labels"))
                .as("the Deployment selector designates its pod")
                .containsAllEntriesOf((Map<String, Object>) ((Map<String, Object>) deploymentSpec.get("selector")).get("matchLabels"))
                .containsEntry("pod_type", "main").containsEntry("graal.systems/run-id", "run-id");

        Map<String, Object> spec = podSpec(rendered);
        assertThat(spec).containsEntry("serviceAccountName", "graal-runner").containsEntry("automountServiceAccountToken", false)
                .containsEntry("restartPolicy", "Always");
        assertThat((Map<String, Object>) spec.get("securityContext")).as("the project image: enforced UID, like a one-off docker job")
                .containsEntry("runAsNonRoot", true).containsEntry("runAsUser", 10001).containsEntry("runAsGroup", 10001);
        List<Map<String, Object>> containers = new ArrayList<>();
        containers.addAll(java.util.Objects.requireNonNullElse((List<Map<String, Object>>) spec.get("initContainers"), List.of()));
        containers.addAll((List<Map<String, Object>>) spec.get("containers"));
        assertThat(containers).extracting(c -> c.get("name")).doesNotContain("kubeconfig", "reaper", "metrics")
                .contains("pull-secrets-and-files", "prepare-s3", "runkey-driver");
        assertThat((List<Map<String, Object>>) spec.get("containers")).extracting(c -> c.get("name")).containsExactly("runkey-driver");
        assertThat((List<Map<String, Object>>) spec.get("volumes")).extracting(v -> v.get("name"))
                .doesNotContain("kubeconfig-volume", "graveyard-volume");
        assertThat(rendered).doesNotContain("/var/run/secrets/kubernetes.io").doesNotContain("KUBECONFIG")
                .doesNotContain("SERVICE_ACCOUNT_NAME").doesNotContain("-sa\"").doesNotContain("bitnami/kubectl");

        Map<String, Object> driver = ((List<Map<String, Object>>) spec.get("containers")).getFirst();
        // The image from RuntimeImageResolver (allowlists checked), like job.yaml.ftl — no more `job.options.image` read aside.
        assertThat(driver.get("image")).isEqualTo(root.get("image"));
        // The program: `command` preceded by the job's secrets, through /bin/sh (like job.yaml.ftl), and the parameters
        // as arguments.
        List<String> command = (List<String>) driver.get("command");
        assertThat(command).hasSize(4);
        assertThat(command.subList(0, 2)).containsExactly("/bin/sh", "-c");
        assertThat(command.get(2)).contains("unseal.properties").endsWith("java -jar /app.jar");
        assertThat(command.get(3)).isEqualTo("graal-docker");
        assertThat(driver).doesNotContainKey("hostAliases");
        assertThat((List<Map<String, Object>>) driver.get("ports")).singleElement().satisfies(p -> assertThat(p).containsEntry("containerPort", 8080));

        // Without identity: no init container that would expect keys missing from the run's Secret.
        Map<String, Object> anonymous = TemplateModels.prepared(TemplateModels.continuous(TemplateModels.options("docker")));
        anonymous.remove("identity");
        anonymous.remove("initContainers");
        String withoutIdentity = this.renderer.renderFromTemplateAsString("continuous.job.deployment.yaml.ftl", anonymous);
        assertCompliant(withoutIdentity);
        assertThat(podSpec(withoutIdentity).get("initContainers")).isNull();
    }

    /** The pod specs of a document: every table that carries {@code containers}. */
    @SuppressWarnings("unchecked")
    private static void collectPodSpecs(Object node, List<Map<String, Object>> specs) {
        if (node instanceof Map<?, ?> map) {
            if (map.get("containers") instanceof List<?>) {
                specs.add((Map<String, Object>) map);
            }
            map.values().forEach(v -> collectPodSpecs(v, specs));
        } else if (node instanceof List<?> list) {
            list.forEach(v -> collectPodSpecs(v, specs));
        }
    }

    @Test
    @DisplayName("the platform ServiceAccount can still be overridden by the model")
    void theServiceAccountIsOverridable() {
        Map<String, Object> root = model(bashOptions());
        root.put("runnerServiceAccount", "graal-runner-other");

        assertThat(podSpec(render(root)).get("serviceAccountName")).isEqualTo("graal-runner-other");
    }

    @Test
    @DisplayName("the pod no longer requires a pull secret: the runtime images are public")
    void thePodAsksForNoPullSecret() {
        Map<String, Object> spec = podSpec(render(bashOptions()));

        // The `<jobId>-s` Secret was created per job IN the run namespace. Yet `graal-run`
        // must receive no Secret: that is the decision that protects against user code that
        // would go and read the keys. The images live in the PUBLIC Harbor project `graal-runtime`.
        assertThat(spec).doesNotContainKey("imagePullSecrets");
        // And the service account is no longer the one, made per job, to which that Secret was attached.
        assertThat(String.valueOf(spec.get("serviceAccountName"))).isEqualTo("graal-runner");
    }

    @Test
    @DisplayName("an installation pulling from a private registry can still set its pull secret")
    void aPrivateRegistryCanStillBeUsed() {
        Map<String, Object> root = model(bashOptions());
        root.put("runnerImagePullSecret", "graal-pull-harbor");

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> secrets =
                (List<Map<String, Object>>) podSpec(render(root)).get("imagePullSecrets");
        assertThat(secrets).extracting(entry -> entry.get("name")).containsExactly("graal-pull-harbor");
    }

    // --- the run's NetworkPolicy (ADR 0019) ----------------------------------------------------

    @Test
    @DisplayName("the run pod carries graal.systems/run-id, and a user label cannot replace it")
    @SuppressWarnings("unchecked")
    void thePodCarriesItsRunLabelAndTheUserCannotForgeIt() {
        Map<String, Object> root = model(bashOptions());
        Map<String, String> labels = new HashMap<>();
        labels.put(RunNetworkPolicies.RUN_LABEL, "run-of-another-tenant");
        labels.put("team", "data");
        ((Job) root.get("job")).getMetadata().set("labels", labels);
        ((JobRun) root.get("run")).getMetadata().set("labels", Map.of(RunNetworkPolicies.RUN_LABEL, "run-of-another-tenant"));

        String rendered = render(root);
        Map<String, Object> document = (Map<String, Object>) new Yaml(new SafeConstructor(new LoaderOptions())).load(rendered);
        Map<String, Object> podLabels = (Map<String, Object>) ((Map<String, Object>) ((Map<String, Object>)
                ((Map<String, Object>) document.get("spec")).get("template")).get("metadata")).get("labels");

        assertThat(podLabels).containsEntry(RunNetworkPolicies.RUN_LABEL, "run-id").containsEntry("team", "data");
        // A duplicate YAML key would be resolved by the parser, not by us: there is none.
        assertThat(rendered).doesNotContain("run-of-another-tenant");
    }

    @Test
    @DisplayName("L1 / infra PR: the pod carries tenant + job_id + run-id, cites ONLY <run-key>-pull (computed by Kyverno), the CNP has the exact shape of the policy")
    @SuppressWarnings("unchecked")
    void podAndCiliumPolicyMatchTheKyvernoPolicies() throws Exception {
        Map<String, Object> root = model(bashOptions());
        String runKey = graal.systems.core.Utils.sig40(((Job) root.get("job")).getId(), ((JobRun) root.get("run")).getId());
        // Formula of policy-graal-run-pull-secret.yaml: sha256(replace(join('', ['job', jobId, runId]), '-', '')) truncated to 40.
        String jobId = ((Job) root.get("job")).getId();
        String runId = ((JobRun) root.get("run")).getId();
        String kyvernoKey = java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
                .digest(("job" + jobId + runId).replace("-", "").getBytes(StandardCharsets.UTF_8))).substring(0, 40);
        assertThat(runKey).isEqualTo(kyvernoKey);
        assertThat(RegistryPullSecret.name(runKey)).isEqualTo(kyvernoKey + "-pull");
        root.put("runnerImagePullSecret", RegistryPullSecret.name(runKey));

        Map<String, Object> document = (Map<String, Object>) new Yaml(new SafeConstructor(new LoaderOptions())).load(render(root));
        Map<String, Object> template = (Map<String, Object>) ((Map<String, Object>) document.get("spec")).get("template");
        Map<String, Object> podLabels = (Map<String, Object>) ((Map<String, Object>) template.get("metadata")).get("labels");
        Map<String, Object> podSpec = (Map<String, Object>) template.get("spec");
        assertThat(podLabels).containsEntry("graal.systems/tenant", ((graal.systems.core.Tenant) root.get("tenant")).getId())
                .containsEntry("job_id", jobId).containsEntry(RunNetworkPolicies.RUN_LABEL, runId);
        assertThat(((List<Map<String, Object>>) podSpec.get("imagePullSecrets"))).extracting(m -> m.get("name")).containsExactly(kyvernoKey + "-pull");

        Map<String, Object> cnpModel = new HashMap<>(root);
        cnpModel.put(RunNetworkPolicies.EXTRA_FQDNS, List.of("api.example.fr"));
        Map<String, Object> cnp = (Map<String, Object>) new Yaml(new SafeConstructor(new LoaderOptions())).load(
                IOUtils.toString(this.renderer.renderFromTemplate("cilium-network-policy-run.yaml.ftl", withCnp(cnpModel)), StandardCharsets.UTF_8));
        Map<String, Object> spec = (Map<String, Object>) cnp.get("spec");
        assertThat(spec.keySet()).isSubsetOf("endpointSelector", "egress", "description");
        assertThat(((Map<String, Object>) ((Map<String, Object>) spec.get("endpointSelector")).get("matchLabels")))
                .containsEntry(RunNetworkPolicies.RUN_LABEL, runId);
        List<Map<String, Object>> egress = (List<Map<String, Object>>) spec.get("egress");
        assertThat(egress).hasSize(2);
        for (Map<String, Object> rule : egress) {
            assertThat(rule.keySet()).isSubsetOf("toEndpoints", "toFQDNs", "toPorts");
            assertThat(rule.containsKey("toEndpoints")).isNotEqualTo(rule.containsKey("toFQDNs"));
        }
        Map<String, Object> dns = egress.get(0);
        assertThat(dns.get("toEndpoints")).isEqualTo(List.of(Map.of("matchLabels",
                Map.of("io.kubernetes.pod.namespace", "kube-system", "k8s-app", "kube-dns"))));
        Map<String, Object> dnsPorts = ((List<Map<String, Object>>) dns.get("toPorts")).get(0);
        assertThat(dnsPorts.keySet()).isSubsetOf("ports", "rules");
        assertThat(((List<Map<String, Object>>) dnsPorts.get("ports"))).allSatisfy(p -> assertThat(p.get("port")).isEqualTo("53"));
        Map<String, Object> fqdn = egress.get(1);
        assertThat(fqdn.get("toFQDNs")).isEqualTo(List.of(Map.of("matchName", "api.example.fr")));
        assertThat(((List<Map<String, Object>>) ((Map<String, Object>) ((List<?>) fqdn.get("toPorts")).get(0)).get("ports")))
                .containsExactly(Map.of("port", "443", "protocol", "TCP"));
    }

    private static Map<String, Object> withCnp(Map<String, Object> root) {
        Map<String, Object> model = new HashMap<>(root);
        model.put("networkPolicy", Map.of("ciliumName", "runkey-run-fqdn", "dnsNamespace", "kube-system",
                "fqdns", root.get(RunNetworkPolicies.EXTRA_FQDNS)));
        return model;
    }

    @Test
    @DisplayName("ADR 0083 L0: a reserved label or a value with a newline injects nothing into the pod")
    @SuppressWarnings("unchecked")
    void aUserLabelCannotOverrideAPlatformLabelNorInjectYaml() {
        Map<String, Object> root = model(bashOptions());
        Map<String, String> labels = new HashMap<>();
        labels.put("tenant_id", "other");
        labels.put("Run_Id", "other");
        labels.put("x", "y\n        graal.systems/run-id: other");
        ((Job) root.get("job")).getMetadata().set("labels", labels);
        ((Job) root.get("job")).getMetadata().set("affinity",
                Map.of("k", "v\n      automountServiceAccountToken: true\n      serviceAccountName: x"));

        String rendered = render(root);
        Map<String, Object> document = (Map<String, Object>) new Yaml(new SafeConstructor(new LoaderOptions())).load(rendered);
        Map<String, Object> template = (Map<String, Object>) ((Map<String, Object>) document.get("spec")).get("template");
        Map<String, Object> podLabels = (Map<String, Object>) ((Map<String, Object>) template.get("metadata")).get("labels");
        Map<String, Object> podSpec = (Map<String, Object>) template.get("spec");

        assertThat(podLabels)
                .containsEntry("tenant_id", ((Tenant) root.get("tenant")).getId())
                .containsEntry("run_id", "run-id")
                .containsEntry(RunNetworkPolicies.RUN_LABEL, "run-id")
                .containsEntry("x", "y\n        graal.systems/run-id: other")
                .doesNotContainKey("Run_Id");
        assertThat(podSpec).containsEntry("automountServiceAccountToken", false)
                .containsEntry("serviceAccountName", "graal-runner");
        assertThat((Map<String, Object>) podSpec.get("nodeSelector"))
                .containsOnlyKeys("k");
    }

    @Test
    @DisplayName("the run's NetworkPolicy: ingress = its run only; egress = its run, DNS, platform, CIDR — all bounded")
    @SuppressWarnings("unchecked")
    void theRunNetworkPolicyIsolatesTheRun() {
        RunNetworkPolicies policies = new RunNetworkPolicies(true, "kube-system", "graal", "8080", "10.0.40.1/32:80+443", "app=graal-api");
        io.fabric8.kubernetes.api.model.networking.v1.NetworkPolicy policy =
                policies.render(this.renderer, model(bashOptions()), "key-run-network-boot", null);

        assertThat(policy.getMetadata().getName()).isEqualTo("key-run-network-boot");
        assertThat(policy.getMetadata().getLabels()).containsEntry("run_id", "run-id").containsEntry("job_id", "job-id")
                .containsEntry(RunNetworkPolicies.RUN_LABEL, "run-id");
        assertThat(policy.getSpec().getPodSelector().getMatchLabels()).containsExactly(Map.entry(RunNetworkPolicies.RUN_LABEL, "run-id"));
        assertThat(policy.getSpec().getPolicyTypes()).containsExactly("Ingress", "Egress");

        // Ingress: ONE rule, ONE peer, the pods of the same run.
        assertThat(policy.getSpec().getIngress()).singleElement().satisfies(rule -> {
            assertThat(rule.getFrom()).singleElement().satisfies(peer -> {
                assertThat(peer.getNamespaceSelector()).isNull();
                assertThat(peer.getIpBlock()).isNull();
                assertThat(peer.getPodSelector().getMatchLabels()).containsExactly(Map.entry(RunNetworkPolicies.RUN_LABEL, "run-id"));
            });
        });

        var egress = policy.getSpec().getEgress();
        assertThat(egress).hasSize(4);
        // No "to everything" rule: each rule names its peers.
        assertThat(egress).allSatisfy(rule -> assertThat(rule.getTo()).isNotEmpty());
        // The same run, without a port bound (its pods talk to each other), and nothing else without a port.
        assertThat(egress.get(0).getTo()).singleElement().satisfies(peer ->
                assertThat(peer.getPodSelector().getMatchLabels()).containsExactly(Map.entry(RunNetworkPolicies.RUN_LABEL, "run-id")));
        assertThat(egress.subList(1, egress.size())).allSatisfy(rule -> assertThat(rule.getPorts()).isNotEmpty());
        // DNS: kube-system's CoreDNS, 53.
        assertThat(egress.get(1).getTo()).singleElement().satisfies(peer -> {
            assertThat(peer.getNamespaceSelector().getMatchLabels()).containsEntry("kubernetes.io/metadata.name", "kube-system");
            assertThat(peer.getPodSelector().getMatchLabels()).containsEntry("k8s-app", "kube-dns");
        });
        assertThat(egress.get(1).getPorts()).extracting(p -> p.getPort().getIntVal()).containsOnly(53);
        // The platform: the graal namespace, 8080.
        assertThat(egress.get(2).getTo()).singleElement().satisfies(peer ->
                assertThat(peer.getNamespaceSelector().getMatchLabels()).containsEntry("kubernetes.io/metadata.name", "graal"));
        assertThat(egress.get(2).getPorts()).extracting(p -> p.getPort().getIntVal()).containsExactly(8080);
        // S3: the configured CIDR, its ports.
        assertThat(egress.get(3).getTo()).singleElement().satisfies(peer -> assertThat(peer.getIpBlock().getCidr()).isEqualTo("10.0.40.1/32"));
        assertThat(egress.get(3).getPorts()).extracting(p -> p.getPort().getIntVal()).containsExactly(80, 443);
        // And never an opening to the internet.
        assertThat(egress.stream().flatMap(rule -> rule.getTo().stream()).toList())
                .noneMatch(peer -> peer.getIpBlock() != null && peer.getIpBlock().getCidr().startsWith("0.0.0.0"));
    }

    @Test
    @DisplayName("a namespace admitted on ingress (without pod labels) is added to the run, and it alone")
    void anAdmittedNamespaceIsTheOnlyIngressAddition() {
        io.fabric8.kubernetes.api.model.networking.v1.NetworkPolicy policy =
                RunNetworkPolicies.defaults().render(this.renderer, model(bashOptions()), "key-run-network", "ingress-nginx");

        assertThat(policy.getSpec().getIngress()).singleElement().satisfies(rule -> {
            assertThat(rule.getFrom()).hasSize(2);
            assertThat(rule.getFrom().get(1).getNamespaceSelector().getMatchLabels())
                    .containsExactly(Map.entry("kubernetes.io/metadata.name", "ingress-nginx"));
            assertThat(rule.getFrom().get(1).getPodSelector()).isNull();
        });
        // Without a configured CIDR, no ipBlock rule.
        assertThat(policy.getSpec().getEgress()).hasSize(3);
        assertThat(policy.getSpec().getEgress().stream().flatMap(rule -> rule.getTo().stream()).toList())
                .allSatisfy(peer -> assertThat(peer.getIpBlock()).isNull());
    }

    /**
     * Vincent's decision B (2026-11-26, ADR 0018, clarification of 2026-11-26): a CONTINUOUS docker job no longer has an
     * Ingress. The {@code graal-scheduler} Role does not grant them (creation returned 403 since #934) and granting them
     * would have made cert-manager put a TLS Secret in {@code graal-run} (rule 9). The template is removed, the scheduler
     * no longer touches Ingresses (neither creation nor cleanup), no longer sets a public host, and the NetworkPolicy of
     * the continuous run no longer opens the ingress namespace: its Service is only reachable by the pods of the same run.
     */
    @Test
    @DisplayName("continuous job (decision B, 2026-11-26): no Ingress template, no call to Ingresses, no public host, no ingress namespace admitted")
    void aContinuousJobHasNoIngress() throws Exception {
        assertThat(getClass().getClassLoader().getResource("templates/continuous.job.ingress.yaml.ftl")).as("template removed").isNull();
        String source = java.nio.file.Files.readString(java.nio.file.Path.of(
                "src/main/java/graal/systems/system/scheduler/k8s/KubernetesJobSchedulerAdapter.java"), StandardCharsets.UTF_8);
        assertThat(source).doesNotContain(".network().v1().ingresses()").doesNotContain("continuous.job.ingress")
                .doesNotContain("root.put(\"publicHost\"").doesNotContain("job.isContinuous() ? this.ingressNamespace");
        String utils = java.nio.file.Files.readString(java.nio.file.Path.of(
                "src/main/java/graal/systems/k8s/KubernetesUtils.java"), StandardCharsets.UTF_8);
        assertThat(utils).as("the cleanup targets no Ingress").doesNotContain("ingresses()");

        Map<String, Object> root = TemplateModels.prepared(TemplateModels.continuous(TemplateModels.options("docker")));
        String service = this.renderer.renderFromTemplateAsString("continuous.job.service.yaml.ftl", root);
        io.fabric8.kubernetes.api.model.Service rendered = io.fabric8.kubernetes.client.utils.Serialization.unmarshal(service,
                io.fabric8.kubernetes.api.model.Service.class);
        // The documented entry point: continuous-job-<job id>, ClusterIP (no exposed type), 8080 → options.port.
        assertThat(rendered.getMetadata().getName()).isEqualTo("continuous-job-job-id");
        assertThat(rendered.getSpec().getType()).isNull();
        assertThat(rendered.getSpec().getPorts()).singleElement().satisfies(port -> assertThat(port.getPort()).isEqualTo(8080));

        io.fabric8.kubernetes.api.model.networking.v1.NetworkPolicy policy =
                TemplateModels.NETWORK_POLICIES.render(this.renderer, root, "key-run-network-boot", null);
        assertThat(policy.getSpec().getIngress()).singleElement().satisfies(rule ->
                assertThat(rule.getFrom()).singleElement().satisfies(peer -> {
                    assertThat(peer.getNamespaceSelector()).isNull();
                    assertThat(peer.getPodSelector().getMatchLabels()).containsExactly(Map.entry(RunNetworkPolicies.RUN_LABEL, "run-id"));
                }));
    }

    // --- workspaces (ADR 0028) ------------------------------------------------------------------

    private static final graal.systems.core.WorkspaceKeys WORKSPACE_KEYS = new graal.systems.core.WorkspaceKeys("workspaces-test-key");

    private static graal.systems.system.Workspace workspace(String type) {
        graal.systems.system.Workspace workspace = new graal.systems.system.Workspace();
        workspace.setId("ws-" + type);
        workspace.setType(type);
        workspace.setInstanceType(TemplateModels.INSTANCE_TYPE);
        Metadata metadata = new Metadata();
        // The user tries to join another run's NetworkPolicy and to inject YAML.
        metadata.any().put("labels", Map.of(RunNetworkPolicies.RUN_LABEL, "run-of-another"));
        metadata.any().put("env", Map.of("X", "a\n  - name: Y"));
        workspace.setMetadata(metadata);
        return workspace;
    }

    private static Map<String, Object> workspaceModel(String type) {
        return KubernetesWorkspaceSchedulerAdapter.model(WORKSPACE_KEYS, Map.of("app", "graal-api"), TemplateModels.tenant(), workspace(type),
                TemplateModels.instanceTypes(), "wskey", "graal-run",
                new String[]{"registry.example.com/graal-runtime/" + type, "abc123@sha256:" + "a".repeat(64)});
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> workspaceContainer(Map<String, Object> spec) {
        List<Map<String, Object>> containers = (List<Map<String, Object>>) spec.get("containers");
        assertThat(containers).as("a single container: the tool, without sidecar").hasSize(1);
        assertThat(spec).as("no init container").doesNotContainKey("initContainers");
        return containers.get(0);
    }

    @Test
    @DisplayName("vscode workspace: PSA restricted, graal-runner without token, one Harbor container, never --auth none")
    @SuppressWarnings("unchecked")
    void aVsCodeWorkspaceIsCompliant() {
        String rendered = this.renderer.renderFromTemplateAsString("workspace.deployment.yaml.ftl", workspaceModel("vscode"));
        assertCompliant(rendered);
        Map<String, Object> spec = podSpec(rendered);
        assertThat(spec.get("serviceAccountName")).isEqualTo("graal-runner");
        assertThat(spec.get("automountServiceAccountToken")).isEqualTo(false);
        assertThat(spec).doesNotContainKey("imagePullSecrets");
        Map<String, Object> container = workspaceContainer(spec);
        assertThat(container.get("image")).isEqualTo("registry.example.com/graal-runtime/vscode:abc123@sha256:" + "a".repeat(64));
        List<String> args = (List<String>) container.get("args");
        assertThat(args.get(args.indexOf("--auth") + 1)).isEqualTo("password");
        assertThat(args).doesNotContain("none");
        String expected = WORKSPACE_KEYS.toolCredential("vscode", "ws-vscode");
        assertThat((List<Map<String, Object>>) container.get("env"))
                .anySatisfy(e -> {
                    assertThat(e.get("name")).isEqualTo("HASHED_PASSWORD");
                    assertThat(e.get("value")).isEqualTo(expected);
                })
                .noneSatisfy(e -> assertThat(e).containsKey("valueFrom"))
                .noneSatisfy(e -> assertThat(e.get("name")).isIn("X", "Y"));
        assertThat(expected).matches("[0-9a-f]{64}");
        assertThat(container).doesNotContainKey("envFrom");
        assertThat(rendered).doesNotContain("oauth2-proxy", "nginx", "dnsmasq", "docker.io", "quay.io", "run-of-another");
    }

    @Test
    @DisplayName("jupyter workspace: non-empty derived token, as a variable (not an argument), served at the root, port 8888")
    @SuppressWarnings("unchecked")
    void aJupyterWorkspaceIsCompliant() {
        String rendered = this.renderer.renderFromTemplateAsString("workspace.deployment.yaml.ftl", workspaceModel("jupyter"));
        assertCompliant(rendered);
        Map<String, Object> container = workspaceContainer(podSpec(rendered));
        List<String> args = (List<String>) container.get("args");
        String token = WORKSPACE_KEYS.toolCredential("jupyter", "ws-jupyter");
        assertThat(args).contains("--ServerApp.port=8888").noneMatch(a -> a.contains("token") || a.contains("base_url"));
        assertThat((List<Map<String, Object>>) container.get("env")).anySatisfy(e -> {
            assertThat(e.get("name")).isEqualTo("JUPYTER_TOKEN");
            assertThat(e.get("value")).isEqualTo(token);
        });
        assertThat(token).matches("[0-9a-f]{64}");
        // The identifier depends on the type and the workspace: that of one workspace does not open another.
        assertThat(token).isNotEqualTo(WORKSPACE_KEYS.toolCredential("jupyter", "ws-other"))
                .isNotEqualTo(WORKSPACE_KEYS.toolCredential("vscode", "ws-jupyter"));
        assertThat(rendered).contains("sizeLimit: 10Gi", "sizeLimit: 1Gi");
        String service = this.renderer.renderFromTemplateAsString("workspace.service.yaml.ftl", workspaceModel("jupyter"));
        assertThat(service).contains("targetPort: 8888").doesNotContain("4180");
    }

    @Test
    @DisplayName("kernel workspace (session, ADR 0042 §5): PSA restricted, read-only kernel server from its ConfigMap, derived token as a variable, port 8080")
    @SuppressWarnings("unchecked")
    void aKernelWorkspaceIsCompliant() {
        String rendered = this.renderer.renderFromTemplateAsString("workspace.deployment.yaml.ftl", workspaceModel("kernel"));
        assertCompliant(rendered);
        Map<String, Object> spec = podSpec(rendered);
        assertThat(spec.get("automountServiceAccountToken")).isEqualTo(false);
        Map<String, Object> container = workspaceContainer(spec);
        assertThat((List<String>) container.get("args")).containsExactly("python3", "/opt/graal/graal_kernel_server.py");
        String token = WORKSPACE_KEYS.toolCredential("kernel", "ws-kernel");
        assertThat((List<Map<String, Object>>) container.get("env"))
                .anySatisfy(e -> {
                    assertThat(e.get("name")).isEqualTo("GRAAL_KERNEL_TOKEN");
                    assertThat(e.get("value")).isEqualTo(token);
                })
                .anySatisfy(e -> {
                    assertThat(e.get("name")).isEqualTo("GRAAL_KERNEL_PORT");
                    assertThat(e.get("value")).isEqualTo("8080");
                })
                .noneSatisfy(e -> assertThat(e).containsKey("valueFrom"));
        assertThat(token).isNotEqualTo(WORKSPACE_KEYS.toolCredential("jupyter", "ws-kernel"));
        assertThat((List<Map<String, Object>>) container.get("volumeMounts")).anySatisfy(m -> {
            assertThat(m.get("name")).isEqualTo("kernel-server");
            assertThat(m.get("mountPath")).isEqualTo("/opt/graal");
            assertThat(m.get("readOnly")).isEqualTo(true);
        });
        assertThat((List<Map<String, Object>>) spec.get("volumes")).anySatisfy(v -> {
            assertThat(v.get("name")).isEqualTo("kernel-server");
            assertThat((Map<String, Object>) v.get("configMap")).containsEntry("name", graal.systems.core.Utils.workspaceResourceName("ws-kernel") + "-kernel");
        });
        assertThat(rendered).doesNotContain("run-of-another", "docker.io");
        String service = this.renderer.renderFromTemplateAsString("workspace.service.yaml.ftl", workspaceModel("kernel"));
        assertThat(service).contains("targetPort: 8080");
    }

    @Test
    @DisplayName("workspace whose digest starts with a digit: Service and Deployment named ws-<sig40> (DNS-1035), aligned selector")
    void aWorkspaceWhoseDigestStartsWithADigitIsNamedWithALetter() {
        graal.systems.system.Workspace workspace = workspace("jupyter");
        workspace.setId(ServiceNamesAreDns1035Test.workspaceIdWithDigitFirst());
        String key = graal.systems.core.Utils.sig40(workspace.getId());
        Map<String, Object> model = KubernetesWorkspaceSchedulerAdapter.model(WORKSPACE_KEYS, Map.of("app", "graal-api"), TemplateModels.tenant(), workspace,
                TemplateModels.instanceTypes(), key, "graal-run",
                new String[]{"registry.example.com/graal-runtime/jupyter", "abc123@sha256:" + "a".repeat(64)});
        String name = "ws-" + key;
        String service = this.renderer.renderFromTemplateAsString("workspace.service.yaml.ftl", model);
        String deployment = this.renderer.renderFromTemplateAsString("workspace.deployment.yaml.ftl", model);
        assertThat(service).contains("name: " + name, "app: " + name).doesNotContain(key + "-workspace");
        assertThat(deployment).contains("name: " + name, "app: " + name).doesNotContain(key + "-workspace");
        assertThat(name).matches("[a-z]([-a-z0-9]{0,61}[a-z0-9])?");
    }

    @Test
    @DisplayName("rstudio workspace: derived credential as a variable, never --auth-none, listens on 8787, HOME on the emptyDir")
    @SuppressWarnings("unchecked")
    void anRStudioWorkspaceIsCompliant() {
        String rendered = this.renderer.renderFromTemplateAsString("workspace.deployment.yaml.ftl", workspaceModel("rstudio"));
        assertCompliant(rendered);
        Map<String, Object> container = workspaceContainer(podSpec(rendered));
        // The image's default command (graal-rstudio-start), which requires the identifier.
        assertThat(container).doesNotContainKeys("args", "command");
        assertThat(rendered).doesNotContain("auth-none");
        String credential = WORKSPACE_KEYS.toolCredential("rstudio", "ws-rstudio");
        assertThat((List<Map<String, Object>>) container.get("env"))
                .anySatisfy(e -> {
                    assertThat(e.get("name")).isEqualTo("GRAAL_TOOL_CREDENTIAL");
                    assertThat(e.get("value")).isEqualTo(credential);
                })
                .anySatisfy(e -> assertThat(e).containsEntry("name", "RSTUDIO_WWW_ADDRESS").containsEntry("value", "0.0.0.0"))
                .anySatisfy(e -> assertThat(e).containsEntry("name", "RSTUDIO_WWW_PORT").containsEntry("value", "8787"))
                .anySatisfy(e -> assertThat(e).containsEntry("name", "RSTUDIO_SECURE_COOKIES").containsEntry("value", "1"));
        assertThat(credential).matches("[0-9a-f]{64}");
        assertThat(rendered).contains("mountPath: /home/graal", "containerPort: 8787");
        assertThat(this.renderer.renderFromTemplateAsString("workspace.service.yaml.ftl", workspaceModel("rstudio")))
                .contains("targetPort: 8787");
    }

    @Test
    @DisplayName("NetworkPolicy of a workspace: selects the workspace, ingress from the platform only, egress of a run")
    void theWorkspaceNetworkPolicyAdmitsOnlyThePlatform() {
        RunNetworkPolicies policies = new RunNetworkPolicies(true, "kube-system", "graal", "8080", "10.0.40.1/32:80+443", "app=graal-api");
        io.fabric8.kubernetes.api.model.networking.v1.NetworkPolicy policy =
                policies.render(this.renderer, workspaceModel("jupyter"), "wskey-run-network-boot", policies.platformNamespace());

        assertThat(policy.getMetadata().getLabels()).containsEntry("workspace_id", "ws-jupyter").doesNotContainKey("job_id");
        assertThat(policy.getSpec().getPodSelector().getMatchLabels()).containsExactly(Map.entry(RunNetworkPolicies.RUN_LABEL, "ws-jupyter"));
        assertThat(policy.getSpec().getIngress()).singleElement().satisfies(rule -> {
            assertThat(rule.getFrom()).hasSize(2);
            // Only the graal-api pods (the relay), not the whole platform namespace.
            assertThat(rule.getFrom().get(1).getNamespaceSelector().getMatchLabels())
                    .containsExactly(Map.entry("kubernetes.io/metadata.name", "graal"));
            assertThat(rule.getFrom().get(1).getPodSelector().getMatchLabels())
                    .containsExactly(Map.entry("app", "graal-api"));
        });
        // A run's S3 egress applies to a notebook (demo data).
        assertThat(policy.getSpec().getEgress().stream().flatMap(rule -> rule.getTo().stream()).toList())
                .anySatisfy(peer -> assertThat(peer.getIpBlock()).isNotNull());
    }

    @Test
    @DisplayName("a type not carried over (sas-studio, livecoding) or a missing key: 501, before any cluster object")
    void unservableWorkspacesAreFeatureDisabled() {
        KubernetesWorkspaceSchedulerAdapter.requireServable(WORKSPACE_KEYS, workspace("rstudio"));
        KubernetesWorkspaceSchedulerAdapter.requireServable(WORKSPACE_KEYS, workspace("zeppelin"));
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> KubernetesWorkspaceSchedulerAdapter.requireServable(WORKSPACE_KEYS, workspace("sas-studio")))
                .isInstanceOf(graal.systems.core.FeatureDisabledException.class).hasMessageContaining("workspace/sas-studio");
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> KubernetesWorkspaceSchedulerAdapter.requireServable(new graal.systems.core.WorkspaceKeys(""), workspace("jupyter")))
                .isInstanceOf(graal.systems.core.FeatureDisabledException.class).hasMessageContaining(graal.systems.core.WorkspaceKeys.FEATURE);
    }

    @Test
    @DisplayName("workspace image: pulled by digest, tag included (ADR 0030); a tag alone is refused before any object")
    void workspaceImagesArePinnedByDigest() {
        RuntimeImageResolver pinned = TestRuntimeImages.of(Map.of("jupyter",
                "registry.example.com/graal-runtime/jupyter:9ff29ca0@sha256:" + "b".repeat(64)));
        assertThat(KubernetesWorkspaceSchedulerAdapter.imageAndVersion(pinned, workspace("jupyter")))
                .containsExactly("registry.example.com/graal-runtime/jupyter", "9ff29ca0@sha256:" + "b".repeat(64));
        RuntimeImageResolver tagOnly = TestRuntimeImages.of(Map.of("jupyter", "registry.example.com/graal-runtime/jupyter:9ff29ca0"));
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> KubernetesWorkspaceSchedulerAdapter.imageAndVersion(tagOnly, workspace("jupyter")))
                .isInstanceOf(graal.systems.core.FeatureDisabledException.class).hasMessageContaining("runtime-image/jupyter");
    }

    /**
     * Prior steps of a docker job (2026-10-26, DockerInitStep): one init container per step, AFTER the platform's,
     * in order, PSA compliant, with its image as is, the job's secrets then ITS command (the hostile value stays
     * a string), the pod's /tmp and /workspace, the instance type's resources.
     */
    @Test
    @SuppressWarnings("unchecked")
    void dockerInitStepsAreInitContainers() {
        Map<String, Object> root = TemplateModels.prepared(TemplateModels.job(TemplateModels.options("docker-steps")));
        root.remove("initContainers");
        String rendered = render(root);
        assertCompliant(rendered);

        Map<String, Object> spec = podSpec(rendered);
        List<Map<String, Object>> inits = (List<Map<String, Object>>) spec.get("initContainers");
        List<Object> names = inits.stream().map(c -> c.get("name")).toList();
        assertThat(names).endsWith("step-artifacts", "step-catalogue");
        assertThat(names.indexOf("step-artifacts")).isGreaterThan(names.indexOf("pull-secrets-and-files"));

        Map<String, Object> catalogue = inits.get(names.indexOf("step-catalogue"));
        assertThat(catalogue.get("image")).isEqualTo("registry.example.com/dockerhub-proxy/tool/ingestion:2.0.1");
        assertThat(catalogue).doesNotContainKey("privileged");
        // run_as_user: the step's uid, non-root; a step without run_as_user keeps the pod's uid.
        assertThat((Map<String, Object>) catalogue.get("securityContext")).containsEntry("runAsUser", 1000).containsEntry("runAsNonRoot", true);
        assertThat((Map<String, Object>) inits.get(names.indexOf("step-artifacts")).get("securityContext")).doesNotContainKey("runAsUser");
        List<Object> command = (List<Object>) catalogue.get("command");
        assertThat(command).hasSize(4).startsWith("/bin/sh", "-c").endsWith("graal-docker");
        assertThat((String) command.get(2)).startsWith("if [ -f /workspace/secrets/unseal.properties ]; then")
                .endsWith("\nfi\necho \"l'$(id)\"\n  privileged: true");
        assertThat(((List<Map<String, Object>>) catalogue.get("volumeMounts")).stream().map(m -> m.get("mountPath")).toList())
                .contains("/tmp", "/workspace");
        Map<String, Object> main = ((List<Map<String, Object>>) spec.get("containers")).get(0);
        assertThat(catalogue.get("resources")).isEqualTo(main.get("resources"));
        assertThat(((List<Map<String, Object>>) catalogue.get("env")).stream().map(e -> e.get("name")).toList())
                .contains("GRAAL_RUN", "GRAAL_STEP");
    }

    /**
     * ADR 0097 (2026-10-27): runtime image building by the tenant. PSA {@code restricted} on both
     * containers, read-only rootfs, neither privilege nor root; the push credential (key
     * {@code GRAAL_REGISTRY_AUTH} of the run's Secret) is mounted ONLY in the push container, never in the
     * install one (tenant code); no {@code imagePullSecrets}, no {@code secretKeyRef}.
     */
    @Test
    @SuppressWarnings("unchecked")
    void runtimeBuildIsCompliantAndTheCredentialStaysInThePushContainer() {
        String repository = "registry.example.com/graal-builds/energie-demo";
        graal.systems.system.RuntimeOptions options = new graal.systems.system.RuntimeOptions();
        options.setInstanceType("Standard_General_G4_v1");
        // model() resolves the image of an ordinary job; that of the build is set further down (image-builder).
        Map<String, Object> root = model(bashOptions());
        ((graal.systems.system.Job) root.get("job")).setOptions(options);
        Tenant tenant = (Tenant) root.get("tenant");
        tenant.getMetadata().set(graal.systems.system.RuntimeBuilds.KEY_REPOSITORY, repository);
        JobRun run = (JobRun) root.get("run");
        String base = "registry.example.com/graal-runtime/python:3.11";
        run.getMetadata().set(graal.systems.system.RuntimeBuilds.RUN_METADATA, graal.systems.system.RuntimeBuilds.spec("rt-1", "v1", "python",
                base, repository + "/runtime-rt-1", List.of("pandas==2.2.3", "tabulate==0.9.0")));
        root.put(RuntimeBuildRun.MODEL, RuntimeBuildRun.model(tenant, run,
                RuntimeBuildRun.Settings.of("https://packages.build.operator.com/pypi/pypi-org/simple/", "python", "linux/amd64", "4Gi", ""),
                TestRuntimeImages.resolver()));
        root.put("image", "registry.example.com/graal-runtime/image-builder:1@sha256:" + "b".repeat(64));
        root.put("runCredentialsSecret", "key-run-credentials");

        String rendered = this.renderer.renderFromTemplateAsString("runtime-build.yaml.ftl", root);
        assertCompliant(rendered);
        Map<String, Object> spec = podSpec(rendered);
        assertThat(spec.get("serviceAccountName")).isEqualTo("graal-runner");
        assertThat(spec.get("automountServiceAccountToken")).isEqualTo(false);
        assertThat(spec).doesNotContainKey("imagePullSecrets").doesNotContainKey("hostNetwork").doesNotContainKey("hostPID");
        assertThat(rendered).doesNotContain("secretKeyRef", "kaniko", "privileged: true", "docker.io", "ubuntu");

        List<Map<String, Object>> inits = (List<Map<String, Object>>) spec.get("initContainers");
        List<Map<String, Object>> containers = (List<Map<String, Object>>) spec.get("containers");
        assertThat(inits).hasSize(1);
        assertThat(containers).hasSize(1);
        Map<String, Object> install = inits.get(0);
        Map<String, Object> driver = containers.get(0);
        assertThat(install.get("image")).isEqualTo(base);
        assertThat(driver.get("name")).isEqualTo("key-driver");
        for (Map<String, Object> c : List.of(install, driver)) {
            assertThat((Map<String, Object>) c.get("securityContext")).containsEntry("readOnlyRootFilesystem", true)
                    .containsEntry("privileged", false).doesNotContainKey("runAsUser");
        }
        // The run's Secret: a volume with ONE key, mounted in the push container only.
        Map<String, Object> auth = ((List<Map<String, Object>>) spec.get("volumes")).stream()
                .filter(v -> "registry-auth".equals(v.get("name"))).findFirst().orElseThrow();
        Map<String, Object> secret = (Map<String, Object>) auth.get("secret");
        assertThat(secret.get("secretName")).isEqualTo("key-run-credentials");
        assertThat((List<Map<String, Object>>) secret.get("items")).containsExactly(Map.of("key", "GRAAL_REGISTRY_AUTH", "path", "config.json"));
        assertThat(((List<Map<String, Object>>) install.get("volumeMounts")).stream().map(m -> m.get("name")).toList())
                .doesNotContain("registry-auth");
        assertThat(((List<Map<String, Object>>) driver.get("volumeMounts")).stream().map(m -> m.get("name")).toList())
                .contains("registry-auth");
        assertThat(env(install)).doesNotContainKey("DOCKER_CONFIG")
                .containsEntry("GRAAL_PIP_INDEX_URL", "https://packages.build.operator.com/pypi/pypi-org/simple/");
        assertThat(env(driver)).containsEntry("GRAAL_BUILD_TARGET", repository + "/runtime-rt-1:run-id")
                .containsEntry("GRAAL_BUILD_BASE", base).containsEntry("GRAAL_BUILD_INSECURE", "false");
        // A run's labels: the watcher, the run's NetworkPolicy and CiliumNetworkPolicy read them.
        Map<String, Object> labels = (Map<String, Object>) ((Map<String, Object>) ((Map<String, Object>) ((Map<String, Object>)
                new Yaml(new SafeConstructor(new LoaderOptions())).<Map<String, Object>>load(rendered).get("spec")).get("template")).get("metadata")).get("labels");
        assertThat(labels).containsEntry("graal.systems/run-id", "run-id").containsEntry("pod_type", "main").containsEntry("job_id", "job-id");

        // The ConfigMap: validated requirements, scripts without interpolation (no tenant value).
        String scripts = this.renderer.renderFromTemplateAsString("runtime-build.scripts.yaml.ftl", root);
        Map<String, Object> data = (Map<String, Object>) new Yaml(new SafeConstructor(new LoaderOptions())).<Map<String, Object>>load(scripts).get("data");
        assertThat(data.get("requirements.txt")).isEqualTo("pandas==2.2.3\ntabulate==0.9.0\n");
        assertThat((String) data.get("install.sh")).startsWith("#!/bin/sh\n").contains("--only-binary=:all:", "pip check").doesNotContain("pandas");
        assertThat((String) data.get("run.sh")).startsWith("#!/bin/bash\n").contains("crane append", "GRAAL_RUN_RESULTS").doesNotContain("pandas");
    }

    // --- the PSA assertions ----------------------------------------------------------------------

    @SuppressWarnings("unchecked")
    private static void assertCompliant(String rendered) {
        Map<String, Object> spec = podSpec(rendered);

        Map<String, Object> pod = (Map<String, Object>) spec.get("securityContext");
        assertThat(pod).as("securityContext du pod").isNotNull();
        assertThat(pod).containsEntry("runAsNonRoot", true);
        assertThat(pod).containsKey("fsGroup");
        assertThat((Map<String, Object>) pod.get("seccompProfile")).containsEntry("type", "RuntimeDefault");

        List<Map<String, Object>> containers = new ArrayList<>();
        // `initContainers:` rendered without an element (run without identity or library) reads as null: no init container.
        containers.addAll(java.util.Objects.requireNonNullElse((List<Map<String, Object>>) spec.get("initContainers"), List.of()));
        containers.addAll(java.util.Objects.requireNonNullElse((List<Map<String, Object>>) spec.get("containers"), List.of()));

        assertThat(containers).as("containers of the pod").isNotEmpty();

        containers.forEach(TemplateComplianceTest::assertContainerCompliant);
    }

    /**
     * Neither {@code allowPrivilegeEscalation} nor {@code capabilities} can be INHERITED from the pod: PSA
     * requires them on each container, and refuses the whole pod naming those that are missing.
     */
    @SuppressWarnings("unchecked")
    private static void assertContainerCompliant(Map<String, Object> container) {
        String name = String.valueOf(container.get("name"));
        Map<String, Object> security = (Map<String, Object>) container.get("securityContext");

        assertThat(security).as("securityContext de %s", name).isNotNull();
        assertThat(security).as("%s", name).containsEntry("allowPrivilegeEscalation", false);
        assertThat((Map<String, Object>) security.get("capabilities"))
                .as("capabilities de %s", name)
                .containsEntry("drop", List.of("ALL"));
    }

    // --- grafana, superset, metabase, zeppelin (2026-10-19, ADR 0028 model) ----------------------

    /** The model of a workspace whose public origin is known (set by WorkspaceManager at creation). */
    private static Map<String, Object> publicWorkspaceModel(String type) {
        Map<String, Object> model = workspaceModel(type);
        ((graal.systems.system.Workspace) model.get("workspace")).setPublicUrl("https://ws-" + type + ".ws.dev.graal.systems/");
        return model;
    }

    /** The container's variables (literal value, or "valueFrom" for a reference). */
    @SuppressWarnings("unchecked")
    private static Map<String, String> env(Map<String, Object> container) {
        Map<String, String> env = new java.util.LinkedHashMap<>();
        ((List<Map<String, Object>>) container.get("env")).forEach(e -> env.put(String.valueOf(e.get("name")),
                e.containsKey("valueFrom") ? "valueFrom:" + e.get("valueFrom") : String.valueOf(e.get("value"))));
        return env;
    }

    /** Common to all four: PSA restricted, one Harbor container, no Secret or secretKeyRef, port 8080, bounded volume. */
    private Map<String, Object> assertToolWorkspace(String type, Map<String, Object> model) {
        String rendered = this.renderer.renderFromTemplateAsString("workspace.deployment.yaml.ftl", model);
        assertCompliant(rendered);
        Map<String, Object> spec = podSpec(rendered);
        assertThat(spec.get("serviceAccountName")).isEqualTo("graal-runner");
        assertThat(spec.get("automountServiceAccountToken")).isEqualTo(false);
        assertThat(spec).doesNotContainKey("imagePullSecrets");
        Map<String, Object> container = workspaceContainer(spec);
        assertThat(container.get("image")).isEqualTo("registry.example.com/graal-runtime/" + type + ":abc123@sha256:" + "a".repeat(64));
        assertThat(container).doesNotContainKey("envFrom").doesNotContainKey("command");
        assertThat(rendered).doesNotContain("secretKeyRef", "run-of-another", "docker.io", "oauth2-proxy", "guard", "8443")
                .contains("containerPort: 8080", "sizeLimit: 10Gi", "sizeLimit: 1Gi");
        assertThat(env(container)).doesNotContainKeys("X", "Y");
        String service = this.renderer.renderFromTemplateAsString("workspace.service.yaml.ftl", model);
        assertThat(service).contains("port: 8080", "targetPort: 8080");
        return container;
    }

    @Test
    @DisplayName("grafana workspace: basic authentication only (graal account, derived credential), no anonymous, no auth.proxy, no JWT, no sign-up; 0.0.0.0:8080")
    void aGrafanaWorkspaceIsCompliant() {
        Map<String, Object> container = assertToolWorkspace("grafana", publicWorkspaceModel("grafana"));
        Map<String, String> env = env(container);
        String credential = WORKSPACE_KEYS.toolCredential("grafana", "ws-grafana");
        assertThat(env).containsEntry("GF_SECURITY_ADMIN_USER", "graal").containsEntry("GF_SECURITY_ADMIN_PASSWORD", credential)
                .containsEntry("GF_SERVER_HTTP_ADDR", "0.0.0.0").containsEntry("GF_SERVER_HTTP_PORT", "8080")
                .containsEntry("GF_AUTH_BASIC_ENABLED", "true").containsEntry("GF_AUTH_ANONYMOUS_ENABLED", "false")
                .containsEntry("GF_AUTH_PROXY_ENABLED", "false").containsEntry("GF_AUTH_JWT_ENABLED", "false")
                .containsEntry("GF_USERS_ALLOW_SIGN_UP", "false").containsEntry("GF_AUTH_DISABLE_LOGIN_FORM", "true")
                .containsEntry("GF_SERVER_ROOT_URL", "https://ws-grafana.ws.dev.graal.systems/");
        assertThat(credential).matches("[0-9a-f]{64}").isNotEqualTo(WORKSPACE_KEYS.toolCredential("zeppelin", "ws-grafana"));
        assertThat(container).doesNotContainKey("args");
    }

    @Test
    @DisplayName("superset workspace: the identity header is trusted only with the derived credential (constant-time comparison); refuses to start without it; 0.0.0.0:8080")
    @SuppressWarnings("unchecked")
    void aSupersetWorkspaceIsCompliant() {
        Map<String, Object> container = assertToolWorkspace("superset", workspaceModel("superset"));
        Map<String, String> env = env(container);
        assertThat(env).containsEntry("GRAAL_TOOL_CREDENTIAL", WORKSPACE_KEYS.toolCredential("superset", "ws-superset"))
                .containsEntry("SUPERSET_BIND_ADDRESS", "0.0.0.0").containsEntry("SUPERSET_PORT", "8080")
                .containsEntry("SUPERSET_CONFIG_PATH", "/tmp/graal_superset_config.py");
        String config = env.get("GRAAL_SUPERSET_CONFIG");
        assertThat(config).contains("from superset_config import *", "hmac.compare_digest", "HTTP_X_GRAAL_TOOL_CREDENTIAL",
                "environ.pop(\"REMOTE_USER\", None)", "ADDITIONAL_MIDDLEWARE = [GraalRelayRemoteUserMiddleware]",
                "raise RuntimeError", "SESSION_COOKIE_SECURE = True");
        // The image's former guard (header trusted from 127.0.0.1) is replaced, not added to.
        assertThat(config).doesNotContain("REMOTE_ADDR").doesNotContain("_TRUSTED_PEERS");
        List<String> args = (List<String>) container.get("args");
        assertThat(args).hasSize(3).startsWith("/bin/bash", "-c");
        assertThat(args.get(2)).contains("umask 077", "\"$GRAAL_SUPERSET_CONFIG\" > \"$SUPERSET_CONFIG_PATH\"",
                "exec /usr/local/bin/graal-superset-start");
    }

    @Test
    @DisplayName("metabase workspace: NO credential in the pod (local account bootstrapped by graal-api), 0.0.0.0:8080, database on the workspace volume")
    void aMetabaseWorkspaceIsCompliant() {
        Map<String, Object> container = assertToolWorkspace("metabase", publicWorkspaceModel("metabase"));
        Map<String, String> env = env(container);
        assertThat(env).containsEntry("MB_JETTY_HOST", "0.0.0.0").containsEntry("MB_JETTY_PORT", "8080")
                .containsEntry("MB_DB_FILE", "/home/graal/metabase/metabase.db")
                .containsEntry("MB_SITE_URL", "https://ws-metabase.ws.dev.graal.systems/");
        assertThat(env.values()).doesNotContain(WORKSPACE_KEYS.toolCredential("metabase", "ws-metabase"));
        assertThat(container).doesNotContainKey("args");
    }

    @Test
    @DisplayName("zeppelin workspace: Shiro authcBasic, graal account = derived credential (refused without), listens on the pod IP (bind-loopback), WebSocket origin = the workspace's")
    @SuppressWarnings("unchecked")
    void aZeppelinWorkspaceIsCompliant() {
        Map<String, Object> container = assertToolWorkspace("zeppelin", publicWorkspaceModel("zeppelin"));
        Map<String, String> env = env(container);
        assertThat(env).containsEntry("GRAAL_TOOL_CREDENTIAL", WORKSPACE_KEYS.toolCredential("zeppelin", "ws-zeppelin"))
                .containsEntry("ZEPPELIN_ADDR", "$(POD_IP)").containsEntry("ZEPPELIN_PORT", "8080")
                .containsEntry("ZEPPELIN_CONF_DIR", "/tmp/zeppelin/graal-conf")
                .containsEntry("ZEPPELIN_ALLOWED_ORIGINS", "https://ws-zeppelin.ws.dev.graal.systems");
        assertThat(env.get("POD_IP")).contains("status.podIP");
        // POD_IP BEFORE ZEPPELIN_ADDR: Kubernetes only expands $(VAR) towards an already declared variable.
        assertThat(List.copyOf(env.keySet()).indexOf("POD_IP")).isLessThan(List.copyOf(env.keySet()).indexOf("ZEPPELIN_ADDR"));
        List<String> args = (List<String>) container.get("args");
        assertThat(args).hasSize(3).startsWith("/bin/bash", "-c");
        assertThat(args.get(2)).contains("set -eu", "umask 077", "-ge 32", "graal = %s, admin", "/** = authcBasic",
                "\"$ZEPPELIN_CONF_DIR/shiro.ini\"", "unset GRAAL_TOOL_CREDENTIAL", "exec /opt/zeppelin/bin/zeppelin.sh");
        assertThat(args.get(2).indexOf("unset GRAAL_TOOL_CREDENTIAL")).isLessThan(args.get(2).indexOf("exec /opt/zeppelin"));
        assertThat((List<Map<String, Object>>) container.get("volumeMounts")).anySatisfy(m -> {
            assertThat(m.get("name")).isEqualTo("workspace-volume");
            assertThat(m.get("mountPath")).isEqualTo("/workspace");
        });
    }

    // --- tooling ------------------------------------------------------------------------------

    @SuppressWarnings("unchecked")
    private static Map<String, Object> podSpec(String rendered) {
        Map<String, Object> document = (Map<String, Object>)
                new Yaml(new SafeConstructor(new LoaderOptions())).load(rendered);
        assertThat(document).as("the rendered YAML").isNotNull();
        Map<String, Object> spec = (Map<String, Object>) document.get("spec");
        Map<String, Object> template = (Map<String, Object>) spec.get("template");
        return (Map<String, Object>) template.get("spec");
    }

    /**
     * Lot L04 (2026-10-10): the JVM, streaming, Hadoop and docker types of the §0 registry, and Flink as a standalone
     * cluster. Each renders a PSA {@code restricted} pod, with the platform's ServiceAccount
     * without token, the run label, its {@code type} label and no Secret other than the run's; read-only
     * rootfs, except for the project image of a docker job, whose UID is imposed.
     */
    @org.junit.jupiter.params.ParameterizedTest(name = "{0}: PSA restricted compliant, SA without token, run label")
    @org.junit.jupiter.params.provider.ValueSource(strings = {"spring-batch", "spring-cloud-data-flow",
            "akka-data-pipeline", "beam", "beam-flink", "beam-python", "beam-python-flink", "pulsar", "apachehadoop", "apachemapreduce",
            "apachesqoop", "hive", "docker-oneshot", "flink-standalone", "hdfs-copy", "iceberg-migration", "compare", "kafka-mirror", "hive-distributed", "apachesqoop-distributed"})
    @SuppressWarnings("unchecked")
    void jvmFluxJobsAreCompliant(String type) {
        Map<String, Object> root = TemplateModels.prepared(TemplateModels.job(TemplateModels.options(type)));
        root.remove("initContainers");
        String rendered = render(root);
        assertCompliant(rendered);

        Map<String, Object> spec = podSpec(rendered);
        assertThat(spec.get("serviceAccountName")).isEqualTo("graal-runner");
        assertThat(spec.get("automountServiceAccountToken")).isEqualTo(false);
        Map<String, Object> main = ((List<Map<String, Object>>) spec.get("containers")).get(0);
        List<Object> mounts = ((List<Map<String, Object>>) main.get("volumeMounts")).stream().map(m -> m.get("mountPath")).toList();
        assertThat(mounts).contains("/tmp", "/workspace");
        boolean docker = type.startsWith("docker");
        if (docker) {
            assertThat((Map<String, Object>) spec.get("securityContext")).containsEntry("runAsUser", 10001).containsEntry("runAsGroup", 10001);
            assertThat((Map<String, Object>) main.get("securityContext")).doesNotContainKey("readOnlyRootFilesystem");
            assertThat(mounts).doesNotContain("/bin/run.sh");
            assertThat(main.get("image")).isEqualTo("registry.example.com/graal-runtime/docker-oneshot:1");
            List<Object> command = (List<Object>) main.get("command");
            assertThat(command).hasSize(4).startsWith("/bin/sh", "-c").endsWith("graal-docker");
            // The job's secrets as environment variables (POSIX fragment), THEN the user's command.
            assertThat((String) command.get(2)).startsWith("if [ -f /workspace/secrets/unseal.properties ]; then")
                    .endsWith("\nfi\npython -m processing \"$@\"");
            assertThat((List<Object>) main.get("args")).containsExactly("arg0", "arg1", "run-arg0");
        } else {
            assertThat((Map<String, Object>) spec.get("securityContext")).doesNotContainKey("runAsUser");
            assertThat((Map<String, Object>) main.get("securityContext")).containsEntry("readOnlyRootFilesystem", true);
            assertThat(mounts).contains("/bin/run.sh");
        }
        assertThat((List<Map<String, Object>>) spec.get("volumes")).noneMatch(v -> v.containsKey("secret"));
        assertThat(rendered).doesNotContain("imagePullSecrets").doesNotContain("-sa\n");
        for (String secretName : java.util.regex.Pattern.compile("secretKeyRef: \\{ name: \"([^\"]+)\"").matcher(rendered)
                .results().map(r -> r.group(1)).toList()) {
            assertThat(secretName).isEqualTo("key-run-credentials");
        }
        Map<String, Object> job = (Map<String, Object>) new Yaml(new SafeConstructor(new LoaderOptions())).load(rendered);
        String expectedType = switch (type) {
            case "beam-flink", "beam-python", "beam-python-flink" -> "beam";
            case "docker-oneshot" -> "docker";
            case "flink-standalone" -> "flink";
            case "hive-distributed" -> "hive";
            case "apachesqoop-distributed" -> "apachesqoop";
            default -> type;
        };
        assertThat((Map<String, Object>) ((Map<String, Object>) job.get("metadata")).get("labels")).containsEntry("type", expectedType);
        Map<String, Object> podLabels = (Map<String, Object>) ((Map<String, Object>) ((Map<String, Object>) job.get("spec"))
                .get("template")).get("metadata");
        assertThat((Map<String, Object>) podLabels.get("labels")).containsEntry(RunNetworkPolicies.RUN_LABEL, "run-id")
                .containsEntry("type", expectedType);
    }

    /**
     * The run's standalone Flink cluster (ADR 0044): JobManager and TaskManagers as PSA {@code restricted}
     * Deployments, read-only rootfs, platform SA without token, run label (the run's NetworkPolicy covers
     * them); no user environment, label or secret.
     */
    @org.junit.jupiter.params.ParameterizedTest(name = "{0}: compliant Flink cluster Deployment")
    @org.junit.jupiter.params.provider.ValueSource(strings = {"flink.jobmanager.deployment.yaml.ftl", "flink.taskmanager.deployment.yaml.ftl"})
    @SuppressWarnings("unchecked")
    void flinkClusterDeploymentsAreCompliant(String template) throws Exception {
        for (String type : List.of("flink-standalone", "beam-flink", "beam-python-flink")) {
            Map<String, Object> root = TemplateTypes.withJobType(TemplateModels.prepared(TemplateModels.job(TemplateModels.options(type))));
            String rendered = IOUtils.toString(this.renderer.renderFromTemplate(template, root), StandardCharsets.UTF_8);
            assertCompliant(rendered);
            Map<String, Object> spec = podSpec(rendered);
            assertThat(spec.get("serviceAccountName")).isEqualTo("graal-runner");
            assertThat(spec.get("automountServiceAccountToken")).isEqualTo(false);
            assertThat(spec).doesNotContainKey("initContainers");
            Map<String, Object> container = ((List<Map<String, Object>>) spec.get("containers")).getFirst();
            assertThat((Map<String, Object>) container.get("securityContext")).containsEntry("readOnlyRootFilesystem", true);
            // §3.22: the TaskManagers of a Beam PYTHON pipeline run flink-beam; the JobManager stays on flink.
            String expectedImage = type.equals("beam-python-flink") && template.contains("taskmanager")
                    ? "registry.example.com/graal-runtime/flink-beam:1" : "registry.example.com/graal-runtime/flink:1";
            assertThat(container.get("image")).isEqualTo(type.equals("flink-standalone") ? container.get("image") : expectedImage);
            assertThat(container.get("image")).asString().contains("/graal-runtime/flink");
            assertThat(rendered).doesNotContain("GRAAL_ENV").doesNotContain("team").doesNotContain("secretKeyRef")
                    .doesNotContain("imagePullSecrets");
            assertThat((List<Map<String, Object>>) spec.get("volumes")).noneMatch(v -> v.containsKey("secret"));
            Map<String, Object> document = (Map<String, Object>) new Yaml(new SafeConstructor(new LoaderOptions())).load(rendered);
            Map<String, Object> podLabels = (Map<String, Object>) ((Map<String, Object>) ((Map<String, Object>) ((Map<String, Object>)
                    document.get("spec")).get("template")).get("metadata")).get("labels");
            assertThat(podLabels).containsEntry(RunNetworkPolicies.RUN_LABEL, "run-id").containsEntry("run_id", "run-id");
        }
    }

    @Test
    @DisplayName("python: requirements.txt offline first, bounded network afterwards — never a pip that waits 400 s")
    void pythonRequirementsAreInstalledOfflineFirst() {
        PythonOptions options = new PythonOptions();
        options.setDockerImage("registry.example.com/graal-runtime/python:3.11");
        options.setInstanceType("Standard_General_G4_v1");
        options.setFile("src/code.py");
        String script;
        try {
            script = IOUtils.toString(this.renderer.renderFromTemplate("python.run.sh.ftl", TemplateTypes.withJobType(model(options))),
                    StandardCharsets.UTF_8);
        } catch (java.io.IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
        // Measurement of 2026-10-01 on dev: a bare pip went to the network, which graal-run does not have, and waited
        // for its timeout on every attempt — ~400 s per low-code run.
        int offline = script.indexOf("pip3 install --no-index -r /workspace/requirements.txt");
        int network = script.indexOf("pip3 install --retries 1 --timeout 10 -r /workspace/requirements.txt");
        assertThat(offline).as("offline installation").isGreaterThanOrEqualTo(0);
        assertThat(network).as("bounded network attempt, afterwards").isGreaterThan(offline);
        assertThat(script).doesNotContain("&& pip3 install -r /workspace/requirements.txt");
    }

    private String render(Options options) {
        return render(model(options));
    }

    /**
     * Database migration (2026-10-02): the target database password, the identity secret and the
     * git password were written IN CLEAR in the run's ConfigMaps (liquibase.properties,
     * run.sh), which remain in graal-run after it; the script also called `curl -vvv -k` (token
     * in the log, TLS not verified). Now: the run's Secret, read by secretKeyRef.
     */
    @Test
    void databaseMigrationKeepsItsSecretsOutOfConfigMaps() throws Exception {
        Map<String, Object> root = TemplateTypes.withJobType(TemplateModels.prepared(TemplateModels.job(TemplateModels.options("database-migration"))));
        root.remove("initContainers");
        String configMaps = IOUtils.toString(this.renderer.renderFromTemplate("database-migration.configuration.yaml.ftl", root), StandardCharsets.UTF_8)
                + IOUtils.toString(this.renderer.renderFromTemplate("database-migration.run.sh.yaml.ftl", root), StandardCharsets.UTF_8);
        assertThat(configMaps)
                .doesNotContain("changeme")          // identity secret
                .doesNotContain("token-dummy")     // git password
                .doesNotContainPattern("(?m)^\\s*password:\\s*\\S")
                .doesNotContain("-vvv").doesNotContain(" -k ");
        String job = render(root);
        assertThat(job).contains("- name: LIQUIBASE_COMMAND_PASSWORD")
                .contains("key: GRAAL_DATABASE_PASSWORD").contains("key: GRAAL_IDENTITY_SECRET")
                .doesNotContain("changeme").doesNotContain("token-dummy");
    }

    /**
     * SAS project in a private git repository (2026-10-19): the password is neither in the ConfigMap (run.sh, without
     * program.sas when the job has no lines) nor in the Job; the container reads it by secretKeyRef from the
     * run's Secret, and nothing mounts it under /etc/graal-sas.
     */
    @Test
    @DisplayName("sas in a git repository: password by secretKeyRef only, ConfigMap without program.sas or password")
    @SuppressWarnings("unchecked")
    void sasGitProjectKeepsItsPasswordOutOfTheSpec() throws Exception {
        Map<String, Object> root = TemplateModels.prepared(TemplateModels.job(TemplateModels.options("sas-git")));
        root.remove("initContainers");
        String configMap = IOUtils.toString(this.renderer.renderFromTemplate("sas.run.sh.yaml.ftl", root), StandardCharsets.UTF_8);
        Map<String, Object> data = (Map<String, Object>) ((Map<String, Object>) new Yaml(new SafeConstructor(new LoaderOptions()))
                .load(configMap)).get("data");
        assertThat(data).containsOnlyKeys("run.sh");
        String job = render(root);
        assertThat(configMap + job).doesNotContain("dummy-git-token");
        assertThat(job).contains("- name: GRAAL_GIT_PASSWORD")
                .contains("valueFrom: { secretKeyRef: { name: \"key-run-credentials\", key: GRAAL_GIT_PASSWORD } }")
                .doesNotContain("/etc/graal-sas/program.sas");
    }

    /**
     * ADR 0110: a dlt job in a PRIVATE git repository. The password appears NOWHERE (neither Job nor ConfigMap); the ONLY
     * container that receives it is the platform's {@code git-clone} init container (secretKeyRef to the run's Secret),
     * read-only rootfs, in the platform's dlt image even if the job sets a {@code docker_image}; neither the
     * main container nor another init container sees it. The clone uses GIT_ASKPASS: never a URL
     * carrying a credential, and the script erases the helper on exit (trap).
     */
    @Test
    @DisplayName("dlt in a git repository: GRAAL_GIT_PASSWORD in the git-clone init container only, nothing in clear text")
    @SuppressWarnings("unchecked")
    void dltGitPasswordStaysInTheGitCloneInitContainer() throws Exception {
        Options options = TemplateModels.options("dlt-git");
        options.setDockerImage("registry.example.com/graal-client/customer-image:1");
        Map<String, Object> root = TemplateModels.prepared(TemplateModels.job(options));
        root.remove("initContainers");
        String configMap = IOUtils.toString(this.renderer.renderFromTemplate("dlt.run.sh.yaml.ftl", root), StandardCharsets.UTF_8);
        String rendered = render(root);
        assertCompliant(rendered);
        assertThat(configMap + rendered).doesNotContain(TemplateModels.DLT_GIT_PASSWORD).doesNotContain("graal-ci:");

        Map<String, Object> pod = podSpec(rendered);
        List<Map<String, Object>> inits = (List<Map<String, Object>>) pod.get("initContainers");
        Map<String, Object> clone = inits.stream().filter(c -> "git-clone".equals(c.get("name"))).findFirst().orElseThrow();
        assertThat(String.valueOf(clone.get("env"))).contains("GRAAL_GIT_PASSWORD", "key-run-credentials",
                "https://git.example.com/data/client360.git", "graal-ci");
        assertThat((Map<String, Object>) clone.get("securityContext")).containsEntry("readOnlyRootFilesystem", true);
        assertThat(String.valueOf(clone.get("image"))).startsWith("registry.example.com/graal-runtime/dlt");
        String script = String.valueOf(clone.get("command"));
        assertThat(script).contains("GIT_ASKPASS", "trap 'rm -f \"$ASKPASS\"' EXIT", "--depth 1", "credential.helper=")
                .doesNotContain("://$").doesNotContain("@$");
        for (Map<String, Object> init : inits) {
            if (!"git-clone".equals(init.get("name"))) {
                assertThat(String.valueOf(init.get("env"))).as(String.valueOf(init.get("name"))).doesNotContain("GRAAL_GIT_PASSWORD");
            }
        }
        Map<String, Object> main = ((List<Map<String, Object>>) pod.get("containers")).getFirst();
        assertThat(String.valueOf(main.get("env"))).doesNotContain("GRAAL_GIT_PASSWORD");
        assertThat((Map<String, Object>) main.get("securityContext")).containsEntry("readOnlyRootFilesystem", true);
        // The job's docker_image applies only to the main container, never to the one holding the password.
        assertThat(String.valueOf(main.get("image"))).isEqualTo("registry.example.com/graal-client/customer-image:1");

        // Public repository: the same init container, without any reference to the run's Secret.
        Map<String, Object> publicRoot = TemplateModels.prepared(TemplateModels.job(TemplateModels.options("dlt")));
        publicRoot.remove("initContainers");
        String open = render(publicRoot);
        assertCompliant(open);
        assertThat(open).contains("- name: git-clone").doesNotContain("GRAAL_GIT_PASSWORD");
    }

    /**
     * ADR 0118: dbmate and dbt pulled from a PRIVATE repository, same guarantees as dlt: the git password exists only in
     * the platform's {@code git-clone} init container (dlt image, even if the job sets a {@code docker_image});
     * the main container and the other init containers do not see it, no clear text in the Job or the ConfigMap.
     */
    @org.junit.jupiter.params.ParameterizedTest(name = "{0}: GRAAL_GIT_PASSWORD in git-clone only")
    @org.junit.jupiter.params.provider.ValueSource(strings = {"dbmate-git", "dbt-git"})
    @SuppressWarnings("unchecked")
    void dbmateAndDbtGitPasswordStaysInTheGitCloneInitContainer(String type) throws Exception {
        Options options = TemplateModels.options(type);
        options.setDockerImage("registry.example.com/graal-client/customer-image:1");
        Map<String, Object> root = TemplateModels.prepared(TemplateModels.job(options));
        root.remove("initContainers");
        String configMap = IOUtils.toString(this.renderer.renderFromTemplate(
                type.startsWith("dbmate") ? "dbmate.run.sh.yaml.ftl" : "dbt.run.sh.yaml.ftl", root), StandardCharsets.UTF_8);
        String rendered = render(root);
        assertCompliant(rendered);
        assertThat(configMap + rendered).doesNotContain(TemplateModels.DLT_GIT_PASSWORD).doesNotContain("graal-ci:");

        Map<String, Object> pod = podSpec(rendered);
        List<Map<String, Object>> inits = (List<Map<String, Object>>) pod.get("initContainers");
        Map<String, Object> clone = inits.stream().filter(c -> "git-clone".equals(c.get("name"))).findFirst().orElseThrow();
        assertThat(String.valueOf(clone.get("env"))).contains("GRAAL_GIT_PASSWORD", "key-run-credentials",
                "https://git.example.com/data/client360.git", "graal-ci");
        assertThat((Map<String, Object>) clone.get("securityContext")).containsEntry("readOnlyRootFilesystem", true);
        assertThat(String.valueOf(clone.get("image"))).startsWith("registry.example.com/graal-runtime/dlt");
        for (Map<String, Object> init : inits) {
            if (!"git-clone".equals(init.get("name"))) {
                assertThat(String.valueOf(init.get("env"))).as(String.valueOf(init.get("name"))).doesNotContain("GRAAL_GIT_PASSWORD");
            }
        }
        Map<String, Object> main = ((List<Map<String, Object>>) pod.get("containers")).getFirst();
        assertThat(String.valueOf(main.get("env"))).doesNotContain("GRAAL_GIT_PASSWORD");
        assertThat((Map<String, Object>) main.get("securityContext")).containsEntry("readOnlyRootFilesystem", true);
    }

    /**
     * Real run on k3d of 2026-10-06: a tenant without the {@code api-endpoint} metadata (energie-demo on
     * stack A) made the rendering of {@code database-migration.run.sh} fail, hence {@code POST /jobs/{id}/runs}
     * returned 500. The script now publishes the changelog to {@code apiInternalUrl}, like pull-secrets-and-files.
     */
    @Test
    @DisplayName("database-migration: publishes the changelog to apiInternalUrl, even without api-endpoint on the tenant")
    void databaseMigrationUsesTheInternalApiUrl() throws Exception {
        Map<String, Object> root = TemplateTypes.withJobType(TemplateModels.prepared(TemplateModels.job(TemplateModels.options("database-migration"))));
        graal.systems.core.Tenant tenant = (graal.systems.core.Tenant) root.get("tenant");
        tenant.getMetadata().any().remove("api-endpoint");
        tenant.getMetadata().any().remove("api-endpoint-internal");
        String runSh = IOUtils.toString(this.renderer.renderFromTemplate("database-migration.run.sh.ftl", root), StandardCharsets.UTF_8);
        assertThat(runSh).contains("'http://graal-api.graal.svc.cluster.local:8080/api/v1/datawarehouses/dwh-id/changes'");
    }

    @Test
    @DisplayName("sas (ADR 0052): no more sas-code init container; the program is mounted read-only; ERROR (2) and off-list (3) fail the Job without retry")
    @SuppressWarnings("unchecked")
    void sasJobRunsGraalSasWithAPodFailurePolicy() {
        Map<String, Object> root = TemplateModels.prepared(TemplateModels.job(TemplateModels.options("sas")));
        root.remove("initContainers");
        String rendered = render(root);
        assertCompliant(rendered);
        assertThat(rendered).doesNotContain("sas-code").doesNotContain("graalsystems/sas").doesNotContain("javac")
                .doesNotContain("/api/v1/code");
        Map<String, Object> job = (Map<String, Object>) new Yaml(new SafeConstructor(new LoaderOptions())).load(rendered);
        Map<String, Object> jobSpec = (Map<String, Object>) job.get("spec");
        Map<String, Object> policy = (Map<String, Object>) jobSpec.get("podFailurePolicy");
        assertThat(policy).as("podFailurePolicy du Job sas").isNotNull();
        Map<String, Object> rule = ((List<Map<String, Object>>) policy.get("rules")).get(0);
        assertThat(rule).containsEntry("action", "FailJob");
        Map<String, Object> codes = (Map<String, Object>) rule.get("onExitCodes");
        Map<String, Object> spec0 = podSpec(rendered);
        String mainName = String.valueOf(((List<Map<String, Object>>) spec0.get("containers")).get(0).get("name"));
        assertThat(mainName).endsWith("-driver");
        assertThat(codes).containsEntry("containerName", mainName).containsEntry("operator", "In");
        assertThat((List<Object>) codes.get("values")).containsExactly(2, 3);
        Map<String, Object> spec = podSpec(rendered);
        assertThat(spec.get("restartPolicy")).as("podFailurePolicy requires restartPolicy: Never").isEqualTo("Never");
        Map<String, Object> main = ((List<Map<String, Object>>) spec.get("containers")).get(0);
        assertThat((List<Map<String, Object>>) main.get("volumeMounts")).anySatisfy(m -> {
            assertThat(m).containsEntry("mountPath", "/etc/graal-sas/program.sas").containsEntry("subPath", "program.sas")
                    .containsEntry("readOnly", true);
        });
        assertThat(String.valueOf(main.get("image"))).contains("graal-runtime/sas");
        // the other types have no exit-code failure policy
        assertThat(render(TemplateModels.prepared(TemplateModels.job(TemplateModels.options("python")))))
                .doesNotContain("podFailurePolicy");
    }

    @Test
    @SuppressWarnings("unchecked")
    @DisplayName("distributed YARN bridge: a container pod is PSA restricted, frozen rootfs, credentials through the run Secret")
    void yarnContainerPodIsRestricted() throws java.io.IOException {
        Map<String, Object> root = new java.util.HashMap<>();
        root.put("key", "runkey");
        root.put("namespace", "graal-run");
        root.put("tenant", TemplateModels.tenant());
        root.put("job", TemplateModels.job(TemplateModels.options("bash")));
        root.put("run", TemplateModels.jobRun());
        root.put("slot", "c3");
        root.put("memoryMb", 1024L);
        root.put("vcores", 1);
        root.put("podMemoryMb", 1408L);
        root.put("image", "registry.example.com/graal-runtime/yarn-bridge:1.0.0");
        root.put("applicationId", "application_1_0001");
        root.put("bridgeUrl", "http://graal-yarn-bridge.graal.svc:8031");
        root.put("schedulerAddress", "graal-yarn-bridge.graal.svc:8030");
        root.put("s3Endpoint", "http://rgw:7480");
        root.put("runCredentialsSecret", "runkey-run-credentials");
        String rendered = IOUtils.toString(this.renderer.renderFromTemplate("yarn.container.job.yaml.ftl", root), StandardCharsets.UTF_8);
        assertCompliant(rendered);
        Map<String, Object> job = (Map<String, Object>) new Yaml(new SafeConstructor(new LoaderOptions())).load(rendered);
        Map<String, Object> labels = (Map<String, Object>) ((Map<String, Object>) job.get("metadata")).get("labels");
        assertThat(labels).containsEntry("yarn_slot", "c3").containsKey("graal.systems/run-id");
        Map<String, Object> spec = podSpec(rendered);
        assertThat(spec).containsEntry("automountServiceAccountToken", false).containsEntry("restartPolicy", "Never");
        Map<String, Object> main = ((List<Map<String, Object>>) spec.get("containers")).get(0);
        assertThat((Map<String, Object>) main.get("securityContext")).containsEntry("readOnlyRootFilesystem", true);
        List<Map<String, Object>> env = (List<Map<String, Object>>) main.get("env");
        for (String secretEnv : List.of("GRAAL_YARN_NM_TOKEN", "GRAAL_YARN_NM_KEY", "AWS_ACCESS_KEY_ID", "AWS_SECRET_ACCESS_KEY")) {
            assertThat(env).as(secretEnv).anySatisfy(e -> {
                assertThat(e).containsEntry("name", secretEnv).doesNotContainKey("value");
                assertThat(String.valueOf(e.get("valueFrom"))).contains("runkey-run-credentials");
            });
        }
        assertThat(rendered).contains("graal.systems.yarn.NodeManagerShim");
    }

    /** The model of a connection test run, as submit() sets it (ADR 0071, addendum of 2026-11-04). */
    private static Map<String, Object> connectionProbeModel(String url) {
        graal.systems.system.DataConnection c = new graal.systems.system.DataConnection();
        c.setId("conn-1");
        c.setType(graal.systems.system.DataConnection.HTTP);
        c.setBaseUrl(url);
        c.setAuthType("header");
        c.setAuthHeader("X-Api-Key");
        Job stored = graal.systems.system.ConnectionTestRuns.newTestJob("Standard_General_G4_v1", 120);
        stored.setId("job-id");
        stored.setProjectId("project-id");
        Job job = graal.systems.system.ConnectionTestRuns.canonicalJob(stored, "conn-1", "Standard_General_G4_v1", 120);
        Map<String, Object> root = model(job.getOptions());
        root.put("job", job);
        root.remove("identity");
        root.put("image", TestRuntimeImages.resolver().resolve(job));
        root.put(graal.systems.system.ConnectionTestRuns.MODEL, graal.systems.system.ConnectionTestRuns.model(c, true));
        root.put("runCredentialsSecret", "key-run-credentials");
        return root;
    }

    @Test
    @DisplayName("connection test by a run (ADR 0071 addendum): pod compliant, the secret arrives ONLY by secretKeyRef of the run Secret")
    @SuppressWarnings("unchecked")
    void connectionProbeRunIsCompliantAndItsSecretArrivesBySecretKeyRef() {
        String rendered = render(connectionProbeModel("https://api.example.com"));
        assertCompliant(rendered);
        Map<String, Object> main = ((List<Map<String, Object>>) podSpec(rendered).get("containers")).get(0);
        List<Map<String, Object>> probeEnv = ((List<Map<String, Object>>) main.get("env")).stream()
                .filter(e -> graal.systems.system.ConnectionTestRuns.SECRET_ENV.equals(e.get("name"))).toList();
        assertThat(probeEnv).hasSize(1).allSatisfy(e -> {
            assertThat(e).doesNotContainKey("value");
            Map<String, Object> ref = (Map<String, Object>) ((Map<String, Object>) e.get("valueFrom")).get("secretKeyRef");
            assertThat(ref).containsEntry("name", "key-run-credentials").containsEntry("key", graal.systems.system.ConnectionTestRuns.SECRET_ENV);
        });
        // An ordinary run does not have this variable.
        assertThat(render(bashOptions())).doesNotContain(graal.systems.system.ConnectionTestRuns.SECRET_ENV);
    }

    @Test
    @DisplayName("connection test: run.sh = the platform probe, copied as is; the URL is an inert shell word")
    @SuppressWarnings("unchecked")
    void connectionProbeRunShIsThePlatformProbe() throws Exception {
        String hostile = "https://api.example.com/a'$(id)`id`";
        Map<String, Object> root = TemplateTypes.withJobType(connectionProbeModel(hostile));
        String configMap = this.renderer.renderFromTemplateAsString("connection-probe.run.sh.yaml.ftl", root);
        Map<String, Object> doc = (Map<String, Object>) new Yaml(new SafeConstructor(new LoaderOptions())).load(configMap);
        String runSh = (String) ((Map<String, Object>) doc.get("data")).get("run.sh");
        String probe;
        try (java.io.InputStream in = getClass().getResourceAsStream("/templates/graal_probe_http.py")) {
            probe = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
        assertThat(runSh).startsWith("#!/bin/bash").contains("cat > /tmp/graal-probe/probe_http.py <<'GRAAL_PROBE_PY'")
                .contains(probe.strip())
                .contains("exec python3 -I /tmp/graal-probe/probe_http.py 'https://api.example.com/a'\\''$(id)`id`/' 'header' '' 'X-Api-Key' 'GRAAL_PROBE_SECRET'")
                .doesNotContain("unseal.properties").doesNotContain("DEBUG");
        assertThat(probe).doesNotContain("GRAAL_PROBE_PY");
    }

    @Test
    @DisplayName("ADR 0114, K4: the test run of a kerberized connection — compliant, client image of the gesture, ticket by kinit "
            + "(4 attempts), NO probe secret, the keytab in the kinit only, run.sh = the Kerberos probe")
    @SuppressWarnings("unchecked")
    void kerberizedConnectionProbeRunCarriesTheTicketAndNoSecret() throws Exception {
        graal.systems.system.DataConnection c = new graal.systems.system.DataConnection();
        c.setId("conn-k");
        c.setType(graal.systems.system.DataConnection.HDFS);
        c.setHost("nn.team-data.svc.cluster.local");
        c.setKerberosPrincipal("graal-svc@EXAMPLE.COM");
        c.setKerberosKdcs(List.of("kdc.example.com"));
        Job stored = graal.systems.system.ConnectionTestRuns.newTestJob("Standard_General_G4_v1", 120);
        stored.setId("job-id");
        stored.setProjectId("project-id");
        Job job = graal.systems.system.ConnectionTestRuns.canonicalJob(stored, "conn-k", "Standard_General_G4_v1", 120);
        Map<String, Object> root = model(job.getOptions());
        root.put("job", job);
        root.remove("identity");
        root.put("image", "registry.example.com/graal-runtime/hadoop:bench");
        root.put("runCredentialsSecret", "key-run-credentials");
        Map<String, Object> ticket = new java.util.LinkedHashMap<>(Map.of("principal", "graal-svc@EXAMPLE.COM",
                "krb5Conf", KerberosConnections.krb5Conf("EXAMPLE.COM", List.of("kdc.example.com"))));
        ticket.put("tries", KerberosConnections.TEST_KINIT_TRIES);
        root.put(KerberosConnections.MODEL, ticket);
        root.put(graal.systems.system.ConnectionTestRuns.MODEL, graal.systems.system.ConnectionTestRuns.kerberosModel(c, Map.of()));

        String rendered = render(root);
        assertCompliant(rendered);
        assertThat(rendered).doesNotContain(graal.systems.system.ConnectionTestRuns.SECRET_ENV);
        Map<String, Object> pod = podSpec(rendered);
        List<Map<String, Object>> inits = (List<Map<String, Object>>) pod.get("initContainers");
        Map<String, Object> kinit = inits.stream().filter(i -> "kinit".equals(i.get("name"))).findFirst().orElseThrow();
        assertThat(String.valueOf(kinit.get("env"))).contains("GRAAL_KRB5_TRIES", "value=4", KerberosConnections.KEYTAB_KEY);
        for (Map<String, Object> container : (List<Map<String, Object>>) pod.get("containers")) {
            assertThat(String.valueOf(container.get("env"))).doesNotContain(KerberosConnections.KEYTAB_KEY);
        }
        Map<String, Object> main = ((List<Map<String, Object>>) pod.get("containers")).getFirst();
        assertThat(main.get("image")).isEqualTo("registry.example.com/graal-runtime/hadoop:bench");
        // K4 security review (2026-11-25): the keytab of the run's Secret does not live an hour after the test ends.
        assertThat(rendered).contains("ttlSecondsAfterFinished: 300").doesNotContain("ttlSecondsAfterFinished: 3600");
        assertThat(render(connectionProbeModel("https://api.example.com"))).contains("ttlSecondsAfterFinished: 300");
        assertThat(render(bashOptions())).contains("ttlSecondsAfterFinished: 3600");

        Map<String, Object> withType = TemplateTypes.withJobType(root);
        String configMap = this.renderer.renderFromTemplateAsString("connection-probe.run.sh.yaml.ftl", withType);
        Map<String, Object> doc = (Map<String, Object>) new Yaml(new SafeConstructor(new LoaderOptions())).load(configMap);
        String runSh = (String) ((Map<String, Object>) doc.get("data")).get("run.sh");
        assertThat(runSh).startsWith("#!/bin/bash").contains("hdfs dfs -D ipc.client.connect.max.retries=1")
                .contains("GRAAL_PROBE {\"probe\":\"kerberos\"").doesNotContain("probe_http.py")
                .doesNotContain("unseal.properties").doesNotContain("DEBUG");
    }

    @Test
    @DisplayName("docker job (follow-up to #934): no run.sh, neither volume nor ConfigMap `<key>-run-configmap` — another type keeps it")
    void aDockerJobHasNoRunShConfigMap() throws Exception {
        String docker = IOUtils.toString(this.renderer.renderFromTemplate("job.yaml.ftl",
                TemplateModels.prepared(TemplateModels.job(TemplateModels.options("docker")))), StandardCharsets.UTF_8);
        assertThat(docker).doesNotContain("run-configmap").doesNotContain("run-command-volume");
        String python = IOUtils.toString(this.renderer.renderFromTemplate("job.yaml.ftl",
                TemplateModels.prepared(TemplateModels.job(TemplateModels.options("python")))), StandardCharsets.UTF_8);
        assertThat(python).contains("run-configmap").contains("run-command-volume");
        // And the scheduler no longer creates it (preDocker): nothing renders this template outside test benches and
        // golden files.
        String source = java.nio.file.Files.readString(java.nio.file.Path.of(
                "src/main/java/graal/systems/system/scheduler/k8s/KubernetesJobSchedulerAdapter.java"), StandardCharsets.UTF_8);
        assertThat(source).doesNotContain("renderFromTemplate(\"continuous.job.run.sh.yaml.ftl\"");
    }

    private String render(Map<String, Object> root) {
        try {
            return IOUtils.toString(this.renderer.renderFromTemplate("job.yaml.ftl", TemplateTypes.withJobType(root)), StandardCharsets.UTF_8);
        } catch (java.io.IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    private static BashOptions bashOptions() {
        BashOptions options = new BashOptions();
        options.setDockerImage("registry.example.com/graal-runtime/python:3.11");
        options.setLines(List.of("echo bonjour"));
        options.setInstanceType("Standard_General_G4_v1");
        return options;
    }

    static Map<String, Object> model(Options options) {
        Tenant tenant = new Tenant();
        tenant.setId("energie-demo");
        tenant.setRealm("energie-demo");
        Metadata tenantMetadata = new Metadata();
        tenantMetadata.any().put("registry-endpoint", "registry.example.com");
        tenantMetadata.any().put("registry-username", "robot");
        tenantMetadata.any().put("registry-password", "changeme");
        tenantMetadata.any().put("api-endpoint", "http://localhost:8080");
        tenantMetadata.any().put("libraries-blob-storage-access-id", "access_id");
        tenantMetadata.any().put("libraries-blob-storage-access-secret", "access_secret");
        tenantMetadata.any().put("libraries-blob-storage-region", "region");
        tenantMetadata.any().put("libraries-blob-storage-bucket", "bucket");
        tenantMetadata.any().put("libraries-blob-storage-type", "s3");
        tenant.setMetadata(tenantMetadata);

        Identity identity = new Identity();
        identity.setId("identity-id");
        identity.setSecret("identity-secret");

        Job job = new Job();
        job.setId("job-id");
        job.setIdentityId("identity-id");
        job.setProjectId("project-id");
        job.setName("Test Job");
        job.setParameters(Arrays.asList("arg0", "arg1"));
        job.setOptions(options);
        job.setMetadata(new Metadata());

        JobRun run = new JobRun();
        run.setId("run-id");
        run.setName("Run");
        run.setMetadata(new Metadata());

        InstanceType g4 = new InstanceType();
        g4.setMemory(DataSize.ofGigabytes(8));
        g4.setCpus(2.0);

        Map<String, Object> root = new HashMap<>();
        root.put("tenant", tenant);
        root.put("target", new KubernetesTarget());
        root.put("namespace", "graal-run");
        root.put("key", "key");
        root.put("job", job);
        root.put("run", run);
        root.put("identity", identity);
        root.put("instanceTypes", Map.of("Standard_General_G4_v1", g4));
        root.put("authUrl", "authUrl");
        root.put("kubeConfig", Map.of("masterUrl", "kubernetes.default.svc.cluster.local"));
        // NetworkUtils sets this entry in production: { ip_raw, port }.
        root.put("apiserver", Map.of("ip_raw", "10.43.0.1", "port", 443));
        // S6: what run() sets from the RuntimeImageResolver (ADR 0016).
        root.put("image", TestRuntimeImages.resolver().resolve(job));
        root.put("toolboxImage", TestRuntimeImages.resolver().toolbox());
        root.put("lowcodeImage", "registry.example.com/graal-runtime/lowcode:0");
        return root;
    }

    /**
     * ADR 0114, lot K2 (PR 3): a {@code password} identity. The PASSWORD is only read (secretKeyRef
     * {@code GRAAL_KRB5_PASSWORD}) by the {@code kinit} init container; it lives in the keytab's in-memory volume,
     * mounted by {@code kinit} and {@code krb5-renew} ONLY; no other container, init container or sidecar names the key or
     * the volume; neither the keytab nor its key appears; the Job fails without retry on a permanent failure (wrong
     * password: AD lockout).
     */
    @Test
    @SuppressWarnings("unchecked")
    void kerberosPasswordStaysInKinitAndRenew() {
        Map<String, Object> root = model(bashOptions());
        root.put("runCredentialsSecret", "key-run-credentials");
        Map<String, Object> kerberos = new java.util.LinkedHashMap<>();
        kerberos.put("principal", "svc-graal@AD.EXAMPLE.COM");
        kerberos.put("krb5Conf", KerberosConnections.krb5Conf("AD.EXAMPLE.COM", List.of("dc1.ad.example.com")));
        kerberos.put("password", true);
        root.put(KerberosConnections.MODEL, kerberos);
        String rendered = render(root);
        assertCompliant(rendered);
        Map<String, Object> pod = podSpec(rendered);
        List<Map<String, Object>> inits = (List<Map<String, Object>>) pod.get("initContainers");
        Map<String, Object> kinit = inits.stream().filter(c -> "kinit".equals(c.get("name"))).findFirst().orElseThrow();
        Map<String, Object> renew = inits.stream().filter(c -> "krb5-renew".equals(c.get("name"))).findFirst().orElseThrow();

        List<Map<String, Object>> kinitEnv = (List<Map<String, Object>>) kinit.get("env");
        assertThat(kinitEnv).filteredOn(e -> KerberosConnections.PASSWORD_KEY.equals(e.get("name"))).singleElement().satisfies(e -> {
            assertThat(e).doesNotContainKey("value");
            assertThat(String.valueOf(e.get("valueFrom"))).isEqualTo("{secretKeyRef={name=key-run-credentials, key=GRAAL_KRB5_PASSWORD}}");
        });
        assertThat(String.valueOf(kinitEnv)).doesNotContain(KerberosConnections.KEYTAB_KEY);
        assertThat(String.valueOf(renew.get("env"))).doesNotContain(KerberosConnections.PASSWORD_KEY, KerberosConnections.KEYTAB_KEY);
        // The password goes to kinit's input, from the volume's file, at renewal as at opening.
        assertThat(String.valueOf(kinit.get("command"))).contains("< \"$PW\"", "PW=\"$K/run.password\"", "rm -f \"$KT\" \"$PW\"",
                "unset GRAAL_KRB5_PASSWORD", "trap graal_krb5_stop TERM INT");
        for (Map<String, Object> platform : List.of(kinit, renew)) {
            assertThat((Map<String, Object>) platform.get("securityContext")).containsEntry("runAsUser", 10002).containsEntry("readOnlyRootFilesystem", true);
            assertThat((List<Map<String, Object>>) platform.get("volumeMounts")).extracting(m -> m.get("name"))
                    .containsExactlyInAnyOrder("krb5-volume", "krb5-keytab-volume");
        }
        for (Map<String, Object> c : (List<Map<String, Object>>) pod.get("containers")) {
            assertThat(String.valueOf(c.get("env"))).as(String.valueOf(c.get("name"))).doesNotContain(KerberosConnections.PASSWORD_KEY, KerberosConnections.KEYTAB_KEY);
            assertThat(String.valueOf(c.get("volumeMounts"))).as(String.valueOf(c.get("name"))).doesNotContain("krb5-keytab-volume");
        }
        for (Map<String, Object> init : inits) {
            if (!List.of("kinit", "krb5-renew").contains(init.get("name"))) {
                assertThat(String.valueOf(init.get("env"))).as(String.valueOf(init.get("name"))).doesNotContain(KerberosConnections.PASSWORD_KEY);
                assertThat(String.valueOf(init.get("volumeMounts"))).as(String.valueOf(init.get("name"))).doesNotContain("krb5");
            }
        }
        assertThat(rendered).containsOnlyOnce("key: \"GRAAL_KRB5_PASSWORD\"");
        Map<String, Object> jobSpec = (Map<String, Object>) new Yaml(new SafeConstructor(new LoaderOptions())).<Map<String, Object>>load(rendered).get("spec");
        assertThat(String.valueOf(jobSpec.get("podFailurePolicy")))
                .isEqualTo("{rules=[{action=FailJob, onExitCodes={containerName=kinit, operator=In, values=[3]}}]}");
    }
}
