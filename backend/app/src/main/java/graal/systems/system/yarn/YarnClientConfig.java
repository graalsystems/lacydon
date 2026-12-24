package graal.systems.system.yarn;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.system.Bridge;

import java.time.Instant;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * The configuration of a stock Hadoop client for a YARN bridge (ADR 0054), returned by {@code GET /bridges/{id}}
 * in {@code configuration}: {@code core-site.xml}, {@code yarn-site.xml}, {@code mapred-site.xml} and
 * {@code graal-yarn.tokens} (the Hadoop token file, in base64, to set in
 * {@code HADOOP_TOKEN_FILE_LOCATION}). With the token, and if the bridge's identity is entitled to it,
 * {@code graal-s3.env}: the bucket's S3 keys as {@code AWS_*} variables, which S3A's default credential chain
 * reads from the client's environment. Never in an XML: {@code core-site.xml} is copied into {@code job.xml}
 * (and {@code __spark_hadoop_conf__.xml}), written to the staging and read by the history server; the run, for
 * its part, receives the keys through its Secret.
 */
public final class YarnClientConfig {

    public static final String TOKEN_FILE = "graal-yarn.tokens";
    public static final String S3_FILE = graal.systems.system.port.YarnBridgeClientPort.S3_FILE;
    /** What an S3 key contains (AWS, RGW, SeaweedFS): nothing that a shell or {@code docker --env-file} interprets. */
    private static final Pattern KEY = Pattern.compile("[A-Za-z0-9+/=._-]{1,256}");
    /** An STS session token (AWS: base64 of several hundred characters; RGW: same) — same alphabet. */
    private static final Pattern SESSION_TOKEN = Pattern.compile("[A-Za-z0-9+/=._-]{1,4096}");

    private YarnClientConfig() {
    }

    static String xml(String v) {
        return v.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;").replace("'", "&apos;");
    }

    private static String property(String name, String value) {
        return "  <property><name>" + name + "</name><value>" + xml(value) + "</value></property>\n";
    }

    private static String document(String body) {
        return "<?xml version=\"1.0\"?>\n<!-- Rendered by graal (YARN bridge, ADR 0054). -->\n<configuration>\n" + body + "</configuration>\n";
    }

    public static Map<String, String> render(Bridge bridge, YarnBridgeSettings settings, YarnBridgeTokens tokens,
                                             String tenantId, Instant now) {
        Map<String, String> files = new LinkedHashMap<>();
        String bucket = YarnApplications.meta(bridge, YarnApplications.META_BUCKET);
        String endpoint = YarnApplications.meta(bridge, "s3_endpoint");
        StringBuilder core = new StringBuilder();
        if (!bucket.isEmpty()) {
            core.append(property("fs.defaultFS", "s3a://" + bucket));
        }
        if (!endpoint.isEmpty()) {
            core.append(property("fs.s3a.endpoint", endpoint));
            core.append(property("fs.s3a.connection.ssl.enabled", String.valueOf(endpoint.startsWith("https://"))));
        }
        core.append(property("fs.s3a.path.style.access", "true"));
        // the token's service is "host:port" as configured (not the resolved IP): it must equal that of the token
        core.append(property("hadoop.security.token.service.use_ip", "false"));
        // ADR 0105, H12: hdfs:// paths mounted on the bridge's bucket (ViewFileSystemOverloadScheme, Hadoop ≥ 3.3);
        // validated when the bridge is written (BridgeManager), a malformed entry is never rendered.
        List<graal.systems.system.YarnHdfsMounts.Mount> mounts = mounts(bridge);
        if (!mounts.isEmpty() && !bucket.isEmpty()) {
            core.append(property("fs.hdfs.impl", "org.apache.hadoop.fs.viewfs.ViewFileSystemOverloadScheme"));
            for (graal.systems.system.YarnHdfsMounts.Mount m : mounts) {
                core.append(property("fs.viewfs.mounttable." + m.host() + ".link." + m.path(),
                        "s3a://" + bucket + (m.prefix().isEmpty() ? "" : "/" + m.prefix())));
            }
        }
        files.put("core-site.xml", document(core.toString()));
        // The emulated scheduler (distributed mode): the ApplicationMaster reads it from the configuration that the
        // client ships (Spark: __spark_hadoop_conf__.xml; MapReduce: job.xml) — the address as seen from the run's pods.
        files.put("yarn-site.xml", document(property("yarn.resourcemanager.address", settings.address())
                + property("yarn.resourcemanager.scheduler.address", settings.schedulerAddress())));
        files.put("mapred-site.xml", document(property("mapreduce.framework.name", "yarn")
                + property("mapreduce.jobhistory.address", settings.historyAddress())
                + property("yarn.app.mapreduce.am.staging-dir", "/tmp/hadoop-yarn/staging")
                // ADR 0105, H12 (yarn-bridge.md §3.5): the client NEVER reaches the ApplicationMaster (it runs in the run's
                // pod, unreachable from outside the cluster); state and counters come from the emulated RM and history server.
                + property("mapreduce.job.am-access-disabled", "true")));
        if (tokens != null) {
            String identity = YarnApplications.meta(bridge, YarnApplications.META_IDENTITY);
            String project = YarnApplications.meta(bridge, YarnApplications.META_PROJECT);
            if (!identity.isEmpty() && !project.isEmpty()) {
                String token = tokens.mint(tenantId, bridge.getId(), project, identity,
                        now.getEpochSecond() + settings.tokenLifetimeSeconds(), UUID.randomUUID().toString());
                files.put(TOKEN_FILE, Base64.getEncoder().encodeToString(
                        tokens.tokenStorageFile(token, settings.address(), settings.historyAddress())));
            }
        }
        return files;
    }

    /** The bridge's hdfs:// mounts; empty if absent or malformed (refused when the bridge is written). */
    static List<graal.systems.system.YarnHdfsMounts.Mount> mounts(Bridge bridge) {
        try {
            return graal.systems.system.YarnHdfsMounts.parse(YarnApplications.meta(bridge, graal.systems.system.YarnHdfsMounts.KEY));
        } catch (IllegalArgumentException e) {
            return List.of();
        }
    }

    /**
     * {@code graal-s3.env}: one {@code KEY=value} per line, readable by {@code set -a; . graal-s3.env} as well as by
     * {@code docker run --env-file}. Empty if a key contains a character that neither of the two would read as is.
     */
    static Optional<String> s3Env(graal.systems.system.port.BucketKeysPort.Keys keys) {
        if (keys == null || keys.accessKey() == null || keys.secretKey() == null
                || !KEY.matcher(keys.accessKey()).matches() || !KEY.matcher(keys.secretKey()).matches()
                || (keys.sessionToken() != null && !SESSION_TOKEN.matcher(keys.sessionToken()).matches())) {
            return Optional.empty();
        }
        // H11 (ADR 0105): temporary keys carry their token; S3A's default chain
        // (EnvironmentVariableCredentialsProvider) reads AWS_SESSION_TOKEN along with the two others.
        return Optional.of("# S3 keys " + (keys.sessionToken() == null ? "of the bucket" : "(TEMPORARY, STS) of the bucket")
                + " of the bridge (graal, ADR 0054): set -a; . ./" + S3_FILE + "; set +a\n"
                + "AWS_ACCESS_KEY_ID=" + keys.accessKey() + "\n"
                + "AWS_SECRET_ACCESS_KEY=" + keys.secretKey() + "\n"
                + (keys.sessionToken() == null ? "" : "AWS_SESSION_TOKEN=" + keys.sessionToken() + "\n"));
    }
}
