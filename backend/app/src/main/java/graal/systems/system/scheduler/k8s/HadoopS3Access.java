package graal.systems.system.scheduler.k8s;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.system.ApacheHadoopOptions;
import graal.systems.system.Job;
import graal.systems.system.JobRun;
import graal.systems.system.MapReduceOptions;
import graal.systems.system.Options;
import graal.systems.system.SqoopOptions;
import graal.systems.system.StandardErrorCodes;
import org.apache.commons.lang3.StringUtils;

import java.net.URI;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The automatic S3A access of Hadoop runs ({@code apachehadoop}, {@code apachemapreduce}) and of the Sqoop
 * facade ({@code apachesqoop}, Spark JDBC): an {@code s3a://<bucket>/…} path written in the parameters of the
 * job or the run, in the properties ({@code -D}) or in the Sqoop line designates THE run's bucket — as the S3
 * connector of a low-code DAG designates its own.
 *
 * <h2>The same rules as low-code</h2>
 * <p>The named bucket is only handed over by {@link LowCodeS3Credentials#resolveNamed}: it carries the label
 * {@code graal.systems/project} = the job's project, and the <strong>job's identity</strong> (never the
 * launcher) has {@code /bucket/read} AND {@code /bucket/edit} on it — a MapReduce program reads and writes,
 * and nothing says which of its paths are inputs. A single bucket per run (fixed variable names); two buckets
 * or a refusal: 400 {@code LOWCODE_S3_BUCKET}. No identity: the same 400, at run creation rather than an
 * {@code AccessDenied} in the middle of the job.</p>
 *
 * <h2>Where the keys go</h2>
 * <p>In the run's Secret ({@code LOWCODE_S3_*}, ADR 0025), read through {@code secretKeyRef} into
 * {@code AWS_ACCESS_KEY_ID}/{@code AWS_SECRET_ACCESS_KEY} of the main container ({@code job.yaml.ftl}) — never
 * in the spec, never in a ConfigMap. The S3A configuration ({@link #properties}) only carries the endpoint, the
 * region, the path style and the credentials PROVIDER: the environment one.</p>
 */
final class HadoopS3Access {

    /** The template model: the {@code fs.s3a.*} properties of the run ({@code hadoop.env.sh.ftl}, {@code sqoop.run.sh.ftl}). */
    static final String MODEL = "hadoopS3";
    static final String DEFAULT_REGION = "us-east-1";
    /** The AWS SDK v2 provider that reads {@code AWS_ACCESS_KEY_ID}/{@code AWS_SECRET_ACCESS_KEY} (Hadoop 3.4). */
    static final String ENV_CREDENTIALS_PROVIDER = "software.amazon.awssdk.auth.credentials.EnvironmentVariableCredentialsProvider";

    /** An S3A path: the bucket name is the host (S3 naming rules, lowercase). */
    private static final Pattern S3A = Pattern.compile("s3a://([^/\\s,;'\"`]*)");
    private static final Pattern BUCKET_NAME = Pattern.compile("[a-z0-9][a-z0-9.-]{1,61}[a-z0-9]");
    private static final Pattern REGION = Pattern.compile("[a-z0-9-]{1,32}");

    private HadoopS3Access() {
    }

    /** True for the types whose program reads or writes {@code s3a://} in the run's pod. */
    static boolean applies(Options options) {
        return options instanceof ApacheHadoopOptions || options instanceof MapReduceOptions || options instanceof SqoopOptions
                || options instanceof graal.systems.system.HdfsCopyOptions || options instanceof graal.systems.system.CompareOptions;
    }

    /**
     * The buckets named in {@code s3a://} by the job and its run: parameters of the job, of the run, property values
     * (Hadoop types), Sqoop line. A name that is not an S3 bucket name is refused (400) rather than ignored: it
     * would give a run without keys, which would fail later and less clearly.
     */
    static Set<String> buckets(Job job, JobRun run) {
        List<String> texts = new ArrayList<>();
        if (job.getParameters() != null) {
            texts.addAll(job.getParameters());
        }
        if (run != null && run.getParameters() != null) {
            texts.addAll(run.getParameters());
        }
        if (job.getOptions() instanceof graal.systems.system.JvmOptions jvm && jvm.getProperties() != null) {
            texts.addAll(jvm.getProperties().values());
        }
        if (job.getOptions() instanceof SqoopOptions sqoop && sqoop.getCommand() != null) {
            texts.add(sqoop.getCommand());
        }
        if (job.getOptions() instanceof graal.systems.system.HdfsCopyOptions copy && copy.getTarget() != null) {
            // hdfs-copy (ADR 0105, H3): the target is the run's bucket.
            texts.add(copy.getTarget());
        }
        if (job.getOptions() instanceof graal.systems.system.CompareOptions compare) {
            // compare (ADR 0105, H8): a parquet:/orc:s3a://<bucket> side is the run's bucket (Compare validated it).
            for (String side : new String[]{compare.getLeft(), compare.getRight()}) {
                String bucket = graal.systems.system.Compare.bucket(side);
                if (bucket != null) {
                    texts.add("s3a://" + bucket);
                }
            }
        }
        Set<String> names = new TreeSet<>();
        for (String text : texts) {
            if (text == null) {
                continue;
            }
            Matcher m = S3A.matcher(text);
            while (m.find()) {
                String name = m.group(1);
                if (!BUCKET_NAME.matcher(name).matches()) {
                    throw StandardErrorCodes.LOWCODE_S3_BUCKET.wrapAsException(
                            "s3a://" + StringUtils.abbreviate(name, 70) + ": not a S3 bucket name (lower case, 3 to 63 characters)");
                }
                names.add(name);
            }
        }
        return names;
    }

    /**
     * The S3A properties of the run, without any credentials: the bucket's endpoint (empty = AWS), path style
     * (default: yes, RGW and SeaweedFS), region (default {@value #DEFAULT_REGION}, v4 signature of an
     * S3-compatible store), the environment credentials provider, and the settings of the local replay of the
     * YARN bridge ({@code LocalReplay}, measured on Hadoop 3.4.3: classic stream, no audit). These values are
     * written into a {@code core-site.xml} and into spark-submit options: the endpoint and region are VALIDATED
     * here (400 otherwise), never escaped further on.
     */
    static Map<String, String> properties(LowCodeS3Credentials.Resolved s3) {
        Map<String, String> p = new LinkedHashMap<>();
        String endpoint = StringUtils.trimToEmpty(s3.endpoint());
        if (!endpoint.isEmpty()) {
            if (!validEndpoint(endpoint)) {
                throw StandardErrorCodes.LOWCODE_S3_BUCKET.wrapAsException(
                        "The endpoint of the bucket is not a plain http(s) URL: it cannot be given to S3A");
            }
            p.put("fs.s3a.endpoint", endpoint);
            p.put("fs.s3a.connection.ssl.enabled", String.valueOf(endpoint.startsWith("https://")));
        }
        String region = StringUtils.defaultIfBlank(StringUtils.trimToEmpty(s3.region()), DEFAULT_REGION);
        if (!REGION.matcher(region).matches()) {
            throw StandardErrorCodes.LOWCODE_S3_BUCKET.wrapAsException("The region of the bucket is not a region name");
        }
        p.put("fs.s3a.endpoint.region", region);
        p.put("fs.s3a.path.style.access", String.valueOf(s3.pathStyleAccess() == null || s3.pathStyleAccess()));
        p.put("fs.s3a.aws.credentials.provider", ENV_CREDENTIALS_PROVIDER);
        p.put("fs.s3a.audit.enabled", "false");
        p.put("fs.s3a.input.stream.type", "classic");
        p.put("fs.s3a.analytics.accelerator.enabled", "false");
        return p;
    }

    /** An http(s) URL without credentials, without blanks or any character that XML or a shell would interpret. */
    static boolean validEndpoint(String endpoint) {
        if (!endpoint.matches("https?://[A-Za-z0-9.\\-\\[\\]:/_%]+") || LowCodeS3Credentials.hasUserInfo(endpoint)) {
            return false;
        }
        try {
            return URI.create(endpoint).getHost() != null;
        } catch (IllegalArgumentException e) {
            return false;
        }
    }
}
