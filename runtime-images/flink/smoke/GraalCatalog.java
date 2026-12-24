// SPDX-License-Identifier: Apache-2.0
/*
 * The `graal` Iceberg catalog of a Flink job by table NAME (lot 0 of the catalog, 2026-10-19).
 *
 *   flink run -t local -c GraalCatalog catalogue-graal.jar <table> [<BIGINT value to add>]
 *
 * The run received from the pull-secrets-and-files init container (single iceberg.json source) the catalog as
 * SQL, `CREATE CATALOG graal WITH (...)`, designated by GRAAL_FLINK_CATALOG_SQL (flink.run.sh): the job
 * runs it, then reads its tables by name. No S3 path, no key: run token, S3 signing
 * delegated to graal-api's facade. Outputs `GRAAL_FLINK_CATALOG database=<namespace>` then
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

public class GraalCatalog {
    public static void main(String[] args) throws Exception {
        String table = args.length > 0 ? args[0] : "proof_spark";
        String sql = System.getenv("GRAAL_FLINK_CATALOG_SQL");
        if (sql == null || !Files.isRegularFile(Path.of(sql))) {
            throw new IllegalStateException("graal catalog unavailable for this run (GRAAL_FLINK_CATALOG_SQL missing)");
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
