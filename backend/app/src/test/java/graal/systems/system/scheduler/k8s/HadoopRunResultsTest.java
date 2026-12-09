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
import graal.systems.system.JobRun;
import graal.systems.system.JvmOptions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Le {@code run.sh} d'un run {@code apachehadoop} / {@code apachemapreduce} publie ses résultats : la dernière ligne
 * est {@code GRAAL_RUN_RESULTS {json}} (code de sortie, durée, chaque job MapReduce avec son état et des compteurs
 * choisis), lue par {@link RunResults#parse} comme le fera {@code RunEventWatcher}. Le script rendu est EXÉCUTÉ par
 * bash ; {@code hadoop} est une fonction qui rejoue un journal de Hadoop 3.4.3 en mode local (deux jobs, comme
 * l'exemple {@code grep}), avec des lignes piégées : rien de ce qui n'est pas un compteur de la liste ne passe, et
 * les compteurs d'une TÂCHE (« Final Counters for attempt_… », imprimés par le LocalJobRunner) ne sont pas ceux du job.
 */
class HadoopRunResultsTest {

    private static final Path BASH = Path.of("/bin/bash");

    /** Un extrait du journal de {@code hadoop jar … grep} (Hadoop 3.4.3, LocalJobRunner), deux jobs, le second en échec. */
    private static final String JOURNAL = """
            2026-10-19 10:00:01,000 INFO mapreduce.Job: Running job: job_local1234567890_0001
            2026-10-19 10:00:05,000 INFO mapred.Task: Final Counters for attempt_local1234567890_0001_m_000000_0: Counters: 23
            \tFile System Counters
            \t\tS3A: Number of bytes read=33558528
            \tMap-Reduce Framework
            \t\tMap input records=175382
            2026-10-19 10:00:09,000 INFO mapreduce.Job:  map 100% reduce 100%
            2026-10-19 10:00:09,100 INFO mapreduce.Job: Job job_local1234567890_0001 completed successfully
            2026-10-19 10:00:09,200 INFO mapreduce.Job: Counters: 36
            \tFile System Counters
            \t\tFILE: Number of bytes read=5012
            \t\tFILE: Number of bytes written=1407334
            \t\tS3A: Number of bytes read=40283346
            \t\tS3A: Number of bytes written=0
            \tMap-Reduce Framework
            \t\tMap input records=210240
            \t\tMap output records=210240
            \t\tReduce input records=12
            \t\tReduce output records=12
            \t\tMap input records=999
            \t\tGRAAL_INJECT"},"pwned":{"x=1
            \t\tCPU time spent (ms)=0012
            \t\tTotal committed heap usage (bytes)=1073741824
            GRAAL_RUN_RESULTS {"faux":"le programme peut écrire cette ligne, la dernière l'emporte"}
            2026-10-19 10:00:10,000 INFO mapreduce.Job: Running job: job_local1234567890_0002
            2026-10-19 10:00:12,000 INFO mapreduce.Job: Job job_local1234567890_0002 failed with state FAILED due to: NA
            2026-10-19 10:00:12,100 INFO mapreduce.Job: Counters: 2
            \tFile Output Format Counters\s
            \t\tBytes Written=0
            """;

    private final FreemarkerRenderer renderer = new FreemarkerRenderer(Optional.empty());

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"apachemapreduce", "apachehadoop"})
    @DisplayName("dernière ligne GRAAL_RUN_RESULTS : code de sortie, durée, jobs, compteurs de la liste seulement")
    void runScriptPublishesItsResults(String type, @TempDir Path dir) throws Exception {
        assumeTrue(Files.isExecutable(BASH), "bash absent");
        JvmOptions options = (JvmOptions) TemplateModels.options(type);
        options.setMainClassName("grep");
        Job job = TemplateModels.job(options);
        Map<String, Object> root = TemplateModels.prepared(job);
        ((JobRun) root.get("run")).setParameters(List.of());
        String rendered = this.renderer.renderFromTemplateAsString("hadoop.jar.run.sh.yaml.ftl", root);
        @SuppressWarnings("unchecked")
        String runSh = ((Map<String, Map<String, String>>) new Yaml(new SafeConstructor(new LoaderOptions())).load(rendered))
                .get("data").get("run.sh");

        // /workspace et /tmp/ redirigés dans le dossier du test ; `hadoop` rejoue le journal et sort en 3.
        String sandboxed = Pattern.compile("/workspace|/tmp/").matcher(runSh).replaceAll(m -> Matcher.quoteReplacement(
                m.group().equals("/workspace") ? dir.resolve("workspace").toString() : dir.resolve("tmp") + "/"));
        Files.createDirectories(dir.resolve("workspace"));
        Files.createDirectories(dir.resolve("tmp"));
        Files.writeString(dir.resolve("journal.txt"), JOURNAL, StandardCharsets.UTF_8);
        String fake = "/opt/hadoop/bin/hadoop() { while IFS= read -r l; do printf '%s\\n' \"$l\" >&2; done < "
                + dir.resolve("journal.txt") + "; return 3; }\n";
        Path script = dir.resolve("run.sh");
        Files.writeString(script, sandboxed.replaceFirst("#!/bin/bash\n", "#!/bin/bash\n" + Matcher.quoteReplacement(fake)), StandardCharsets.UTF_8);

        ProcessBuilder builder = new ProcessBuilder(BASH.toString(), script.toString()).directory(dir.toFile()).redirectErrorStream(true);
        builder.environment().put("HOME", dir.toString());
        Process process = builder.start();
        process.getOutputStream().close();
        String out = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(process.waitFor(60, TimeUnit.SECONDS)).isTrue();

        assertThat(process.exitValue()).as("le code de sortie de hadoop est celui du run (%s)", out).isEqualTo(3);
        assertThat(out).as("le journal de hadoop est recopié tel quel").contains("Map input records=210240")
                .contains("GRAAL_INJECT\"},\"pwned\":{\"x=1");
        List<String> lines = new ArrayList<>(out.lines().toList());
        assertThat(lines.getLast()).startsWith(RunResults.MARKER);

        Map<String, Object> results = RunResults.parse(out).orElseThrow();
        assertThat(results).containsEntry("exit_code", 3).containsKey("duration_s").doesNotContainKey("faux").doesNotContainKey("pwned");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> jobs = (List<Map<String, Object>>) results.get("jobs");
        assertThat(jobs).hasSize(2);
        assertThat(jobs.get(0)).containsEntry("id", "job_local1234567890_0001").containsEntry("state", "succeeded");
        assertThat(jobs.get(0).get("counters")).isEqualTo(Map.of(
                "file_bytes_read", 5012, "file_bytes_written", 1407334,
                "s3a_bytes_read", 40283346, "s3a_bytes_written", 0,
                "map_input_records", 210240, "map_output_records", 210240,
                "reduce_input_records", 12, "reduce_output_records", 12, "cpu_ms", 12));
        assertThat(jobs.get(1)).containsEntry("id", "job_local1234567890_0002").containsEntry("state", "failed")
                .containsEntry("counters", Map.of("output_bytes", 0));
    }
}
