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
 * Le gabarit de job rend un pod que PSA {@code restricted} accepte — risque n° 1 du plan
 * ({@code docs/plan-relance.md}), confirme sur piece en montant la plateforme sur k3d.
 *
 * <p>Deux defauts etaient cumules dans {@code job.yaml.ftl}, et chacun suffisait a faire refuser
 * le pod :</p>
 * <ol>
 *   <li><strong>aucun {@code securityContext}</strong>, ni au niveau du pod ni au niveau des
 *       conteneurs ;</li>
 *   <li><strong>{@code serviceAccountName: ${job.id}-sa}</strong> — un ServiceAccount par job, que
 *       le Role {@code graal-scheduler} interdit justement de creer. Le job qui a tourne sur k3d
 *       etait ecrit a la main : il prouvait que le chemin existait, pas que le generateur produisait
 *       quelque chose d'acceptable.</li>
 * </ol>
 *
 * <p>Le test <strong>parse</strong> le YAML rendu, il ne cherche pas des chaines : un
 * {@code securityContext} pose au mauvais niveau d'indentation passerait un {@code contains} et
 * echoue ici.</p>
 */
class TemplateComplianceTest {

    private final FreemarkerRenderer renderer = new FreemarkerRenderer(Optional.empty());

    /**
     * R0.3. L'init-container qui rappelle l'API avec l'identité du job tournait en {@code set -x} et
     * {@code curl -vvv} (secret et jeton dans {@code kubectl logs}), et portait le secret client de
     * l'identité dans ses {@code args} (lisible par {@code kubectl get pod -o yaml}). Avec le Secret du
     * run, le secret n'apparaît NULLE PART dans le rendu : il arrive par {@code secretKeyRef}.
     */
    @Test
    @DisplayName("pull-secrets-and-files : conforme, aucun secret en args/env/logs")
    void pullSecretsInitContainerCarriesNoCredential() {
        Map<String, Object> container = renderInitContainer("pull-secrets-and-files.yaml.ftl", withRunSecret(model(bashOptions())));
        assertContainerCompliant(container);
        assertNoCredentialAnywhere(container);
        assertThat(script(container)).contains("unseal.properties").doesNotContain(" -k ");
        assertIdentityFromSecret(container);
    }

    @Test
    @DisplayName("low-code : conforme, aucun secret, et la définition n'est plus dans le pod")
    void lowCodeInitContainerCarriesNoCredential() {
        Map<String, Object> root = withRunSecret(model(bashOptions()));
        Job job = (Job) root.get("job");
        job.getMetadata().set("lowcode", "true");
        // Même si le modèle en portait une (il ne la porte plus, fix/lowcode-definition), le gabarit
        // ne la lit plus : le pod envoie la référence de son run, le serveur relit le job.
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
    @org.junit.jupiter.api.DisplayName("run avec bibliothèque, locataire de type s3 SANS identifiants : 400 TENANT_CONFIGURATION_ERROR, pas une NPE (2026-10-03)")
    void aRunWithALibraryOnATenantWithoutStorageCredentialsIsNamed() {
        Tenant tenant = new Tenant();
        tenant.setId("sans-stockage");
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
    @DisplayName("prepare-s3 : identifiants S3 par secretKeyRef, jamais en env littéral")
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
    @DisplayName("le Secret du run porte l'identité et les identifiants S3 des bibliothèques")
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
    @DisplayName("low-code sans identité : aucune référence à des clés absentes du Secret")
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
            // Sans identité, le rendu de repli échoue (comportement antérieur) : ce qui compte est
            // qu'on ne produise pas un pod bloqué sur des clés GRAAL_IDENTITY_* absentes.
            return;
        }
        assertThat(rendered).doesNotContain("GRAAL_IDENTITY_SECRET");
    }

    @Test
    @DisplayName("options.env : une valeur utilisateur ne peut pas injecter de YAML")
    void envValuesCannotInjectYaml() {
        BashOptions options = bashOptions();
        options.setEnv(new HashMap<>(Map.of("EVIL",
                "x\n              valueFrom: { secretKeyRef: { name: autre-run-credentials, key: GRAAL_IDENTITY_SECRET } }")));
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
    @DisplayName("SEC-4 : le sidecar metrics lit les identifiants du stockage de métriques au Secret du run, jamais en ligne de commande")
    void metricsSidecarCarriesNoCredential() {
        Map<String, Object> container = renderInitContainer("metrics.yaml.ftl",
                TemplateModels.run(TemplateModels.job(TemplateModels.options("bash"))));
        // infrastructure() du modèle : utilisateur « metriques », mot de passe « changeme »
        assertThat(String.valueOf(container)).doesNotContain("metriques").doesNotContain("changeme");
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
        assertThat(rendered).as("rendu brut de %s", template).doesNotContain("identity-secret");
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
        // Les autres variables (identifiants du run, URL, mode : SEC-5) ne sont pas des secrets.
        assertThat(env).filteredOn(e -> String.valueOf(e.get("name")).startsWith("GRAAL_IDENTITY_")).allSatisfy(e -> {
            assertThat(e).doesNotContainKey("value");
            Map<String, Object> ref = (Map<String, Object>) ((Map<String, Object>) e.get("valueFrom")).get("secretKeyRef");
            assertThat(ref.get("name")).isEqualTo("key-run-credentials");
        });
    }

    /** Les gabarits qui créent un pod de run, et le nombre de conteneurs principaux de chacun. */
    static final Map<String, Integer> RUN_POD_TEMPLATES = Map.of(
            "job.yaml.ftl", 1,
            "pod.yaml.ftl", 1, // le pod de continuous.job.deployment.yaml.ftl
            "spark.distributed.yaml.ftl", 2, // master et workers
            "yarn.container.job.yaml.ftl", 1,
            "endpoint.deployment.yaml.ftl", 1,
            "stream.deployment.yaml.ftl", 1,
            "flink.jobmanager.deployment.yaml.ftl", 1,
            "flink.taskmanager.deployment.yaml.ftl", 1);

    @Test
    @DisplayName("F9.8 : chaque gabarit de pod de run pose OTEL_SERVICE_NAME (macro _otel-env), modèle présent ou non")
    void everyRunPodTemplateCarriesOtelServiceName() throws java.io.IOException {
        for (Map.Entry<String, Integer> template : RUN_POD_TEMPLATES.entrySet()) {
            String source;
            try (java.io.InputStream in = getClass().getClassLoader().getResourceAsStream("templates/" + template.getKey())) {
                assertThat(in).as(template.getKey()).isNotNull();
                source = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            }
            assertThat(source).as(template.getKey()).contains("<#import \"_otel-env.ftl\" as otelenv>");
            assertThat(source.split("<@otelenv\\.env ", -1).length - 1).as("appels de la macro dans %s", template.getKey())
                    .isEqualTo(template.getValue());
        }
        for (String excluded : List.of("dwh.deployment.yaml.ftl", "starburst.coordinator.deployment.yaml.ftl")) {
            try (java.io.InputStream in = getClass().getClassLoader().getResourceAsStream("templates/" + excluded)) {
                assertThat(new String(in.readAllBytes(), StandardCharsets.UTF_8)).as("%s n'est pas un pod de run", excluded)
                        .doesNotContain("otelenv");
            }
        }

        // Rendu : sans modèle `otel` (adaptateur construit à la main), le défaut — un nom et aucun exportateur.
        String fallback = render(bashOptions());
        assertThat(fallback).contains("name: \"OTEL_SERVICE_NAME\"").contains("value: \"graal-run\"")
                .contains("name: \"OTEL_TRACES_EXPORTER\"");
        assertCompliant(fallback);
        // Avec le modèle de RunTelemetry : ses valeurs, TRACEPARENT compris, et une YAML toujours valide.
        Map<String, Object> root = model(bashOptions());
        root.put("otel", RunTelemetry.env(null, null, null, "bash", List.of(), "00-0af7651916cd43dd8448eb211c80319c-b7ad6b7169203331-01", "http://otel.example:4318"));
        String traced = render(root);
        assertThat(traced).contains("value: \"graal-run-bash\"")
                .contains("name: \"TRACEPARENT\"").contains("value: \"00-0af7651916cd43dd8448eb211c80319c-b7ad6b7169203331-01\"")
                .contains("value: \"http://otel.example:4318\"").doesNotContain("OTEL_TRACES_EXPORTER");
        assertCompliant(traced);
    }

    @Test
    @DisplayName("#448 : le parallélisme d'un run vient de son type d'instance (arrondi au-dessus), et la variable de l'utilisateur gagne")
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
        // Kubernetes garde la DERNIÈRE occurrence d'un nom : c'est elle qui compte.
        Map<String, Object> effective = new HashMap<>();
        env.forEach(e -> effective.put((String) e.get("name"), e.get("value")));
        for (String key : List.of("GRAAL_CPUS", "PYTHON_CPU_COUNT", "OPENBLAS_NUM_THREADS", "MKL_NUM_THREADS", "POLARS_MAX_THREADS", "PYICEBERG_MAX_WORKERS")) {
            assertThat(effective).as(key).containsEntry(key, "1");
        }
        assertThat(effective).containsEntry("OMP_NUM_THREADS", "8");
    }

    @Test
    @DisplayName("connexion http épinglée (2026-10-27) : hostAliases au niveau du POD, le nom vers l'adresse déclarée, pod conforme")
    @SuppressWarnings("unchecked")
    void pinnedConnectionRendersPodHostAliases() {
        Map<String, Object> root = model(bashOptions());
        root.put("runHostAliases", List.of(Map.of("ip", "10.0.240.3", "host", "catalog.shared.operateur.com")));
        String rendered = render(root);
        assertCompliant(rendered);
        Map<String, Object> doc = (Map<String, Object>) new Yaml(new SafeConstructor(new LoaderOptions())).load(rendered);
        Map<String, Object> pod = (Map<String, Object>) ((Map<String, Object>) ((Map<String, Object>) doc.get("spec")).get("template")).get("spec");
        assertThat(pod.get("hostAliases")).isEqualTo(List.of(Map.of("ip", "10.0.240.3", "hostnames", List.of("catalog.shared.operateur.com"))));
        assertThat(render(bashOptions())).doesNotContain("hostAliases");
    }

