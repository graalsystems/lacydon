// SPDX-License-Identifier: Apache-2.0
package graal.systems.yarn;

import com.fasterxml.jackson.databind.JsonNode;
import org.apache.hadoop.conf.Configuration;
import org.apache.hadoop.fs.FileSystem;
import org.apache.hadoop.fs.Path;
import org.apache.hadoop.mapred.JobConf;
import org.apache.hadoop.mapreduce.Job;

import java.io.File;
import java.net.URI;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;

/**
 * The RUN side of the bridge (ADR 0054): executes in the run pod the YARN application a client submitted.
 *
 * <p>MapReduce: the ApplicationMaster resources (job.xml, job.jar) are read from the application’s
 * storage (S3A, credentials of the bridge bucket delivered by the run Secret), then the job described by
 * job.xml is executed in LOCAL mode in this pod ({@code mapreduce.framework.name=local}), like all
 * graal types in v1 (D1). The splits are recomputed; the output is committed by the same
 * OutputCommitter as on a cluster. Exit code: 0 success, 1 job failure, 3 unsupported application
 * type.</p>
 *
 * <p>Inputs: {@code GRAAL_YARN_APPLICATION} (JSON: type, resources), {@code GRAAL_YARN_S3_ENDPOINT},
 * {@code GRAAL_YARN_S3_PATH_STYLE}, and the S3 credentials in {@code AWS_ACCESS_KEY_ID} /
 * {@code AWS_SECRET_ACCESS_KEY} (run Secret, never in clear text in the spec).</p>
 */
public final class LocalReplay {

    private LocalReplay() {
    }

    static void storage(Configuration conf) {
        String endpoint = System.getenv("GRAAL_YARN_S3_ENDPOINT");
        if (endpoint == null || endpoint.isBlank()) {
            endpoint = System.getenv("AWS_ENDPOINT_URL");
        }
        if (endpoint != null && !endpoint.isBlank()) {
            conf.set("fs.s3a.endpoint", endpoint.trim());
            conf.setBoolean("fs.s3a.connection.ssl.enabled", endpoint.trim().startsWith("https://"));
        }
        conf.setBoolean("fs.s3a.path.style.access",
                !"false".equalsIgnoreCase(System.getenv().getOrDefault("GRAAL_YARN_S3_PATH_STYLE", "true")));
        String region = System.getenv("AWS_DEFAULT_REGION");
        conf.set("fs.s3a.endpoint.region", region == null || region.isBlank() ? "us-east-1" : region);
        String ak = System.getenv("AWS_ACCESS_KEY_ID");
        String sk = System.getenv("AWS_SECRET_ACCESS_KEY");
        if (ak != null && sk != null) {
            conf.set("fs.s3a.aws.credentials.provider", "org.apache.hadoop.fs.s3a.SimpleAWSCredentialsProvider");
            conf.set("fs.s3a.access.key", ak);
            conf.set("fs.s3a.secret.key", sk);
        }
        // no S3A audit log and no magic committer in local mode
        conf.setBoolean("fs.s3a.audit.enabled", false);
        // the "analytics accelerator" stream of Hadoop 3.4.3 hangs on large objects of an S3-compatible storage
        // (SeaweedFS, measured on 2026-10-11 on a 150 MB archive): classic stream
        conf.set("fs.s3a.input.stream.type", "classic");
        conf.setBoolean("fs.s3a.analytics.accelerator.enabled", false);
    }

