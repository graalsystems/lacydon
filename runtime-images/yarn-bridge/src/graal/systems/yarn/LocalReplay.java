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
 * Le côté RUN du pont (ADR 0054) : exécute dans le pod du run l'application YARN qu'un client a soumise.
 *
 * <p>MapReduce : les ressources de l'ApplicationMaster (job.xml, job.jar) sont lues sur le stockage de
 * l'application (S3A, identifiants du bucket du pont remis par le Secret du run), puis le job décrit par
 * job.xml est exécuté en mode LOCAL dans ce pod ({@code mapreduce.framework.name=local}), comme tous les
 * types de graal en v1 (D1). Les découpages sont recalculés ; la sortie est validée par le même
 * OutputCommitter que sur un cluster. Code de sortie : 0 succès, 1 échec du job, 3 type d'application
 * non pris en charge.</p>
 *
 * <p>Entrées : {@code GRAAL_YARN_APPLICATION} (JSON : type, ressources), {@code GRAAL_YARN_S3_ENDPOINT},
 * {@code GRAAL_YARN_S3_PATH_STYLE}, et les identifiants S3 dans {@code AWS_ACCESS_KEY_ID} /
 * {@code AWS_SECRET_ACCESS_KEY} (Secret du run, jamais en clair dans la spec).</p>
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
        // pas de journal d'audit S3A ni de magic committer en mode local
        conf.setBoolean("fs.s3a.audit.enabled", false);
        // le flux « analytics accelerator » de Hadoop 3.4.3 se fige sur les gros objets d'un S3 compatible
        // (SeaweedFS, mesuré le 2026-10-11 sur une archive de 150 Mo) : flux classique
        conf.set("fs.s3a.input.stream.type", "classic");
        conf.setBoolean("fs.s3a.analytics.accelerator.enabled", false);
    }

    public static void main(String[] args) throws Exception {
        String raw = System.getenv("GRAAL_YARN_APPLICATION");
        if ((raw == null || raw.isBlank()) && args.length > 0) {
            // paramètre du run graal : la description de l'application, en base64 (graal-api, ADR 0054)
            raw = new String(java.util.Base64.getDecoder().decode(args[0].trim()), java.nio.charset.StandardCharsets.UTF_8);
        }
        if (raw == null || raw.isBlank()) {
            System.err.println("GRAAL_YARN_APPLICATION absente");
            System.exit(2);
        }
        JsonNode app = GraalApi.JSON.readTree(raw);
        String type = app.path("type").asText("");
        if ("distributed".equals(app.path("mode").asText(""))) {
            // phase 2 : ce pod est le NodeManager émulé qui porte l'ApplicationMaster ; chaque conteneur demandé
            // par celui-ci sera un pod de plus du run (NodeManagerShim, ADR 0054)
            System.out.println("graal : application YARN " + app.path("application_id").asText() + " (" + type
                    + ", mode réparti) : ce pod porte l'ApplicationMaster");
            int code;
            try {
                code = NodeManagerShim.runAsApplicationMasterHost(app);
            } catch (Exception e) {
                System.err.println("graal-nm : " + e);
                code = 1;
            }
            System.exit(code);
        }
        System.out.println("graal : application YARN " + app.path("application_id").asText() + " (" + type + ")");
        if (!"MAPREDUCE".equalsIgnoreCase(type)) {
            System.err.println("ERROR: le type d'application YARN « " + type + " » n'est pas pris en charge par le pont "
                    + "de graal (MAPREDUCE seulement en phase 1, ADR 0054).");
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
            System.out.println("graal : localisation de " + name + " depuis " + url);
            fs.copyToLocalFile(false, src, new Path(local.toURI()), true);
            if (name.equals("job.xml")) {
                jobXml = local;
            } else {
                jars.add(local.toURI().toURL());
            }
        }
        if (jobXml == null) {
            System.err.println("ERROR: job.xml absent des ressources de l'ApplicationMaster");
            System.exit(1);
        }
        ClassLoader cl = new URLClassLoader(jars.toArray(new URL[0]), LocalReplay.class.getClassLoader());
        Thread.currentThread().setContextClassLoader(cl);
        JobConf conf = new JobConf(false);
        conf.setClassLoader(cl);
        conf.addResource(new Path(jobXml.toURI()));
        // mode local dans ce pod : aucune autre ressource YARN n'est demandée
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
        System.out.println("graal : job MapReduce " + (ok ? "terminé avec succès" : "en échec"));
        // les compteurs, rangés par graal dans le run (RunResults) et rendus par l'historique émulé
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
            System.out.println("graal : compteurs illisibles (" + e + ")");
        }
        String line = GraalApi.JSON.writeValueAsString(results);
        if (line.length() < 60000) {
            System.out.println("GRAAL_RUN_RESULTS " + line);
        }
        System.exit(ok ? 0 : 1);
    }
}
