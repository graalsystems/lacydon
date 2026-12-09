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
 * Banc des exemples publics ({@code graalsystems/examples}) : le {@code job.json} de chaque exemple,
 * désérialisé par le MÊME Jackson que l'API ({@link CoreJacksonConfigurer}), puis rendu par le MÊME
 * gabarit {@code <type>.run.sh.yaml.ftl} que l'ordonnanceur, avec le modèle de {@link TemplateModels}
 * (celui des golden). Le {@code run.sh} obtenu est écrit à côté, pour être exécuté dans l'image de
 * runtime en conditions de pod ({@code docker run --read-only --user 10001 --cap-drop ALL}).
 *
 * <p>Sauté sans {@code -Dexamples.dir=<clone de graalsystems/examples>} ; sortie dans
 * {@code -Dexamples.out} (défaut {@code target/example-run-scripts}). Ce test ne prouve pas que
 * l'exemple tourne : il prouve que son {@code job.json} est accepté tel quel par le modèle de l'API et
 * donne le script que le banc exécute.</p>
 */
class ExampleRunScriptsTest {

    /** Le gabarit {@code run.sh} de chaque type, tel que {@link GoldenTemplatesTest} le fige. */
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
        Assumptions.assumeTrue(dir != null && !dir.isBlank(), "-Dexamples.dir absent : banc des exemples sauté");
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
            // Les <PLACEHOLDERS> que deploy.sh remplit : une image autorisée pour <IMAGE>, un jeton pour le reste.
            String text = Files.readString(file, StandardCharsets.UTF_8)
                    .replace("<IMAGE>", "registry.example.com/graal-examples/image:1")
                    .replaceAll("<([A-Z][A-Z0-9_]*)>", "banc-$1");
            JsonNode json = this.mapper.readTree(text);
            String type = json.path("options").path("type").asString();
            String template = RUN_TEMPLATE.get(type);
            if ("lowcode".equals(type)) {
                // Le gabarit du mode, comme preLowCode : pyspark → spark.run.sh, pandas → python.run.sh (golden lowcode-*).
                String mode = json.path("options").path("mode").asString();
                template = "pyspark".equals(mode) ? "spark.run.sh.yaml.ftl" : "pandas".equals(mode) ? "python.run.sh.yaml.ftl" : null;
            }
            if (template == null) {
                continue;
            }
            Options options = this.mapper.treeToValue(json.get("options"), Options.class);
            if (options.getDockerImage() == null) {
                // Le modèle des golden ne connaît que les images par défaut (python, spark, bash) : l'image
                // n'entre pas dans run.sh, le banc l'exécute dans SON image de runtime.
                options.setDockerImage("registry.example.com/graal-runtime/" + type + ":banc");
            }
            if (!TemplateModels.instanceTypes().containsKey(options.getInstanceType())) {
                // Le catalogue du modèle des golden : 2 vCPU, 8 Gio, le gabaritage des tailles de l'exemple.
                options.setInstanceType(TemplateModels.INSTANCE_TYPE);
            }
            Job job = TemplateModels.job(options);
            job.setName(json.path("name").asString(job.getName()));
            List<String> parameters = new ArrayList<>();
            json.path("parameters").forEach(p -> parameters.add(p.asString()));
            job.setParameters(parameters);
            Map<String, Object> root = TemplateModels.prepared(job);
            // Un run lancé sans paramètres, et sans la bibliothèque fictive `lib/extra.jar` des golden : le
            // fichier principal garde le nom du modèle (`app/main.jar`, `src/main.py`…), que le banc pose.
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
        System.out.println("[exemples] rendus : " + rendered);
        assertThat(rendered).isNotEmpty();
    }
}