    /**
     * Kerberos (ADR 0105 lot H1, ADR 0114 lot K1) : la keytab ne quitte jamais les deux conteneurs de la plateforme —
     * l'init-container {@code kinit} (seul lecteur du Secret du run, secretKeyRef) et le sidecar NATIF {@code krb5-renew}
     * (init-container {@code restartPolicy: Always}, qui renouvelle le ticket depuis elle) ; le conteneur principal ne
     * monte que le cache du ticket et le krb5.conf, en LECTURE SEULE, et ne voit ni la clé du Secret ni le volume de la
     * keytab. Le sidecar n'admet le conteneur principal qu'avec un TGT valide (startupProbe) ; une panne définitive de
     * kinit (sortie 3) fait échouer le Job aussitôt (podFailurePolicy).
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
        assertThat(inits.indexOf(renew)).as("le sidecar suit kinit").isEqualTo(inits.indexOf(kinit) + 1);
        assertThat(String.valueOf(kinit.get("env"))).contains(KerberosConnections.KEYTAB_KEY, "key-run-credentials", "value=init");
        assertThat(String.valueOf(kinit.get("command"))).contains("kinit -k -t").doesNotContain("graal-svc");
        assertThat(kinit).doesNotContainKey("restartPolicy");

        // Le sidecar natif : redémarré s'il tombe, ticket valide exigé avant le conteneur principal, rootfs RO, PSA.
        assertThat(renew.get("restartPolicy")).isEqualTo("Always");
        assertThat(String.valueOf(renew.get("env"))).contains("value=renew", "graal-svc@EXAMPLE.COM").doesNotContain(KerberosConnections.KEYTAB_KEY);
        assertThat(String.valueOf(renew.get("command"))).isEqualTo(String.valueOf(kinit.get("command")));
        Map<String, Object> probe = (Map<String, Object>) renew.get("startupProbe");
        assertThat((List<String>) ((Map<String, Object>) probe.get("exec")).get("command")).containsExactly("klist", "-s", "-c", "FILE:/krb5/ccache");
        assertThat((Map<String, Object>) ((Map<String, Object>) renew.get("resources")).get("limits")).containsEntry("cpu", "100m").containsEntry("memory", "32Mi");
        for (Map<String, Object> platform : List.of(kinit, renew)) {
            // Revue sécurité du 2026-11-22 (n° 1) : un UID à part (10002), pas celui des runs (10001) — la keytab (0400)
            // n'est qu'à lui, même si l'isolation des systèmes de fichiers des conteneurs venait à manquer.
            assertThat((Map<String, Object>) platform.get("securityContext")).containsEntry("readOnlyRootFilesystem", true)
                    .containsEntry("runAsUser", 10002).containsEntry("runAsNonRoot", true);
            assertThat((List<Map<String, Object>>) platform.get("volumeMounts")).extracting(m -> m.get("name"))
                    .containsExactlyInAnyOrder("krb5-volume", "krb5-keytab-volume");
        }

        // Revue sécurité du 2026-11-22 (n° 2) : TOUS les conteneurs ordinaires — aucun ne voit la keytab, chaque montage du
        // cache est en lecture seule, aucun ne tourne sous l'UID des conteneurs Kerberos ; et pas de PID partagé.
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
                    assertThat(m.get("readOnly")).as("le cache, en lecture seule").isEqualTo(true);
                });
        // La keytab : effacée si kinit échoue, au SIGTERM du sidecar ; jamais montée ailleurs que dans ces deux conteneurs.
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
        // Une panne définitive (kinit sort en 3) échoue le Job sans nouvel essai.
        Map<String, Object> jobSpec = (Map<String, Object>) new Yaml(new SafeConstructor(new LoaderOptions())).<Map<String, Object>>load(rendered).get("spec");
        assertThat(String.valueOf(jobSpec.get("podFailurePolicy")))
                .isEqualTo("{rules=[{action=FailJob, onExitCodes={containerName=kinit, operator=In, values=[3]}}]}");
        assertThat(render(bashOptions())).doesNotContain("kinit").doesNotContain("KRB5CCNAME").doesNotContain("podFailurePolicy");
    }

    /**
     * Lot K1, seconde partie (2026-11-23) : CHAQUE pod d'un run réparti qui porte un ticket — master et workers de Spark,
     * JobManager et TaskManagers de Flink — a SA paire kinit + krb5-renew ; la keytab ne vit que dans ces deux conteneurs
     * de la plateforme (UID 10002), chaque conteneur ordinaire monte le cache en lecture seule et reçoit KRB5CCNAME et le
     * krb5.conf de la JVM ; les jetons de délégation d'un worker Spark vivent dans un volume en mémoire. PSA restricted.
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
                    // Revue sécurité du 2026-11-23, n° 2 : le master ne parle ni à HDFS ni au métastore — ni keytab ni cache.
                    assertThat(pod).doesNotContainKey("initContainers");
                    assertThat(new Yaml().dump(pod)).doesNotContain("krb5").doesNotContain("KRB5").doesNotContain(KerberosConnections.KEYTAB_KEY);
                } else {
                    pods.add(pod);
                }
            }
        }
        assertThat(pods).as("les workers").hasSize(1);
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
        // Le worker (et lui seul) écrit ses jetons de délégation HDFS avant de démarrer, et ses executors les chargent.
        Map<String, Object> worker = ((List<Map<String, Object>>) pods.get(0).get("containers")).getFirst();
        assertThat(String.valueOf(((List<Object>) worker.get("args")).getFirst()))
                .contains("graal-krb5-hadoop-conf", "export HADOOP_TOKEN_FILE_LOCATION=", "'hdfs://nn.equipe-data.svc.cluster.local:8020'");
        assertThat(String.valueOf(((List<Map<String, Object>>) pods.get(1).get("containers")).getFirst())).doesNotContain("HADOOP_TOKEN");
        // Sans ticket : rien de Kerberos dans ces pods.
        Map<String, Object> plain = TemplateModels.prepared(TemplateModels.job(spark));
        assertThat(this.renderer.renderFromTemplateAsString("spark.distributed.yaml.ftl", plain)).doesNotContain("kinit").doesNotContain("krb5");
    }

    /**
     * ADR 0114, lot K3 : la keytab d'une identité {@code cluster-secret} reste dans un Secret du namespace de
     * l'infrastructure, que graal ne lit jamais. Le kubelet la monte — volume {@code secret} d'UNE clé, {@code optional},
     * 0440 — en LECTURE SEULE dans l'init-container {@code kinit} SEUL ; aucune {@code secretKeyRef} du Secret du run (il
     * n'y a pas de clé à y mettre), aucun autre conteneur ne voit ce volume ; le sidecar renouvelle depuis la copie en
     * mémoire. Même règle dans chaque pod d'un run réparti (workers Spark, JobManager et TaskManagers Flink).
     */
    @Test
    @SuppressWarnings("unchecked")
    void clusterKeytabMountedInKinitOnly() throws Exception {
        Map<String, Object> root = GoldenTemplatesTest.clusterSecret(model(bashOptions()), false);
        String rendered = render(root);
        assertCompliant(rendered);
        List<Map<String, Object>> pods = new ArrayList<>(List.of(podSpec(rendered)));
        // Aucune clé du Secret du run : il n'y a pas de clé à y mettre (aucune secretKeyRef Kerberos, dans aucun conteneur).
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
        // Le script : la copie 0400, l'absence NOMMÉE (sortie 3) avant tout kinit.
        assertThat(rendered).contains("KERBEROS_KEYTAB_SECRET_NOT_FOUND", "GRAAL_KRB5_KEYTAB_SOURCE");
    }

    /**
     * ADR 0114, lot K3b : des jetons de délégation HDFS fournis par le client ({@code hdfs fetchdt}) dans un Secret du
     * namespace. Ni {@code kinit}, ni sidecar, ni {@code krb5.conf}, ni KRB5CCNAME : l'init-container {@code hadoop-tokens}
     * de la plateforme, seul à monter le Secret, vérifie l'en-tête et pose les jetons en LECTURE SEULE dans CHAQUE pod qui
     * parle à HDFS (driver, workers de Spark réparti, JobManager, TaskManagers) — HADOOP_TOKEN_FILE_LOCATION ; un worker
     * Spark n'en obtient pas lui-même (aucun ticket) ; une absence échoue le Job au premier essai.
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
        assertThat(distributed).as("le worker n'obtient pas de jetons : ils viennent du client")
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
                assertThat(secret).containsEntry("secretName", "hdfs-jetons").containsEntry("optional", true).containsEntry("defaultMode", 288);
                assertThat(secret.get("items")).isEqualTo(List.of(Map.of("key", "jetons.dt", "path", "tokens")));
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

    /** K1 : un run sas kerbérisé garde ses deux règles d'échec — le programme SAS en erreur ET la panne Kerberos définitive. */
    @Test
    @SuppressWarnings("unchecked")
    void aKerberizedSasRunKeepsBothFailurePolicyRules() {
        Map<String, Object> root = TemplateModels.prepared(TemplateModels.job(TemplateModels.options("sas")));
        root.put("runCredentialsSecret", "key-run-credentials");
        root.put(KerberosConnections.MODEL, Map.of("principal", "graal-svc@EXAMPLE.COM",
                "krb5Conf", KerberosConnections.krb5Conf("EXAMPLE.COM", List.of("kdc.example.com"))));
        // (le modèle des golden porte un faux init-container prepare-s3 sans securityContext : la conformité PSA est
        // vérifiée ailleurs, ici seulement les règles d'échec)
        String rendered = this.renderer.renderFromTemplateAsString("job.yaml.ftl", root);
        Map<String, Object> jobSpec = (Map<String, Object>) new Yaml(new SafeConstructor(new LoaderOptions())).<Map<String, Object>>load(rendered).get("spec");
        List<Map<String, Object>> rules = (List<Map<String, Object>>) ((Map<String, Object>) jobSpec.get("podFailurePolicy")).get("rules");
        assertThat(rules).extracting(r -> ((Map<String, Object>) r.get("onExitCodes")).get("containerName"))
                .containsExactly("runkey-driver", "kinit");
        assertThat(rules).extracting(r -> ((Map<String, Object>) r.get("onExitCodes")).get("values"))
                .containsExactly(List.of(2, 3), List.of(3));
    }