    public static void main(String[] args) throws Exception {
        String raw = System.getenv("GRAAL_YARN_APPLICATION");
        if ((raw == null || raw.isBlank()) && args.length > 0) {
            // graal run parameter: the description of the application, in base64 (graal-api, ADR 0054)
            raw = new String(java.util.Base64.getDecoder().decode(args[0].trim()), java.nio.charset.StandardCharsets.UTF_8);
        }
        if (raw == null || raw.isBlank()) {
            System.err.println("GRAAL_YARN_APPLICATION missing");
            System.exit(2);
        }
        JsonNode app = GraalApi.JSON.readTree(raw);
        String type = app.path("type").asText("");
        if ("distributed".equals(app.path("mode").asText(""))) {
            // phase 2: this pod is the emulated NodeManager that carries the ApplicationMaster; each container requested
            // by the latter will be one more pod of the run (NodeManagerShim, ADR 0054)
            System.out.println("graal: YARN application " + app.path("application_id").asText() + " (" + type
                    + ", distributed mode): this pod carries the ApplicationMaster");
            int code;
            try {
                code = NodeManagerShim.runAsApplicationMasterHost(app);
            } catch (Exception e) {
                System.err.println("graal-nm: " + e);
                code = 1;
            }
            System.exit(code);
        }
        System.out.println("graal: YARN application " + app.path("application_id").asText() + " (" + type + ")");
        if (!"MAPREDUCE".equalsIgnoreCase(type)) {
            System.err.println("ERROR: YARN application type '" + type + "' is not supported by the graal "
                    + "bridge (MAPREDUCE only in phase 1, ADR 0054).");
            System.exit(3);
        }
        File dir = new File(System.getenv().getOrDefault("GRAAL_YARN_WORKDIR", "/tmp/graal-yarn"));
        Files.createDirectories(dir.toPath());
        Configuration base = new Configuration();
        storage(base);
        File jobXml = null;
        List<URL> jars = new ArrayList<>();
        for (JsonNode r : app.path("am").path("resources")) {
            String name = r.path("name").asText();
            String url = r.path("url").asText();
            if (!name.equals("job.xml") && !name.equals("job.jar") && !url.endsWith(".jar")) {
                continue;
            }
            File local = new File(dir, name.replace('/', '_'));
            Path src = new Path(URI.create(url));
            FileSystem fs = src.getFileSystem(base);
            System.out.println("graal: localizing " + name + " from " + url);
            fs.copyToLocalFile(false, src, new Path(local.toURI()), true);
            if (name.equals("job.xml")) {
                jobXml = local;
            } else {
                jars.add(local.toURI().toURL());
            }
        }
        if (jobXml == null) {
            System.err.println("ERROR: job.xml missing from the ApplicationMaster resources");
            System.exit(1);
        }
        ClassLoader cl = new URLClassLoader(jars.toArray(new URL[0]), LocalReplay.class.getClassLoader());
        Thread.currentThread().setContextClassLoader(cl);
        JobConf conf = new JobConf(false);
        conf.setClassLoader(cl);
        conf.addResource(new Path(jobXml.toURI()));
        // local mode in this pod: no other YARN resource is requested
        conf.set("mapreduce.framework.name", "local");
        conf.set("mapreduce.jobtracker.staging.root.dir", new File(dir, "staging").toURI().toString());
        conf.set("mapreduce.cluster.local.dir", new File(dir, "local").getAbsolutePath());
        conf.set("hadoop.tmp.dir", new File(dir, "tmp").getAbsolutePath());
        conf.unset("mapreduce.job.dir");
        if (!jars.isEmpty()) {
            for (URL u : jars) {
                if (u.getPath().endsWith("job.jar")) {
                    conf.setJar(u.getPath());
                }
            }
        }
        storage(conf);
        Job job = Job.getInstance(conf);
        boolean ok = job.waitForCompletion(true);
        System.out.println("graal: MapReduce job " + (ok ? "completed successfully" : "failed"));
        // the counters, stored by graal in the run (RunResults) and returned by the emulated history
        com.fasterxml.jackson.databind.node.ObjectNode results = GraalApi.JSON.createObjectNode();
        results.put("application_id", app.path("application_id").asText());
        results.put("succeeded", ok);
        com.fasterxml.jackson.databind.node.ObjectNode counters = results.putObject("counters");
        try {
            for (org.apache.hadoop.mapreduce.CounterGroup g : job.getCounters()) {
                com.fasterxml.jackson.databind.node.ObjectNode gn = counters.putObject(g.getName());
                for (org.apache.hadoop.mapreduce.Counter c : g) {
                    gn.put(c.getName(), c.getValue());
                }
            }
        } catch (Exception e) {
            System.out.println("graal: unreadable counters (" + e + ")");
        }
        String line = GraalApi.JSON.writeValueAsString(results);
        if (line.length() < 60000) {
            System.out.println("GRAAL_RUN_RESULTS " + line);
        }
        System.exit(ok ? 0 : 1);
    }
}
