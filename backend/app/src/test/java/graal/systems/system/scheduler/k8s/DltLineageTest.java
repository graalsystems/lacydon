package graal.systems.system.scheduler.k8s;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import com.networknt.schema.Error;
import com.networknt.schema.SchemaLocation;
import com.networknt.schema.SchemaRegistry;
import com.networknt.schema.SpecificationVersion;
import graal.systems.system.port.LineageManagerInputPort;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * The OpenLineage lineage of a {@code dlt} run (ADR 0110, {@code templates/dlt_openlineage.py}): each event is
 * VALIDATED against the OpenLineage 2-0-2 schema ({@code RunEvent}) and each facet against the schema named by its
 * {@code _schemaURL} — copies under {@code src/test/resources/lineage/openlineage-2-0-2/}, downloaded on 2026-11-05
 * from openlineage.io, no network access during the test. Output datasets are named like dbt's sources
 * (openlineage-dbt 1.55) so that dlt and dbt meet on the same database; inputs are the connections bound
 * as {@code source} (ADR 0109), without ever reading a secret value. The script is run by {@code python3 -I}, as
 * in the run.
 */
class DltLineageTest {

    private static final String SPEC = "https://openlineage.io/spec/";
    private static final String LOCAL = "classpath:lineage/openlineage-2-0-2/";
    private static final String RUN_EVENT = SPEC + "2-0-2/OpenLineage.json#/$defs/RunEvent";
    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    /** The 2-0-2 schema and its facets, resolved in the test resources (never over the network). */
    static final SchemaRegistry REGISTRY = SchemaRegistry.withDefaultDialect(SpecificationVersion.DRAFT_2020_12,
            builder -> builder.schemaIdResolvers(resolvers -> resolvers.mappings(id -> {
                if (id.startsWith(SPEC + "2-0-2/")) {
                    return LOCAL + id.substring((SPEC + "2-0-2/").length());
                }
                if (id.startsWith(SPEC + "facets/")) {
                    return LOCAL + id.substring(id.lastIndexOf('/') + 1);
                }
                return null;
            })));

    private static final String PIPELINE_TRACES = """
            {"trace_id":"t1","pipeline":"entra","step":"extract","started_at":"2026-11-05T08:00:00+00:00","finished_at":"2026-11-05T08:00:01+00:00","duration_seconds":1.0,"exception":null,"dlt_version":"1.29.1","tables":{"users":3}}
            {"trace_id":"t1","pipeline":"entra","step":"normalize","started_at":"2026-11-05T08:00:01+00:00","finished_at":"2026-11-05T08:00:02+00:00","duration_seconds":1.0,"exception":null,"dlt_version":"1.29.1","tables":{"users":3,"users__roles":5,"_dlt_pipeline_state":1}}
            {"trace_id":"t1","pipeline":"entra","step":"load","started_at":"2026-11-05T08:00:02+00:00","finished_at":"2026-11-05T08:00:04+00:00","duration_seconds":2.0,"exception":null,"dlt_version":"1.29.1","destination":%s,"load_packages":[{"load_id":"1793880029.1","state":"loaded","completed_tables":["_dlt_pipeline_state","_dlt_loads","users","users__roles"],"completed_jobs":4,"failed_jobs":[],"failed_count":0}],"schemas":{"users":[{"name":"id","type":"text"},{"name":"display_name","type":"text"},{"name":"_dlt_id","type":"text"}],"_dlt_loads":[{"name":"load_id","type":"text"}]}}
            {"trace_id":"t1","pipeline":"entra","step":"run","started_at":"2026-11-05T08:00:00+00:00","finished_at":"2026-11-05T08:00:04+00:00","duration_seconds":4.0,"exception":null,"dlt_version":"1.29.1","destination":%s}
            """;

    private static final String POSTGRES = """
            {"name":"postgres","type":"dlt.destinations.postgres","dataset":"raw","scheme":"postgresql","host":"pg.example.internal","port":5432,"database":"analytics"}""";

    @TempDir
    Path dir;
    private Path script;

    @BeforeEach
    void script() throws Exception {
        this.script = this.dir.resolve("graal-openlineage.py");
        try (InputStream in = DltLineageTest.class.getResourceAsStream("/templates/dlt_openlineage.py")) {
            assertThat(in).as("templates/dlt_openlineage.py").isNotNull();
            Files.write(this.script, in.readAllBytes());
        }
    }

