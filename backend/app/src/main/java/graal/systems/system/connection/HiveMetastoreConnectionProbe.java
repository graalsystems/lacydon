package graal.systems.system.connection;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.net.DestinationPolicy;
import graal.systems.system.ConnectionInspection;
import graal.systems.system.ConnectionTestResult;
import graal.systems.system.DataConnection;
import graal.systems.system.StandardErrorCodes;
import graal.systems.system.adapter.ConnectionProbeAdapter;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.net.SocketTimeoutException;
import java.util.List;

/**
 * Le métastore Hive d'un client (ADR 0106, lot H2a), par {@link HiveMetastoreClient} : le test liste les bases ;
 * l'inspection liste les bases (objet vide), les tables d'une base ({@code base}) ou les colonnes d'une table
 * ({@code base/table}). Sans authentification : un métastore kerbérisé (SASL GSSAPI) se teste par un run depuis le lot
 * K4 de l'ADR 0114 ({@code ConnectionTestRuns}), et ne s'inspecte ni ne se récolte plus d'ici (501). Lecture seule par
 * construction : le client ne connaît aucune écriture.
 */
@Slf4j
@Component
public class HiveMetastoreConnectionProbe implements ConnectionProbeAdapter, graal.systems.system.adapter.CatalogHarvestAdapter {

    static final int CONNECT_TIMEOUT_MS = 10_000;
    static final int READ_TIMEOUT_MS = 30_000;
    /** Au-delà, la liste est tronquée (comme les autres sondes) : la récolte (H2b) lit tout, l'aperçu non. */
    static final int MAX_LISTED = 1000;
    /**
     * Un métastore Hive 4.x reste utilisable par la sonde, l'inspection et la récolte, mais pas par le client intégré de
     * Spark : le test réussit et le DIT (déclarer {@code hive_version} 4), plutôt que de laisser le run échouer sur
     * « Invalid method name: 'get_table' ».
     */
    static final String SPARK_CLIENT_INCOMPATIBLE = "; warning: this metastore no longer serves get_table (Hive 4.x),"
            + " Spark jobs cannot read it with Spark's built-in Hive 2.3 client: set hive_version to 4 on this connection";
    /** Le même métastore, déclaré 4.x : les runs chargent le client 3.1.3 ; seul {@code migrate} reste fermé. */
    static final String HIVE_4_DECLARED = "; Hive 4.x (hive_version 4): Spark jobs use the Hive 3.1 client,"
            + " iceberg-migration cannot migrate in place (use snapshot, add_files or copy)";

    private DestinationPolicy destinations = DestinationPolicy.STRICT;

    @Value("${graal.connections.allowed-cidrs:}")
    void setAllowedCidrs(String cidrs) {
        this.destinations = DestinationPolicy.of(cidrs);
    }

    @Override
    public boolean supports(String type) {
        return DataConnection.HIVE_METASTORE.equals(type);
    }

    @FunctionalInterface
    private interface Work<T> {
        T run(HiveMetastoreClient client) throws IOException;
    }

    /**
     * Ouvre le client SANS authentification, exécute {@code work}, referme ; l'hôte passe la politique d'abord. Un
     * métastore KERBÉRISÉ n'est jamais servi ici : depuis le lot K4 de l'ADR 0114 (2026-11-25), graal-api ne parle plus
     * Kerberos (test par un run, inspection et récolte coupées en 501 par {@code DataConnectionManager}). Seconde barrière.
     */
    private <T> T withClient(DataConnection c, String secret, Work<T> work) throws Exception {
        if (c.kerberos() || c.managedKerberos() || c.designatesKerberosIdentity()) {
            throw new graal.systems.core.FeatureDisabledException("connection.kerberos.inspect");
        }
        String host = Probes.checkHost(this.destinations, c.getHost());
        try (HiveMetastoreClient client = HiveMetastoreClient.open(host, c.effectivePort(), CONNECT_TIMEOUT_MS, READ_TIMEOUT_MS)) {
            return work.run(client);
        }
    }

