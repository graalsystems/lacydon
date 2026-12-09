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
import graal.systems.system.DltOptions;
import graal.systems.system.Job;
import graal.systems.system.JobRun;
import graal.systems.system.RunMeasures;
import graal.systems.system.RunReport;
import graal.systems.system.port.LineageManagerInputPort;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Un run {@code dlt} de bout en bout (ADR 0110) : {@code dlt.run.sh.ftl} rendu par le MÊME modèle que la production,
 * puis joué.
 * <ul>
 *   <li>{@link #theRealImageRunsARealPipelineIntoDuckDb} : dans l'image dlt de la plateforme
 *       ({@value #DEFAULT_IMAGE}, propriété {@code graal.test.dlt.image}), rootfs en lecture seule, {@code /tmp} en
 *       tmpfs, dépôt monté en lecture seule là où l'init-container {@code git-clone} l'aurait cloné, utilisateur de
 *       l'image (10001) ; un VRAI pipeline vers DuckDB, capté par le sitecustomize de la plateforme sans toucher au
 *       code du client. Sauté sans Docker ou sans l'image (CI Tekton) ;</li>
 *   <li>les autres : bash et python3 de l'hôte, le programme du client simulé par une fonction {@code python} qui
 *       écrit les traces que le sitecustomize aurait écrites — les trois lignes, et le code de sortie du client.</li>
 * </ul>
 * Les trois lignes sont relues par les lecteurs de la plateforme ({@link RunResults}, {@link RunReports},
 * {@link RunArtifacts}), comme {@code RunEventWatcher} à la fin du Job.
 */
class DltRunTest {

    private static final Path BASH = Path.of("/bin/bash");
    static final String DEFAULT_IMAGE = "graal-rt-test/dlt:1.29.1";
    private static final String RUN_ID = "6c1d3f2e-7a4b-4c5d-9e8f-0a1b2c3d4e5f";
    private static final String COMMIT = "3f1c2a7d9e0b4c6a8f2e1d0c9b8a7f6e5d4c3b2a";

    /** Le programme du client : deux pipelines ; seul « demo » est retenu (pipeline_name). */
    static final String PIPELINE = """
            import os
            import sys

            import dlt


            @dlt.resource(name="clients", write_disposition="replace")
            def clients():
                yield [{"id": 1, "nom": "a"}, {"id": 2, "nom": "b"}, {"id": 3, "nom": "c"}]


            @dlt.resource(name="commandes")
            def commandes():
                yield [{"id": i, "lignes": [{"article": i}]} for i in range(4)]


            if __name__ == "__main__":
                print("paramètres", sys.argv[1:])
                os.makedirs("/tmp/graal-test", exist_ok=True)
                demo = dlt.pipeline(pipeline_name="demo", dataset_name="brut",
                                    destination=dlt.destinations.duckdb("/tmp/graal-test/demo.duckdb"))
                print(demo.run([clients(), commandes()]))
                autre = dlt.pipeline(pipeline_name="autre", dataset_name="x",
                                     destination=dlt.destinations.duckdb("/tmp/graal-test/autre.duckdb"))
                autre.run([{"k": 1}], table_name="ignoree")
                if "--echec" in sys.argv:
                    sys.exit(3)
            """;

    /** Traces d'un pipeline.run() vers PostgreSQL, une tâche de chargement en échec (forme du sitecustomize). */
    static final String POSTGRES_TRACES = """
            {"trace_id":"t1","pipeline":"entra","step":"extract","started_at":"2026-11-05T08:00:00+00:00","finished_at":"2026-11-05T08:00:01+00:00","duration_seconds":1.0,"exception":null,"dlt_version":"1.29.1","tables":{"users":3,"groups":2,"_dlt_pipeline_state":1}}
            {"trace_id":"t1","pipeline":"entra","step":"normalize","started_at":"2026-11-05T08:00:01+00:00","finished_at":"2026-11-05T08:00:02+00:00","duration_seconds":1.0,"exception":null,"dlt_version":"1.29.1","tables":{"users":3,"users__roles":5,"groups":2,"_dlt_pipeline_state":1}}
            {"trace_id":"t1","pipeline":"entra","step":"load","started_at":"2026-11-05T08:00:02+00:00","finished_at":"2026-11-05T08:00:04+00:00","duration_seconds":2.0,"exception":null,"dlt_version":"1.29.1","destination":{"name":"postgres","type":"dlt.destinations.postgres","dataset":"raw","scheme":"postgresql","host":"pg.example.internal","port":5432,"database":"analytics"},"load_packages":[{"load_id":"1793880029.1","state":"loaded","completed_tables":["_dlt_pipeline_state","users","users__roles"],"completed_jobs":3,"failed_jobs":[{"table":"groups","message":"value too long for type character varying(10)"}],"failed_count":1}],"schemas":{"users":[{"name":"id","type":"text"},{"name":"display_name","type":"text"}]}}
            {"trace_id":"t1","pipeline":"entra","step":"run","started_at":"2026-11-05T08:00:00+00:00","finished_at":"2026-11-05T08:00:04+00:00","duration_seconds":4.0,"exception":null,"dlt_version":"1.29.1","destination":{"name":"postgres","dataset":"raw","scheme":"postgresql","host":"pg.example.internal","port":5432,"database":"analytics"}}
            """;

    private final FreemarkerRenderer renderer = new FreemarkerRenderer(Optional.empty());
    @TempDir
    Path dir;

    record Result(int exit, String output) {
        Map<String, Object> results() {
            return RunResults.parse(this.output).orElseThrow(() -> new AssertionError("pas de GRAAL_RUN_RESULTS :\n" + this.output));
        }

        Optional<Map<String, Object>> report() {
            return RunReports.parse(this.output);
        }

        /** Les mesures telles que la plateforme les garde (RunMeasures) : nom + dimensions → valeur. */
        Map<String, Double> measures() {
            RunMeasures.Declared declared = (RunMeasures.Declared) RunArtifacts.parse(this.output).get(RunMeasures.ARTIFACT);
            Map<String, Double> out = new java.util.TreeMap<>();
            if (declared != null) {
                assertThat(declared.ignored()).as("points écartés par la plateforme").isZero();
                declared.points().forEach(p -> out.put(p.getName() + p.getDimensions(), p.getValue()));
            }
            return out;
        }

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> events() {
            Object events = RunArtifacts.parse(this.output).get(LineageManagerInputPort.OPENLINEAGE);
            return events == null ? List.of() : (List<Map<String, Object>>) events;
        }
    }

    /** {@code dlt.run.sh} rendu : le MÊME modèle que {@code KubernetesJobSchedulerAdapter.preDlt}. */
    private String render(Consumer<DltOptions> setup) {
        DltOptions options = (DltOptions) TemplateModels.options("dlt");
        options.setConnections(null);
        setup.accept(options);
        Job job = TemplateModels.job(options);
        job.setParameters(List.of());
        Map<String, Object> root = TemplateModels.prepared(job);
        JobRun run = (JobRun) root.get("run");
        run.setParameters(List.of());
        root.put(DltRunModel.MODEL, DltRunModel.model(job, run, false, "registry.example.com/graal-runtime/dlt:test"));
        return this.renderer.renderFromTemplateAsString("dlt.run.sh.ftl", root);
    }

    /** Le dépôt « cloné » : {@code repo/.git}, le programme sous {@code extract/src}, le commit noté par l'init. */
    private Path workspace() throws IOException {
        Path workspace = Files.createDirectories(this.dir.resolve("workspace"));
        Path repo = Files.createDirectories(workspace.resolve("repo"));
        Files.createDirectories(repo.resolve(".git"));
        Files.writeString(repo.resolve(".git/HEAD"), COMMIT + "\n");
        Path demo = Files.createDirectories(repo.resolve("extract/src/demo"));
        Files.writeString(demo.resolve("pipeline.py"), PIPELINE);
        Files.writeString(workspace.resolve(".graal-git-commit"), COMMIT + "\n");
        return workspace;
    }

    // ── L'image réelle ────────────────────────────────────────────────────────────────────────────

    private static String image() {
        return System.getProperty("graal.test.dlt.image", DEFAULT_IMAGE);
    }

    private static boolean dockerHasImage(String image) {
        try {
            Process p = new ProcessBuilder("docker", "image", "inspect", "--format", "{{.Id}}", image).redirectErrorStream(true).start();
            p.getInputStream().readAllBytes();
            return p.waitFor(60, TimeUnit.SECONDS) && p.exitValue() == 0;
        } catch (Exception e) {
            return false;
        }
    }

    /** Lisible par l'utilisateur de l'image (10001) : le @TempDir est en 0700. */
    private void readableByAll() throws IOException {
        try (Stream<Path> paths = Files.walk(this.dir)) {
            for (Path p : paths.toList()) {
                Files.setPosixFilePermissions(p, PosixFilePermissions.fromString(Files.isDirectory(p) ? "rwxr-xr-x" : "rw-r--r--"));
            }
        }
    }

    private Result inImage(String runSh) throws Exception {
        Path workspace = workspace();
        Path script = this.dir.resolve("run.sh");
        Files.writeString(script, runSh, StandardCharsets.UTF_8);
        readableByAll();
        List<String> command = new ArrayList<>(List.of("docker", "run", "--rm", "--read-only", "--tmpfs", "/tmp",
                "--cap-drop=ALL", "--security-opt", "no-new-privileges",
                "-v", workspace + ":/workspace:ro", "-v", script + ":/opt/graal/run.sh:ro",
                // ce que job.yaml.ftl pose dans le conteneur principal ; une connexion liée en source (ADR 0109)
                "-e", "GRAAL_TENANT=tenant-a", "-e", "GRAAL_JOB=job-id", "-e", "GRAAL_RUN=" + RUN_ID,
                "-e", "ENTRA_ROLE=source", "-e", "ENTRA_TYPE=http", "-e", "ENTRA_BASE_URL=https://graph.microsoft.com/v1.0",
                "-e", "ENTRA_TOKEN=jeton-qui-ne-doit-pas-sortir",
                "--entrypoint", "bash", image(), "/opt/graal/run.sh"));
        Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
        process.getOutputStream().close();
        String out = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(process.waitFor(300, TimeUnit.SECONDS)).isTrue();
        return new Result(process.exitValue(), out);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> map(Object value) {
        return (Map<String, Object>) value;
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> list(Object value) {
        return value == null ? List.of() : (List<Map<String, Object>>) value;
    }

    @Test
    @DisplayName("image dlt réelle : un vrai pipeline vers DuckDB, capté sans toucher au code, trois lignes, code du client")
    void theRealImageRunsARealPipelineIntoDuckDb() throws Exception {
        assumeTrue(dockerHasImage(image()), "Docker ou l'image " + image() + " absent (runtime-images/dlt)");
        Consumer<DltOptions> setup = o -> {
            o.setModule("demo.pipeline");
            o.setPipelineName("demo");
            o.setParameters(List.of("--since", "2026-11-01 00:00"));
        };
        Result ok = inImage(render(setup));

        assertThat(ok.exit()).as(ok.output()).isZero();
        assertThat(ok.output()).contains("paramètres ['--since', '2026-11-01 00:00']")
                .contains("dlt : dépôt " + COMMIT).doesNotContain("jeton-qui-ne-doit-pas-sortir");

        // GRAAL_RUN_RESULTS : les tables chargées, hors tables de dlt ; le pipeline écarté par pipeline_name
        Map<String, Object> results = ok.results();
        assertThat(results).containsEntry("type", "dlt").containsEntry("status", "success").containsEntry("exit_code", 0)
                .containsEntry("pipelines", List.of("demo")).containsEntry("runs", 1).containsEntry("rows_loaded", 11)
                .containsEntry("commit", COMMIT);
        assertThat(map(results.get("tables"))).containsExactlyInAnyOrderEntriesOf(Map.of("clients", 3, "commandes", 4, "commandes__lignes", 4));
        assertThat(map(list(results.get("destinations")).getFirst())).containsEntry("destination", "duckdb").containsEntry("dataset", "brut");

        // GRAAL_RUN_REPORT : le document de la plateforme, une étape par table et par phase
        Map<String, Object> report = ok.report().orElseThrow();
        assertThat(RunReport.isDocument(report)).isTrue();
        assertThat(report).containsEntry("producer", "dlt");
        List<Map<String, Object>> steps = list(report.get("steps"));
        assertThat(steps).extracting(s -> s.get("kind")).containsOnly("extract", "normalize", "load");
        assertThat(steps).filteredOn(s -> "load".equals(s.get("kind")) && "clients".equals(s.get("name"))).singleElement()
                .satisfies(s -> assertThat(s).containsEntry("outcome", "success").containsEntry("rows_affected", 3));
        assertThat(steps).noneMatch(s -> String.valueOf(s.get("name")).startsWith("_dlt_") || String.valueOf(s.get("id")).startsWith("autre"));
        RunReport parsed = RunReport.parse("run-id", tools.jackson.databind.json.JsonMapper.builder().build().writeValueAsString(report));
        assertThat(parsed.getSteps()).hasSameSizeAs(steps);

        // GRAAL_RUN_METRICS : le total sous son propre nom, les tables à part, la durée de chaque phase
        Map<String, Double> measures = ok.measures();
        assertThat(measures).containsEntry("dlt.rows_loaded{}", 11.0).containsEntry("dlt.tables{}", 3.0)
                .containsEntry("dlt.failed_jobs{}", 0.0).containsEntry("dlt.table.rows_loaded{table=clients}", 3.0)
                .containsKeys("dlt.phase_seconds{phase=extract}", "dlt.phase_seconds{phase=normalize}", "dlt.phase_seconds{phase=load}");

        // GRAAL_OPENLINEAGE : START, le pipeline (sorties DuckDB, entrée = la liaison source), COMPLETE
        List<Map<String, Object>> events = ok.events();
        assertThat(events).as(ok.output()).hasSize(3);
        assertThat(events).extracting(e -> e.get("eventType")).containsExactly("START", "COMPLETE", "COMPLETE");
        Map<String, Object> pipeline = events.get(1);
        assertThat(map(pipeline.get("job"))).containsEntry("namespace", "tenant-a").containsEntry("name", "demo");
        assertThat(list(pipeline.get("outputs"))).extracting(d -> d.get("namespace")).containsOnly("duckdb:///tmp/graal-test/demo.duckdb");
        assertThat(list(pipeline.get("outputs"))).extracting(d -> d.get("name"))
                .containsExactly("demo.brut.clients", "demo.brut.commandes", "demo.brut.commandes__lignes");
        assertThat(list(pipeline.get("inputs"))).containsExactly(Map.of("namespace", "https://graph.microsoft.com", "name", "/v1.0"));
        assertThat(map(map(pipeline.get("run")).get("facets")).get("processing_engine")).isNotNull();
        DltLineageTest.assertValid(events);

        // le même programme qui sort en 3 après ses pipelines : les trois lignes, et le code du client
        Result failed = inImage(render(setup.andThen(o -> o.setParameters(List.of("--echec")))));
        assertThat(failed.exit()).as(failed.output()).isEqualTo(3);
        assertThat(failed.results()).containsEntry("status", "failure").containsEntry("exit_code", 3).containsEntry("rows_loaded", 11);
        assertThat(failed.report()).isPresent();
        assertThat(failed.events().getLast()).containsEntry("eventType", "FAIL");
        assertThat(failed.output()).contains("Exit with status 3");
    }

    // ── Programme simulé (bash et python3 de l'hôte) ──────────────────────────────────────────────

    /** Le gabarit joué sur l'hôte : chemins redirigés dans le dossier du test, {@code python} = le client simulé. */
    private Result simulated(String runSh, String traces, int clientExit) throws Exception {
        assumeTrue(Files.isExecutable(BASH), "bash absent");
        Path workspace = workspace();
        Path tmp = Files.createDirectories(this.dir.resolve("tmp"));
        Path fixture = this.dir.resolve("traces.fixture");
        Files.writeString(fixture, traces);
        String sandboxed = Pattern.compile("/workspace|/tmp/").matcher(runSh).replaceAll(m -> Matcher.quoteReplacement(
                m.group().equals("/workspace") ? workspace.toString() : tmp + "/"));
        // le client : il écrit ce que le sitecustomize aurait écrit, puis sort avec son propre code
        String fake = "python() { echo \"client simulé : $* (cwd $PWD, PYTHONPATH $PYTHONPATH)\"; cat " + fixture
                + " >> \"$GRAAL_DLT_TRACES\"; return " + clientExit + "; }\n";
        Path script = this.dir.resolve("run.sh");
        Files.writeString(script, sandboxed.replaceFirst("#!/bin/bash\n", "#!/bin/bash\n" + Matcher.quoteReplacement(fake)),
                StandardCharsets.UTF_8);
        ProcessBuilder builder = new ProcessBuilder(BASH.toString(), script.toString()).directory(this.dir.toFile()).redirectErrorStream(true);
        Map<String, String> env = builder.environment();
        env.put("HOME", this.dir.toString());
        env.put("GRAAL_TENANT", "tenant-a");
        env.put("GRAAL_JOB", "job-id");
        env.put("GRAAL_RUN", RUN_ID);
        env.put("PG__ROLE", "source");
        env.put("PG__TYPE", "postgresql");
        env.put("PG__HOST", "erp.example.internal");
        env.put("PG__DATABASE", "erp");
        env.put("PG__SCHEMA", "public");
        env.put("PG__PASSWORD", "mot-de-passe-qui-ne-doit-pas-sortir");
        Process process = builder.start();
        process.getOutputStream().close();
        String out = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(process.waitFor(120, TimeUnit.SECONDS)).isTrue();
        return new Result(process.exitValue(), out);
    }

    @Test
    @DisplayName("client simulé : répertoire de travail, PYTHONPATH, paramètres ; une tâche en échec = avertissement, code du client gardé")
    void aFailedLoadJobIsAWarningAndTheClientCodeIsKept() throws Exception {
        assumeTrue(python3(), "python3 absent");
        Result result = simulated(render(o -> o.setParameters(List.of("--since", "$(date)"))), POSTGRES_TRACES, 0);

        assertThat(result.exit()).as(result.output()).isZero();
        assertThat(result.output()).contains("client simulé : -m pipelines.entra --since $(date) (cwd " + this.dir.resolve("workspace/repo/extract"))
                .contains("PYTHONPATH " + this.dir.resolve("tmp/graal-dlt/graal") + ":" + this.dir.resolve("workspace/repo/extract/src") + ")")
                .doesNotContain("mot-de-passe-qui-ne-doit-pas-sortir");
        Map<String, Object> results = result.results();
        assertThat(results).containsEntry("status", "warning").containsEntry("failed_jobs_count", 1).containsEntry("rows_loaded", 8);
        assertThat(map(results.get("tables"))).containsExactlyInAnyOrderEntriesOf(Map.of("users", 3, "users__roles", 5));
        assertThat(list(results.get("failed_jobs"))).singleElement().satisfies(f -> assertThat(f).containsEntry("table", "groups"));
        assertThat(result.measures()).containsEntry("dlt.rows_loaded{}", 8.0).containsEntry("dlt.failed_jobs{}", 1.0)
                .containsEntry("dlt.load_packages{}", 1.0).containsEntry("dlt.table.rows_loaded{table=users}", 3.0)
                .containsEntry("dlt.table.rows_loaded{table=users__roles}", 5.0).containsEntry("dlt.phase_seconds{phase=load}", 2.0)
                .doesNotContainKey("dlt.table.rows_loaded{table=groups}");

        List<Map<String, Object>> steps = list(result.report().orElseThrow().get("steps"));
        assertThat(steps).filteredOn(s -> "load".equals(s.get("kind")) && "groups".equals(s.get("name"))).singleElement()
                .satisfies(s -> assertThat(s).containsEntry("status", "failed").containsEntry("outcome", "failure").containsEntry("failures", 1));
        assertThat(steps).filteredOn(s -> "load".equals(s.get("kind")) && "users".equals(s.get("name"))).singleElement()
                .satisfies(s -> assertThat(s).containsEntry("depends_on", List.of("entra.t1.users.normalize")));

        List<Map<String, Object>> events = result.events();
        assertThat(events).extracting(e -> e.get("eventType")).containsExactly("START", "FAIL", "COMPLETE");
        assertThat(list(events.get(1).get("outputs"))).extracting(d -> d.get("namespace") + "/" + d.get("name"))
                .containsExactly("postgres://pg.example.internal:5432/analytics.raw.users", "postgres://pg.example.internal:5432/analytics.raw.users__roles");
        assertThat(list(events.get(1).get("inputs"))).containsExactly(Map.of("namespace", "postgres://erp.example.internal:5432", "name", "erp.public"));
        DltLineageTest.assertValid(events);
    }

    @Test
    @DisplayName("client simulé qui échoue avant tout pipeline : résultats « failure », un rapport d'une étape en échec, START puis FAIL, code 4")
    void aClientThatFailsBeforeAnyPipelineKeepsItsCode() throws Exception {
        assumeTrue(python3(), "python3 absent");
        Result result = simulated(render(o -> {
            o.setModule(null);
            o.setFile("main.py");
        }), "", 4);

        assertThat(result.exit()).as(result.output()).isEqualTo(4);
        assertThat(result.output()).contains("client simulé : main.py --since 2026-11-01").contains("Exit with status 4")
                .doesNotContain("GRAAL_RUN_METRICS");
        assertThat(result.results()).containsEntry("status", "failure").containsEntry("runs", 0).containsEntry("exit_code", 4);
        // l'onglet Rapport n'est plus vide : une étape `program` en échec, nommée par le programme (sans ses paramètres)
        Map<String, Object> report = result.report().orElseThrow(() -> new AssertionError("pas de GRAAL_RUN_REPORT :\n" + result.output()));
        assertThat(report).containsEntry("producer", "dlt");
        assertThat(list(report.get("steps"))).singleElement().satisfies(s -> assertThat(s).containsEntry("kind", "program")
                .containsEntry("name", "python main.py").containsEntry("outcome", "failure")
                .hasEntrySatisfying("message", m -> assertThat((String) m).contains("code 4")));
        assertThat(list(report.get("invocations"))).singleElement().satisfies(i -> assertThat(i).containsEntry("exit_code", 4));
        assertThat(result.events()).extracting(e -> e.get("eventType")).containsExactly("START", "FAIL");
    }

    @Test
    @DisplayName("client simulé qui lève à son démarrage : la dernière ligne de l'exception, caviardée, est l'étape en échec du rapport")
    void anExceptionAtStartupIsTheFailedStepWithoutSecret() throws Exception {
        assumeTrue(python3(), "python3 absent");
        // ce que le crochet sys.excepthook du sitecustomize aurait écrit, avec le mot de passe d'une connexion liée
        String runSh = render(o -> { }).replace("rm -f \"$GRAAL_DLT_TRACES\" \"$GRAAL_DLT_EXCEPTION\"",
                "rm -f \"$GRAAL_DLT_TRACES\"; printf '%s' '{\"line\":\"dlt.common.configuration.exceptions.ConfigFieldMissingException: "
                        + "postgresql://dbt:mot-de-passe-qui-ne-doit-pas-sortir@erp.example.internal/erp\"}' > \"$GRAAL_DLT_EXCEPTION\"");
        assertThat(runSh).contains("ConfigFieldMissingException");
        Result result = simulated(runSh, "", 1);

        assertThat(result.exit()).as(result.output()).isEqualTo(1);
        Map<String, Object> step = list(result.report().orElseThrow().get("steps")).getFirst();
        assertThat(step).containsEntry("kind", "program").containsEntry("name", "python -m pipelines.entra")
                .containsEntry("message", "dlt.common.configuration.exceptions.ConfigFieldMissingException: postgresql://***@erp.example.internal/erp");
        assertThat(result.results()).containsEntry("error", step.get("message"));
        assertThat(result.output()).doesNotContain("mot-de-passe-qui-ne-doit-pas-sortir");
        RunReport parsed = RunReport.parse("run-id", tools.jackson.databind.json.JsonMapper.builder().build()
                .writeValueAsString(result.report().orElseThrow()));
        assertThat(parsed.getSteps()).singleElement().satisfies(s -> assertThat(s.getOutcome()).isEqualTo("failure"));
    }

    @Test
    @DisplayName("dépôt absent (init-container git-clone en échec) : sortie 2, aucune ligne de résultat")
    void aMissingRepositoryStopsTheRun() throws Exception {
        String runSh = render(o -> { });
        Path tmp = Files.createDirectories(this.dir.resolve("tmp"));
        Path empty = Files.createDirectories(this.dir.resolve("vide"));
        String sandboxed = Pattern.compile("/workspace|/tmp/").matcher(runSh).replaceAll(m -> Matcher.quoteReplacement(
                m.group().equals("/workspace") ? empty.toString() : tmp + "/"));
        Path script = this.dir.resolve("run.sh");
        Files.writeString(script, sandboxed, StandardCharsets.UTF_8);
        assumeTrue(Files.isExecutable(BASH), "bash absent");
        ProcessBuilder builder = new ProcessBuilder(BASH.toString(), script.toString()).directory(this.dir.toFile()).redirectErrorStream(true);
        builder.environment().put("HOME", this.dir.toString());
        Process process = builder.start();
        String out = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(process.waitFor(60, TimeUnit.SECONDS)).isTrue();
        assertThat(process.exitValue()).as(out).isEqualTo(2);
        assertThat(out).contains("le dépôt n'a pas été cloné").doesNotContain("GRAAL_RUN_RESULTS");
    }

    private static boolean python3() {
        try {
            Process p = new ProcessBuilder("python3", "-c", "import json").redirectErrorStream(true).start();
            return p.waitFor(30, TimeUnit.SECONDS) && p.exitValue() == 0;
        } catch (Exception e) {
            return false;
        }
    }
}
