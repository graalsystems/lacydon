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
 * L'accès S3A automatique des runs Hadoop ({@code apachehadoop}, {@code apachemapreduce}) et de la façade Sqoop
 * ({@code apachesqoop}, Spark JDBC) : un chemin {@code s3a://<bucket>/…} écrit dans les paramètres du job ou du
 * run, dans les propriétés ({@code -D}) ou dans la ligne Sqoop désigne LE bucket du run — comme le connecteur S3
 * d'un DAG low-code désigne le sien.
 *
 * <h2>Les mêmes règles que le low-code</h2>
 * <p>Le bucket nommé n'est remis que par {@link LowCodeS3Credentials#resolveNamed} : il porte le label
 * {@code graal.systems/project} = le projet du job, et l'<strong>identité du job</strong> (jamais le lanceur) a
 * {@code /bucket/read} ET {@code /bucket/edit} sur lui — un programme MapReduce lit et écrit, et rien ne dit
 * lesquels de ses chemins sont des entrées. Un seul bucket par run (noms de variables fixes) ; deux buckets ou un
 * refus : 400 {@code LOWCODE_S3_BUCKET}. Pas d'identité : le même 400, à la création du run plutôt qu'un
 * {@code AccessDenied} au milieu du job.</p>
 *
 * <h2>Où vont les clés</h2>
 * <p>Dans le Secret du run ({@code LOWCODE_S3_*}, ADR 0025), lues par {@code secretKeyRef} dans
 * {@code AWS_ACCESS_KEY_ID}/{@code AWS_SECRET_ACCESS_KEY} du conteneur principal ({@code job.yaml.ftl}) — jamais
 * dans la spec, jamais dans une ConfigMap. La configuration S3A ({@link #properties}) ne porte que l'endpoint, la
 * région, le style de chemin et le FOURNISSEUR d'identifiants : celui de l'environnement.</p>
 */
final class HadoopS3Access {

    /** Le modèle des gabarits : les propriétés {@code fs.s3a.*} du run ({@code hadoop.env.sh.ftl}, {@code sqoop.run.sh.ftl}). */
    static final String MODEL = "hadoopS3";
    static final String DEFAULT_REGION = "us-east-1";
    /** Le fournisseur du SDK AWS v2 qui lit {@code AWS_ACCESS_KEY_ID}/{@code AWS_SECRET_ACCESS_KEY} (Hadoop 3.4). */
    static final String ENV_CREDENTIALS_PROVIDER = "software.amazon.awssdk.auth.credentials.EnvironmentVariableCredentialsProvider";

    /** Un chemin S3A : le nom du bucket est l'hôte (règles de nommage S3, minuscules). */
    private static final Pattern S3A = Pattern.compile("s3a://([^/\\s,;'\"`]*)");
    private static final Pattern BUCKET_NAME = Pattern.compile("[a-z0-9][a-z0-9.-]{1,61}[a-z0-9]");
    private static final Pattern REGION = Pattern.compile("[a-z0-9-]{1,32}");

    private HadoopS3Access() {
    }

    /** Vrai pour les types dont le programme lit ou écrit en {@code s3a://} dans le pod du run. */
    static boolean applies(Options options) {
        return options instanceof ApacheHadoopOptions || options instanceof MapReduceOptions || options instanceof SqoopOptions
                || options instanceof graal.systems.system.HdfsCopyOptions || options instanceof graal.systems.system.CompareOptions;
    }

    /**
     * Les buckets nommés en {@code s3a://} par le job et son run : paramètres du job, du run, valeurs des propriétés
     * (types Hadoop), ligne Sqoop. Un nom qui n'est pas un nom de bucket S3 est refusé (400) plutôt qu'ignoré : il
     * donnerait un run sans clés, qui échouerait plus loin et moins clairement.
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
            // hdfs-copy (ADR 0105, H3) : la cible est le bucket du run.
            texts.add(copy.getTarget());
        }
        if (job.getOptions() instanceof graal.systems.system.CompareOptions compare) {
            // compare (ADR 0105, H8) : un côté parquet:/orc:s3a://<bucket> est le bucket du run (Compare l'a validé).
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
                            "s3a://" + StringUtils.abbreviate(name, 70) + " : not a S3 bucket name (lower case, 3 to 63 characters)");
                }
                names.add(name);
            }
        }
        return names;
    }

    /**
     * Les propriétés S3A du run, sans aucun identifiant : endpoint du bucket (vide = AWS), style de chemin (défaut :
     * oui, RGW et SeaweedFS), région (défaut {@value #DEFAULT_REGION}, signature v4 d'un S3 compatible), fournisseur
     * d'identifiants de l'environnement, et les réglages du rejeu local du pont YARN ({@code LocalReplay}, mesurés
     * sur Hadoop 3.4.3 : flux classique, pas d'audit). Ces valeurs sont écrites dans un {@code core-site.xml} et
     * dans des options de spark-submit : l'endpoint et la région sont VALIDÉS ici (400 sinon), jamais échappés plus loin.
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

    /** Une URL http(s) sans identifiants, sans blanc ni caractère que XML ou un shell interpréterait. */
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
