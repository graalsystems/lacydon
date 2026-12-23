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
 * fix/lowcode-definition (2026-09-29): the pod of a low-code run carries NEITHER the DAG definition NOR
 * its S3 keys. Before, {@code preLowCode} copied the definition into the model and
 * {@code low-code.yaml.ftl} pasted it into the init container's command (heredoc {@code OTT}):
 * readable with {@code kubectl get pod -o yaml} from {@code graal-run}, where workspaces have
 * an {@code edit} RoleBinding.
 *
 * <p>The test's job still carries keys in its definition — the case of a job written before the
 * fix. The rendering goes through the SAME translation as production
 * ({@code KubernetesJobSchedulerAdapter#lowCodeTranslation}). The values are inert markers.</p>
 */
class LowCodePodSpecTest {

    private static final String ACCESS = "PLACEHOLDER-ACCESS-NOT-A-KEY";
    private static final String SECRET = "PLACEHOLDER-SECRET-NOT-A-KEY";
    private static final String MARKER = "dag-marker-task";

    private final FreemarkerRenderer renderer = new FreemarkerRenderer(Optional.empty());

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"pandas", "pyspark"})
    @DisplayName("the rendered pod contains neither secret_key, nor access_key, nor the definition")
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

        // The init container sends only the reference of its run.
        @SuppressWarnings("unchecked")
        Map<String, Object> lowCode = ((List<Map<String, Object>>) spec.get("initContainers")).stream()
                .filter(c -> "low-code".equals(c.get("name"))).findFirst().orElseThrow();
        // SEC-5 (2026-10-06): the script is fixed, the values arrive through the environment.
        assertThat(String.valueOf(lowCode.get("command")))
                .contains("--form \"job_id=$GRAAL_JOB_ID\"").contains("--form \"run_id=$GRAAL_RUN_ID\"")
                .contains("/api/v1/code?download&source=etl&destination=$GRAAL_LOWCODE_MODE")
                .doesNotContain("job-id").doesNotContain(mode);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> lowCodeEnv = (List<Map<String, Object>>) lowCode.get("env");
        assertThat(lowCodeEnv).anySatisfy(e -> assertThat(e).containsEntry("name", "GRAAL_JOB_ID").containsEntry("value", "job-id"));
        assertThat(lowCodeEnv).anySatisfy(e -> assertThat(e).containsEntry("name", "GRAAL_RUN_ID").containsEntry("value", "run-id"));
        assertThat(lowCodeEnv).anySatisfy(e -> assertThat(e).containsEntry("name", "GRAAL_LOWCODE_MODE").containsEntry("value", mode));

        // The main container reads its S3 credentials by secretKeyRef to the run's Secret.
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
    @DisplayName("the translation of the low-code job no longer carries the definition")
    void translationDropsTheDefinition(String mode) {
        LowCodeOptions options = (LowCodeOptions) TemplateModels.options("lowcode-" + mode);
        Job translated = KubernetesJobSchedulerAdapter.lowCodeTranslation(TemplateModels.job(options), options);
        assertThat(translated.getMetadata().any()).containsOnlyKeys("lowcode", "mode").containsEntry("mode", mode);
    }
}