    /**
     * ADR 0109 : les connexions LIÉES au job. Aucune valeur secrète (mot de passe, jeton, clé S3, DSN) n'apparaît dans le
     * Job rendu ; chacune arrive par {@code secretKeyRef} depuis le SEUL Secret du run, sous une clé {@code binding.*} ;
     * le certificat d'un entrepôt géré est monté en lecture seule depuis ce même Secret, ses seules clés {@code binding.*}
     * en {@code items}. Le pod reste conforme PSA restricted.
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
                pg, "mot-de-passe-lie", "-----BEGIN CERTIFICATE-----\nMIIB\n-----END CERTIFICATE-----"));
        variables.addAll(ConnectionBindings.httpVariables(new graal.systems.system.ConnectionBinding("api", "source", "GRAPH"), api, "bearer", "jeton-lie"));
        variables.addAll(ConnectionBindings.s3Variables(new graal.systems.system.ConnectionBinding("lac", "source", "LAKE"), lake, "lac-projet",
                new LowCodeS3Credentials.Resolved("AKIA-LIEE", "cle-s3-liee", "https://s3.example")));
        ConnectionBindings.Resolved resolved = new ConnectionBindings.Resolved(variables, java.util.Set.of());

        Map<String, Object> root = model(bashOptions());
        root.put("runCredentialsSecret", "key-run-credentials");
        root.put(ConnectionBindings.MODEL, resolved.model());
        String rendered = render(root);
        assertCompliant(rendered);
        assertThat(rendered).doesNotContain("mot-de-passe-lie").doesNotContain("jeton-lie").doesNotContain("cle-s3-liee")
                .doesNotContain("AKIA-LIEE").doesNotContain("BEGIN CERTIFICATE");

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
        assertThat(env.get("LAKE_BUCKET")).containsEntry("value", "lac-projet");
        // Toute référence à un Secret, dans tout le pod, vise le Secret du run.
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
        // Aucun init-container ne voit les variables d'une liaison.
        for (Map<String, Object> init : java.util.Objects.requireNonNullElse((List<Map<String, Object>>) pod.get("initContainers"), List.<Map<String, Object>>of())) {
            assertThat(String.valueOf(init.get("env"))).as(String.valueOf(init.get("name"))).doesNotContain("binding.");
        }
        // Sans liaison : rien de tout cela.
        assertThat(render(bashOptions())).doesNotContain("connection-files").doesNotContain("binding.");
    }

    /**
     * ADR 0112 : le jeton OAuth d'une connexion LIÉE est obtenu par l'init-container {@code connection-token} de la
     * plateforme. Le secret client et l'assertion (clés {@code token.*} du Secret du run) ne sont lus par {@code secretKeyRef}
     * que dans CE conteneur ; le volume des jetons est en mémoire, écrit par lui, monté EN LECTURE SEULE dans le conteneur
     * principal ; aucune valeur n'est dans le Job rendu ; le pod reste conforme PSA restricted.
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
        String clientSecret = String.join("-", "secret", "client", "lie");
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

        // Le conteneur principal : ni la clé token.*, ni GRAAL_OAUTH_*, le volume en lecture seule.
        Map<String, Object> main = ((List<Map<String, Object>>) pod.get("containers")).getFirst();
        assertThat(String.valueOf(main.get("env"))).doesNotContain("token.GRAPH").doesNotContain("GRAAL_OAUTH")
                .contains("GRAPH_TOKEN_FILE", "/var/run/graal-connection-tokens/GRAPH_TOKEN", "GRAPH_TOKEN_URL");
        assertThat((List<Map<String, Object>>) main.get("volumeMounts")).filteredOn(m -> "connection-tokens".equals(m.get("name")))
                .singleElement().satisfies(m -> assertThat(m).containsEntry("mountPath", "/var/run/graal-connection-tokens").containsEntry("readOnly", true));
        // Aucun AUTRE init-container ne voit la clé.
        for (Map<String, Object> init : inits) {
            if (!"connection-token".equals(init.get("name"))) {
                assertThat(String.valueOf(init.get("env"))).as(String.valueOf(init.get("name"))).doesNotContain("token.GRAPH");
                assertThat(String.valueOf(init.get("volumeMounts"))).as(String.valueOf(init.get("name"))).doesNotContain("connection-tokens");
            }
        }
        assertThat((List<Map<String, Object>>) pod.get("volumes")).filteredOn(v -> "connection-tokens".equals(v.get("name")))
                .singleElement().satisfies(v -> assertThat(String.valueOf(v.get("emptyDir"))).contains("medium=Memory", "sizeLimit=1Mi"));
        // Sans liaison OAuth : rien de tout cela.
        assertThat(render(bashOptions())).doesNotContain("connection-token").doesNotContain("GRAAL_OAUTH");
    }

    /**
     * Revue du 2026-11-05 (ADR 0112) : Kubernetes développe {@code $(NOM)} dans un {@code value} à partir des variables
     * DÉJÀ déclarées du conteneur. Une liaison B dont la portée vaut {@code $(GRAAL_OAUTH_0_PROOF)} (et le point de jeton
     * celui de son auteur) ne doit jamais recevoir la preuve de la liaison A : toutes les preuves sont déclarées APRÈS
     * toutes les valeurs en clair, et chaque valeur en clair est échappée ({@code $} → {@code $$}, rendue littérale).
     * Même règle dans le conteneur principal : les valeurs en clair des liaisons avant toute variable lue d'un Secret.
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
        variables.add(new ConnectionBindings.Variable("PG_PASSWORD", "mot-de-passe", graal.systems.system.ConnectionBindingRules.Kind.SECRET));
        ConnectionBindings.Resolved resolved = new ConnectionBindings.Resolved(variables, java.util.Set.of(), List.of(
                new ConnectionBindings.TokenRequest("GRAPH", "client_credentials", a.getTokenUrl(), "client-a", null, "preuve-a"),
                new ConnectionBindings.TokenRequest("EVIL", "client_credentials", b.getTokenUrl(), "client-b", hostile, "preuve-b")));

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
        assertThat(firstSecret).as("première preuve après la dernière valeur en clair").isGreaterThan(lastPlain);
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
        assertThat(firstSecretRef(mainEnv)).as("valeurs en clair des liaisons avant toute variable lue d'un Secret")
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
     * ADR 0100, lot 2 : les gabarits {@code dwh.*} du legacy (image docker.io, Ingress, aucun securityContext) sont
     * réécrits pour le Trino dédié et Starburst ; coordinateur et workers rendent un pod que PSA restricted admet. Le
     * détail (réseau, compte, catalogue) : {@link DedicatedSqlEngineTemplateComplianceTest}.
     */
    @org.junit.jupiter.params.ParameterizedTest(name = "moteur SQL dédié {0} {1} : conforme PSA restricted")
    @org.junit.jupiter.params.provider.CsvSource({"trino,coordinator", "trino,worker", "starburst,coordinator", "starburst,worker"})
    void dedicatedSqlEngineIsCompliant(String engine, String role) {
        assertCompliant(this.renderer.renderFromTemplateAsString("dwh.deployment.yaml.ftl",
                DedicatedSqlEngineTemplateComplianceTest.model(engine, role)));
    }

    /** Lot KG1 : le KDC géré d'un locataire rend un pod que PSA restricted admet ; le détail : {@link ManagedKdcTemplateComplianceTest}. */
    @Test
    @DisplayName("KDC Kerberos géré : conforme PSA restricted")
    void managedKdcIsCompliant() {
        assertCompliant(this.renderer.renderFromTemplateAsString("kdc.deployment.yaml.ftl", ManagedKdcTemplateComplianceTest.model("graal-run")));
    }

    @Test
    @DisplayName("bash : tous les conteneurs sont conformes, le pod aussi")
    void bashJobIsCompliant() {
        assertCompliant(render(bashOptions()));
    }

    @Test
    @DisplayName("python : idem")
    void pythonJobIsCompliant() {
        PythonOptions options = new PythonOptions();
        options.setDockerImage("registry.example.com/graal-runtime/python:3.11");
        options.setInstanceType("Standard_General_G4_v1");
        options.setFile("src/code.py");
        assertCompliant(render(options));
    }

