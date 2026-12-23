package graal.systems.system.scheduler.k8s;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * The Hive → Iceberg conversion script (ADR 0105, lot H4) EXECUTED by python3 against a fake {@code pyspark} that
 * records what it is asked: the SQL of the Iceberg procedures, the {@code writeTo} writes, the partitions — without
 * Spark (the image is not started here). The plan is revalidated by the script: a malformed identifier produces nothing.
 */
class IcebergMigrationScriptTest {

    /** A fake pyspark: each call is a line in calls.log; a table named "broken" raises. */
    private static final String FAKE_PYSPARK = """
            import os
            LOG = os.environ["GRAAL_FAKE_LOG"]
            def log(*parts):
                with open(LOG, "a", encoding="utf-8") as f:
                    f.write(" ".join(str(p) for p in parts) + "\\n")
            class Column:
                def __init__(self, name, part): self.name, self.isPartition = name, part
            class Writer:
                def __init__(self, target): self.target, self.parts = target, []
                def using(self, fmt): log("using", fmt); return self
                def partitionedBy(self, *cols): self.parts = list(cols); return self
                def createOrReplace(self): log("createOrReplace", self.target, "partitions=" + ",".join(self.parts))
                def create(self): log("create", self.target, "partitions=" + ",".join(self.parts))
            class Frame:
                def __init__(self, name): self.name = name
                def writeTo(self, target): return Writer(target)
                def limit(self, n): return self
                def count(self): return 42
            class Catalog:
                def listColumns(self, name):
                    log("listColumns", name)
                    return [Column("id", False), Column("day", True)]
                def tableExists(self, name): log("tableExists", name); return False
            class Spark:
                catalog = Catalog()
                def sql(self, statement):
                    log("sql", statement)
                    if "broken" in statement: raise RuntimeError("table missing from the metastore")
                def table(self, name):
                    log("table", name)
                    if "broken" in name: raise RuntimeError("table missing from the metastore")
                    return Frame(name)
            class Builder:
                def getOrCreate(self): return Spark()
            class SparkSession:
                builder = Builder()
            """;

    @TempDir
    Path dir;

    private record Result(int code, String stdout, List<String> calls) {
    }

    private Result run(String plan, String namespaceEnv) throws IOException, InterruptedException {
        String template = Files.readString(Path.of("src/main/resources/templates/iceberg.migration.py.ftl"), StandardCharsets.UTF_8);
        String script = template.substring(template.indexOf("<#noparse>") + "<#noparse>".length(), template.indexOf("</#noparse>"));
        Files.writeString(this.dir.resolve("iceberg_migration.py"), script, StandardCharsets.UTF_8);
        Path sql = Files.createDirectories(this.dir.resolve("pyspark/sql"));
        Files.writeString(this.dir.resolve("pyspark/__init__.py"), "");
        Files.writeString(sql.resolve("__init__.py"), FAKE_PYSPARK, StandardCharsets.UTF_8);
        Files.writeString(sql.resolve("functions.py"), "def col(name):\n    return name\n");
        Path log = this.dir.resolve("calls.log");
        Files.deleteIfExists(log);
        ProcessBuilder pb = new ProcessBuilder("python3", "iceberg_migration.py", plan).directory(this.dir.toFile()).redirectErrorStream(true);
        pb.environment().put("GRAAL_FAKE_LOG", log.toString());
        pb.environment().put("PYTHONPATH", this.dir.toString());
        pb.environment().remove("GRAAL_ICEBERG_NS");
        if (namespaceEnv != null) {
            pb.environment().put("GRAAL_ICEBERG_NS", namespaceEnv);
        }
        Process p = pb.start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(p.waitFor(60, TimeUnit.SECONDS)).isTrue();
        return new Result(p.exitValue(), out, Files.exists(log) ? Files.readAllLines(log) : new ArrayList<>());
    }

    private static boolean python() {
        try {
            return new ProcessBuilder("python3", "--version").start().waitFor(10, TimeUnit.SECONDS);
        } catch (IOException | InterruptedException e) {
            return false;
        }
    }

    @Test
    @DisplayName("copy: each table rewritten in graal.<tenant namespace>, partitions of the Hive table kept; a failing table does not stop the others")
    void copy() throws Exception {
        assumeTrue(python(), "python3 absent");
        Result r = run("{\"action\":\"copy\",\"tables\":[\"ventes.orders\",\"ventes.broken\"]}", "t_energie_demo");
        assertThat(r.code()).as(r.stdout()).isEqualTo(1);
        assertThat(r.calls()).contains("sql CREATE NAMESPACE IF NOT EXISTS graal.`t_energie_demo`",
                "table spark_catalog.`ventes`.`orders`",
                "listColumns spark_catalog.`ventes`.`orders`",
                "createOrReplace graal.`t_energie_demo`.`orders` partitions=day");
        assertThat(r.stdout()).contains("GRAAL_RUN_REPORT").contains("\"rows_affected\": 42").contains("table missing from the metastore")
                .contains("GRAAL_RUN_RESULTS {\"action\": \"copy\", \"namespace\": \"t_energie_demo\", \"converted\": 1, \"failed\": 1}");
    }

    @Test
    @DisplayName("snapshot, add_files, migrate: the Iceberg procedures, the target table created empty for add_files")
    void procedures() throws Exception {
        assumeTrue(python(), "python3 absent");
        // Outside `migrate`, the run's graal catalog (GRAAL_ICEBERG_NS) is required since c3daa48b7, and it is the ONLY
        // namespace: a `namespace` in the plan (field target_namespace removed on 2026-11-05) is ignored.
        assertThat(run("{\"action\":\"snapshot\",\"namespace\":\"lac\",\"tables\":[\"ventes.orders\"]}", "t_energie_demo").calls())
                // Qualified names: the procedure resolves both against the CURRENT catalog (graal) — without `spark_catalog.`,
                // "Cannot snapshot a table that isn't in the session catalog", measured on 2026-11-07 on a real metastore.
                .contains("sql CALL graal.system.snapshot(source_table => 'spark_catalog.ventes.orders', table => 'graal.t_energie_demo.orders')")
                .noneMatch(call -> call.contains("lac"));
        assertThat(run("{\"action\":\"add_files\",\"tables\":[\"ventes.orders\"]}", "t_energie_demo").calls())
                .contains("create graal.`t_energie_demo`.`orders` partitions=day",
                        "sql CALL graal.system.add_files(table => 't_energie_demo.orders', source_table => 'ventes.orders')");
        Result migrate = run("{\"action\":\"migrate\",\"tables\":[\"ventes.orders\"]}", null);
        assertThat(migrate.calls()).containsExactly("sql CALL spark_catalog.system.migrate('ventes.orders')");
        assertThat(migrate.code()).isZero();
    }

    @Test
    @DisplayName("revalidation: ill-formed identifier, unknown action, tenant catalog absent → code 2, no call to Spark")
    void refusals() throws Exception {
        assumeTrue(python(), "python3 absent");
        for (String plan : new String[]{
                "{\"action\":\"copy\",\"tables\":[\"ventes.x`; DROP TABLE y; --\"]}",
                "{\"action\":\"drop\",\"tables\":[\"ventes.orders\"]}",
                "{\"action\":\"copy\",\"tables\":[\"ventes.orders\"]}",
                "{\"action\":\"copy\",\"namespace\":\"lac\",\"tables\":[\"ventes.orders\"]}"}) {
            Result r = run(plan, null);
            assertThat(r.code()).as(plan).isEqualTo(2);
            assertThat(r.calls()).as(plan).isEmpty();
        }
    }
}
