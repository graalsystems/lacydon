// SPDX-License-Identifier: Apache-2.0
/*
 * Le catalogue Iceberg `graal` d'un job Flink par le NOM des tables (lot 0 du catalogue, 2026-10-19).
 *
 *   flink run -t local -c CatalogueGraal catalogue-graal.jar <table> [<valeur BIGINT à ajouter>]
 *
 * Le run a reçu de l'init-container pull-secrets-and-files (source unique iceberg.json) le catalogue en
 * SQL, `CREATE CATALOG graal WITH (...)`, désigné par GRAAL_FLINK_CATALOG_SQL (flink.run.sh) : le job le
 * joue, puis lit ses tables par leur nom. Aucun chemin S3, aucune clé : jeton du run, signature S3
 * déportée par la façade de graal-api. Sort `GRAAL_FLINK_CATALOG database=<namespace>` puis
 * `GRAAL_FLINK_COUNT <table> <n>`.
 */
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import org.apache.flink.table.api.EnvironmentSettings;
import org.apache.flink.table.api.TableEnvironment;
import org.apache.flink.table.api.TableResult;
import org.apache.flink.types.Row;
import org.apache.flink.util.CloseableIterator;

public class CatalogueGraal {
    public static void main(String[] args) throws Exception {
        String table = args.length > 0 ? args[0] : "preuve_spark";
        String sql = System.getenv("GRAAL_FLINK_CATALOG_SQL");
        if (sql == null || !Files.isRegularFile(Path.of(sql))) {
            throw new IllegalStateException("catalogue graal indisponible pour ce run (GRAAL_FLINK_CATALOG_SQL absent)");
        }
        TableEnvironment tEnv = TableEnvironment.create(EnvironmentSettings.inBatchMode());
        tEnv.executeSql(Files.readString(Path.of(sql), StandardCharsets.UTF_8).strip().replaceAll(";$", ""));
        tEnv.useCatalog("graal");
        System.out.println("GRAAL_FLINK_CATALOG database=" + tEnv.getCurrentDatabase());
        if (args.length > 1) {
            tEnv.executeSql("INSERT INTO `" + table + "` VALUES (" + Long.parseLong(args[1]) + ")").await();
        }
        TableResult result = tEnv.executeSql("SELECT count(*) FROM `" + table + "`");
        try (CloseableIterator<Row> rows = result.collect()) {
            System.out.println("GRAAL_FLINK_COUNT " + table + " " + rows.next().getField(0));
        }
    }
}
