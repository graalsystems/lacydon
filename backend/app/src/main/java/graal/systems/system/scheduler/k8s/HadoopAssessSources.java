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
 * La configuration d'un run {@code hadoop-assess} (ADR 0105, lot H6), calculée au LANCEMENT depuis les connexions
 * VALIDÉES du projet : l'URL de chaque source, l'utilisateur simple de WebHDFS, et si le run porte un ticket
 * Kerberos (une connexion kerbérisée citée : son init-container {@code kinit}, {@link KerberosConnections}).
 *
 * <p>Refus nommés (400 {@code RUN_CONNECTION_INVALID}) : une source qui n'est pas du bon type ({@code http} pour
 * ResourceManager, JobHistory, Oozie et Ranger ; {@code hdfs} pour WebHDFS), une connexion {@code http} qui
 * s'authentifie autrement que par Kerberos (jeton, mot de passe : pas servis en v1, aucun secret n'entre dans ce
 * run), une source absente de {@code options.connections} (son egress ne serait pas ouvert).</p>
 *
 * <p>La configuration ne porte AUCUN secret : des URL et un nom d'utilisateur.</p>
 */
@Component
public class HadoopAssessSources {

    /** La clé du modèle des gabarits : la configuration JSON, écrite telle quelle par {@code run.sh}. */
    public static final String MODEL = "hadoopAssessConfig";

    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    private final ObjectProvider<DataConnectionManagerInputPort> connections;

    public HadoopAssessSources(ObjectProvider<DataConnectionManagerInputPort> connections) {
        this.connections = connections;
    }

    /** La configuration JSON du run, ou vide pour un autre type de job. */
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
        // Le ticket du run vient de toute connexion kerbérisée citée (une seule identité, KerberosConnections).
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