    // ── validation ────────────────────────────────────────────────────────────────────────────────

    /** The schema errors of an event: the RunEvent, then each facet against its {@code _schemaURL}. */
    static List<String> violations(JsonNode event) {
        List<String> errors = new ArrayList<>();
        for (Error e : REGISTRY.getSchema(SchemaLocation.of(RUN_EVENT)).validate(event)) {
            errors.add("RunEvent: " + e);
        }
        List<JsonNode> facets = new ArrayList<>();
        collect(event.path("run").path("facets"), facets);
        collect(event.path("job").path("facets"), facets);
        for (String side : List.of("inputs", "outputs")) {
            for (JsonNode dataset : event.path(side)) {
                collect(dataset.path("facets"), facets);
                collect(dataset.path("inputFacets"), facets);
                collect(dataset.path("outputFacets"), facets);
            }
        }
        for (JsonNode facet : facets) {
            String url = facet.path("_schemaURL").asString("");
            if (!url.startsWith(SPEC + "facets/")) {
                errors.add("facet without an OpenLineage _schemaURL: " + facet);
                continue;
            }
            String file = url.contains("#") ? url.substring(0, url.indexOf('#')) : url;
            for (Error e : REGISTRY.getSchema(SchemaLocation.of(url)).validate(facet)) {
                errors.add(file.substring(file.lastIndexOf('/') + 1) + ": " + e);
            }
        }
        return errors;
    }

    private static void collect(JsonNode facets, List<JsonNode> into) {
        if (facets.isObject()) {
            facets.properties().forEach(entry -> into.add(entry.getValue()));
        }
    }

    /** For {@link DltRunTest}: events read back by {@link RunArtifacts}, all valid. */
    static void assertValid(List<Map<String, Object>> events) {
        assertThat(events).isNotEmpty();
        for (Map<String, Object> event : events) {
            JsonNode node = MAPPER.valueToTree(event);
            assertThat(violations(node)).as(node.toString()).isEmpty();
        }
    }

    // ── the script, run as in the run ─────────────────────────────────────────────────────────────

    record Emitted(String output, List<Map<String, Object>> events) {
    }

    @SuppressWarnings("unchecked")
    private Emitted emit(String traces, String exitCode, Map<String, String> bindings) throws Exception {
        assumeTrue(python3(), "python3 absent");
        Path file = this.dir.resolve("traces.jsonl");
        Files.writeString(file, traces);
        ProcessBuilder builder = new ProcessBuilder("python3", "-I", this.script.toString(), exitCode).redirectErrorStream(true);
        Map<String, String> env = builder.environment();
        String path = env.get("PATH");
        env.clear();
        env.put("PATH", path == null ? "/usr/bin:/bin" : path);
        env.put("GRAAL_DLT_TRACES", file.toString());
        env.put("GRAAL_TENANT", "tenant-a");
        env.put("GRAAL_JOB", "job-id");
        env.put("GRAAL_RUN", "6c1d3f2e-7a4b-4c5d-9e8f-0a1b2c3d4e5f");
        env.put("GRAAL_DLT_STARTED", "2026-11-05T07:59:59Z");
        env.putAll(bindings);
        Process process = builder.start();
        process.getOutputStream().close();
        String out = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(process.waitFor(60, TimeUnit.SECONDS)).isTrue();
        assertThat(process.exitValue()).as("lineage never makes the run fail:\n" + out).isZero();
        Object events = RunArtifacts.parse(out).get(LineageManagerInputPort.OPENLINEAGE);
        return new Emitted(out, events == null ? List.of() : (List<Map<String, Object>>) events);
    }

    private static boolean python3() {
        try {
            Process p = new ProcessBuilder("python3", "-c", "import json").redirectErrorStream(true).start();
            return p.waitFor(30, TimeUnit.SECONDS) && p.exitValue() == 0;
        } catch (Exception e) {
            return false;
        }
    }

