// SPDX-License-Identifier: Apache-2.0
package graal.systems.system.scheduler.k8s;

import graal.systems.common.FreemarkerRenderer;
import graal.systems.system.Job;
import graal.systems.system.LowCodeOptions;
import org.apache.commons.io.IOUtils;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * fix/lowcode-definition (2026-09-29) : le pod d'un run low-code ne porte NI la définition du DAG, NI
 * ses clés S3. Avant, {@code preLowCode} recopiait la définition dans le modèle et
 * {@code low-code.yaml.ftl} la collait dans la commande de l'init-container (heredoc {@code OTT}) :
 * lisible par {@code kubectl get pod -o yaml} depuis {@code graal-run}, où les espaces de travail ont
 * un RoleBinding {@code edit}.
 *
 * <p>Le job du test porte encore des clés dans sa définition — le cas d'un job écrit avant le
 * correctif. Le rendu passe par la MÊME traduction que la production
 * ({@code KubernetesJobSchedulerAdapter#lowCodeTranslation}). Les valeurs sont des marqueurs inertes.</p>
 */
class LowCodePodSpecTest {

    private static final String ACCESS = "PLACEHOLDER-ACCESS-NOT-A-KEY";
    private static final String SECRET = "PLACEHOLDER-SECRET-NOT-A-KEY";
    private static final String MARKER = "tache-marqueur-du-dag";

    private final FreemarkerRenderer renderer = new FreemarkerRenderer(Optional.empty());

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"pandas", "pyspark"})
    @DisplayName("le pod rendu ne contient ni secret_key, ni access_key, ni la définition")
    void renderedPodCarriesNeitherDefinitionNorKeys(String mode) throws Exception {
        LowCodeOptions options = (LowCodeOptions) TemplateModels.options("lowcode-" + mode);
        options.setDefinition(JsonMapper.builder().build().readTree("""
                {"id": "dag", "tasks": [{"id": "%s", "type": "read", "params": {"type": "file",
                  "object": {"type": "parquet", "path": "raw/x"},
                  "connector": {"type": "s3", "options": {"bucket": "energie-demo",
                    "access_key": "%s", "secret_key": "%s"}}}}]}
                """.formatted(MARKER, ACCESS, SECRET)));
        Job job = TemplateModels.job(options);

        Map<String, Object> root = TemplateModels.prepared(job);
        String pod = IOUtils.toString(this.renderer.renderFromTemplate("job.yaml.ftl", TemplateTypes.withJobType(root)), StandardCharsets.UTF_8);

        assertThat(pod).doesNotContain("secret_key").doesNotContain("access_key")
                .doesNotContain(ACCESS).doesNotContain(SECRET)
                .doesNotContain(MARKER).doesNotContain("definition.json").doesNotContain("<<'OTT'");

        @SuppressWarnings("unchecked")
        Map<String, Object> spec = (Map<String, Object>) ((Map<String, Object>) ((Map<String, Object>)
                ((Map<String, Object>) new Yaml(new SafeConstructor(new LoaderOptions())).load(pod)).get("spec")).get("template")).get("spec");

        // L'init-container n'envoie que la référence de son run.
        @SuppressWarnings("unchecked")
        Map<String, Object> lowCode = ((List<Map<String, Object>>) spec.get("initContainers")).stream()
                .filter(c -> "low-code".equals(c.get("name"))).findFirst().orElseThrow();
        // SEC-5 (2026-10-06) : le script est fixe, les valeurs arrivent par l'environnement.
        assertThat(String.valueOf(lowCode.get("command")))
                .contains("--form \"job_id=$GRAAL_JOB_ID\"").contains("--form \"run_id=$GRAAL_RUN_ID\"")
                .contains("/api/v1/code?download&source=etl&destination=$GRAAL_LOWCODE_MODE")
                .doesNotContain("job-id").doesNotContain(mode);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> lowCodeEnv = (List<Map<String, Object>>) lowCode.get("env");
        assertThat(lowCodeEnv).anySatisfy(e -> assertThat(e).containsEntry("name", "GRAAL_JOB_ID").containsEntry("value", "job-id"));
        assertThat(lowCodeEnv).anySatisfy(e -> assertThat(e).containsEntry("name", "GRAAL_RUN_ID").containsEntry("value", "run-id"));
        assertThat(lowCodeEnv).anySatisfy(e -> assertThat(e).containsEntry("name", "GRAAL_LOWCODE_MODE").containsEntry("value", mode));

        // Le conteneur principal lit ses identifiants S3 par secretKeyRef vers le Secret du run.
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> env = (List<Map<String, Object>>) ((List<Map<String, Object>>) spec.get("containers")).get(0).get("env");
        assertThat(env).filteredOn(e -> String.valueOf(e.get("name")).startsWith("AWS_ACCESS_KEY_ID") || String.valueOf(e.get("name")).startsWith("AWS_SECRET_ACCESS_KEY"))
                .hasSize(2)
                .allSatisfy(e -> {
                    assertThat(e).doesNotContainKey("value");
                    @SuppressWarnings("unchecked")
                    Map<String, Object> ref = (Map<String, Object>) ((Map<String, Object>) e.get("valueFrom")).get("secretKeyRef");
                    assertThat(ref.get("name")).isEqualTo("key-run-credentials");
                    assertThat(String.valueOf(ref.get("key"))).startsWith("LOWCODE_S3_");
                });
        assertThat(env).anySatisfy(e -> {
            assertThat(e.get("name")).isEqualTo("AWS_ENDPOINT_URL");
            assertThat(e.get("value")).isEqualTo("http://host.k3d.internal:8333");
        });
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"pandas", "pyspark"})
    @DisplayName("la traduction du job low-code ne porte plus la définition")
    void translationDropsTheDefinition(String mode) {
        LowCodeOptions options = (LowCodeOptions) TemplateModels.options("lowcode-" + mode);
        Job translated = KubernetesJobSchedulerAdapter.lowCodeTranslation(TemplateModels.job(options), options);
        assertThat(translated.getMetadata().any()).containsOnlyKeys("lowcode", "mode").containsEntry("mode", mode);
    }
}
