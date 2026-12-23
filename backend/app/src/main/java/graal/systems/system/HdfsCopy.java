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
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The validation of an {@code hdfs-copy} job (ADR 0105, lot H3), on write: paths, target, bounds; the {@code
 * hdfs}
 * connection becomes {@code options.connections} (egress of the namenode and the declared datanodes, {@code
 * kinit} of a
 * kerberized connection). The connection type is checked at LAUNCH ({@code HdfsCopySources}).
 */
public final class HdfsCopy {

    public static final int MAX_SOURCES = 50;
    public static final int MAX_MAPS = 64;

    private static final Pattern CONNECTION_ID = Pattern.compile("[A-Za-z0-9-]{1,64}");
    /** An absolute HDFS directory: letters, digits, {@code ._@=+,: -}, no {@code ..} and no control characters. */
    private static final Pattern HDFS_PATH = Pattern.compile("/[\\p{L}\\p{N}._@=+,: /-]{1,1023}");
    private static final Pattern TARGET = Pattern.compile("s3a://([a-z0-9][a-z0-9.-]{1,61}[a-z0-9])(/[\\p{L}\\p{N}._@=+,: /-]{0,1023})?");

    private HdfsCopy() {
    }

    /** Validates and sets {@code options.connections}; no effect for another type. */
    public static void normalize(Job job) {
        if (job == null || !(job.getOptions() instanceof HdfsCopyOptions options)) {
            return;
        }
        if (options.isGpu()) {
            throw invalid("GPU unavailable for the hdfs-copy runtime");
        }
        if (StringUtils.isNotBlank(options.getDockerImage())) {
            throw invalid("docker_image: hdfs-copy runs the image of the platform");
        }
        if (StringUtils.isBlank(options.getHdfsConnectionId()) || !CONNECTION_ID.matcher(options.getHdfsConnectionId().strip()).matches()) {
            throw invalid("hdfs_connection_id: the id of an hdfs connection of the project ([A-Za-z0-9-]{1,64})");
        }
        plan(options);
        if (options.getMaxMaps() != null && (options.getMaxMaps() < 1 || options.getMaxMaps() > MAX_MAPS)) {
            throw invalid("max_maps: between 1 and " + MAX_MAPS);
        }
        options.setConnections(List.of(options.getHdfsConnectionId().strip()));
    }

    /** The bucket of {@code target}, or {@code null} if the target is malformed. */
    public static String bucket(String target) {
        Matcher m = target == null ? null : TARGET.matcher(target.strip());
        return m != null && m.matches() ? m.group(1) : null;
    }

    /**
     * The (source, destination) pairs: each directory goes under {@code <target>/<its name>}. Explicit refusals: no
     * source, more than {@value #MAX_SOURCES}, malformed path or with {@code ..}, the root, two sources with the
     * same name.
     */
    public static List<Map<String, String>> plan(HdfsCopyOptions options) {
        List<String> sources = options.getSources() == null ? List.of() : options.getSources();
        if (sources.isEmpty() || sources.size() > MAX_SOURCES) {
            throw invalid("sources: 1 to " + MAX_SOURCES + " HDFS directories");
        }
        String target = options.getTarget() == null ? "" : options.getTarget().strip();
        if (!TARGET.matcher(target).matches() || dotSegment(target.substring("s3a://".length()))) {
            throw invalid("target: s3a://<bucket of the project>[/<prefix>] (no '..' segment)");
        }
        target = target.replaceAll("/+$", "");
        List<Map<String, String>> plan = new ArrayList<>();
        Set<String> names = new HashSet<>();
        for (String source : sources) {
            String path = source == null ? "" : source.strip().replaceAll("/+$", "");
            if (!HDFS_PATH.matcher(path).matches() || dotSegment(path)) {
                throw invalid("sources: absolute HDFS directories (letters, digits, ._@=+,: /-, no '..' segment), not the root");
            }
            String name = path.substring(path.lastIndexOf('/') + 1);
            if (!names.add(name)) {
                throw invalid("sources: two directories named " + name + " would be copied to the same place");
            }
            Map<String, String> pair = new LinkedHashMap<>();
            pair.put("source", path);
            pair.put("destination", target + "/" + name);
            plan.add(pair);
        }
        return plan;
    }

    private static boolean dotSegment(String path) {
        return Arrays.stream(path.split("/")).anyMatch(s -> s.equals("..") || s.equals("."));
    }

    private static RuntimeException invalid(String message) {
        return StandardErrorCodes.INVALID_DEFINITION.wrapAsException(message);
    }
}