    private static String traces(String destination) {
        return PIPELINE_TRACES.formatted(destination, destination);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> map(Object value) {
        return (Map<String, Object>) value;
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> list(Object value) {
        return value == null ? List.of() : (List<Map<String, Object>>) value;
    }

    private static List<String> qualified(Object datasets) {
        return list(datasets).stream().map(d -> d.get("namespace") + " " + d.get("name")).toList();
    }

    // ── the cases ─────────────────────────────────────────────────────────────────────────────────

    @Test
    @DisplayName("PostgreSQL: outputs named like dbt's sources, inputs = source bindings, everything valid against OpenLineage 2-0-2")
    void aPostgresLoadIsNamedLikeDbtAndValid() throws Exception {
        Map<String, String> bindings = new LinkedHashMap<>();
        bindings.put("ENTRA_ROLE", "source");
        bindings.put("ENTRA_TYPE", "http");
        bindings.put("ENTRA_BASE_URL", "https://graph.microsoft.com/v1.0");
        bindings.put("ENTRA_TOKEN", "token-that-must-not-leak");
        bindings.put("ERP__ROLE", "source");
        bindings.put("ERP__TYPE", "postgresql");
        bindings.put("ERP__HOST", "erp.example.internal");
        bindings.put("ERP__PORT", "6432");
        bindings.put("ERP__DATABASE", "erp");
        bindings.put("ERP__SCHEMA", "public");
        bindings.put("ERP__PASSWORD", "password-that-must-not-leak");
        bindings.put("LAC_ROLE", "source");
        bindings.put("LAC_TYPE", "s3");
        bindings.put("LAC_BUCKET", "lac-project");
        bindings.put("LAC_PATH", "/raw/entra/");
        bindings.put("LAC_SECRET_ACCESS_KEY", "key-that-must-not-leak");
        // a binding as destination is not an input
        bindings.put("DWH_ROLE", "destination");
        bindings.put("DWH_TYPE", "postgresql");
        bindings.put("DWH_HOST", "pg.example.internal");
        Emitted emitted = emit(traces(POSTGRES), "0", bindings);

        assertThat(emitted.output()).doesNotContain("that-must-not-leak").contains("dlt: OpenLineage lineage, 3 event(s)");
        List<Map<String, Object>> events = emitted.events();
        assertThat(events).extracting(e -> e.get("eventType")).containsExactly("START", "COMPLETE", "COMPLETE");
        assertValid(events);

        // the enclosing graal run: job = job identifier in the tenant's namespace, run = the graal run
        assertThat(map(events.getFirst().get("job"))).containsEntry("namespace", "tenant-a").containsEntry("name", "job-id");
        assertThat(map(events.getFirst().get("run"))).containsEntry("runId", "6c1d3f2e-7a4b-4c5d-9e8f-0a1b2c3d4e5f");
        assertThat(events.getFirst()).containsEntry("eventTime", "2026-11-05T07:59:59Z");

        Map<String, Object> pipeline = events.get(1);
        assertThat(map(pipeline.get("job"))).containsEntry("namespace", "tenant-a").containsEntry("name", "entra");
        assertThat(pipeline).containsEntry("eventTime", "2026-11-05T08:00:04+00:00").containsEntry("producer", "https://graal.systems/runtime/dlt");
        // outputs: postgres://host:port, <base>.<dataset>.<table> — the _dlt_* tables excluded
        assertThat(qualified(pipeline.get("outputs"))).containsExactly(
                "postgres://pg.example.internal:5432 analytics.raw.users",
                "postgres://pg.example.internal:5432 analytics.raw.users__roles");
        Map<String, Object> users = list(pipeline.get("outputs")).getFirst();
        assertThat(map(map(users.get("facets")).get("schema")).get("fields")).isEqualTo(List.of(
                Map.of("name", "id", "type", "text"), Map.of("name", "display_name", "type", "text"), Map.of("name", "_dlt_id", "type", "text")));
        assertThat(map(map(users.get("outputFacets")).get("outputStatistics"))).containsEntry("rowCount", 3);
        // inputs: http (host, path), database (declared port), s3 (bucket, path); never the destination
        assertThat(qualified(pipeline.get("inputs"))).containsExactlyInAnyOrder(
                "https://graph.microsoft.com /v1.0",
                "postgres://erp.example.internal:6432 erp.public",
                "s3://lac-project raw/entra");
        // the pipeline run is attached to the graal run (parent facet), dlt engine
        Map<String, Object> facets = map(map(pipeline.get("run")).get("facets"));
        assertThat(map(map(facets.get("parent")).get("run"))).containsEntry("runId", "6c1d3f2e-7a4b-4c5d-9e8f-0a1b2c3d4e5f");
        assertThat(map(facets.get("processing_engine"))).containsEntry("name", "dlt").containsEntry("version", "1.29.1");
        assertThat(map(map(map(pipeline.get("job")).get("facets")).get("jobType"))).containsEntry("integration", "DLT");
    }

    @Test
    @DisplayName("DuckDB and file system: duckdb://<file> and <name>.<dataset>.<table>; s3://<bucket> and <path>/<dataset>/<table>")
    void duckDbAndFilesystemDestinations() throws Exception {
        Emitted duck = emit(traces("""
                {"name":"duckdb","dataset":"raw","scheme":"duckdb","host":null,"port":null,"path":"/tmp/work/demo.duckdb"}"""), "0", Map.of());
        assertValid(duck.events());
        assertThat(qualified(duck.events().get(1).get("outputs"))).containsExactly(
                "duckdb:///tmp/work/demo.duckdb demo.raw.users", "duckdb:///tmp/work/demo.duckdb demo.raw.users__roles");
        assertThat(list(duck.events().get(1).get("inputs"))).isEmpty();

        Emitted files = emit(traces("""
                {"name":"filesystem","dataset":"raw","scheme":"s3","host":"lac-project","port":null,"database":"entra","bucket":"lac-project","path":"/entra"}"""), "0", Map.of());
        assertValid(files.events());
        assertThat(qualified(files.events().get(1).get("outputs"))).containsExactly(
                "s3://lac-project entra/raw/users", "s3://lac-project entra/raw/users__roles");
    }

    @Test
    @DisplayName("a failing load, then the program exits with 1: FAIL and errorMessage valid, nothing loaded")
    void aFailedPipelineIsAValidFailEvent() throws Exception {
        String failed = traces(POSTGRES)
                .replace("\"completed_tables\":[\"_dlt_pipeline_state\",\"_dlt_loads\",\"users\",\"users__roles\"]", "\"completed_tables\":[]")
                .replace("\"step\":\"load\",\"started_at\":\"2026-11-05T08:00:02+00:00\",\"finished_at\":\"2026-11-05T08:00:04+00:00\",\"duration_seconds\":2.0,\"exception\":null",
                        "\"step\":\"load\",\"started_at\":\"2026-11-05T08:00:02+00:00\",\"finished_at\":\"2026-11-05T08:00:04+00:00\",\"duration_seconds\":2.0,"
                                + "\"exception\":\"LoadClientJobFailed: relation raw.users: permission denied\"");
        Emitted emitted = emit(failed, "1", Map.of());

        List<Map<String, Object>> events = emitted.events();
        assertValid(events);
        assertThat(events).extracting(e -> e.get("eventType")).containsExactly("START", "FAIL", "FAIL");
        Map<String, Object> pipeline = events.get(1);
        assertThat(list(pipeline.get("outputs"))).isEmpty();
        assertThat(map(map(map(pipeline.get("run")).get("facets")).get("errorMessage")))
                .containsEntry("message", "LoadClientJobFailed: relation raw.users: permission denied")
                .containsEntry("programmingLanguage", "PYTHON");
    }

    @Test
    @DisplayName("no trace (the program launched no pipeline): START then COMPLETE of the graal run, valid")
    void noPipelineStillFramesTheRun() throws Exception {
        Emitted emitted = emit("", "0", Map.of());
        assertValid(emitted.events());
        assertThat(emitted.events()).extracting(e -> e.get("eventType")).containsExactly("START", "COMPLETE");
    }

    @Test
    @DisplayName("the validator is not lenient: an event without a producer, a badly typed facet are refused")
    void theValidatorRefusesWhatTheSchemaForbids() throws Exception {
        List<Map<String, Object>> events = emit(traces(POSTGRES), "0", Map.of()).events();
        ObjectNode withoutProducer = MAPPER.valueToTree(events.get(1));
        withoutProducer.remove("producer");
        assertThat(violations(withoutProducer)).anyMatch(v -> v.startsWith("RunEvent") && v.contains("producer"));

        ObjectNode badFacet = MAPPER.valueToTree(events.get(1));
        ((ObjectNode) badFacet.path("outputs").get(0).path("outputFacets").path("outputStatistics")).put("rowCount", "three");
        assertThat(violations(badFacet)).anyMatch(v -> v.startsWith("OutputStatisticsOutputDatasetFacet.json"));

        ObjectNode badType = MAPPER.valueToTree(events.get(1));
        badType.put("eventType", "TERMINE");
        assertThat(violations(badType)).anyMatch(v -> v.startsWith("RunEvent") && v.contains("eventType"));
    }
}
