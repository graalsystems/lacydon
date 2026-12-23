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
import graal.systems.system.Job;
import graal.systems.system.Options;
import graal.systems.system.json.CoreJacksonConfigurer;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Test bench for the public examples ({@code graalsystems/examples}): each example's {@code job.json},
 * deserialized by the SAME Jackson as the API ({@link CoreJacksonConfigurer}), then rendered by the SAME
 * {@code <type>.run.sh.yaml.ftl} template as the scheduler, with the model of {@link TemplateModels}
 * (that of the golden files). The resulting {@code run.sh} is written next to it, to be executed in the runtime
 * image under pod conditions ({@code docker run --read-only --user 10001 --cap-drop ALL}).
 *
 * <p>Skipped without {@code -Dexamples.dir=<clone of graalsystems/examples>}; output in
 * {@code -Dexamples.out} (default {@code target/example-run-scripts}). This test does not prove that
 * the example runs: it proves that its {@code job.json} is accepted as is by the API model and
 * yields the script the test bench executes.</p>
 */
class ExampleRunScriptsTest {

    /** The {@code run.sh} template of each type, as {@link GoldenTemplatesTest} pins it. */
    static final Map<String, String> RUN_TEMPLATE = Map.ofEntries(
            Map.entry("bash", "bash.run.sh.yaml.ftl"),
            Map.entry("python", "python.run.sh.yaml.ftl"),
            Map.entry("spark", "spark.run.sh.yaml.ftl"),
            Map.entry("dbt", "dbt.run.sh.yaml.ftl"),
            Map.entry("dask", "dask.run.sh.yaml.ftl"),
            Map.entry("ray", "ray.run.sh.yaml.ftl"),
            Map.entry("flink", "flink.run.sh.yaml.ftl"),
            Map.entry("database-migration", "database-migration.run.sh.yaml.ftl"),
            Map.entry("hive", "hive.run.sh.yaml.ftl"),
            Map.entry("apachehadoop", "hadoop.jar.run.sh.yaml.ftl"),
            Map.entry("apachemapreduce", "hadoop.jar.run.sh.yaml.ftl"),
            Map.entry("apachesqoop", "sqoop.run.sh.yaml.ftl"),
            Map.entry("beam", "jvm.run.sh.yaml.ftl"),
            Map.entry("spring-batch", "jvm.run.sh.yaml.ftl"),
            Map.entry("spring-cloud-data-flow", "jvm.run.sh.yaml.ftl"),
            Map.entry("akka-data-pipeline", "jvm.run.sh.yaml.ftl"),
            Map.entry("pulsar", "pulsar.run.sh.yaml.ftl"),
            Map.entry("notebook", "notebook.run.sh.yaml.ftl"),
            Map.entry("docker", "continuous.job.run.sh.yaml.ftl"),
            Map.entry("knime", "knime.run.sh.yaml.ftl"),
            Map.entry("airflow", "airflow.run.sh.yaml.ftl"),
            Map.entry("sas", "sas.run.sh.yaml.ftl"));

    private final FreemarkerRenderer renderer = new FreemarkerRenderer(Optional.empty());
    private final ObjectMapper mapper = mapper();

    private static ObjectMapper mapper() {
        JsonMapper.Builder builder = JsonMapper.builder();
        CoreJacksonConfigurer.configure(builder);
        return builder.build();
    }

    @Test
    void rendersTheRunScriptOfEveryExample() throws IOException {
        String dir = System.getProperty("examples.dir");
        Assumptions.assumeTrue(dir != null && !dir.isBlank(), "-Dexamples.dir absent: examples test bench skipped");
        Path out = Path.of(System.getProperty("examples.out", "target/example-run-scripts"));
        List<Path> jobs;
        try (Stream<Path> walk = Files.walk(Path.of(dir), 3)) {
            jobs = walk.filter(p -> p.getFileName().toString().matches("job(\\..+)?\\.json"))
                    .filter(p -> !p.getFileName().toString().endsWith(".local.json"))
                    .filter(p -> !p.toString().contains("/target/") && !p.toString().contains("/node_modules/"))
                    .sorted().toList();
        }
        List<String> rendered = new ArrayList<>();
        for (Path file : jobs) {
            // The <PLACEHOLDERS> that deploy.sh fills in: an allowed image for <IMAGE>, a token for the rest.
            String text = Files.readString(file, StandardCharsets.UTF_8)
                    .replace("<IMAGE>", "registry.example.com/graal-examples/image:1")
                    .replaceAll("<([A-Z][A-Z0-9_]*)>", "bench-$1");
            JsonNode json = this.mapper.readTree(text);
            String type = json.path("options").path("type").asString();
            String template = RUN_TEMPLATE.get(type);
            if ("lowcode".equals(type)) {
                // The mode's template, as preLowCode does: pyspark → spark.run.sh, pandas → python.run.sh (golden lowcode-*).
                String mode = json.path("options").path("mode").asString();
                template = "pyspark".equals(mode) ? "spark.run.sh.yaml.ftl" : "pandas".equals(mode) ? "python.run.sh.yaml.ftl" : null;
            }
            if (template == null) {
                continue;
            }
            Options options = this.mapper.treeToValue(json.get("options"), Options.class);
            if (options.getDockerImage() == null) {
                // The golden model knows only the default images (python, spark, bash): the image
                // does not go into run.sh, the test bench runs it in ITS runtime image.
                options.setDockerImage("registry.example.com/graal-runtime/" + type + ":bench");
            }
            if (!TemplateModels.instanceTypes().containsKey(options.getInstanceType())) {
                // The golden model's catalog: 2 vCPU, 8 GiB, the templating of the example's sizes.
                options.setInstanceType(TemplateModels.INSTANCE_TYPE);
            }
            Job job = TemplateModels.job(options);
            job.setName(json.path("name").asString(job.getName()));
            List<String> parameters = new ArrayList<>();
            json.path("parameters").forEach(p -> parameters.add(p.asString()));
            job.setParameters(parameters);
            Map<String, Object> root = TemplateModels.prepared(job);
            // A run launched without parameters, and without the golden files' fictitious library `lib/extra.jar`: the
            // main file keeps the model's name (`app/main.jar`, `src/main.py`…), which the test bench puts in place.
            ((graal.systems.system.JobRun) root.get("run")).setParameters(List.of());
            if (root.get("libraries") instanceof List<?> libraries && !libraries.isEmpty() && root.containsKey("main_file")) {
                root.put("libraries", List.of());
            }
            String yaml = this.renderer.renderFromTemplateAsString(template, root);
            String name = Path.of(dir).relativize(file).toString()
                    .replace(".json", "").replace('/', '_');
            Path target = out.resolve(name);
            Files.createDirectories(target);
            Files.writeString(target.resolve("configmap.yaml"), yaml, StandardCharsets.UTF_8);
            Files.writeString(target.resolve("type"), type, StandardCharsets.UTF_8);
            rendered.add(name + " (" + type + ")");
        }
        System.out.println("[examples] rendered: " + rendered);
        assertThat(rendered).isNotEmpty();
    }
}
