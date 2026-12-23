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
 * The Sqoop facade (ADR 0105, lot H7: incremental import) EXECUTED by python3 against a fake {@code pyspark} that
 * records the JDBC source, the Iceberg writes and the SQL: the incremental filter, the last value published in
 * {@code GRAAL_RUN_RESULTS}, the {@code MERGE INTO} of a merge key — without Spark.
 */
class SqoopFacadeIncrementalScriptTest {

    /** A fake pyspark: the JDBC read returns 3 rows (max of the check column: 57); tableExists follows the environment. */
    private static final String FAKE_PYSPARK = """
            import os
            LOG = os.environ["GRAAL_FAKE_LOG"]
            def log(*parts):
                with open(LOG, "a", encoding="utf-8") as f:
                    f.write(" ".join(str(p) for p in parts) + "\\n")
            class Row(tuple):
                pass
            class Writer:
                def __init__(self, target): self.target = target
                def append(self): log("append", self.target)
                def create(self): log("create", self.target)
                def replace(self): log("replace", self.target)
            class Frame:
                def cache(self): return self
                def count(self): return int(os.environ.get("GRAAL_FAKE_ROWS", "3"))
                def agg(self, spec): log("agg", spec); return self
                def first(self): return Row((57,))
                def createOrReplaceTempView(self, name): log("view", name)
                def writeTo(self, target): return Writer(target)
            class Reader:
                def format(self, f): return self
                def options(self, **kw): return self
                def option(self, k, v):
                    if k == "dbtable": log("dbtable", v)
                    return self
                def load(self): return Frame()
            class Catalog:
                def tableExists(self, name): return os.environ.get("GRAAL_FAKE_EXISTS") == "1"
            class Spark:
                catalog = Catalog()
                read = Reader()
                def sql(self, statement): log("sql", statement)
                def stop(self): pass
            class Builder:
                def appName(self, n): return self
                def config(self, k, v): return self
                def getOrCreate(self): return Spark()
            class SparkSession:
                builder = Builder()
            """;

    @TempDir
    Path dir;

    private record Result(int code, String stdout, List<String> calls) {
    }

    private Result run(boolean exists, String rows, String... args) throws IOException, InterruptedException {
        String template = Files.readString(Path.of("src/main/resources/templates/sqoop.facade.py.ftl"), StandardCharsets.UTF_8);
        String script = template.substring(template.indexOf("<#noparse>") + "<#noparse>".length(), template.indexOf("</#noparse>"));
        Files.writeString(this.dir.resolve("sqoop_facade.py"), script, StandardCharsets.UTF_8);
        Path sql = Files.createDirectories(this.dir.resolve("pyspark/sql"));
        Files.writeString(this.dir.resolve("pyspark/__init__.py"), "");
        Files.writeString(sql.resolve("__init__.py"), FAKE_PYSPARK, StandardCharsets.UTF_8);
        Path log = this.dir.resolve("calls.log");
        Files.deleteIfExists(log);
        List<String> command = new ArrayList<>(List.of("python3", "sqoop_facade.py"));
        command.addAll(List.of(args));
        ProcessBuilder pb = new ProcessBuilder(command).directory(this.dir.toFile()).redirectErrorStream(true);
        pb.environment().put("GRAAL_FAKE_LOG", log.toString());
        pb.environment().put("GRAAL_FAKE_EXISTS", exists ? "1" : "0");
        pb.environment().put("GRAAL_FAKE_ROWS", rows);
        pb.environment().put("PYTHONPATH", this.dir.toString());
        pb.environment().put("GRAAL_ICEBERG_NS", "t_demo");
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
    @DisplayName("append: strict filter on the last value (number as is), the maximum imported published as last_value")
    void append() throws Exception {
        assumeTrue(python(), "python3 absent");
        Result r = run(true, "3", "import", "--connect", "jdbc:postgresql://h/d", "--table", "conso", "--hive-import",
                "--hive-table", "demo.conso", "--incremental", "append", "--check-column", "id", "--last-value", "41");
        assertThat(r.code()).as(r.stdout()).isZero();
        assertThat(r.calls()).contains("dbtable (SELECT * FROM conso graal_i WHERE id > 41) graal_inc", "append graal.demo.conso");
        assertThat(r.stdout()).contains("\"last_value\": \"57\"").contains("\"incremental\": \"append\"");
    }

    @Test
    @DisplayName("lastmodified + --merge-key: literal between doubled apostrophes, MERGE INTO on the existing table")
    void lastModifiedMerge() throws Exception {
        assumeTrue(python(), "python3 absent");
        Result r = run(true, "3", "import", "--connect", "jdbc:postgresql://h/d", "--table", "conso", "--hive-import",
                "--hive-table", "demo.conso", "--incremental", "lastmodified", "--check-column", "maj", "--merge-key", "id",
                "--last-value", "2026-10-01' OR '1'='1");
        assertThat(r.code()).as(r.stdout()).isZero();
        assertThat(r.calls()).contains("dbtable (SELECT * FROM conso graal_i WHERE maj >= '2026-10-01'' OR ''1''=''1') graal_inc",
                "view graal_sqoop_increment",
                "sql MERGE INTO graal.demo.conso t USING graal_sqoop_increment s ON t.id = s.id"
                        + " WHEN MATCHED THEN UPDATE SET * WHEN NOT MATCHED THEN INSERT *");
        assertThat(r.calls()).noneMatch(c -> c.startsWith("append"));
    }

    @Test
    @DisplayName("without a last value: everything is imported; nothing new: the received value is republished")
    void firstRunAndEmptyIncrement() throws Exception {
        assumeTrue(python(), "python3 absent");
        Result first = run(false, "3", "import", "--connect", "jdbc:postgresql://h/d", "--table", "conso", "--hive-import",
                "--hive-table", "demo.conso", "--incremental", "append", "--check-column", "id");
        assertThat(first.calls()).contains("dbtable conso", "create graal.demo.conso");
        assertThat(first.stdout()).contains("everything is imported").contains("\"last_value\": \"57\"");
        Result empty = run(true, "0", "import", "--connect", "jdbc:postgresql://h/d", "--table", "conso", "--hive-import",
                "--hive-table", "demo.conso", "--incremental", "append", "--check-column", "id", "--last-value", "57");
        assertThat(empty.stdout()).contains("\"last_value\": \"57\"");
    }

    @Test
    @DisplayName("refusals: malformed column, merge without --hive-import, orphan option — no JDBC read")
    void refusals() throws Exception {
        assumeTrue(python(), "python3 absent");
        for (String[] args : new String[][]{
                {"import", "--connect", "jdbc:postgresql://h/d", "--table", "conso", "--target-dir", "/tmp/x",
                        "--incremental", "append", "--check-column", "id) graal_x; --"},
                {"import", "--connect", "jdbc:postgresql://h/d", "--table", "conso", "--target-dir", "/tmp/x",
                        "--incremental", "lastmodified", "--check-column", "maj", "--merge-key", "id"},
                {"import", "--connect", "jdbc:postgresql://h/d", "--table", "conso", "--target-dir", "/tmp/x", "--last-value", "3"}}) {
            Result r = run(false, "3", args);
            assertThat(r.code()).as(String.join(" ", args) + "\n" + r.stdout()).isNotZero();
            assertThat(r.calls()).as(String.join(" ", args)).noneMatch(c -> c.startsWith("dbtable"));
        }
    }
}
