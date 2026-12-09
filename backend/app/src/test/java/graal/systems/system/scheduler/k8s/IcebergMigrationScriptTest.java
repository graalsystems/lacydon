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
 * Le script de conversion Hive → Iceberg (ADR 0105, lot H4) EXÉCUTÉ par python3 contre un faux {@code pyspark} qui
 * enregistre ce qu'on lui demande : le SQL des procédures Iceberg, les écritures {@code writeTo}, les partitions — sans
 * Spark (l'image n'est pas lancée ici). Le plan est revalidé par le script : un identifiant hors forme ne produit rien.
 */
class IcebergMigrationScriptTest {

    /** Un faux pyspark : chaque appel est une ligne de calls.log ; une table nommée « casse » lève. */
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
                    return [Column("id", False), Column("jour", True)]
                def tableExists(self, name): log("tableExists", name); return False
            class Spark:
                catalog = Catalog()
                def sql(self, statement):
                    log("sql", statement)
                    if "casse" in statement: raise RuntimeError("table absente du métastore")
                def table(self, name):
                    log("table", name)
                    if "casse" in name: raise RuntimeError("table absente du métastore")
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
    @DisplayName("copy : chaque table réécrite dans graal.<namespace du locataire>, partitions de la table Hive gardées ; une table en échec n'arrête pas les autres")
    void copy() throws Exception {
        assumeTrue(python(), "python3 absent");
        Result r = run("{\"action\":\"copy\",\"tables\":[\"ventes.commandes\",\"ventes.casse\"]}", "t_energie_demo");
        assertThat(r.code()).as(r.stdout()).isEqualTo(1);
        assertThat(r.calls()).contains("sql CREATE NAMESPACE IF NOT EXISTS graal.`t_energie_demo`",
                "table spark_catalog.`ventes`.`commandes`",
                "listColumns spark_catalog.`ventes`.`commandes`",
                "createOrReplace graal.`t_energie_demo`.`commandes` partitions=jour");
        assertThat(r.stdout()).contains("GRAAL_RUN_REPORT").contains("\"rows_affected\": 42").contains("table absente du métastore")
                .contains("GRAAL_RUN_RESULTS {\"action\": \"copy\", \"namespace\": \"t_energie_demo\", \"converted\": 1, \"failed\": 1}");
    }

    @Test
    @DisplayName("snapshot, add_files, migrate : les procédures Iceberg, la table cible créée vide pour add_files")
    void procedures() throws Exception {
        assumeTrue(python(), "python3 absent");
        // Hors `migrate`, le catalogue graal du run (GRAAL_ICEBERG_NS) est exigé depuis c3daa48b7, et c'est le SEUL namespace :
        // un `namespace` dans le plan (champ target_namespace retiré le 2026-11-05) est ignoré.
        assertThat(run("{\"action\":\"snapshot\",\"namespace\":\"lac\",\"tables\":[\"ventes.commandes\"]}", "t_energie_demo").calls())
                // Noms qualifiés : la procédure résout les deux contre le catalogue COURANT (graal) — sans `spark_catalog.`,
                // « Cannot snapshot a table that isn't in the session catalog », mesuré le 2026-11-07 sur un vrai métastore.
                .contains("sql CALL graal.system.snapshot(source_table => 'spark_catalog.ventes.commandes', table => 'graal.t_energie_demo.commandes')")
                .noneMatch(call -> call.contains("lac"));
        assertThat(run("{\"action\":\"add_files\",\"tables\":[\"ventes.commandes\"]}", "t_energie_demo").calls())
                .contains("create graal.`t_energie_demo`.`commandes` partitions=jour",
                        "sql CALL graal.system.add_files(table => 't_energie_demo.commandes', source_table => 'ventes.commandes')");
        Result migrate = run("{\"action\":\"migrate\",\"tables\":[\"ventes.commandes\"]}", null);
        assertThat(migrate.calls()).containsExactly("sql CALL spark_catalog.system.migrate('ventes.commandes')");
        assertThat(migrate.code()).isZero();
    }

    @Test
    @DisplayName("revalidation : identifiant hors forme, action inconnue, catalogue du locataire absent → code 2, aucun appel à Spark")
    void refusals() throws Exception {
        assumeTrue(python(), "python3 absent");
        for (String plan : new String[]{
                "{\"action\":\"copy\",\"tables\":[\"ventes.x`; DROP TABLE y; --\"]}",
                "{\"action\":\"drop\",\"tables\":[\"ventes.commandes\"]}",
                "{\"action\":\"copy\",\"tables\":[\"ventes.commandes\"]}",
                "{\"action\":\"copy\",\"namespace\":\"lac\",\"tables\":[\"ventes.commandes\"]}"}) {
            Result r = run(plan, null);
            assertThat(r.code()).as(plan).isEqualTo(2);
            assertThat(r.calls()).as(plan).isEmpty();
        }
    }
}