    @Override
    public ConnectionTestResult test(DataConnection c, String secret) {
        long start = System.nanoTime();
        try {
            String summary = withClient(c, secret, client -> {
                int databases = client.databases().size();
                return databases + " database(s)" + (client.servesGetTable() ? "" : c.hive4() ? HIVE_4_DECLARED : SPARK_CLIENT_INCOMPATIBLE);
            });
            return Probes.result(true, start, "Hive metastore reachable, " + summary, "hive-metastore");
        } catch (graal.systems.core.InternalException e) {
            throw e;
        } catch (HiveMetastoreClient.MetastoreException e) {
            return Probes.result(false, start, "Hive metastore error: " + e.getMessage(), "hive-metastore");
        } catch (Exception e) {
            return Probes.result(false, start, unreachable(c, e), null);
        }
    }

    @Override
    public ConnectionInspection inspect(DataConnection c, String secret, String object, int limit) {
        long start = System.nanoTime();
        // « base/ » (la console descend dans une base comme dans un dossier) vaut « base ».
        String path = object == null ? "" : object.strip().replaceAll("/$", "");
        String[] parts = path.isEmpty() ? new String[0] : path.split("/", -1);
        if (parts.length > 2 || java.util.Arrays.stream(parts).anyMatch(p -> !p.matches("[A-Za-z0-9_$.-]{1,256}"))) {
            throw StandardErrorCodes.CONNECTION_INVALID.wrapAsException("object must be <database> or <database>/<table>");
        }
        ConnectionInspection inspection = new ConnectionInspection();
        try {
            withClient(c, secret, client -> {
                if (parts.length == 2) {
                    HiveMetastoreClient.Table table = client.table(parts[0], parts[1]);
                    inspection.setFormat(format(table));
                    for (HiveMetastoreClient.Column column : concat(table.columns(), table.partitionKeys())) {
                        inspection.getColumns().add(new ConnectionInspection.Column(column.name(), column.type(), null));
                    }
                } else {
                    List<String> names = parts.length == 0 ? client.databases() : client.tables(parts[0]);
                    String kind = parts.length == 0 ? "database" : "table";
                    for (String name : names) {
                        if (inspection.getObjects().size() == MAX_LISTED) {
                            inspection.setTruncated(true);
                            break;
                        }
                        inspection.getObjects().add(new ConnectionInspection.Entry(name, kind, null));
                    }
                }
                return null;
            });
        } catch (graal.systems.core.InternalException e) {
            throw e;
        } catch (HiveMetastoreClient.MetastoreException e) {
            throw StandardErrorCodes.CONNECTION_INVALID.wrapAsException("Hive metastore error: " + e.getMessage());
        } catch (Exception e) {
            throw StandardErrorCodes.CONNECTION_INVALID.wrapAsException(unreachable(c, e));
        }
        inspection.setObject(object);
        inspection.setElapsedMs((System.nanoTime() - start) / 1_000_000);
        return inspection;
    }

    /**
     * La récolte pour le catalogue (ADR 0106, lot H2b) : toutes les bases, leurs tables (au plus {@code max}, une de
     * plus signale une liste tronquée), et pour chacune ses colonnes puis ses clés de partition, son format, son
     * emplacement (sans identifiants) et son type Hive. L'heure de la dernière DDL tient lieu de « fichier de
     * métadonnées » : une table dont la DDL n'a pas bougé n'est pas réécrite au catalogue.
     */
    @Override
    public List<graal.systems.core.catalog.EngineTable> harvest(DataConnection c, String secret, int max) {
        try {
            return withClient(c, secret, client -> {
                List<graal.systems.core.catalog.EngineTable> tables = new java.util.ArrayList<>();
                for (String database : client.databases()) {
                    for (String name : client.tables(database)) {
                        if (tables.size() > max) {
                            return tables;
                        }
                        tables.add(engineTable(client.table(database, name)));
                    }
                }
                return tables;
            });
        } catch (graal.systems.core.InternalException e) {
            throw e;
        } catch (HiveMetastoreClient.MetastoreException e) {
            throw StandardErrorCodes.CONNECTION_INVALID.wrapAsException("Hive metastore error: " + e.getMessage());
        } catch (Exception e) {
            throw StandardErrorCodes.CONNECTION_INVALID.wrapAsException(unreachable(c, e));
        }
    }

