package graal.systems.system;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import org.apache.commons.lang3.StringUtils;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * The validation of a {@code hadoop-assess} job (ADR 0105, lot H6), on write: everything that would make the
 * run fail
 * in its pod is refused HERE (explicit 400), and the designated connections become {@code
 * options.connections} — which
 * opens their egress to the run ({@link RunConnections}) and, for a kerberized {@code hdfs} connection, its
 * {@code kinit} init container. The type and authentication of each connection are checked at LAUNCH
 * (a connection changes after the job is written).
 */
public final class HadoopAssess {

    public static final int MAX_PATHS = 20;
    public static final int MAX_WINDOW_DAYS = 365;
    public static final int MAX_APPLICATIONS = 10_000;

    private static final Pattern CONNECTION_ID = Pattern.compile("[A-Za-z0-9-]{1,64}");
    /** An absolute HDFS path, without {@code ..} or control characters (it goes encoded into a WebHDFS URL). */
    private static final Pattern HDFS_PATH = Pattern.compile("/[\\p{L}\\p{N}._@=+,: /-]{0,1023}");

    private HadoopAssess() {
    }

    /** Validates and sets {@code options.connections}; no effect for another type. */
    public static void normalize(Job job) {
        if (job == null || !(job.getOptions() instanceof HadoopAssessOptions options)) {
            return;
        }
        if (options.isGpu()) {
            throw invalid("GPU unavailable for the hadoop-assess runtime");
        }
        if (StringUtils.isNotBlank(options.getDockerImage())) {
            throw invalid("docker_image: hadoop-assess runs the image of the platform");
        }
        List<String> ids = new ArrayList<>();
        Stream.of(options.getResourceManagerConnectionId(), options.getJobHistoryConnectionId(), options.getOozieConnectionId(),
                        options.getRangerConnectionId(), options.getHdfsConnectionId())
                .filter(StringUtils::isNotBlank)
                .forEach(id -> {
                    if (!CONNECTION_ID.matcher(id.strip()).matches()) {
                        throw invalid("a *_connection_id is the id of a data connection of the project ([A-Za-z0-9-]{1,64})");
                    }
                    ids.add(id.strip());
                });
        if (ids.isEmpty()) {
            throw invalid("hadoop-assess needs at least one source (resource_manager, job_history, oozie, ranger or hdfs connection)");
        }
        List<String> paths = options.getHdfsPaths() == null ? List.of() : options.getHdfsPaths();
        if (!paths.isEmpty() && StringUtils.isBlank(options.getHdfsConnectionId())) {
            throw invalid("hdfs_paths needs hdfs_connection_id");
        }
        if (paths.size() > MAX_PATHS) {
            throw invalid("hdfs_paths: at most " + MAX_PATHS + " paths");
        }
        for (String path : paths) {
            if (path == null || !HDFS_PATH.matcher(path).matches() || java.util.Arrays.asList(path.split("/")).contains("..")) {
                throw invalid("hdfs_paths: absolute HDFS paths (letters, digits, ._@=+,: /-, no '..' segment)");
            }
        }
        if (options.getWindowDays() != null && (options.getWindowDays() < 1 || options.getWindowDays() > MAX_WINDOW_DAYS)) {
            throw invalid("window_days: between 1 and " + MAX_WINDOW_DAYS);
        }
        if (options.getMaxApplications() != null && (options.getMaxApplications() < 1 || options.getMaxApplications() > MAX_APPLICATIONS)) {
            throw invalid("max_applications: between 1 and " + MAX_APPLICATIONS);
        }
        options.setConnections(List.copyOf(new LinkedHashSet<>(ids)));
    }

    private static RuntimeException invalid(String message) {
        return StandardErrorCodes.INVALID_DEFINITION.wrapAsException(message);
    }
}
