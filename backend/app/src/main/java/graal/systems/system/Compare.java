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
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The validation of a {@code compare} job (ADR 0105, lot H8), on write, and its plan (the script's JSON).
 * Identifiers
 * and paths are allow-listed: the script composes them into SQL and paths without any other escaping.
 */
public final class Compare {

    public static final int MAX_COLUMNS = 500;
    public static final int MAX_SAMPLE_ROWS = 100;

    private static final Pattern SIDE = Pattern.compile(
            "(graal|hive):([A-Za-z0-9_]{1,128})\\.([A-Za-z0-9_]{1,128})|(parquet|orc):(s3a://([a-z0-9][a-z0-9.-]{1,61}[a-z0-9])(/[A-Za-z0-9._=/-]{0,1023})?)");
    private static final Pattern COLUMN = Pattern.compile("[A-Za-z_][A-Za-z0-9_]{0,127}");
    private static final Pattern CONNECTION_ID = Pattern.compile("[A-Za-z0-9-]{1,64}");

    private Compare() {
    }

    public static void normalize(Job job) {
        if (job == null || !(job.getOptions() instanceof CompareOptions options)) {
            return;
        }
        if (options.isGpu()) {
            throw invalid("GPU unavailable for the compare runtime");
        }
        if (StringUtils.isNotBlank(options.getDockerImage())) {
            throw invalid("docker_image: compare runs the image of the platform");
        }
        Map<String, Object> left = side(options.getLeft(), "left");
        Map<String, Object> right = side(options.getRight(), "right");
        columns(options.getKeys(), "keys");
        columns(options.getColumns(), "columns");
        if (options.getTolerance() != null && (options.getTolerance() < 0 || options.getTolerance() > 1)) {
            throw invalid("tolerance: between 0 and 1 (relative difference of numeric sums)");
        }
        if (options.getSampleRows() != null && (options.getSampleRows() < 0 || options.getSampleRows() > MAX_SAMPLE_ROWS)) {
            throw invalid("sample_rows: between 0 and " + MAX_SAMPLE_ROWS);
        }
        boolean hive = "hive".equals(left.get("kind")) || "hive".equals(right.get("kind"));
        if (hive != StringUtils.isNotBlank(options.getMetastoreConnectionId())) {
            throw invalid(hive ? "metastore_connection_id: a hive: side reads the Hive metastore of a connection of the project"
                    : "metastore_connection_id: only for a hive: side");
        }
        long buckets = java.util.stream.Stream.of(left.get("bucket"), right.get("bucket")).filter(java.util.Objects::nonNull).distinct().count();
        if (buckets > 1) {
            throw invalid("left, right: a compare run reads a single S3 bucket");
        }
        if (hive) {
            if (!CONNECTION_ID.matcher(options.getMetastoreConnectionId().strip()).matches()) {
                throw invalid("metastore_connection_id: [A-Za-z0-9-]{1,64}");
            }
            List<String> connections = new java.util.ArrayList<>(List.of(options.getMetastoreConnectionId().strip()));
            if (StringUtils.isNotBlank(options.getHdfsConnectionId())) {
                if (!CONNECTION_ID.matcher(options.getHdfsConnectionId().strip()).matches()) {
                    throw invalid("hdfs_connection_id: [A-Za-z0-9-]{1,64}");
                }
                options.setHdfsConnectionId(options.getHdfsConnectionId().strip());
                connections.add(options.getHdfsConnectionId());
            }
            options.setConnections(List.copyOf(new java.util.LinkedHashSet<>(connections)));
        } else {
            if (StringUtils.isNotBlank(options.getHdfsConnectionId())) {
                throw invalid("hdfs_connection_id: only with a hive: side (the files of its tables)");
            }
            options.setConnections(null);
        }
    }

    /** The JSON plan of the script (analyzed sides, keys, columns, tolerance, sample, fail on difference). */
    public static Map<String, Object> plan(CompareOptions options) {
        Map<String, Object> plan = new LinkedHashMap<>();
        plan.put("left", side(options.getLeft(), "left"));
        plan.put("right", side(options.getRight(), "right"));
        plan.put("keys", columns(options.getKeys(), "keys"));
        plan.put("columns", columns(options.getColumns(), "columns"));
        plan.put("tolerance", options.getTolerance() == null ? 0.0 : options.getTolerance());
        plan.put("sample_rows", options.getSampleRows() == null ? 20 : options.getSampleRows());
        plan.put("fail_on_difference", Boolean.TRUE.equals(options.getFailOnDifference()));
        return plan;
    }

    /** The bucket of an S3 side, or {@code null}. */
    public static String bucket(String spec) {
        Matcher m = spec == null ? null : SIDE.matcher(spec.strip());
        return m != null && m.matches() ? m.group(6) : null;
    }

    static Map<String, Object> side(String spec, String field) {
        Matcher m = spec == null ? null : SIDE.matcher(spec.strip());
        if (m == null || !m.matches() || (m.group(7) != null && m.group(7).contains(".."))) {
            throw invalid(field + ": graal:<namespace>.<table>, hive:<database>.<table>, or parquet:|orc:s3a://<bucket>[/<prefix>]");
        }
        Map<String, Object> side = new LinkedHashMap<>();
        if (m.group(1) != null) {
            side.put("kind", m.group(1));
            side.put("database", m.group(2));
            side.put("table", m.group(3));
        } else {
            side.put("kind", m.group(4));
            side.put("path", m.group(5));
            side.put("bucket", m.group(6));
        }
        return side;
    }

    static List<String> columns(List<String> names, String field) {
        if (names == null) {
            return List.of();
        }
        if (names.size() > MAX_COLUMNS) {
            throw invalid(field + ": at most " + MAX_COLUMNS + " columns");
        }
        List<String> out = new ArrayList<>(new LinkedHashSet<>(names));
        for (String name : out) {
            if (name == null || !COLUMN.matcher(name).matches()) {
                throw invalid(field + ": column names ([A-Za-z_][A-Za-z0-9_]*)");
            }
        }
        return out;
    }

    private static RuntimeException invalid(String message) {
        return StandardErrorCodes.INVALID_DEFINITION.wrapAsException(message);
    }
}
