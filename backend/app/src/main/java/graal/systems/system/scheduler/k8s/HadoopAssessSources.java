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
import graal.systems.system.HadoopAssessOptions;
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
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * The configuration of a {@code hadoop-assess} run (ADR 0105, lot H6), computed at LAUNCH from the VALIDATED
 * connections of the project: the URL of each source, the WebHDFS simple user, and whether the run carries a
 * Kerberos ticket (a cited Kerberized connection: its {@code kinit} init container, {@link
 * KerberosConnections}).
 *
 * <p>Explicit refusals (400 {@code RUN_CONNECTION_INVALID}): a source of the wrong type ({@code http} for
 * ResourceManager, JobHistory, Oozie and Ranger; {@code hdfs} for WebHDFS), an {@code http} connection that
 * authenticates otherwise than by Kerberos (token, password: not served in v1, no secret enters this
 * run), a source absent from {@code options.connections} (its egress would not be opened).</p>
 *
 * <p>The configuration carries NO secret: URLs and a user name.</p>
 */
@Component
public class HadoopAssessSources {

    /** The key of the template model: the JSON configuration, written as is by {@code run.sh}. */
    public static final String MODEL = "hadoopAssessConfig";

    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    private final ObjectProvider<DataConnectionManagerInputPort> connections;

    public HadoopAssessSources(ObjectProvider<DataConnectionManagerInputPort> connections) {
        this.connections = connections;
    }

    /** The JSON configuration of the run, or empty for another job type. */
    public Mono<Optional<String>> config(Tenant tenant, Job job) {
        if (!(job.getOptions() instanceof HadoopAssessOptions options)) {
            return Mono.just(Optional.empty());
        }
        DataConnectionManagerInputPort port = this.connections == null ? null : this.connections.getIfAvailable();
        if (port == null) {
            return Mono.error(() -> StandardErrorCodes.RUN_CONNECTION_INVALID.wrapAsException(
                    "No data connection service: the sources of hadoop-assess cannot be read"));
        }
        return port.internalFindConnections(tenant, job.getProjectId())
                .collectMap(DataConnection::getId)
                .map(byId -> Optional.of(json(build(options, byId, job.getProjectId()))));
    }

    static Map<String, Object> build(HadoopAssessOptions options, Map<String, DataConnection> byId, String projectId) {
        List<String> cited = options.getConnections() == null ? List.of() : options.getConnections();
        Map<String, Object> sources = new LinkedHashMap<>();
        boolean kerberos = false;
        Map<String, String> http = new LinkedHashMap<>();
        http.put("resource_manager", options.getResourceManagerConnectionId());
        http.put("job_history", options.getJobHistoryConnectionId());
        http.put("oozie", options.getOozieConnectionId());
        http.put("ranger", options.getRangerConnectionId());
        for (Map.Entry<String, String> source : http.entrySet()) {
            if (StringUtils.isBlank(source.getValue())) {
                continue;
            }
            DataConnection c = connection(byId, cited, source.getKey(), source.getValue().strip(), DataConnection.HTTP, projectId);
            if (StringUtils.isNotBlank(c.getAuthType()) && !"none".equals(c.getAuthType())) {
                throw refused(source.getKey(), c, "an http source is read without authentication or by Kerberos (SPNEGO), not by "
                        + c.getAuthType());
            }
            sources.put(source.getKey(), Map.of("url", c.getBaseUrl().strip().replaceAll("/+$", "")));
        }
        if (StringUtils.isNotBlank(options.getHdfsConnectionId())) {
            DataConnection c = connection(byId, cited, "webhdfs", options.getHdfsConnectionId().strip(), DataConnection.HDFS, projectId);
            Map<String, Object> webhdfs = new LinkedHashMap<>();
            webhdfs.put("url", "http://" + c.getHost().strip().toLowerCase(Locale.ROOT) + ":" + c.effectivePort());
            if (c.kerberos()) {
                kerberos = true;
            } else if (StringUtils.isNotBlank(c.getUsername())) {
                webhdfs.put("user", c.getUsername().strip());
            }
            sources.put("webhdfs", webhdfs);
        }
        // The run's ticket comes from any cited Kerberized connection (a single identity, KerberosConnections).
        kerberos = kerberos || cited.stream().map(byId::get).anyMatch(c -> c != null && c.kerberos());
        Map<String, Object> config = new LinkedHashMap<>();
        config.put("kerberos", kerberos);
        config.put("window_days", options.getWindowDays() == null ? 30 : options.getWindowDays());
        config.put("max_applications", options.getMaxApplications() == null ? 1000 : options.getMaxApplications());
        config.put("hdfs_paths", options.getHdfsPaths() == null || options.getHdfsPaths().isEmpty()
                ? List.of("/") : List.copyOf(options.getHdfsPaths()));
        config.put("sources", sources);
        return config;
    }

    private static DataConnection connection(Map<String, DataConnection> byId, List<String> cited, String role, String id,
                                             String type, String projectId) {
        DataConnection c = byId.get(id);
        if (c == null) {
            throw StandardErrorCodes.RUN_CONNECTION_INVALID.wrapAsException(
                    "hadoop-assess " + role + ": connection " + id + " is not a data connection of project " + projectId);
        }
        if (!type.equals(c.getType())) {
            throw refused(role, c, "it must be an " + type + " connection, not " + c.getType());
        }
        if (!cited.contains(id)) {
            throw refused(role, c, "it is not in options.connections (its egress would stay closed)");
        }
        if (DataConnection.HTTP.equals(type) && StringUtils.isBlank(c.getBaseUrl())) {
            throw refused(role, c, "it has no base_url");
        }
        if (DataConnection.HDFS.equals(type) && StringUtils.isBlank(c.getHost())) {
            throw refused(role, c, "it has no host");
        }
        return c;
    }

    private static RuntimeException refused(String role, DataConnection c, String reason) {
        return StandardErrorCodes.RUN_CONNECTION_INVALID.wrapAsException(
                "hadoop-assess " + role + ": connection " + c.getId() + " cannot be read: " + reason);
    }

    static String json(Map<String, Object> config) {
        return MAPPER.writeValueAsString(config);
    }
}
