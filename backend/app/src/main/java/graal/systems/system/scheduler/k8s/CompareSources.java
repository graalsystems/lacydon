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
import graal.systems.system.Compare;
import graal.systems.system.CompareOptions;
import graal.systems.system.DataConnection;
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
 * The model of a {@code compare} run (ADR 0105, lot H8), at LAUNCH: the Spark configuration of the customer's
 * metastore when a side is {@code hive:} (that of {@link HiveMetastoreConnections#conf}, H2d; Kerberos
 * through H1's {@code kinit}), and the JSON plan passed to the script ({@link Compare#plan}). A {@code
 * parquet:}/{@code orc:} side receives the S3A configuration of the run's bucket through {@link
 * HadoopS3Access} (no key here). No secret.
 */
@Component
public class CompareSources {

    public static final String MODEL = "compare";

    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    private final ObjectProvider<DataConnectionManagerInputPort> connections;

    public CompareSources(ObjectProvider<DataConnectionManagerInputPort> connections) {
        this.connections = connections;
    }

    public Mono<Optional<Map<String, Object>>> model(Tenant tenant, Job job) {
        if (!(job.getOptions() instanceof CompareOptions options)) {
            return Mono.just(Optional.empty());
        }
        if (StringUtils.isBlank(options.getMetastoreConnectionId())) {
            return Mono.just(Optional.of(build(options, Map.of(), job.getProjectId())));
        }
        DataConnectionManagerInputPort port = this.connections == null ? null : this.connections.getIfAvailable();
        if (port == null) {
            return Mono.error(() -> StandardErrorCodes.RUN_CONNECTION_INVALID.wrapAsException(
                    "No data connection service: the metastore of compare cannot be read"));
        }
        return port.internalFindConnections(tenant, job.getProjectId())
                .collectMap(DataConnection::getId)
                .map(byId -> Optional.of(build(options, byId, job.getProjectId())));
    }

    static Map<String, Object> build(CompareOptions options, Map<String, DataConnection> byId, String projectId) {
        Map<String, String> conf = new LinkedHashMap<>();
        if (StringUtils.isNotBlank(options.getMetastoreConnectionId())) {
            String key = options.getMetastoreConnectionId().strip();
            DataConnection metastore = byId.get(key);
            List<String> cited = options.getConnections() == null ? List.of() : options.getConnections();
            if (metastore == null) {
                throw StandardErrorCodes.RUN_CONNECTION_INVALID.wrapAsException(
                        "compare: connection " + key + " is not a data connection of project " + projectId);
            }
            if (!DataConnection.HIVE_METASTORE.equals(metastore.getType()) || StringUtils.isBlank(metastore.getHost())) {
                throw StandardErrorCodes.RUN_CONNECTION_INVALID.wrapAsException(
                        "compare: connection " + key + " must be a " + DataConnection.HIVE_METASTORE + " connection with a host, not "
                                + metastore.getType());
            }
            if (!cited.contains(key)) {
                throw StandardErrorCodes.RUN_CONNECTION_INVALID.wrapAsException(
                        "compare: connection " + key + " is not in options.connections (its egress would stay closed)");
            }
            conf.putAll(HiveMetastoreConnections.conf(metastore));
            if (StringUtils.isNotBlank(options.getHdfsConnectionId())) {
                String id = options.getHdfsConnectionId().strip();
                DataConnection hdfs = byId.get(id);
                if (hdfs == null || !DataConnection.HDFS.equals(hdfs.getType()) || StringUtils.isBlank(hdfs.getHost())) {
                    throw StandardErrorCodes.RUN_CONNECTION_INVALID.wrapAsException(
                            "compare: connection " + id + " must be an hdfs connection of project " + projectId + " with a host");
                }
                if (!cited.contains(id)) {
                    throw StandardErrorCodes.RUN_CONNECTION_INVALID.wrapAsException(
                            "compare: connection " + id + " is not in options.connections (its egress would stay closed)");
                }
                if (hdfs.kerberos()) {
                    conf.put("spark.hadoop.hadoop.security.authentication", "kerberos");
                    conf.put("spark.hadoop.dfs.namenode.kerberos.principal", hdfs.effectiveServicePrincipal());
                }
            }
        }
        Map<String, Object> model = new LinkedHashMap<>();
        model.put("conf", conf);
        model.put("plan", MAPPER.writeValueAsString(Compare.plan(options)));
        return model;
    }
}
