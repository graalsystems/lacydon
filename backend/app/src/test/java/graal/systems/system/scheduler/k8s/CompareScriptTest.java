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
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Le comparateur de double run (ADR 0105, lot H8) EXÉCUTÉ par python3 contre un mini {@code pyspark} en mémoire
 * ({@code src/test/resources/compare/fake_pyspark.py} : colonnes, agrégats, jointure externe, {@code exceptAll}) — sans
 * Spark. Les écarts injectés (ligne en moins, valeur modifiée, ligne en trop) sont détectés ; deux tables identiques
 * donnent {@code equal: true} ; un plan hors forme ne lit rien.
 */
class CompareScriptTest {

    private static final String LEFT = "{\"types\":{\"id\":\"int\",\"montant\":\"double\",\"pays\":\"string\"},\"rows\":["
            + "{\"id\":1,\"montant\":10.0,\"pays\":\"FR\"},{\"id\":2,\"montant\":20.0,\"pays\":\"DE\"},{\"id\":3,\"montant\":30.0,\"pays\":\"FR\"}]}";

    @TempDir
    Path dir;

    private String icebergNamespace = "t_demo";

    private record Result(int code, String stdout) {
    }

    private Result run(String tables, String plan) throws IOException, InterruptedException {
        String template = Files.readString(Path.of("src/main/resources/templates/compare.py.ftl"), StandardCharsets.UTF_8);
        String script = template.substring(template.indexOf("<#noparse>") + "<#noparse>".length(), template.indexOf("</#noparse>"));
        Files.writeString(this.dir.resolve("compare.py"), script, StandardCharsets.UTF_8);
        Path sql = Files.createDirectories(this.dir.resolve("pyspark/sql"));
        Files.writeString(this.dir.resolve("pyspark/__init__.py"), "");
        Files.copy(Path.of("src/test/resources/compare/fake_pyspark.py"), sql.resolve("__init__.py"), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        Files.writeString(sql.resolve("functions.py"), "from pyspark.sql import col, count, sum, min, max, struct, to_json, sha2  # noqa\n");
        ProcessBuilder pb = new ProcessBuilder("python3", "compare.py", plan).directory(this.dir.toFile()).redirectErrorStream(true);
        pb.environment().put("GRAAL_FAKE_TABLES", tables);
        pb.environment().put("PYTHONPATH", this.dir.toString());
        // Depuis c3daa48b7, un côté graal: exige le catalogue Iceberg du run (posé par catalog.spark.sh, ici simulé).
        pb.environment().remove("GRAAL_ICEBERG_NS");
        if (this.icebergNamespace != null) {
            pb.environment().put("GRAAL_ICEBERG_NS", this.icebergNamespace);
        }
        Process p = pb.start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(p.waitFor(60, TimeUnit.SECONDS)).isTrue();
        return new Result(p.exitValue(), out);
    }

    private static String plan(String keys, boolean failOnDifference, double tolerance) {
        return "{\"left\":{\"kind\":\"hive\",\"database\":\"ventes\",\"table\":\"cmd\"},"
                + "\"right\":{\"kind\":\"graal\",\"database\":\"lac\",\"table\":\"cmd\"},\"keys\":" + keys
                + ",\"columns\":[],\"tolerance\":" + tolerance + ",\"sample_rows\":5,\"fail_on_difference\":" + failOnDifference + "}";
    }

    private static String tables(String right) {
        return "{\"spark_catalog.ventes.cmd\":" + LEFT + ",\"graal.lac.cmd\":" + right + "}";
    }

    private static boolean python() {
        try {
            return new ProcessBuilder("python3", "--version").start().waitFor(10, TimeUnit.SECONDS);
        } catch (IOException | InterruptedException e) {
            return false;
        }
    }

    @Test
    @DisplayName("par clé : une ligne en moins et une valeur modifiée détectées, exemple de clé rapporté, run en échec si demandé")
    void keyedDifferences() throws Exception {
        assumeTrue(python(), "python3 absent");
        String right = "{\"types\":{\"id\":\"int\",\"montant\":\"double\",\"pays\":\"string\"},\"rows\":["
                + "{\"id\":1,\"montant\":10.0,\"pays\":\"FR\"},{\"id\":2,\"montant\":21.0,\"pays\":\"DE\"}]}";
        Result r = run(tables(right), plan("[\"id\"]", true, 0.0));
        assertThat(r.code()).as(r.stdout()).isEqualTo(1);
        assertThat(r.stdout()).contains("GRAAL_RUN_RESULTS {\"equal\": false, \"left_rows\": 3, \"right_rows\": 2, \"only_left\": 1,"
                        + " \"only_right\": 0, \"different\": 1")
                .contains("exemples (clés) : [{\\\"id\\\": 2}]").contains("GRAAL_RUN_REPORT");
        assertThat(run(tables(right), plan("[\"id\"]", false, 0.0)).code()).isZero();
    }

    @Test
    @DisplayName("identiques : equal vrai, code 0 même avec fail_on_difference")
    void identical() throws Exception {
        assumeTrue(python(), "python3 absent");
        Result r = run(tables(LEFT), plan("[\"id\"]", true, 0.0));
        assertThat(r.code()).as(r.stdout()).isZero();
        assertThat(r.stdout()).contains("\"equal\": true").contains("compare : identiques");
    }

    @Test
    @DisplayName("sans clé : comparaison multiensemble (ligne en trop à droite) ; tolérance relative sur les sommes")
    void multisetAndTolerance() throws Exception {
        assumeTrue(python(), "python3 absent");
        String extra = "{\"types\":{\"id\":\"int\",\"montant\":\"double\",\"pays\":\"string\"},\"rows\":["
                + "{\"id\":1,\"montant\":10.0,\"pays\":\"FR\"},{\"id\":2,\"montant\":20.0,\"pays\":\"DE\"},{\"id\":3,\"montant\":30.0,\"pays\":\"FR\"},"
                + "{\"id\":3,\"montant\":30.0,\"pays\":\"FR\"}]}";
        assertThat(run(tables(extra), plan("[]", false, 0.0)).stdout()).contains("\"only_left\": 0, \"only_right\": 1");
        String rounded = "{\"types\":{\"id\":\"int\",\"montant\":\"double\",\"pays\":\"string\"},\"rows\":["
                + "{\"id\":1,\"montant\":10.0,\"pays\":\"FR\"},{\"id\":2,\"montant\":20.0,\"pays\":\"DE\"},{\"id\":3,\"montant\":30.01,\"pays\":\"FR\"}]}";
        Result tolerant = run(tables(rounded), "{\"left\":{\"kind\":\"hive\",\"database\":\"ventes\",\"table\":\"cmd\"},"
                + "\"right\":{\"kind\":\"graal\",\"database\":\"lac\",\"table\":\"cmd\"},\"keys\":[],\"columns\":[\"id\",\"montant\"],"
                + "\"tolerance\":0.01,\"sample_rows\":0,\"fail_on_difference\":false}");
        assertThat(tolerant.stdout()).contains("\"columns_mismatch\": []").contains("\"id\": \"column.montant\"")
                .contains("\"only_left\": 1");
    }

    @Test
    @DisplayName("revalidation : table, chemin ou colonne hors forme → code 2, aucune donnée lue")
    void refusals() throws Exception {
        assumeTrue(python(), "python3 absent");
        for (String plan : new String[]{
                "{\"left\":{\"kind\":\"hive\",\"database\":\"ventes`; DROP\",\"table\":\"cmd\"},\"right\":{\"kind\":\"graal\",\"database\":\"lac\",\"table\":\"cmd\"}}",
                "{\"left\":{\"kind\":\"parquet\",\"path\":\"s3a://lac/../autre\"},\"right\":{\"kind\":\"graal\",\"database\":\"lac\",\"table\":\"cmd\"}}",
                "{\"left\":{\"kind\":\"jdbc\",\"path\":\"x\"},\"right\":{\"kind\":\"graal\",\"database\":\"lac\",\"table\":\"cmd\"}}",
                plan("[\"id) OR (1\"]", false, 0.0)}) {
            Result r = run("{}", plan);
            assertThat(r.code()).as(plan + "\n" + r.stdout()).isEqualTo(2);
            assertThat(r.stdout()).as(plan).doesNotContain("GRAAL_RUN_RESULTS").doesNotContain("Table or view not found");
        }
    }

    @Test
    @DisplayName("un côté graal: sans catalogue Iceberg configuré pour le run → arrêt nommé, aucune donnée lue")
    void aGraalSideWithoutTheCatalogStopsNamed() throws Exception {
        assumeTrue(python(), "python3 absent");
        this.icebergNamespace = null;
        Result r = run(tables(LEFT), plan("[\"id\"]", false, 0.0));
        assertThat(r.code()).as(r.stdout()).isEqualTo(2);
        assertThat(r.stdout()).contains("exige le catalogue Iceberg du locataire").doesNotContain("GRAAL_RUN_RESULTS");
    }
}