    static graal.systems.core.catalog.EngineTable engineTable(HiveMetastoreClient.Table table) {
        List<graal.systems.core.catalog.EngineColumn> columns = new java.util.ArrayList<>();
        int position = 0;
        for (HiveMetastoreClient.Column column : concat(table.columns(), table.partitionKeys())) {
            boolean partition = position >= table.columns().size();
            String doc = partition ? (column.comment() == null ? "partition" : column.comment() + " (partition)") : column.comment();
            columns.add(new graal.systems.core.catalog.EngineColumn(position + 1, column.name(), column.type(), trinoType(column.type()),
                    false, position, doc));
            position++;
        }
        java.util.Map<String, String> properties = new java.util.LinkedHashMap<>();
        if (table.tableType() != null) {
            properties.put("hive.table_type", table.tableType());
        }
        if (table.owner() != null) {
            properties.put("hive.owner", table.owner());
        }
        if (!table.partitionKeys().isEmpty()) {
            properties.put("hive.partition_keys", String.join(",", table.partitionKeys().stream().map(HiveMetastoreClient.Column::name).toList()));
        }
        String ddl = table.parameters() == null ? null : table.parameters().get("transient_lastDdlTime");
        return new graal.systems.core.catalog.EngineTable(table.database(), table.name(), withoutCredentials(table.location()), format(table),
                columns, null, null, ddl == null ? null : "hive-ddl:" + ddl, properties);
    }

    /** Un emplacement {@code hdfs://user:secret@nn/…} perd ses identifiants avant d'entrer au catalogue. */
    static String withoutCredentials(String location) {
        if (location == null) {
            return null;
        }
        try {
            java.net.URI uri = java.net.URI.create(location);
            if (uri.getRawUserInfo() == null) {
                return location;
            }
            return new java.net.URI(uri.getScheme(), null, uri.getHost(), uri.getPort(), uri.getPath(), null, null).toString();
        } catch (IllegalArgumentException | java.net.URISyntaxException e) {
            return null;
        }
    }

    /** Le type Trino d'un type Hive (connecteur {@code hive} de Trino) ; {@code null} pour un type composé. */
    static String trinoType(String hive) {
        if (hive == null) {
            return null;
        }
        String t = hive.strip().toLowerCase(java.util.Locale.ROOT);
        if (t.startsWith("decimal") || t.startsWith("char") || t.startsWith("varchar")) {
            return t;
        }
        return switch (t) {
            case "tinyint" -> "tinyint";
            case "smallint" -> "smallint";
            case "int", "integer" -> "integer";
            case "bigint" -> "bigint";
            case "float" -> "real";
            case "double" -> "double";
            case "boolean" -> "boolean";
            case "string" -> "varchar";
            case "binary" -> "varbinary";
            case "date" -> "date";
            case "timestamp" -> "timestamp(3)";
            default -> null;
        };
    }

    private static String unreachable(DataConnection c, Exception e) {
        log.warn("Connection {} (hive-metastore) unreachable: {}", c.getId(), e.getClass().getSimpleName());
        return e instanceof SocketTimeoutException ? "Hive metastore did not answer in time" : "Hive metastore unreachable";
    }

    /** Le format de stockage, d'après la classe d'entrée de Hive ({@code …ParquetInputFormat} → {@code parquet}). */
    static String format(HiveMetastoreClient.Table table) {
        if (table.parameters() != null && "ICEBERG".equalsIgnoreCase(table.parameters().get("table_type"))) {
            return "iceberg";
        }
        String input = table.inputFormat() == null ? "" : table.inputFormat().toLowerCase(java.util.Locale.ROOT);
        for (String format : List.of("parquet", "orc", "avro", "text", "sequencefile", "rcfile")) {
            if (input.contains(format)) {
                return format;
            }
        }
        return input.isEmpty() ? null : "hive";
    }

    private static <T> List<T> concat(List<T> a, List<T> b) {
        java.util.ArrayList<T> all = new java.util.ArrayList<>(a);
        all.addAll(b);
        return all;
    }
}
