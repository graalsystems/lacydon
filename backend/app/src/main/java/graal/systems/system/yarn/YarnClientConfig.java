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
 * La configuration d'un client Hadoop stock pour un pont YARN (ADR 0054), rendue par {@code GET /bridges/{id}}
 * dans {@code configuration} : {@code core-site.xml}, {@code yarn-site.xml}, {@code mapred-site.xml} et
 * {@code graal-yarn.tokens} (le fichier de jetons Hadoop, en base64, à poser dans
 * {@code HADOOP_TOKEN_FILE_LOCATION}). Avec le jeton, et si l'identité du pont y a droit, {@code graal-s3.env} : les
 * clés S3 du bucket en variables {@code AWS_*}, que la chaîne d'identifiants par défaut de S3A lit dans
 * l'environnement du client. Jamais dans un XML : {@code core-site.xml} est recopié dans {@code job.xml} (et
 * {@code __spark_hadoop_conf__.xml}), écrit dans le staging et lu par l'historique ; le run, lui, reçoit les clés par
 * son Secret.
 */
public final class YarnClientConfig {

    public static final String TOKEN_FILE = "graal-yarn.tokens";
    public static final String S3_FILE = graal.systems.system.port.YarnBridgeClientPort.S3_FILE;
    /** Ce qu'une clé S3 contient (AWS, RGW, SeaweedFS) : rien qu'un shell ou {@code docker --env-file} interprète. */
    private static final Pattern KEY = Pattern.compile("[A-Za-z0-9+/=._-]{1,256}");
    /** Un jeton de session STS (AWS : base64 de plusieurs centaines de caractères ; RGW : idem) — même alphabet. */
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
        return "<?xml version=\"1.0\"?>\n<!-- Rendu par graal (pont YARN, ADR 0054). -->\n<configuration>\n" + body + "</configuration>\n";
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
        // le service du jeton est « hôte:port » tel que configuré (pas l'IP résolue) : il doit égaler celui du jeton
        core.append(property("hadoop.security.token.service.use_ip", "false"));
        // ADR 0105, H12 : chemins hdfs:// montés sur le seau du pont (ViewFileSystemOverloadScheme, Hadoop ≥ 3.3) ;
        // validés à l'écriture du pont (BridgeManager), une entrée hors forme n'est jamais rendue.
        List<graal.systems.system.YarnHdfsMounts.Mount> mounts = mounts(bridge);
        if (!mounts.isEmpty() && !bucket.isEmpty()) {
            core.append(property("fs.hdfs.impl", "org.apache.hadoop.fs.viewfs.ViewFileSystemOverloadScheme"));
            for (graal.systems.system.YarnHdfsMounts.Mount m : mounts) {
                core.append(property("fs.viewfs.mounttable." + m.host() + ".link." + m.path(),
                        "s3a://" + bucket + (m.prefix().isEmpty() ? "" : "/" + m.prefix())));
            }
        }
        files.put("core-site.xml", document(core.toString()));
        // L'ordonnanceur émulé (mode réparti) : l'ApplicationMaster le lit dans la configuration que le client
        // embarque (Spark : __spark_hadoop_conf__.xml ; MapReduce : job.xml) — l'adresse vue des pods du run.
        files.put("yarn-site.xml", document(property("yarn.resourcemanager.address", settings.address())
                + property("yarn.resourcemanager.scheduler.address", settings.schedulerAddress())));
        files.put("mapred-site.xml", document(property("mapreduce.framework.name", "yarn")
                + property("mapreduce.jobhistory.address", settings.historyAddress())
                + property("yarn.app.mapreduce.am.staging-dir", "/tmp/hadoop-yarn/staging")
                // ADR 0105, H12 (bridge-yarn.md §3.5) : le client ne joint JAMAIS l'ApplicationMaster (il tourne dans le pod
                // du run, injoignable hors du cluster) ; l'état et les compteurs viennent du RM et de l'historique émulés.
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

    /** Les montages hdfs:// du pont ; vide si absents ou hors forme (refusés à l'écriture du pont). */
    static List<graal.systems.system.YarnHdfsMounts.Mount> mounts(Bridge bridge) {
        try {
            return graal.systems.system.YarnHdfsMounts.parse(YarnApplications.meta(bridge, graal.systems.system.YarnHdfsMounts.KEY));
        } catch (IllegalArgumentException e) {
            return List.of();
        }
    }

    /**
     * {@code graal-s3.env} : {@code KEY=valeur} par ligne, lisible par {@code set -a; . graal-s3.env} comme par
     * {@code docker run --env-file}. Vide si une clé contient un caractère qu'aucun des deux ne lirait tel quel.
     */
    static Optional<String> s3Env(graal.systems.system.port.BucketKeysPort.Keys keys) {
        if (keys == null || keys.accessKey() == null || keys.secretKey() == null
                || !KEY.matcher(keys.accessKey()).matches() || !KEY.matcher(keys.secretKey()).matches()
                || (keys.sessionToken() != null && !SESSION_TOKEN.matcher(keys.sessionToken()).matches())) {
            return Optional.empty();
        }
        // H11 (ADR 0105) : des clés temporaires portent leur jeton ; la chaîne par défaut de S3A
        // (EnvironmentVariableCredentialsProvider) lit AWS_SESSION_TOKEN avec les deux autres.
        return Optional.of("# Clés S3 " + (keys.sessionToken() == null ? "du bucket" : "TEMPORAIRES (STS) du bucket")
                + " du pont (graal, ADR 0054) : set -a; . ./" + S3_FILE + "; set +a\n"
                + "AWS_ACCESS_KEY_ID=" + keys.accessKey() + "\n"
                + "AWS_SECRET_ACCESS_KEY=" + keys.secretKey() + "\n"
                + (keys.sessionToken() == null ? "" : "AWS_SESSION_TOKEN=" + keys.sessionToken() + "\n"));
    }
}
