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
import graal.systems.system.Job;
import graal.systems.system.SparkOptions;
import graal.systems.system.StandardErrorCodes;
import graal.systems.system.port.DataConnectionManagerInputPort;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * A Spark job that cites a {@code hive-metastore} connection ({@code options.connections}, ADR 0106, lot H2d)
 * reads the CUSTOMER's metastore: {@code spark_catalog} on Hive, the connection's Thrift URI, and with
 * Kerberos the service principal — the ticket comes from the run's {@code kinit} init container ({@link
 * KerberosConnections}), the egress to the metastore and its KDCs from {@code RunConnections}. Replaces the
 * old enricher, which read a tenant metadata entry and set the signature of a proprietary metastore, with a
 * token dropped into a ConfigMap of the run.
 *
 * <p>Computed at LAUNCH, never written into the job: a modified connection applies to the next run. The keys set
 * take precedence over the job's (it is the connection that says where the metastore is). A run cites at most
 * one metastore.</p>
 *
 * <p>Lot K1 (ADR 0114, 2026-11-14): a Spark job that cites a Kerberized {@code hdfs} connection ({@code
 * kerberos_managed} or {@code kerberos_principal}) also receives {@value #NAMENODE_PRINCIPAL} = {@link
 * DataConnection#effectiveServicePrincipal()} (without it, the HDFS client fails with "Failed to specify
 * server's Kerberos principal name", K0 bench of 2026-11-09). That key is a DEFAULT value ({@link
 * #JOB_WINS}): a non-empty value set by the job is kept. Several Kerberized {@code hdfs} connections cited:
 * set if they all give the same principal (including the default {@code nn/_HOST@REALM}, which Hadoop
 * resolves per namenode); otherwise NOTHING — the Hadoop client reads only one namenode principal (no
 * per-nameservice key on the client side), choosing one would make the other connection fail silently; the
 * job then sets its own (or {@code spark.hadoop.dfs.namenode.kerberos.principal.pattern}).</p>
 */
@Component
public class HiveMetastoreConnections {

    /** The namenode principal for HDFS RPC, derived from the cited Kerberized {@code hdfs} connection (lot K1). */
    static final String NAMENODE_PRINCIPAL = "spark.hadoop.dfs.namenode.kerberos.principal";

    /** The derived keys that the job keeps when it sets them itself (non-empty value): defaults, not facts of the connection. */
    static final Set<String> JOB_WINS = Set.of(NAMENODE_PRINCIPAL);

    private static final org.slf4j.Logger LOGGER = org.slf4j.LoggerFactory.getLogger(HiveMetastoreConnections.class);

    private final ObjectProvider<DataConnectionManagerInputPort> connections;

    public HiveMetastoreConnections(ObjectProvider<DataConnectionManagerInputPort> connections) {
        this.connections = connections;
    }

    /**
     * The Spark configuration of the cited metastore and the namenode principal of a cited Kerberized {@code
     * hdfs} connection, or empty (not a Spark job, or neither a metastore nor Kerberized HDFS cited).
     */
    public Mono<Map<String, String>> sparkConf(Tenant tenant, Job job) {
        List<String> ids = job.getOptions() == null ? null : job.getOptions().getConnections();
        DataConnectionManagerInputPort port = this.connections == null ? null : this.connections.getIfAvailable();
        if (!(job.getOptions() instanceof SparkOptions) || ids == null || ids.isEmpty() || port == null) {
            return Mono.just(Map.of());
        }
        return port.internalFindConnections(tenant, job.getProjectId())
                .filter(c -> ids.contains(c.getId())
                        && (DataConnection.HIVE_METASTORE.equals(c.getType()) || DataConnection.HDFS.equals(c.getType())))
                .collectList()
                .flatMap(cited -> {
                    List<DataConnection> metastores = cited.stream().filter(c -> DataConnection.HIVE_METASTORE.equals(c.getType())).toList();
                    if (metastores.size() > 1) {
                        return Mono.error(StandardErrorCodes.INVALID_DEFINITION.wrapAsException(
                                "connections: a run reads a single Hive metastore, this one cites " + metastores.size()));
                    }
                    Map<String, String> conf = new LinkedHashMap<>(metastores.isEmpty() ? Map.of() : conf(metastores.getFirst()));
                    conf.putAll(hdfsConf(cited.stream().filter(c -> DataConnection.HDFS.equals(c.getType())).toList()));
                    return Mono.just(conf);
                });
    }

    /**
     * Lot K1: the namenode principal of the cited Kerberized {@code hdfs} connections, if it is UNIQUE; empty
     * otherwise (no Kerberized connection, or different principals — see the class).
     */
    static Map<String, String> hdfsConf(List<DataConnection> hdfs) {
        String principal = uniqueNamenodePrincipal(hdfs);
        return principal == null ? Map.of() : Map.of(NAMENODE_PRINCIPAL, principal);
    }

    /**
     * The namenode principal of the Kerberized {@code hdfs} connections of the list if it is UNIQUE, {@code null}
     * otherwise (none, or several different principals: the Hadoop client reads only one, the log says so).
     * Shared by the {@code core-site.xml} of the engines (lot K1, second part: {@code KerberosConnections}).
     */
    static String uniqueNamenodePrincipal(List<DataConnection> connections) {
        List<String> principals = connections.stream()
                .filter(c -> DataConnection.HDFS.equals(c.getType()) && c.kerberos())
                .map(DataConnection::effectiveServicePrincipal).distinct().toList();
        if (principals.size() > 1) {
            LOGGER.info("Kerberos: {} namenode principals among the cited hdfs connections, dfs.namenode.kerberos.principal not set (the job has to set it)",
                    principals.size());
        }
        return principals.size() == 1 ? principals.getFirst() : null;
    }

    /**
     * The Spark keys of a metastore: values of a VALIDATED connection (host, principals on an allowlist). A
     * 4.x metastore ({@code hive_version} {@code 4}) no longer serves {@code get_table}, which Spark's built-in
     * client (2.3.9) calls: the session catalog then loads the ISOLATED Hive 3.1.3 client of the {@code spark-py}
     * image, which calls {@code get_table_req} (measured on 2026-11-07 against a real 4.0.1: read, partitions,
     * copy, snapshot, add_files). An image without this client fails at the first access to the metastore, naming
     * {@code spark.sql.hive.metastore.jars}.
     */
    static Map<String, String> conf(DataConnection metastore) {
        Map<String, String> conf = new LinkedHashMap<>();
        conf.put("spark.sql.catalogImplementation", "hive");
        conf.put("spark.hadoop.hive.metastore.uris",
                "thrift://" + metastore.getHost().strip().toLowerCase(Locale.ROOT) + ":" + metastore.effectivePort());
        if (metastore.hive4()) {
            conf.put("spark.sql.hive.metastore.version", "3.1.3");
            conf.put("spark.sql.hive.metastore.jars", "path");
            conf.put("spark.sql.hive.metastore.jars.path", DataConnection.HIVE_4_CLIENT_JARS);
        }
        if (metastore.kerberos()) {
            conf.put("spark.hadoop.hive.metastore.sasl.enabled", "true");
            conf.put("spark.hadoop.hive.metastore.kerberos.principal", metastore.effectiveServicePrincipal());
            conf.put("spark.hadoop.hadoop.security.authentication", "kerberos");
        }
        return conf;
    }

    /**
     * The IN-MEMORY job of the run receives the configuration of the connections (a new {@code conf} map, never
     * written back to the database): the metastore's takes precedence, a {@link #JOB_WINS} key set non-empty by
     * the job is kept.
     */
    static void apply(Job job, Map<String, String> conf) {
        if (conf.isEmpty() || !(job.getOptions() instanceof SparkOptions options)) {
            return;
        }
        Map<String, String> merged = new LinkedHashMap<>();
        if (options.getConf() != null) {
            merged.putAll(options.getConf());
        }
        conf.forEach((key, value) -> {
            String own = merged.get(key);
            if (!JOB_WINS.contains(key) || own == null || own.isBlank()) {
                merged.put(key, value);
            }
        });
        options.setConf(merged);
    }
}
