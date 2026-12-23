package graal.systems.system;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * The optional HDFS mount table of a {@code yarn} bridge (ADR 0105, lot H12): metadata {@value #KEY}, {@code
 * <host>/<path>=<prefix>} comma separated, for example {@code nn/data=hdfs/data,nn/warehouse=wh}. Rendered
 * into the client's {@code core-site.xml} (and therefore into the {@code job.xml} the run reads back) by
 * {@code ViewFileSystemOverloadScheme}: a job that reads {@code hdfs://nn/data/…} reads {@code s3a://<bridge
 * bucket>/hdfs/data/…}, without a namenode and without rewriting the job. Proven by the test bench {@code
 * runtime-images/yarn-bridge/compat} (Hadoop 3.4.3 clients; the class does not exist in 3.1). The prefix is
 * ALWAYS relative to the bridge bucket: no other bucket is reachable through a mount table. The host is that
 * of the URI without port (the table is named by the host).
 */
public final class YarnHdfsMounts {

    public static final String KEY = "hdfs_mounts";
    static final int MAX = 16;
    private static final Pattern HOST = Pattern.compile("[a-z0-9](?:[a-z0-9.-]{0,251}[a-z0-9])?");
    private static final Pattern PATH = Pattern.compile("(?:/[A-Za-z0-9._-]+)+");
    private static final Pattern PREFIX = Pattern.compile("(?:[A-Za-z0-9._-]+(?:/[A-Za-z0-9._-]+)*)?");

    /** A mount: {@code hdfs://<host><path>} to {@code s3a://<bucket>/<prefix>}. */
    public record Mount(String host, String path, String prefix) {
    }

    private YarnHdfsMounts() {
    }

    /**
     * The declared mounts; empty list if the metadata is absent or empty.
     *
     * @throws IllegalArgumentException a malformed entry, a path mounted twice, more than {@value #MAX} entries
     */
    public static List<Mount> parse(String value) {
        List<Mount> mounts = new ArrayList<>();
        if (value == null || value.isBlank()) {
            return mounts;
        }
        Set<String> seen = new LinkedHashSet<>();
        for (String raw : value.split(",")) {
            String entry = raw.trim();
            int eq = entry.indexOf('=');
            int slash = entry.indexOf('/');
            if (eq < 0 || slash <= 0 || slash > eq) {
                throw new IllegalArgumentException("hdfs_mounts: '" + entry + "' is not of the form <host>/<path>=<prefix>");
            }
            String host = entry.substring(0, slash).toLowerCase(java.util.Locale.ROOT);
            String path = entry.substring(slash, eq);
            String prefix = entry.substring(eq + 1);
            if (!HOST.matcher(host).matches() || !PATH.matcher(path).matches() || !PREFIX.matcher(prefix).matches()
                    || (path + "/").contains("/../") || (path + "/").contains("/./") || ("/" + prefix + "/").contains("/../")
                    || ("/" + prefix + "/").contains("/./")) {
                throw new IllegalArgumentException("hdfs_mounts: '" + entry + "' is malformed (host without a port, absolute path "
                        + "and prefix relative to the bridge bucket, without '..')");
            }
            if (!seen.add(host + path)) {
                throw new IllegalArgumentException("hdfs_mounts: hdfs://" + host + path + " is mounted twice");
            }
            mounts.add(new Mount(host, path, prefix));
        }
        if (mounts.size() > MAX) {
            throw new IllegalArgumentException("hdfs_mounts: " + mounts.size() + " mounts, " + MAX + " at most");
        }
        return mounts;
    }
}
