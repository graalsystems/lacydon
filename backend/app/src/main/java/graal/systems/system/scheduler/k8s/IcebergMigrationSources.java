package graal.systems.system.scheduler.k8s;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Tenant;
import graal.systems.system.DataConnection;
import graal.systems.system.IcebergMigration;
import graal.systems.system.IcebergMigrationOptions;
import graal.systems.system.Job;
import graal.systems.system.StandardErrorCodes;
import graal.systems.system.port.DataConnectionManagerInputPort;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;
import tools.jackson.databind.json.JsonMapper;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Le modèle d'un run {@code iceberg-migration} (ADR 0105, lot H4), au LANCEMENT : la configuration Spark du métastore
 * du client (celle de {@link HiveMetastoreConnections#conf}, H2d), celle du client HDFS kerbérisé si une connexion
 * {@code hdfs} est citée, et le plan JSON passé au script ({@code action}, {@code namespace}, tables). Aucun secret.
 */
@Component
public class IcebergMigrationSources {

    public static final String MODEL = "icebergMigration";

    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    private final ObjectProvider<DataConnectionManagerInputPort> connections;

    public IcebergMigrationSources(ObjectProvider<DataConnectionManagerInputPort> connections) {
        this.connections = connections;
    }

    public Mono<Optional<Map<String, Object>>> model(Tenant tenant, Job job) {
        if (!(job.getOptions() instanceof IcebergMigrationOptions options)) {
            return Mono.just(Optional.empty());
        }
        DataConnectionManagerInputPort port = this.connections == null ? null : this.connections.getIfAvailable();
        if (port == null) {
            return Mono.error(() -> StandardErrorCodes.RUN_CONNECTION_INVALID.wrapAsException(
                    "No data connection service: the metastore of iceberg-migration cannot be read"));
        }
        return port.internalFindConnections(tenant, job.getProjectId())
                .collectMap(DataConnection::getId)
                .map(byId -> Optional.of(build(options, byId, job.getProjectId())));
    }

    static Map<String, Object> build(IcebergMigrationOptions options, Map<String, DataConnection> byId, String projectId) {
        List<String> cited = options.getConnections() == null ? List.of() : options.getConnections();
        DataConnection metastore = connection(byId, cited, options.getMetastoreConnectionId(), DataConnection.HIVE_METASTORE, projectId);
        Map<String, String> conf = new LinkedHashMap<>(HiveMetastoreConnections.conf(metastore));
        if (StringUtils.isNotBlank(options.getHdfsConnectionId())) {
            DataConnection hdfs = connection(byId, cited, options.getHdfsConnectionId(), DataConnection.HDFS, projectId);
            if (hdfs.kerberos()) {
                conf.put("spark.hadoop.hadoop.security.authentication", "kerberos");
                conf.put("spark.hadoop.dfs.namenode.kerberos.principal", hdfs.effectiveServicePrincipal());
            }
        }
        String action = IcebergMigration.action(options);
        if ("migrate".equals(action)) {
            if (metastore.hive4()) {
                // Le HiveCatalog d'Iceberg charge le client Hive du classpath PRINCIPAL de Spark (2.3.9, get_table) : le
                // client 3.1.3 isolé ne sert que le catalogue de session. Mesuré le 2026-11-07 sur un vrai 4.0.1.
                throw StandardErrorCodes.RUN_CONNECTION_INVALID.wrapAsException(
                        "iceberg-migration: migrate rewrites the table inside the metastore through Iceberg's Hive client, which "
                                + "cannot read a Hive 4.x metastore (connection " + metastore.getId() + ", hive_version 4): use "
                                + "snapshot, add_files or copy");
            }
            // migrate remplace la table DANS le catalogue de session : il doit être celui d'Iceberg, sur le métastore.
            conf.put("spark.sql.catalog.spark_catalog", "org.apache.iceberg.spark.SparkSessionCatalog");
            conf.put("spark.sql.catalog.spark_catalog.type", "hive");
        } else if ("snapshot".equals(action)) {
            // snapshot exige un catalogue de session d'Iceberg (sinon « Cannot create Iceberg table in non-Iceberg
            // Catalog ») ; la table Hive source y est lue par le catalogue de session de SPARK, à qui SparkSessionCatalog
            // délègue toute table qui n'est pas Iceberg. Le catalogue Iceberg propre de la session ne sert à rien ici :
            // un catalogue hadoop JETABLE sous /tmp, jamais le HiveCatalog — qui appellerait get_table avec le client
            // 2.3.9 et casserait un métastore 4.x. Mesuré le 2026-11-07 sur de vrais 3.1.3 et 4.0.1.
            conf.put("spark.sql.catalog.spark_catalog", "org.apache.iceberg.spark.SparkSessionCatalog");
            conf.put("spark.sql.catalog.spark_catalog.type", "hadoop");
            conf.put("spark.sql.catalog.spark_catalog.warehouse", "/tmp/graal-session-catalog");
        }
        Map<String, Object> plan = new LinkedHashMap<>();
        plan.put("action", action);
        plan.put("tables", IcebergMigration.tables(options));
        Map<String, Object> model = new LinkedHashMap<>();
        model.put("conf", conf);
        model.put("plan", MAPPER.writeValueAsString(plan));
        return model;
    }

    private static DataConnection connection(Map<String, DataConnection> byId, List<String> cited, String id, String type, String projectId) {
        String key = StringUtils.trimToEmpty(id);
        DataConnection c = byId.get(key);
        if (c == null) {
            throw StandardErrorCodes.RUN_CONNECTION_INVALID.wrapAsException(
                    "iceberg-migration: connection " + key + " is not a data connection of project " + projectId);
        }
        if (!type.equals(c.getType()) || StringUtils.isBlank(c.getHost())) {
            throw StandardErrorCodes.RUN_CONNECTION_INVALID.wrapAsException(
                    "iceberg-migration: connection " + key + " must be a " + type + " connection with a host, not " + c.getType());
        }
        if (!cited.contains(key)) {
            throw StandardErrorCodes.RUN_CONNECTION_INVALID.wrapAsException(
                    "iceberg-migration: connection " + key + " is not in options.connections (its egress would stay closed)");
        }
        return c;
    }
}
