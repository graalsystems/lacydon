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
import graal.systems.system.HdfsCopy;
import graal.systems.system.HdfsCopyOptions;
import graal.systems.system.Job;
import graal.systems.system.StandardErrorCodes;
import graal.systems.system.port.DataConnectionManagerInputPort;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * The model of an {@code hdfs-copy} run (ADR 0105, lot H3), computed at LAUNCH from the VALIDATED {@code hdfs}
 * connection of the project: the namenode RPC ({@code hdfs://host:port}), the simple user or the Kerberos
 * configuration of the Hadoop client (the ticket comes from the {@code kinit} init container, {@link
 * KerberosConnections}), and the source → destination pairs ({@link HdfsCopy#plan}). No secret.
 */
@Component
public class HdfsCopySources {

    /** The key of the template model. */
    public static final String MODEL = "hdfsCopy";
    /** The Hadoop properties added to the run's {@code core-site.xml} ({@code hadoop.env.sh.ftl}). */
    public static final String CONF_MODEL = "hadoopConf";

    private final ObjectProvider<DataConnectionManagerInputPort> connections;

    public HdfsCopySources(ObjectProvider<DataConnectionManagerInputPort> connections) {
        this.connections = connections;
    }

    /** The model of the run, or empty for another job type. */
    public Mono<Optional<Map<String, Object>>> model(Tenant tenant, Job job) {
        if (!(job.getOptions() instanceof HdfsCopyOptions options)) {
            return Mono.just(Optional.empty());
        }
        DataConnectionManagerInputPort port = this.connections == null ? null : this.connections.getIfAvailable();
        if (port == null) {
            return Mono.error(() -> StandardErrorCodes.RUN_CONNECTION_INVALID.wrapAsException(
                    "No data connection service: the HDFS of hdfs-copy cannot be read"));
        }
        return port.internalFindConnections(tenant, job.getProjectId())
                .collectMap(DataConnection::getId)
                .map(byId -> Optional.of(build(options, byId, job.getProjectId())));
    }

    static Map<String, Object> build(HdfsCopyOptions options, Map<String, DataConnection> byId, String projectId) {
        String id = StringUtils.trimToEmpty(options.getHdfsConnectionId());
        DataConnection c = byId.get(id);
        if (c == null) {
            throw StandardErrorCodes.RUN_CONNECTION_INVALID.wrapAsException(
                    "hdfs-copy: connection " + id + " is not a data connection of project " + projectId);
        }
        if (!DataConnection.HDFS.equals(c.getType()) || StringUtils.isBlank(c.getHost())) {
            throw StandardErrorCodes.RUN_CONNECTION_INVALID.wrapAsException(
                    "hdfs-copy: connection " + id + " must be an hdfs connection with a host, not " + c.getType());
        }
        List<String> cited = options.getConnections() == null ? List.of() : options.getConnections();
        if (!cited.contains(id)) {
            throw StandardErrorCodes.RUN_CONNECTION_INVALID.wrapAsException(
                    "hdfs-copy: connection " + id + " is not in options.connections (its egress would stay closed)");
        }
        String namenode = "hdfs://" + c.getHost().strip().toLowerCase(Locale.ROOT) + ":" + (c.getRpcPort() == null ? 8020 : c.getRpcPort());
        Map<String, String> conf = new LinkedHashMap<>();
        Map<String, Object> model = new LinkedHashMap<>();
        if (c.kerberos()) {
            conf.put("hadoop.security.authentication", "kerberos");
            conf.put("dfs.namenode.kerberos.principal", c.effectiveServicePrincipal());
        } else if (StringUtils.isNotBlank(c.getUsername())) {
            model.put("user", c.getUsername().strip());
        }
        List<Map<String, String>> pairs = HdfsCopy.plan(options).stream().map(p -> {
            Map<String, String> pair = new LinkedHashMap<>(p);
            pair.put("source", namenode + p.get("source"));
            return pair;
        }).toList();
        model.put("pairs", pairs);
        model.put("overwrite", Boolean.TRUE.equals(options.getOverwrite()));
        model.put("verify", !Boolean.FALSE.equals(options.getVerify()));
        if (options.getMaxMaps() != null) {
            model.put("maps", options.getMaxMaps());
        }
        model.put("conf", conf);
        return model;
    }
}