    @Test
    @DisplayName("notebook (ADR 0042 §4) : pod conforme ; notebook et paramètres en base64, aucune valeur de l'utilisateur interprétée")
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
        // Le notebook inline n'apparaît qu'encodé : son `$(id)` ne peut pas être exécuté par bash.
        assertThat(script).doesNotContain("l'$(id)").contains("base64 -d > /tmp/graal-notebook/input.ipynb");
        // Une valeur de l'utilisateur entre apostrophes, l'apostrophe échappée.
        assertThat(script).contains("export GRAAL_NB_EXPERIMENT='rapports'\\''$(id)'");
        assertThat(script).contains("export GRAAL_NB_CELL_TIMEOUT=120");
        // Le code Python du lanceur est dans un document « ici » non interprété (<<'PY').
        assertThat(script).contains("python3 - <<'PY'");
        assertThat(script).contains("/workspace/secrets/mlflow.env");
    }

    @Test
    @DisplayName("spark : idem")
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
    @DisplayName("spark DISTRIBUÉ : le driver, le master et les workers sont PSA restricted, rootfs en lecture seule, SA sans jeton")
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
        assertThat(jobs).as("master et workers").isEqualTo(2);
    }

    /**
     * D1, vague v1.1 : dbt, dask et ray en mode LOCAL. Chacun rend un pod PSA {@code restricted}, au
     * rootfs en lecture seule, avec le ServiceAccount de la plateforme sans jeton, le label du run
     * ({@code graal.systems/run-id}, ADR 0019) et aucun Secret hors celui du run (règle 9, ADR 0025).
     */
    @org.junit.jupiter.params.ParameterizedTest(name = "{0} : conforme PSA restricted, rootfs en lecture seule, SA sans jeton")
    @org.junit.jupiter.params.provider.ValueSource(strings = {"dbt", "dask", "ray", "sas", "sas-projet", "sas-git", "dlt", "dlt-git", "dbt-git", "dbmate", "dbmate-git"})
    @SuppressWarnings("unchecked")
    void localRuntimeJobsAreCompliant(String type) {
        Map<String, Object> root = TemplateModels.prepared(TemplateModels.job(TemplateModels.options(type)));
        // Le `prepare-s3` de TemplateModels est un texte factice (sans securityContext) : le vrai est
        // construit en Java et vérifié par JavaBuiltContainersComplianceTest.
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
        // Aucun volume de Secret, aucune référence à un Secret autre que celui du run.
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

    /** Lot L05 : KNIME en batch et Airflow (dag.test()) ; ADR 0105 H6 : hadoop-assess. Un pod, rootfs en lecture seule, SA sans jeton. */
    @org.junit.jupiter.params.ParameterizedTest(name = "{0} : conforme PSA restricted, rootfs en lecture seule")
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
     * ADR 0048 : TensorFlow, PyTorch, XGBoost et MXNet distribués. Le Job indexé rend des pods PSA
     * {@code restricted}, rootfs en lecture seule, SA de la plateforme sans jeton, label du run, et le
     * Service headless est un Service ordinaire du namespace (ni NodePort, ni LoadBalancer, ni IP).
     */
    @org.junit.jupiter.params.ParameterizedTest(name = "{0} distribué : conforme PSA restricted, rootfs en lecture seule, Service headless")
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
    @DisplayName("dette 34 (revue du 2026-10-02, 7) : un secret du DAG n'arrive au conteneur QUE par secretKeyRef du Secret du run, jamais en valeur")
    @SuppressWarnings("unchecked")
    void lowCodeSecretsArriveOnlyBySecretKeyRef() {
        // Le modèle des golden lowcode-pandas : TemplateModels y pose lowcodeSecrets (le NOM seulement).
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
    @DisplayName("low-code polars et duckdb (2026-10-27) : image polars-duckdb, PSA restricted, init low-code, clés S3 par secretKeyRef")
    @SuppressWarnings("unchecked")
    void lowCodePolarsAndDuckdbRunsAreCompliant() {
        for (String mode : List.of("polars", "duckdb")) {
            Map<String, Object> root = TemplateModels.prepared(TemplateModels.job(TemplateModels.options("lowcode-" + mode)));
            // Le `prepare-s3` de TemplateModels est un texte factice (sans securityContext) : le vrai est
            // construit en Java et vérifié par JavaBuiltContainersComplianceTest.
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
    @DisplayName("ray : /dev/shm est un volume en mémoire borné à son magasin d'objets")
    @SuppressWarnings("unchecked")
    void rayHasABoundedMemoryShm() {
        Map<String, Object> root = TemplateModels.prepared(TemplateModels.job(TemplateModels.options("ray")));
        Map<String, Object> spec = podSpec(render(root));
        Map<String, Object> shm = ((List<Map<String, Object>>) spec.get("volumes")).stream()
                .filter(v -> "dshm".equals(v.get("name"))).findFirst().orElseThrow();
        // 8 Gio dans le modèle : magasin = 30 % (2457 Mio), volume = magasin + 64 Mio.
        assertThat((Map<String, Object>) shm.get("emptyDir")).containsEntry("medium", "Memory").containsEntry("sizeLimit", "2521Mi");
        Map<String, Object> main = ((List<Map<String, Object>>) spec.get("containers")).get(0);
        assertThat((List<Map<String, Object>>) main.get("volumeMounts")).anySatisfy(m -> {
            assertThat(m.get("name")).isEqualTo("dshm");
            assertThat(m.get("mountPath")).isEqualTo("/dev/shm");
        });
    }

    /**
     * Un job <strong>low-code</strong> n'atteint jamais ce gabarit sous cette forme :
     * {@code KubernetesJobSchedulerAdapter} traduit d'abord ses {@code LowCodeOptions} en
     * {@code SparkOptions} ou {@code PythonOptions} selon le {@code mode}. Les deux cas sont donc
     * deja couverts ci-dessus ; ce qui lui est propre, c'est l'init-container
     * {@code low-code.yaml.ftl}, qui porte maintenant son {@code securityContext} et que
     * {@link #lowCodeInitContainerIsCompliant()} verifie.
     */
    @Test
    @DisplayName("low-code : le DAG n'est jamais affiché dans les journaux, et aucun chmod que BusyBox refuse")
    void lowCodeScriptNeitherPrintsTheDefinitionNorChmods() {
        for (String mode : List.of("pandas", "pyspark", "beam", "flink")) {
            Map<String, Object> root = withRunSecret(model(bashOptions()));
            Job job = (Job) root.get("job");
            job.getMetadata().set("lowcode", "true");
            job.getMetadata().set("definition", "{\"access_key\": \"SONDE-CLE\"}");
            job.getMetadata().set("mode", mode);
            String script = script(renderInitContainer("low-code.yaml.ftl", root));
            // Mesure du 2026-09-30 sur dev : `cat definition.json` recopiait le DAG (et ses cles S3
            // litterales) dans les journaux du pod ; `chmod 755 --recursive` faisait echouer TOUT run
            // low-code avec l'image lowcode (BusyBox : « unrecognized option: recursive »).
            assertThat(script).as(mode)
                    .doesNotContain("cat definition")
                    .doesNotContain("--recursive")
                    .doesNotContain("chmod");
        }
    }

    @Test
    @DisplayName("l'init-container low-code porte aussi son securityContext")
    void lowCodeInitContainerIsCompliant() {
        Map<String, Object> root = model(bashOptions());
        // Le gabarit ne rend l'init-container que si le job porte une definition low-code.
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
    @DisplayName("le pod n'emprunte plus un ServiceAccount par job, et ne monte aucun jeton d'API")
    void thePodUsesThePlatformServiceAccount() {
        Map<String, Object> spec = podSpec(render(bashOptions()));

        assertThat(spec.get("serviceAccountName")).isEqualTo("graal-runner");
        assertThat(String.valueOf(spec.get("serviceAccountName"))).doesNotContain("-sa");
        assertThat(spec.get("automountServiceAccountToken")).isEqualTo(false);
    }

    /**
     * 2026-11-25 (revue de #928) : le pod d'un job docker CONTINU ({@code pod.yaml.ftl}, inclus par
     * {@code continuous.job.deployment.yaml.ftl}) gardait {@code serviceAccountName: ${job.id}-sa} sans
     * {@code automountServiceAccountToken: false}. Garde sur TOUS les gabarits de pods de run : dans la source (chaque
     * gabarit de {@link #RUN_POD_TEMPLATES}, plus ceux d'un run hors de cette liste), et dans chaque spec de pod des
     * goldens — que {@code GoldenTemplatesTest} tient égaux au rendu.
     */
    @Test
    @DisplayName("tous les gabarits de pods de run : compte de la plateforme, automountServiceAccountToken: false, jamais <job>-sa")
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
                assertThat(spec).as("spec de pod de %s", name).containsEntry("automountServiceAccountToken", false);
                assertThat(String.valueOf(spec.get("serviceAccountName"))).as("compte de %s", name).isEqualTo("graal-runner");
            }
            podSpecs.merge(file.getParent().getFileName().toString(), specs.size(), Integer::sum);
        }
        // Les goldens couvrent bien des pods de run, le chemin continu compris (sinon la boucle ne vérifierait rien).
        assertThat(podSpecs).as("specs de pod par gabarit dans les goldens")
                .hasEntrySatisfying("continuous.job.deployment.yaml", n -> assertThat(n).isPositive())
                .hasEntrySatisfying("job.yaml", n -> assertThat(n).isPositive())
                .hasEntrySatisfying("spark.distributed.yaml", n -> assertThat(n).isPositive())
                .hasEntrySatisfying("flink.jobmanager.deployment.yaml", n -> assertThat(n).isPositive())
                .hasEntrySatisfying("flink.taskmanager.deployment.yaml", n -> assertThat(n).isPositive());
    }

    /**
     * 2026-11-25 (défaut trouvé par #931) : le pod d'un job docker CONTINU ({@code pod.yaml.ftl}) était refusé par PSA
     * restricted (conteneur {@code <clé>-driver} sans securityContext, aucun runAsNonRoot), et gardait l'init-container
     * {@code kubeconfig} et le sidecar {@code reaper}, qui lisaient le jeton du compte de service — plus monté (#931).
     * Aligné sur la branche docker de {@code job.yaml.ftl}. Rendu par le modèle de production ({@link TemplateModels}).
     */
    @SuppressWarnings("unchecked")
    @Test
    @DisplayName("job docker continu : pod PSA restricted, UID imposé, ni kubeconfig ni reaper ni jeton, Deployment sans champs de Job")
    void theContinuousDockerPodIsCompliant() {
        Map<String, Object> root = TemplateModels.prepared(TemplateModels.continuous(TemplateModels.options("docker")));
        // Les init-containers des bibliothèques tels que getInitContainers les rend (securityContext restreint) : le
        // modèle commun en porte un écrit à la main, sans. Ils doivent arriver DANS la liste, au bon niveau.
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
        assertThat(deploymentSpec).as("champs d'un Job, ignorés par un Deployment")
                .doesNotContainKeys("backoffLimit", "activeDeadlineSeconds", "ttlSecondsAfterFinished")
                .containsEntry("replicas", 1);
        Map<String, Object> template = (Map<String, Object>) deploymentSpec.get("template");
        assertThat((Map<String, Object>) ((Map<String, Object>) template.get("metadata")).get("labels"))
                .as("le sélecteur du Deployment désigne son pod")
                .containsAllEntriesOf((Map<String, Object>) ((Map<String, Object>) deploymentSpec.get("selector")).get("matchLabels"))
                .containsEntry("pod_type", "main").containsEntry("graal.systems/run-id", "run-id");

        Map<String, Object> spec = podSpec(rendered);
        assertThat(spec).containsEntry("serviceAccountName", "graal-runner").containsEntry("automountServiceAccountToken", false)
                .containsEntry("restartPolicy", "Always");
        assertThat((Map<String, Object>) spec.get("securityContext")).as("l'image du projet : UID imposé, comme un job docker ponctuel")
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
        // L'image du RuntimeImageResolver (allowlists vérifiées), comme job.yaml.ftl — plus `job.options.image` lu à côté.
        assertThat(driver.get("image")).isEqualTo(root.get("image"));
        // Le programme : `command` précédé des secrets du job, par /bin/sh (comme job.yaml.ftl), et les paramètres en arguments.
        List<String> command = (List<String>) driver.get("command");
        assertThat(command).hasSize(4);
        assertThat(command.subList(0, 2)).containsExactly("/bin/sh", "-c");
        assertThat(command.get(2)).contains("unseal.properties").endsWith("java -jar /app.jar");
        assertThat(command.get(3)).isEqualTo("graal-docker");
        assertThat(driver).doesNotContainKey("hostAliases");
        assertThat((List<Map<String, Object>>) driver.get("ports")).singleElement().satisfies(p -> assertThat(p).containsEntry("containerPort", 8080));

        // Sans identité : aucun init-container qui attendrait des clés absentes du Secret du run.
        Map<String, Object> anonymous = TemplateModels.prepared(TemplateModels.continuous(TemplateModels.options("docker")));
        anonymous.remove("identity");
        anonymous.remove("initContainers");
        String withoutIdentity = this.renderer.renderFromTemplateAsString("continuous.job.deployment.yaml.ftl", anonymous);
        assertCompliant(withoutIdentity);
        assertThat(podSpec(withoutIdentity).get("initContainers")).isNull();
    }

    /** Les specs de pod d'un document : toute table qui porte {@code containers}. */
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
    @DisplayName("le ServiceAccount de la plateforme reste surchargeable par le modele")
    void theServiceAccountIsOverridable() {
        Map<String, Object> root = model(bashOptions());
        root.put("runnerServiceAccount", "graal-runner-autre");

        assertThat(podSpec(render(root)).get("serviceAccountName")).isEqualTo("graal-runner-autre");
    }

    @Test
    @DisplayName("le pod ne réclame plus de pull secret : les images de runtime sont publiques")
    void thePodAsksForNoPullSecret() {
        Map<String, Object> spec = podSpec(render(bashOptions()));

        // Le Secret `<jobId>-s` était créé par job DANS le namespace d'exécution. Or `graal-run`
        // ne doit recevoir aucun Secret : c'est la décision qui protège du code utilisateur qui
        // irait lire les clés. Les images vivent dans le projet Harbor PUBLIC `graal-runtime`.
        assertThat(spec).doesNotContainKey("imagePullSecrets");
        // Et le compte de service n'est plus celui, fabriqué par job, auquel ce Secret était attaché.
        assertThat(String.valueOf(spec.get("serviceAccountName"))).isEqualTo("graal-runner");
    }

    @Test
    @DisplayName("une installation qui tire d'un registre privé peut toujours poser son pull secret")
    void aPrivateRegistryCanStillBeUsed() {
        Map<String, Object> root = model(bashOptions());
        root.put("runnerImagePullSecret", "graal-pull-harbor");

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> secrets =
                (List<Map<String, Object>>) podSpec(render(root)).get("imagePullSecrets");
        assertThat(secrets).extracting(entry -> entry.get("name")).containsExactly("graal-pull-harbor");
    }

    // --- la NetworkPolicy du run (ADR 0019) ----------------------------------------------------

    @Test
    @DisplayName("le pod du run porte graal.systems/run-id, et un label utilisateur ne peut pas le remplacer")
    @SuppressWarnings("unchecked")
    void thePodCarriesItsRunLabelAndTheUserCannotForgeIt() {
        Map<String, Object> root = model(bashOptions());
        Map<String, String> labels = new HashMap<>();
        labels.put(RunNetworkPolicies.RUN_LABEL, "run-d-un-autre-locataire");
        labels.put("equipe", "data");
        ((Job) root.get("job")).getMetadata().set("labels", labels);
        ((JobRun) root.get("run")).getMetadata().set("labels", Map.of(RunNetworkPolicies.RUN_LABEL, "run-d-un-autre-locataire"));

        String rendered = render(root);
        Map<String, Object> document = (Map<String, Object>) new Yaml(new SafeConstructor(new LoaderOptions())).load(rendered);
        Map<String, Object> podLabels = (Map<String, Object>) ((Map<String, Object>) ((Map<String, Object>)
                ((Map<String, Object>) document.get("spec")).get("template")).get("metadata")).get("labels");

        assertThat(podLabels).containsEntry(RunNetworkPolicies.RUN_LABEL, "run-id").containsEntry("equipe", "data");
        // Une clé YAML en double serait résolue par l'analyseur, pas par nous : il n'y en a aucune.
        assertThat(rendered).doesNotContain("run-d-un-autre-locataire");
    }

    @Test
    @DisplayName("L1 / PR infra : le pod porte tenant + job_id + run-id, cite SEUL <run-key>-pull (calcul Kyverno), la CNP a la forme exacte de la policy")
    @SuppressWarnings("unchecked")
    void podAndCiliumPolicyMatchTheKyvernoPolicies() throws Exception {
        Map<String, Object> root = model(bashOptions());
        String runKey = graal.systems.core.Utils.sig40(((Job) root.get("job")).getId(), ((JobRun) root.get("run")).getId());
        // Formule de policy-graal-run-pull-secret.yaml : sha256(replace(join('', ['job', jobId, runId]), '-', '')) tronqué à 40.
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
        cnpModel.put(RunNetworkPolicies.EXTRA_FQDNS, List.of("api.exemple.fr"));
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
        assertThat(fqdn.get("toFQDNs")).isEqualTo(List.of(Map.of("matchName", "api.exemple.fr")));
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
    @DisplayName("ADR 0083 L0 : un label réservé ou une valeur à saut de ligne n'injecte rien dans le pod")
    @SuppressWarnings("unchecked")
    void aUserLabelCannotOverrideAPlatformLabelNorInjectYaml() {
        Map<String, Object> root = model(bashOptions());
        Map<String, String> labels = new HashMap<>();
        labels.put("tenant_id", "autre");
        labels.put("Run_Id", "autre");
        labels.put("x", "y\n        graal.systems/run-id: autre");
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
                .containsEntry("x", "y\n        graal.systems/run-id: autre")
                .doesNotContainKey("Run_Id");
        assertThat(podSpec).containsEntry("automountServiceAccountToken", false)
                .containsEntry("serviceAccountName", "graal-runner");
        assertThat((Map<String, Object>) podSpec.get("nodeSelector"))
                .containsOnlyKeys("k");
    }

    @Test
    @DisplayName("la NetworkPolicy du run : ingress = son run seul ; egress = son run, DNS, plateforme, CIDR — tous bornés")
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

        // Ingress : UNE règle, UN pair, les pods du même run.
        assertThat(policy.getSpec().getIngress()).singleElement().satisfies(rule -> {
            assertThat(rule.getFrom()).singleElement().satisfies(peer -> {
                assertThat(peer.getNamespaceSelector()).isNull();
                assertThat(peer.getIpBlock()).isNull();
                assertThat(peer.getPodSelector().getMatchLabels()).containsExactly(Map.entry(RunNetworkPolicies.RUN_LABEL, "run-id"));
            });
        });

        var egress = policy.getSpec().getEgress();
        assertThat(egress).hasSize(4);
        // Aucune règle « vers tout » : chaque règle nomme ses pairs.
        assertThat(egress).allSatisfy(rule -> assertThat(rule.getTo()).isNotEmpty());
        // Le même run, sans borne de port (ses pods se parlent), et rien d'autre sans port.
        assertThat(egress.get(0).getTo()).singleElement().satisfies(peer ->
                assertThat(peer.getPodSelector().getMatchLabels()).containsExactly(Map.entry(RunNetworkPolicies.RUN_LABEL, "run-id")));
        assertThat(egress.subList(1, egress.size())).allSatisfy(rule -> assertThat(rule.getPorts()).isNotEmpty());
        // DNS : CoreDNS de kube-system, 53.
        assertThat(egress.get(1).getTo()).singleElement().satisfies(peer -> {
            assertThat(peer.getNamespaceSelector().getMatchLabels()).containsEntry("kubernetes.io/metadata.name", "kube-system");
            assertThat(peer.getPodSelector().getMatchLabels()).containsEntry("k8s-app", "kube-dns");
        });
        assertThat(egress.get(1).getPorts()).extracting(p -> p.getPort().getIntVal()).containsOnly(53);
        // La plateforme : le namespace graal, 8080.
        assertThat(egress.get(2).getTo()).singleElement().satisfies(peer ->
                assertThat(peer.getNamespaceSelector().getMatchLabels()).containsEntry("kubernetes.io/metadata.name", "graal"));
        assertThat(egress.get(2).getPorts()).extracting(p -> p.getPort().getIntVal()).containsExactly(8080);
        // S3 : le CIDR configuré, ses ports.
        assertThat(egress.get(3).getTo()).singleElement().satisfies(peer -> assertThat(peer.getIpBlock().getCidr()).isEqualTo("10.0.40.1/32"));
        assertThat(egress.get(3).getPorts()).extracting(p -> p.getPort().getIntVal()).containsExactly(80, 443);
        // Et jamais d'ouverture sur internet.
        assertThat(egress.stream().flatMap(rule -> rule.getTo().stream()).toList())
                .noneMatch(peer -> peer.getIpBlock() != null && peer.getIpBlock().getCidr().startsWith("0.0.0.0"));
    }

    @Test
    @DisplayName("un namespace admis en entrée (sans labels de pods) s'ajoute au run, et lui seul")
    void anAdmittedNamespaceIsTheOnlyIngressAddition() {
        io.fabric8.kubernetes.api.model.networking.v1.NetworkPolicy policy =
                RunNetworkPolicies.defaults().render(this.renderer, model(bashOptions()), "key-run-network", "ingress-nginx");

        assertThat(policy.getSpec().getIngress()).singleElement().satisfies(rule -> {
            assertThat(rule.getFrom()).hasSize(2);
            assertThat(rule.getFrom().get(1).getNamespaceSelector().getMatchLabels())
                    .containsExactly(Map.entry("kubernetes.io/metadata.name", "ingress-nginx"));
            assertThat(rule.getFrom().get(1).getPodSelector()).isNull();
        });
        // Sans CIDR configuré, pas de règle ipBlock.
        assertThat(policy.getSpec().getEgress()).hasSize(3);
        assertThat(policy.getSpec().getEgress().stream().flatMap(rule -> rule.getTo().stream()).toList())
                .allSatisfy(peer -> assertThat(peer.getIpBlock()).isNull());
    }

    /**
     * Décision B de Vincent (2026-11-26, ADR 0018, précision du 2026-11-26) : un job docker CONTINU n'a plus d'Ingress.
     * Le Role {@code graal-scheduler} ne les accorde pas (la création rendait 403 depuis #934) et les accorder aurait
     * fait poser par cert-manager un Secret TLS dans {@code graal-run} (règle 9). Le gabarit est retiré, l'ordonnanceur
     * ne touche plus aux Ingresses (ni création ni ménage), ne pose plus d'hôte public, et la NetworkPolicy du run
     * continu n'ouvre plus le namespace de l'ingress : son Service n'est joignable que par les pods du même run.
     */
    @Test
    @DisplayName("job continu (décision B, 2026-11-26) : ni gabarit d'Ingress, ni appel aux Ingresses, ni hôte public, ni namespace de l'ingress admis")
    void aContinuousJobHasNoIngress() throws Exception {
        assertThat(getClass().getClassLoader().getResource("templates/continuous.job.ingress.yaml.ftl")).as("gabarit retiré").isNull();
        String source = java.nio.file.Files.readString(java.nio.file.Path.of(
                "src/main/java/graal/systems/system/scheduler/k8s/KubernetesJobSchedulerAdapter.java"), StandardCharsets.UTF_8);
        assertThat(source).doesNotContain(".network().v1().ingresses()").doesNotContain("continuous.job.ingress")
                .doesNotContain("root.put(\"publicHost\"").doesNotContain("job.isContinuous() ? this.ingressNamespace");
        String utils = java.nio.file.Files.readString(java.nio.file.Path.of(
                "src/main/java/graal/systems/k8s/KubernetesUtils.java"), StandardCharsets.UTF_8);
        assertThat(utils).as("le ménage ne vise aucun Ingress").doesNotContain("ingresses()");

        Map<String, Object> root = TemplateModels.prepared(TemplateModels.continuous(TemplateModels.options("docker")));
        String service = this.renderer.renderFromTemplateAsString("continuous.job.service.yaml.ftl", root);
        io.fabric8.kubernetes.api.model.Service rendered = io.fabric8.kubernetes.client.utils.Serialization.unmarshal(service,
                io.fabric8.kubernetes.api.model.Service.class);
        // Le point d'entrée documenté : continuous-job-<id du job>, ClusterIP (aucun type exposé), 8080 → options.port.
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

    // --- les espaces de travail (ADR 0028) ------------------------------------------------------

    private static final graal.systems.core.WorkspaceKeys WORKSPACE_KEYS = new graal.systems.core.WorkspaceKeys("cle-de-test-des-espaces");

    private static graal.systems.system.Workspace workspace(String type) {
        graal.systems.system.Workspace workspace = new graal.systems.system.Workspace();
        workspace.setId("ws-" + type);
        workspace.setType(type);
        workspace.setInstanceType(TemplateModels.INSTANCE_TYPE);
        Metadata metadata = new Metadata();
        // L'utilisateur tente de rejoindre la NetworkPolicy d'un autre run et d'injecter du YAML.
        metadata.any().put("labels", Map.of(RunNetworkPolicies.RUN_LABEL, "run-d-un-autre"));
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
        assertThat(containers).as("un seul conteneur : l'outil, sans sidecar").hasSize(1);
        assertThat(spec).as("aucun init-container").doesNotContainKey("initContainers");
        return containers.get(0);
    }

    @Test
    @DisplayName("espace vscode : PSA restricted, graal-runner sans jeton, un conteneur Harbor, jamais --auth none")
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
        assertThat(rendered).doesNotContain("oauth2-proxy", "nginx", "dnsmasq", "docker.io", "quay.io", "run-d-un-autre");
    }

    @Test
    @DisplayName("espace jupyter : jeton dérivé non vide, en variable (pas en argument), servi à la racine, port 8888")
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
        // L'identifiant dépend du type et de l'espace : celui d'un espace n'ouvre pas un autre.
        assertThat(token).isNotEqualTo(WORKSPACE_KEYS.toolCredential("jupyter", "ws-autre"))
                .isNotEqualTo(WORKSPACE_KEYS.toolCredential("vscode", "ws-jupyter"));
        assertThat(rendered).contains("sizeLimit: 10Gi", "sizeLimit: 1Gi");
        String service = this.renderer.renderFromTemplateAsString("workspace.service.yaml.ftl", workspaceModel("jupyter"));
        assertThat(service).contains("targetPort: 8888").doesNotContain("4180");
    }

    @Test
    @DisplayName("espace kernel (session, ADR 0042 §5) : PSA restricted, serveur de noyau en lecture seule depuis sa ConfigMap, jeton dérivé en variable, port 8080")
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
        assertThat(rendered).doesNotContain("run-d-un-autre", "docker.io");
        String service = this.renderer.renderFromTemplateAsString("workspace.service.yaml.ftl", workspaceModel("kernel"));
        assertThat(service).contains("targetPort: 8080");
    }

    @Test
    @DisplayName("espace dont le condensé commence par un chiffre : Service et Deployment nommés ws-<sig40> (DNS-1035), sélecteur aligné")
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
    @DisplayName("espace rstudio : identifiant dérivé en variable, jamais --auth-none, écoute 8787, HOME sur l'emptyDir")
    @SuppressWarnings("unchecked")
    void anRStudioWorkspaceIsCompliant() {
        String rendered = this.renderer.renderFromTemplateAsString("workspace.deployment.yaml.ftl", workspaceModel("rstudio"));
        assertCompliant(rendered);
        Map<String, Object> container = workspaceContainer(podSpec(rendered));
        // La commande par défaut de l'image (graal-rstudio-start), qui exige l'identifiant.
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
    @DisplayName("NetworkPolicy d'un espace : choisit l'espace, entrée depuis la plateforme seulement, egress d'un run")
    void theWorkspaceNetworkPolicyAdmitsOnlyThePlatform() {
        RunNetworkPolicies policies = new RunNetworkPolicies(true, "kube-system", "graal", "8080", "10.0.40.1/32:80+443", "app=graal-api");
        io.fabric8.kubernetes.api.model.networking.v1.NetworkPolicy policy =
                policies.render(this.renderer, workspaceModel("jupyter"), "wskey-run-network-boot", policies.platformNamespace());

        assertThat(policy.getMetadata().getLabels()).containsEntry("workspace_id", "ws-jupyter").doesNotContainKey("job_id");
        assertThat(policy.getSpec().getPodSelector().getMatchLabels()).containsExactly(Map.entry(RunNetworkPolicies.RUN_LABEL, "ws-jupyter"));
        assertThat(policy.getSpec().getIngress()).singleElement().satisfies(rule -> {
            assertThat(rule.getFrom()).hasSize(2);
            // Les seuls pods de graal-api (le relais), pas tout le namespace de la plateforme.
            assertThat(rule.getFrom().get(1).getNamespaceSelector().getMatchLabels())
                    .containsExactly(Map.entry("kubernetes.io/metadata.name", "graal"));
            assertThat(rule.getFrom().get(1).getPodSelector().getMatchLabels())
                    .containsExactly(Map.entry("app", "graal-api"));
        });
        // L'egress S3 d'un run vaut pour un notebook (données de la démo).
        assertThat(policy.getSpec().getEgress().stream().flatMap(rule -> rule.getTo().stream()).toList())
                .anySatisfy(peer -> assertThat(peer.getIpBlock()).isNotNull());
    }

    @Test
    @DisplayName("un type non repris (sas-studio, livecoding) ou une clé absente : 501, avant tout objet du cluster")
    void unservableWorkspacesAreFeatureDisabled() {
        KubernetesWorkspaceSchedulerAdapter.requireServable(WORKSPACE_KEYS, workspace("rstudio"));
        KubernetesWorkspaceSchedulerAdapter.requireServable(WORKSPACE_KEYS, workspace("zeppelin"));
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> KubernetesWorkspaceSchedulerAdapter.requireServable(WORKSPACE_KEYS, workspace("sas-studio")))
                .isInstanceOf(graal.systems.core.FeatureDisabledException.class).hasMessageContaining("workspace/sas-studio");
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> KubernetesWorkspaceSchedulerAdapter.requireServable(new graal.systems.core.WorkspaceKeys(""), workspace("jupyter")))
                .isInstanceOf(graal.systems.core.FeatureDisabledException.class).hasMessageContaining(graal.systems.core.WorkspaceKeys.FEATURE);
    }

    @Test
    @DisplayName("image d'un espace : tirée par digest, tag compris (ADR 0030) ; un tag seul est refusé avant tout objet")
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
     * Étapes préalables d'un job docker (2026-10-26, DockerInitStep) : un init-container par étape, APRÈS ceux de la
     * plateforme, dans l'ordre, conforme PSA, avec son image telle quelle, les secrets du job puis SA commande (la
     * valeur hostile reste une chaîne), /tmp et /workspace du pod, les ressources du type d'instance.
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
        assertThat(names).endsWith("step-artefacts", "step-catalogue");
        assertThat(names.indexOf("step-artefacts")).isGreaterThan(names.indexOf("pull-secrets-and-files"));

        Map<String, Object> catalogue = inits.get(names.indexOf("step-catalogue"));
        assertThat(catalogue.get("image")).isEqualTo("registry.example.com/dockerhub-proxy/outil/ingestion:2.0.1");
        assertThat(catalogue).doesNotContainKey("privileged");
        // run_as_user : l'uid de l'étape, non root ; une étape sans run_as_user garde l'uid du pod.
        assertThat((Map<String, Object>) catalogue.get("securityContext")).containsEntry("runAsUser", 1000).containsEntry("runAsNonRoot", true);
        assertThat((Map<String, Object>) inits.get(names.indexOf("step-artefacts")).get("securityContext")).doesNotContainKey("runAsUser");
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
     * ADR 0097 (2026-10-27) : la construction d'image de runtime par le locataire. PSA {@code restricted} sur les
     * deux conteneurs, rootfs en lecture seule, ni privilège ni root ; l'identifiant de poussée (clé
     * {@code GRAAL_REGISTRY_AUTH} du Secret du run) n'est monté QUE dans le conteneur de poussée, jamais dans
     * l'installation (code du locataire) ; aucun {@code imagePullSecrets}, aucun {@code secretKeyRef}.
     */
    @Test
    @SuppressWarnings("unchecked")
    void runtimeBuildIsCompliantAndTheCredentialStaysInThePushContainer() {
        String repository = "registry.example.com/graal-builds/energie-demo";
        graal.systems.system.RuntimeOptions options = new graal.systems.system.RuntimeOptions();
        options.setInstanceType("Standard_General_G4_v1");
        // model() résout l'image d'un job ordinaire ; celle de la construction est posée plus bas (image-builder).
        Map<String, Object> root = model(bashOptions());
        ((graal.systems.system.Job) root.get("job")).setOptions(options);
        Tenant tenant = (Tenant) root.get("tenant");
        tenant.getMetadata().set(graal.systems.system.RuntimeBuilds.KEY_REPOSITORY, repository);
        JobRun run = (JobRun) root.get("run");
        String base = "registry.example.com/graal-runtime/python:3.11";
        run.getMetadata().set(graal.systems.system.RuntimeBuilds.RUN_METADATA, graal.systems.system.RuntimeBuilds.spec("rt-1", "v1", "python",
                base, repository + "/runtime-rt-1", List.of("pandas==2.2.3", "tabulate==0.9.0")));
        root.put(RuntimeBuildRun.MODEL, RuntimeBuildRun.model(tenant, run,
                RuntimeBuildRun.Settings.of("https://packages.build.operateur.com/pypi/pypi-org/simple/", "python", "linux/amd64", "4Gi", ""),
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
        // Le Secret du run : un volume à UNE clé, monté dans le seul conteneur de poussée.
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
                .containsEntry("GRAAL_PIP_INDEX_URL", "https://packages.build.operateur.com/pypi/pypi-org/simple/");
        assertThat(env(driver)).containsEntry("GRAAL_BUILD_TARGET", repository + "/runtime-rt-1:run-id")
                .containsEntry("GRAAL_BUILD_BASE", base).containsEntry("GRAAL_BUILD_INSECURE", "false");
        // Les labels d'un run : le watcher, la NetworkPolicy et la CiliumNetworkPolicy du run les lisent.
        Map<String, Object> labels = (Map<String, Object>) ((Map<String, Object>) ((Map<String, Object>) ((Map<String, Object>)
                new Yaml(new SafeConstructor(new LoaderOptions())).<Map<String, Object>>load(rendered).get("spec")).get("template")).get("metadata")).get("labels");
        assertThat(labels).containsEntry("graal.systems/run-id", "run-id").containsEntry("pod_type", "main").containsEntry("job_id", "job-id");

        // La ConfigMap : des exigences validées, des scripts sans interpolation (aucune valeur du locataire).
        String scripts = this.renderer.renderFromTemplateAsString("runtime-build.scripts.yaml.ftl", root);
        Map<String, Object> data = (Map<String, Object>) new Yaml(new SafeConstructor(new LoaderOptions())).<Map<String, Object>>load(scripts).get("data");
        assertThat(data.get("requirements.txt")).isEqualTo("pandas==2.2.3\ntabulate==0.9.0\n");
        assertThat((String) data.get("install.sh")).startsWith("#!/bin/sh\n").contains("--only-binary=:all:", "pip check").doesNotContain("pandas");
        assertThat((String) data.get("run.sh")).startsWith("#!/bin/bash\n").contains("crane append", "GRAAL_RUN_RESULTS").doesNotContain("pandas");
    }

    // --- les assertions PSA ---------------------------------------------------------------------

    @SuppressWarnings("unchecked")
    private static void assertCompliant(String rendered) {
        Map<String, Object> spec = podSpec(rendered);

        Map<String, Object> pod = (Map<String, Object>) spec.get("securityContext");
        assertThat(pod).as("securityContext du pod").isNotNull();
        assertThat(pod).containsEntry("runAsNonRoot", true);
        assertThat(pod).containsKey("fsGroup");
        assertThat((Map<String, Object>) pod.get("seccompProfile")).containsEntry("type", "RuntimeDefault");

        List<Map<String, Object>> containers = new ArrayList<>();
        // `initContainers:` rendu sans élément (run sans identité ni bibliothèque) se lit null : aucun conteneur d'init.
        containers.addAll(java.util.Objects.requireNonNullElse((List<Map<String, Object>>) spec.get("initContainers"), List.of()));
        containers.addAll(java.util.Objects.requireNonNullElse((List<Map<String, Object>>) spec.get("containers"), List.of()));

        assertThat(containers).as("conteneurs du pod").isNotEmpty();

        containers.forEach(TemplateComplianceTest::assertContainerCompliant);
    }

    /**
     * Ni {@code allowPrivilegeEscalation} ni {@code capabilities} ne sont HERITABLES du pod : PSA
     * les exige sur chaque conteneur, et refuse le pod entier en nommant ceux qui manquent.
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

    // --- grafana, superset, metabase, zeppelin (2026-10-19, modèle de l'ADR 0028) ----------------

    /** Le modèle d'un espace dont l'origine publique est connue (posée par WorkspaceManager à la création). */
    private static Map<String, Object> publicWorkspaceModel(String type) {
        Map<String, Object> model = workspaceModel(type);
        ((graal.systems.system.Workspace) model.get("workspace")).setPublicUrl("https://ws-" + type + ".ws.dev.graal.systems/");
        return model;
    }

    /** Les variables du conteneur (valeur littérale, ou « valueFrom » pour une référence). */
    @SuppressWarnings("unchecked")
    private static Map<String, String> env(Map<String, Object> container) {
        Map<String, String> env = new java.util.LinkedHashMap<>();
        ((List<Map<String, Object>>) container.get("env")).forEach(e -> env.put(String.valueOf(e.get("name")),
                e.containsKey("valueFrom") ? "valueFrom:" + e.get("valueFrom") : String.valueOf(e.get("value"))));
        return env;
    }

    /** Commun aux quatre : PSA restricted, un conteneur Harbor, aucun Secret ni secretKeyRef, port 8080, volume borné. */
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
        assertThat(rendered).doesNotContain("secretKeyRef", "run-d-un-autre", "docker.io", "oauth2-proxy", "guard", "8443")
                .contains("containerPort: 8080", "sizeLimit: 10Gi", "sizeLimit: 1Gi");
        assertThat(env(container)).doesNotContainKeys("X", "Y");
        String service = this.renderer.renderFromTemplateAsString("workspace.service.yaml.ftl", model);
        assertThat(service).contains("port: 8080", "targetPort: 8080");
        return container;
    }

    @Test
    @DisplayName("espace grafana : authentification basique seule (compte graal, identifiant dérivé), ni anonyme, ni auth.proxy, ni JWT, ni inscription ; 0.0.0.0:8080")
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
    @DisplayName("espace superset : l'en-tête d'identité n'est cru qu'avec l'identifiant dérivé (comparé en temps constant) ; refus de démarrer sans lui ; 0.0.0.0:8080")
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
        // L'ancien garde de l'image (en-tête cru depuis 127.0.0.1) est remplacé, pas ajouté.
        assertThat(config).doesNotContain("REMOTE_ADDR").doesNotContain("_TRUSTED_PEERS");
        List<String> args = (List<String>) container.get("args");
        assertThat(args).hasSize(3).startsWith("/bin/bash", "-c");
        assertThat(args.get(2)).contains("umask 077", "\"$GRAAL_SUPERSET_CONFIG\" > \"$SUPERSET_CONFIG_PATH\"",
                "exec /usr/local/bin/graal-superset-start");
    }

    @Test
    @DisplayName("espace metabase : AUCUN identifiant dans le pod (compte local amorcé par graal-api), 0.0.0.0:8080, base sur le volume de l'espace")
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
    @DisplayName("espace zeppelin : Shiro authcBasic, compte graal = identifiant dérivé (refus sans), écoute sur l'IP du pod (bind-loopback), origine WebSocket = celle de l'espace")
    @SuppressWarnings("unchecked")
    void aZeppelinWorkspaceIsCompliant() {
        Map<String, Object> container = assertToolWorkspace("zeppelin", publicWorkspaceModel("zeppelin"));
        Map<String, String> env = env(container);
        assertThat(env).containsEntry("GRAAL_TOOL_CREDENTIAL", WORKSPACE_KEYS.toolCredential("zeppelin", "ws-zeppelin"))
                .containsEntry("ZEPPELIN_ADDR", "$(POD_IP)").containsEntry("ZEPPELIN_PORT", "8080")
                .containsEntry("ZEPPELIN_CONF_DIR", "/tmp/zeppelin/graal-conf")
                .containsEntry("ZEPPELIN_ALLOWED_ORIGINS", "https://ws-zeppelin.ws.dev.graal.systems");
        assertThat(env.get("POD_IP")).contains("status.podIP");
        // POD_IP AVANT ZEPPELIN_ADDR : Kubernetes ne développe $(VAR) que vers une variable déjà déclarée.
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

    // --- outillage ------------------------------------------------------------------------------

    @SuppressWarnings("unchecked")
    private static Map<String, Object> podSpec(String rendered) {
        Map<String, Object> document = (Map<String, Object>)
                new Yaml(new SafeConstructor(new LoaderOptions())).load(rendered);
        assertThat(document).as("le YAML rendu").isNotNull();
        Map<String, Object> spec = (Map<String, Object>) document.get("spec");
        Map<String, Object> template = (Map<String, Object>) spec.get("template");
        return (Map<String, Object>) template.get("spec");
    }

    /**
     * Lot L04 (2026-10-10) : les types JVM, flux, Hadoop et docker du registre §0, et Flink en cluster
     * standalone. Chacun rend un pod PSA {@code restricted}, avec le ServiceAccount de la plateforme
     * sans jeton, le label du run, son label {@code type} et aucun Secret hors celui du run ; rootfs en
     * lecture seule, sauf pour l'image du projet d'un job docker, dont l'UID est imposé.
     */
    @org.junit.jupiter.params.ParameterizedTest(name = "{0} : conforme PSA restricted, SA sans jeton, label du run")
    @org.junit.jupiter.params.provider.ValueSource(strings = {"spring-batch", "spring-cloud-data-flow",
            "akka-data-pipeline", "beam", "beam-flink", "beam-python", "beam-python-flink", "pulsar", "apachehadoop", "apachemapreduce",
            "apachesqoop", "hive", "docker-oneshot", "flink-standalone", "hdfs-copy", "iceberg-migration", "compare", "kafka-mirror", "hive-distribue", "apachesqoop-distribue"})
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
            // Les secrets du job en variables d'environnement (fragment POSIX), PUIS la commande de l'utilisateur.
            assertThat((String) command.get(2)).startsWith("if [ -f /workspace/secrets/unseal.properties ]; then")
                    .endsWith("\nfi\npython -m traitement \"$@\"");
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
            case "hive-distribue" -> "hive";
            case "apachesqoop-distribue" -> "apachesqoop";
            default -> type;
        };
        assertThat((Map<String, Object>) ((Map<String, Object>) job.get("metadata")).get("labels")).containsEntry("type", expectedType);
        Map<String, Object> podLabels = (Map<String, Object>) ((Map<String, Object>) ((Map<String, Object>) job.get("spec"))
                .get("template")).get("metadata");
        assertThat((Map<String, Object>) podLabels.get("labels")).containsEntry(RunNetworkPolicies.RUN_LABEL, "run-id")
                .containsEntry("type", expectedType);
    }

    /**
     * Le cluster Flink standalone du run (ADR 0044) : JobManager et TaskManagers en Deployments PSA
     * {@code restricted}, rootfs en lecture seule, SA de la plateforme sans jeton, label du run (la
     * NetworkPolicy du run les englobe) ; aucun environnement, label ni secret de l'utilisateur.
     */
    @org.junit.jupiter.params.ParameterizedTest(name = "{0} : Deployment du cluster Flink conforme")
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
            // §3.22 : les TaskManagers d'un pipeline Beam PYTHON tournent flink-beam ; le JobManager reste sur flink.
            String expectedImage = type.equals("beam-python-flink") && template.contains("taskmanager")
                    ? "registry.example.com/graal-runtime/flink-beam:1" : "registry.example.com/graal-runtime/flink:1";
            assertThat(container.get("image")).isEqualTo(type.equals("flink-standalone") ? container.get("image") : expectedImage);
            assertThat(container.get("image")).asString().contains("/graal-runtime/flink");
            assertThat(rendered).doesNotContain("GRAAL_ENV").doesNotContain("equipe").doesNotContain("secretKeyRef")
                    .doesNotContain("imagePullSecrets");
            assertThat((List<Map<String, Object>>) spec.get("volumes")).noneMatch(v -> v.containsKey("secret"));
            Map<String, Object> document = (Map<String, Object>) new Yaml(new SafeConstructor(new LoaderOptions())).load(rendered);
            Map<String, Object> podLabels = (Map<String, Object>) ((Map<String, Object>) ((Map<String, Object>) ((Map<String, Object>)
                    document.get("spec")).get("template")).get("metadata")).get("labels");
            assertThat(podLabels).containsEntry(RunNetworkPolicies.RUN_LABEL, "run-id").containsEntry("run_id", "run-id");
        }
    }

    @Test
    @DisplayName("python : requirements.txt d'abord hors ligne, réseau borné ensuite — jamais un pip qui attend 400 s")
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
        // Mesure du 2026-10-01 sur dev : un pip nu partait sur le réseau, que graal-run n'a pas, et attendait
        // son délai à chaque essai — ~400 s par run low-code.
        int offline = script.indexOf("pip3 install --no-index -r /workspace/requirements.txt");
        int network = script.indexOf("pip3 install --retries 1 --timeout 10 -r /workspace/requirements.txt");
        assertThat(offline).as("installation hors ligne").isGreaterThanOrEqualTo(0);
        assertThat(network).as("essai réseau borné, après").isGreaterThan(offline);
        assertThat(script).doesNotContain("&& pip3 install -r /workspace/requirements.txt");
    }

    private String render(Options options) {
        return render(model(options));
    }

    /**
     * Migration de base (2026-10-02) : le mot de passe de la base cible, le secret de l'identité et le
     * mot de passe git étaient écrits EN CLAIR dans les ConfigMaps du run (liquibase.properties,
     * run.sh), qui restent dans graal-run après lui ; le script appelait aussi `curl -vvv -k` (jeton
     * dans le journal, TLS non vérifié). Désormais : Secret du run, lu par secretKeyRef.
     */
    @Test
    void databaseMigrationKeepsItsSecretsOutOfConfigMaps() throws Exception {
        Map<String, Object> root = TemplateTypes.withJobType(TemplateModels.prepared(TemplateModels.job(TemplateModels.options("database-migration"))));
        root.remove("initContainers");
        String configMaps = IOUtils.toString(this.renderer.renderFromTemplate("database-migration.configuration.yaml.ftl", root), StandardCharsets.UTF_8)
                + IOUtils.toString(this.renderer.renderFromTemplate("database-migration.run.sh.yaml.ftl", root), StandardCharsets.UTF_8);
        assertThat(configMaps)
                .doesNotContain("changeme")          // secret de l'identité
                .doesNotContain("jeton-factice")     // mot de passe git
                .doesNotContainPattern("(?m)^\\s*password:\\s*\\S")
                .doesNotContain("-vvv").doesNotContain(" -k ");
        String job = render(root);
        assertThat(job).contains("- name: LIQUIBASE_COMMAND_PASSWORD")
                .contains("key: GRAAL_DATABASE_PASSWORD").contains("key: GRAAL_IDENTITY_SECRET")
                .doesNotContain("changeme").doesNotContain("jeton-factice");
    }

    /**
     * Projet SAS en dépôt git privé (2026-10-19) : le mot de passe n'est ni dans la ConfigMap (run.sh, sans
     * program.sas quand le job n'a pas de lignes) ni dans le Job ; le conteneur le lit par secretKeyRef dans le
     * Secret du run, et rien ne le monte sous /etc/graal-sas.
     */
    @Test
    @DisplayName("sas en dépôt git : mot de passe par secretKeyRef seulement, ConfigMap sans program.sas ni mot de passe")
    @SuppressWarnings("unchecked")
    void sasGitProjectKeepsItsPasswordOutOfTheSpec() throws Exception {
        Map<String, Object> root = TemplateModels.prepared(TemplateModels.job(TemplateModels.options("sas-git")));
        root.remove("initContainers");
        String configMap = IOUtils.toString(this.renderer.renderFromTemplate("sas.run.sh.yaml.ftl", root), StandardCharsets.UTF_8);
        Map<String, Object> data = (Map<String, Object>) ((Map<String, Object>) new Yaml(new SafeConstructor(new LoaderOptions()))
                .load(configMap)).get("data");
        assertThat(data).containsOnlyKeys("run.sh");
        String job = render(root);
        assertThat(configMap + job).doesNotContain("jeton-git-factice");
        assertThat(job).contains("- name: GRAAL_GIT_PASSWORD")
                .contains("valueFrom: { secretKeyRef: { name: \"key-run-credentials\", key: GRAAL_GIT_PASSWORD } }")
                .doesNotContain("/etc/graal-sas/program.sas");
    }

    /**
     * ADR 0110 : un job dlt en dépôt git PRIVÉ. Le mot de passe n'apparaît NULLE PART (ni Job, ni ConfigMap) ; le SEUL
     * conteneur qui le reçoit est l'init-container {@code git-clone} de la plateforme (secretKeyRef vers le Secret du
     * run), rootfs en lecture seule, dans l'image dlt de la plateforme même si le job pose un {@code docker_image} ; ni le
     * conteneur principal ni un autre init-container ne le voient. Le clone se fait par GIT_ASKPASS : jamais d'URL
     * porteuse d'identifiant, et le script efface l'aide en sortie (trap).
     */
    @Test
    @DisplayName("dlt en dépôt git : GRAAL_GIT_PASSWORD dans l'init-container git-clone seul, rien en clair")
    @SuppressWarnings("unchecked")
    void dltGitPasswordStaysInTheGitCloneInitContainer() throws Exception {
        Options options = TemplateModels.options("dlt-git");
        options.setDockerImage("registry.example.com/graal-client/image-du-client:1");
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
        // Le docker_image du job ne vaut que pour le conteneur principal, jamais pour celui qui tient le mot de passe.
        assertThat(String.valueOf(main.get("image"))).isEqualTo("registry.example.com/graal-client/image-du-client:1");

        // Dépôt public : le même init-container, sans aucune référence au Secret du run.
        Map<String, Object> publicRoot = TemplateModels.prepared(TemplateModels.job(TemplateModels.options("dlt")));
        publicRoot.remove("initContainers");
        String open = render(publicRoot);
        assertCompliant(open);
        assertThat(open).contains("- name: git-clone").doesNotContain("GRAAL_GIT_PASSWORD");
    }

    /**
     * ADR 0118 : dbmate et dbt tirés d'un dépôt PRIVÉ, mêmes garanties que dlt : le mot de passe git n'existe que dans
     * l'init-container {@code git-clone} de la plateforme (image dlt, même si le job pose un {@code docker_image}) ;
     * le conteneur principal et les autres init-containers ne le voient pas, aucun clair dans le Job ni le ConfigMap.
     */
    @org.junit.jupiter.params.ParameterizedTest(name = "{0} : GRAAL_GIT_PASSWORD dans git-clone seul")
    @org.junit.jupiter.params.provider.ValueSource(strings = {"dbmate-git", "dbt-git"})
    @SuppressWarnings("unchecked")
    void dbmateAndDbtGitPasswordStaysInTheGitCloneInitContainer(String type) throws Exception {
        Options options = TemplateModels.options(type);
        options.setDockerImage("registry.example.com/graal-client/image-du-client:1");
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
     * Run réel sur k3d du 2026-10-06 : un locataire sans métadonnée {@code api-endpoint} (energie-demo sur
     * la pile A) faisait échouer le rendu de {@code database-migration.run.sh}, donc {@code POST /jobs/{id}/runs}
     * en 500. Le script publie désormais le changelog à {@code apiInternalUrl}, comme pull-secrets-and-files.
     */
    @Test
    @DisplayName("database-migration : publie le changelog à apiInternalUrl, même sans api-endpoint au locataire")
    void databaseMigrationUsesTheInternalApiUrl() throws Exception {
        Map<String, Object> root = TemplateTypes.withJobType(TemplateModels.prepared(TemplateModels.job(TemplateModels.options("database-migration"))));
        graal.systems.core.Tenant tenant = (graal.systems.core.Tenant) root.get("tenant");
        tenant.getMetadata().any().remove("api-endpoint");
        tenant.getMetadata().any().remove("api-endpoint-internal");
        String runSh = IOUtils.toString(this.renderer.renderFromTemplate("database-migration.run.sh.ftl", root), StandardCharsets.UTF_8);
        assertThat(runSh).contains("'http://graal-api.graal.svc.cluster.local:8080/api/v1/datawarehouses/dwh-id/changes'");
    }

    @Test
    @DisplayName("sas (ADR 0052) : plus d'init-container sas-code ; le programme est monté en lecture seule ; ERROR (2) et hors liste (3) font échouer le Job sans nouvel essai")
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
        assertThat(spec.get("restartPolicy")).as("podFailurePolicy exige restartPolicy: Never").isEqualTo("Never");
        Map<String, Object> main = ((List<Map<String, Object>>) spec.get("containers")).get(0);
        assertThat((List<Map<String, Object>>) main.get("volumeMounts")).anySatisfy(m -> {
            assertThat(m).containsEntry("mountPath", "/etc/graal-sas/program.sas").containsEntry("subPath", "program.sas")
                    .containsEntry("readOnly", true);
        });
        assertThat(String.valueOf(main.get("image"))).contains("graal-runtime/sas");
        // les autres types n'ont pas de politique d'échec par code
        assertThat(render(TemplateModels.prepared(TemplateModels.job(TemplateModels.options("python")))))
                .doesNotContain("podFailurePolicy");
    }

    @Test
    @SuppressWarnings("unchecked")
    @DisplayName("pont YARN réparti : un pod de conteneur est PSA restricted, rootfs figé, identifiants par le Secret du run")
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

    /** Le modèle d'un run de test de connexion, comme submit() le pose (ADR 0071, addendum du 2026-11-04). */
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
    @DisplayName("test de connexion par un run (ADR 0071 addendum) : pod conforme, le secret n'arrive QUE par secretKeyRef du Secret du run")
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
        // Un run ordinaire n'a pas cette variable.
        assertThat(render(bashOptions())).doesNotContain(graal.systems.system.ConnectionTestRuns.SECRET_ENV);
    }

    @Test
    @DisplayName("test de connexion : run.sh = la sonde de la plateforme, recopiée telle quelle ; l'URL est un mot shell inerte")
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
    @DisplayName("ADR 0114, K4 : le run du test d'une connexion kerbérisée — conforme, image du client du geste, ticket par kinit "
            + "(4 essais), AUCUN secret de sonde, la keytab dans le seul kinit, run.sh = la sonde Kerberos")
    @SuppressWarnings("unchecked")
    void kerberizedConnectionProbeRunCarriesTheTicketAndNoSecret() throws Exception {
        graal.systems.system.DataConnection c = new graal.systems.system.DataConnection();
        c.setId("conn-k");
        c.setType(graal.systems.system.DataConnection.HDFS);
        c.setHost("nn.equipe-data.svc.cluster.local");
        c.setKerberosPrincipal("graal-svc@EXAMPLE.COM");
        c.setKerberosKdcs(List.of("kdc.example.com"));
        Job stored = graal.systems.system.ConnectionTestRuns.newTestJob("Standard_General_G4_v1", 120);
        stored.setId("job-id");
        stored.setProjectId("project-id");
        Job job = graal.systems.system.ConnectionTestRuns.canonicalJob(stored, "conn-k", "Standard_General_G4_v1", 120);
        Map<String, Object> root = model(job.getOptions());
        root.put("job", job);
        root.remove("identity");
        root.put("image", "registry.example.com/graal-runtime/hadoop:banc");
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
        assertThat(main.get("image")).isEqualTo("registry.example.com/graal-runtime/hadoop:banc");
        // Revue sécurité de K4 (2026-11-25) : la keytab du Secret du run ne vit pas une heure après la fin du test.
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
    @DisplayName("job docker (suite de #934) : aucun run.sh, ni volume ni ConfigMap `<clé>-run-configmap` — un autre type la garde")
    void aDockerJobHasNoRunShConfigMap() throws Exception {
        String docker = IOUtils.toString(this.renderer.renderFromTemplate("job.yaml.ftl",
                TemplateModels.prepared(TemplateModels.job(TemplateModels.options("docker")))), StandardCharsets.UTF_8);
        assertThat(docker).doesNotContain("run-configmap").doesNotContain("run-command-volume");
        String python = IOUtils.toString(this.renderer.renderFromTemplate("job.yaml.ftl",
                TemplateModels.prepared(TemplateModels.job(TemplateModels.options("python")))), StandardCharsets.UTF_8);
        assertThat(python).contains("run-configmap").contains("run-command-volume");
        // Et l'ordonnanceur ne la crée plus (preDocker) : rien ne rend plus ce gabarit hors des bancs et des goldens.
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
        // NetworkUtils pose cette entree en production : { ip_raw, port }.
        root.put("apiserver", Map.of("ip_raw", "10.43.0.1", "port", 443));
        // S6 : ce que run() pose depuis le RuntimeImageResolver (ADR 0016).
        root.put("image", TestRuntimeImages.resolver().resolve(job));
        root.put("toolboxImage", TestRuntimeImages.resolver().toolbox());
        root.put("lowcodeImage", "registry.example.com/graal-runtime/lowcode:0");
        return root;
    }

    /**
     * ADR 0114, lot K2 (PR 3) : une identité {@code password}. Le MOT DE PASSE n'est lu (secretKeyRef
     * {@code GRAAL_KRB5_PASSWORD}) que par l'init-container {@code kinit} ; il vit dans le volume en mémoire de la keytab,
     * monté par {@code kinit} et {@code krb5-renew} SEULS ; aucun autre conteneur, init-container ou sidecar ne nomme la clé ni
     * le volume ; ni la keytab ni sa clé n'apparaissent ; le Job échoue sans nouvel essai sur une panne définitive (mot de
     * passe faux : verrouillage AD).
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
        // Le mot de passe va sur l'entrée de kinit, depuis le fichier du volume, au renouvellement comme à l'ouverture.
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
