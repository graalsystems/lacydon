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
 * La façade Sqoop (ADR 0105, lot H7 : import incrémental) EXÉCUTÉE par python3 contre un faux {@code pyspark} qui
 * enregistre la source JDBC, les écritures Iceberg et le SQL : le filtre incrémental, la dernière valeur publiée dans
 * {@code GRAAL_RUN_RESULTS}, le {@code MERGE INTO} d'une clé de fusion — sans Spark.
 */
class SqoopFacadeIncrementalScriptTest {

    /** Un faux pyspark : la lecture JDBC rend 3 lignes (max de la colonne de contrôle : 57) ; tableExists suit l'environnement. */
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
    @DisplayName("append : filtre strict sur la dernière valeur (nombre tel quel), le maximum importé publié en last_value")
    void append() throws Exception {
        assumeTrue(python(), "python3 absent");
        Result r = run(true, "3", "import", "--connect", "jdbc:postgresql://h/d", "--table", "conso", "--hive-import",
                "--hive-table", "demo.conso", "--incremental", "append", "--check-column", "id", "--last-value", "41");
        assertThat(r.code()).as(r.stdout()).isZero();
        assertThat(r.calls()).contains("dbtable (SELECT * FROM conso graal_i WHERE id > 41) graal_inc", "append graal.demo.conso");
        assertThat(r.stdout()).contains("\"last_value\": \"57\"").contains("\"incremental\": \"append\"");
    }

    @Test
    @DisplayName("lastmodified + --merge-key : littéral entre apostrophes doublées, MERGE INTO sur la table existante")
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
    @DisplayName("sans dernière valeur : tout est importé ; rien de neuf : la valeur reçue est republiée")
    void firstRunAndEmptyIncrement() throws Exception {
        assumeTrue(python(), "python3 absent");
        Result first = run(false, "3", "import", "--connect", "jdbc:postgresql://h/d", "--table", "conso", "--hive-import",
                "--hive-table", "demo.conso", "--incremental", "append", "--check-column", "id");
        assertThat(first.calls()).contains("dbtable conso", "create graal.demo.conso");
        assertThat(first.stdout()).contains("tout est importé").contains("\"last_value\": \"57\"");
        Result empty = run(true, "0", "import", "--connect", "jdbc:postgresql://h/d", "--table", "conso", "--hive-import",
                "--hive-table", "demo.conso", "--incremental", "append", "--check-column", "id", "--last-value", "57");
        assertThat(empty.stdout()).contains("\"last_value\": \"57\"");
    }

    @Test
    @DisplayName("refus : colonne hors forme, fusion sans --hive-import, option orpheline — aucune lecture JDBC")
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
