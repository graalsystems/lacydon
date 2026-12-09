package graal.systems.system.scheduler.k8s;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.system.Job;
import graal.systems.system.SparkOptions;
import graal.systems.common.FreemarkerRenderer;
import graal.systems.test.ailleurs.SparkOptionsAilleurs;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.BeanUtils;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;

/**
 * Les gabarits FreeMarker de l'ordonnanceur, rendus octet pour octet contre des fichiers
 * <strong>golden</strong> commites ({@code src/test/resources/golden/<gabarit>/<cas>.golden}).
 *
 * <h2>Pourquoi</h2>
 * <p>Les gabarits choisissent leurs branches sur des chaines que le compilateur ne voit pas : un
 * renommage de paquet ({@code fr.layer4} vers {@code graal.systems}, chantier C5) ou une fusion de
 * modules (C8) peut tout faire compiler, demarrer l'image, et sortir des manifestes Spark, Hadoop ou
 * workflow sans leurs blocs — ce qui ne se verrait qu'a l'execution, chez le client. Ce test fige
 * la sortie ACTUELLE, bugs compris : il ne dit pas que le rendu est juste, il dit qu'il n'a pas
 * change.</p>
 *
 * <h2>Couverture</h2>
 * <p>Chaque gabarit que {@link KubernetesJobSchedulerAdapter} ({@code run}, {@code prepareJob},
 * {@code getFile}) rendent, pour chaque type de job qui le
 * rend en production — dont {@code continuous.job.deployment.yaml.ftl} (et {@code pod.yaml.ftl}
 * qu'il inclut) pour {@code docker}, seul type qu'il rend depuis le 2026-11-25. Le modele vient de
 * {@link TemplateModels}, sans passer par {@code KubernetesJobSchedulerAdapterTests} (rouge).</p>
 *
 * <h2>Mettre a jour les golden</h2>
 * <p>Un changement VOULU de gabarit se regenere, puis se relit dans le diff :
 * {@code GOLDEN_UPDATE=true ./mvnw -pl system/extensions/kubernetes-scheduler -am test
 * -Dtest=GoldenTemplatesTest -Dsurefire.failIfNoSpecifiedTests=false}. Un changement qui ne devait
 * rien changer (renommage, fusion, discriminant) ne regenere RIEN.</p>
 */
class GoldenTemplatesTest {

    private static final Path TEMPLATES = Path.of("src/main/resources/templates");
    private static final Path GOLDEN = Path.of("src/test/resources/golden");
    private static final boolean UPDATE = Boolean.getBoolean("golden.update")
            || Boolean.parseBoolean(System.getenv("GOLDEN_UPDATE"));

    /** Les gabarits qui choisissent une branche sur le type du job ou de la tache. */
    private static final Pattern TYPE_DISPATCH = Pattern.compile("class\\.name|jobType|taskType");
    private static final Pattern INCLUDE = Pattern.compile("<#(?:include|import)\\s+\"([^\"]+)\"");

    private final FreemarkerRenderer renderer = new FreemarkerRenderer(Optional.empty());

    record GoldenCase(String template, String variant, Supplier<Map<String, Object>> model) {

        Path golden() {
            return GOLDEN.resolve(template.replaceFirst("\\.ftl$", "")).resolve(variant + ".golden");
        }

        @Override
        public String toString() {
            return template + " / " + variant;
        }
    }

    static Stream<GoldenCase> cases() {
        return CASES.stream();
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("cases")
    @DisplayName("le rendu est identique au golden")
    void rendersExactlyItsGolden(GoldenCase golden) throws IOException {
        String rendered = this.renderer.renderFromTemplateAsString(golden.template(), golden.model().get());

        if (UPDATE) {
            Files.createDirectories(golden.golden().getParent());
            Files.writeString(golden.golden(), rendered, StandardCharsets.UTF_8);
            return;
        }

        assertThat(golden.golden()).as("golden de %s (GOLDEN_UPDATE=true pour le creer)", golden).exists();
        String expected = Files.readString(golden.golden(), StandardCharsets.UTF_8);
        if (!expected.equals(rendered)) {
            fail(firstDifference(golden, expected, rendered));
        }
    }

    @Test
    @DisplayName("aucun golden orphelin : chaque fichier a son cas")
    void noGoldenIsOrphan() throws IOException {
        Set<Path> expected = CASES.stream().map(GoldenCase::golden).collect(Collectors.toCollection(TreeSet::new));
        Set<Path> present;
        try (Stream<Path> files = Files.walk(GOLDEN)) {
            present = files.filter(p -> p.toString().endsWith(".golden")).collect(Collectors.toCollection(TreeSet::new));
        }
        assertThat(present).as("golden sur disque").containsExactlyInAnyOrderElementsOf(expected);
    }

    /**
     * Un gabarit qui aiguille sur le type (nom de classe hier, discriminant aujourd'hui) et qu'aucun
     * cas ne rend, directement ou par {@code <#include>}, echapperait au filet : ce test le nomme.
     */
    @Test
    @DisplayName("chaque gabarit qui aiguille sur le type est rendu par au moins un cas")
    void everyTypeDispatchingTemplateIsCovered() throws IOException {
        Set<String> covered = new TreeSet<>();
        CASES.forEach(c -> closure(c.template(), covered));

        Set<String> dispatching = new TreeSet<>();
        try (Stream<Path> files = Files.list(TEMPLATES)) {
            for (Path file : files.filter(p -> p.toString().endsWith(".ftl")).toList()) {
                if (TYPE_DISPATCH.matcher(Files.readString(file, StandardCharsets.UTF_8)).find()) {
                    dispatching.add(file.getFileName().toString());
                }
            }
        }
        assertThat(dispatching).as("gabarits qui aiguillent sur le type").isNotEmpty();
        assertThat(covered).as("gabarits rendus par les cas golden").containsAll(dispatching);
    }

    /**
     * Le renommage deplacera chaque classe d'options dans un autre paquet. Une classe d'options
     * Spark qui vit AILLEURS, sous un autre nom, doit rendre exactement le golden Spark : c'etait
     * faux tant que les gabarits comparaient {@code job.options.class.name} a un FQCN.
     */
    @Test
    @DisplayName("une classe d'options deplacee dans un autre paquet rend le meme manifeste")
    void aMovedOptionsClassRendersTheSameManifest() throws IOException {
        SparkOptions moved = new SparkOptionsAilleurs();
        BeanUtils.copyProperties(TemplateModels.options("spark"), moved);
        assertThat(moved.getClass().getPackageName()).isNotEqualTo(SparkOptions.class.getPackageName());

        String rendered = this.renderer.renderFromTemplateAsString("job.yaml.ftl",
                TemplateModels.prepared(TemplateModels.job(moved)));

        assertThat(rendered).isEqualTo(Files.readString(GOLDEN.resolve("job.yaml/spark.golden"), StandardCharsets.UTF_8));
    }

    private static void closure(String template, Set<String> seen) {
        if (!seen.add(template)) {
            return;
        }
        try {
            Matcher matcher = INCLUDE.matcher(Files.readString(TEMPLATES.resolve(template), StandardCharsets.UTF_8));
            while (matcher.find()) {
                closure(matcher.group(1), seen);
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static String firstDifference(GoldenCase golden, String expected, String rendered) {
        String[] want = expected.split("\n", -1);
        String[] got = rendered.split("\n", -1);
        int line = 0;
        while (line < want.length && line < got.length && want[line].equals(got[line])) {
            line++;
        }
        return String.format("%s : le rendu differe du golden %s a la ligne %d (%d lignes attendues, %d rendues)%n"
                        + "  attendu : %s%n  rendu   : %s%n"
                        + "Changement voulu ? Regenerer (GOLDEN_UPDATE=true) et relire le diff. Sinon, c'est une regression.",
                golden, golden.golden(), line + 1, want.length, got.length,
                line < want.length ? want[line] : "<fin>", line < got.length ? got[line] : "<fin>");
    }

    // --- les cas ------------------------------------------------------------------------------

    private static final List<GoldenCase> CASES = new ArrayList<>();

    private static void add(String template, String variant, Supplier<Map<String, Object>> model) {
        CASES.add(new GoldenCase(template, variant, model));
    }

    /**
     * Le modèle d'un run qui porte un ticket Kerberos et cite une connexion {@code hdfs} kerbérisée (lot K1) : ce que
     * {@code KerberosConnections.Resolved#model} pose, avec son namenode et son principal de namenode.
     */
    static Map<String, Object> kerberos(Map<String, Object> root) {
        root.put("runCredentialsSecret", "key-run-credentials");
        Map<String, Object> model = new java.util.LinkedHashMap<>();
        model.put("principal", "run/projet@ACME.GRAAL");
        model.put("krb5Conf", Krb5Conf.of("ACME.GRAAL", List.of("kdc-x.equipe-data.svc.cluster.local:88"))
                .withDomainRealm(Map.of("nn.equipe-data.svc.cluster.local", "ACME.GRAAL")).render());
        model.put("namenodes", List.of("hdfs://nn.equipe-data.svc.cluster.local:8020"));
        model.put("namenodePrincipal", "nn/_HOST@ACME.GRAAL");
        root.put(KerberosConnections.MODEL, model);
        return root;
    }

    /**
     * ADR 0114, lot K3 : une identité {@code cluster-secret} — la keytab (contenu {@code keytab}) ou les jetons de
     * délégation ({@code delegationTokens}) d'un Secret du namespace de l'infrastructure, que graal ne lit jamais.
     */
    static Map<String, Object> clusterSecret(Map<String, Object> root, boolean delegationTokens) {
        root.put("runCredentialsSecret", "key-run-credentials");
        Map<String, Object> model = new java.util.LinkedHashMap<>();
        model.put("principal", "svc-graal@AD.ACME.FR");
        model.put("krb5Conf", delegationTokens ? KerberosConnections.realmOnly("AD.ACME.FR")
                : Krb5Conf.of("AD.ACME.FR", List.of("dc1.ad.acme.fr")).render());
        model.put("clusterSecret", Map.of("name", delegationTokens ? "hdfs-jetons" : "svc-graal-keytab",
                "key", delegationTokens ? "jetons.dt" : "svc-graal.keytab"));
        if (delegationTokens) {
            model.put("delegationTokens", true);
        }
        model.put("namenodes", List.of("hdfs://nn.equipe-data.svc.cluster.local:8020"));
        model.put("namenodePrincipal", "nn/_HOST@AD.ACME.FR");
        root.put(KerberosConnections.MODEL, model);
        return root;
    }

    private static void inCluster(String type, String variant, boolean delegationTokens, String... templates) {
        for (String template : templates) {
            add(template, variant, () -> clusterSecret(TemplateModels.prepared(TemplateModels.job(TemplateModels.options(type))), delegationTokens));
        }
    }

    private static void kerberized(String type, String variant, String... templates) {
        for (String template : templates) {
            add(template, variant, () -> kerberos(TemplateModels.prepared(TemplateModels.job(TemplateModels.options(type)))));
        }
    }

    /** Un type qui passe par {@code run()} : ses gabarits {@code pre<Type>()} puis celui du deploiement. */
    private static void run(String type, String... templates) {
        for (String template : templates) {
            add(template, type, () -> TemplateModels.prepared(TemplateModels.job(TemplateModels.options(type))));
        }
    }

    static {
        // run() : preRun() rend les ConfigMaps du type, deployJob() le Job (ou la CRD), dans cet ordre.
        run("airflow", "airflow.run.sh.yaml.ftl", "job.yaml.ftl");
        // ADR 0105, lot H4 : spark-submit du script de conversion, catalogue de session sur le métastore du client.
        run("iceberg-migration", "iceberg-migration.run.sh.yaml.ftl", "job.yaml.ftl");
        run("compare", "compare.run.sh.yaml.ftl", "job.yaml.ftl");
        run("kafka-mirror", "kafka-mirror.run.sh.yaml.ftl", "job.yaml.ftl");
        // ADR 0105, lot H3 : distcp + vérification, connexion kerbérisée, bucket du run (S3A).
        for (String template : List.of("hdfs-copy.run.sh.yaml.ftl", "job.yaml.ftl")) {
            add(template, "hdfs-copy", () -> TemplateModels.hadoopS3(
                    TemplateModels.prepared(TemplateModels.job(TemplateModels.options("hdfs-copy")))));
        }
        // ADR 0105, lot H6 : la configuration de l'évaluation, calculée au lancement (HadoopAssessSources).
        for (String template : List.of("hadoop-assess.run.sh.yaml.ftl", "job.yaml.ftl")) {
            add(template, "hadoop-assess", () -> {
                Map<String, Object> root = TemplateModels.prepared(TemplateModels.job(TemplateModels.options("hadoop-assess")));
                root.put(HadoopAssessSources.MODEL, "{\"kerberos\":false,\"window_days\":30,\"max_applications\":1000,"
                        + "\"hdfs_paths\":[\"/data\"],\"sources\":{\"resource_manager\":{\"url\":\"http://rm.corp.example:8088\"},"
                        + "\"webhdfs\":{\"url\":\"http://nn.corp.example:9870\",\"user\":\"hdfs\"}}}");
                return root;
            });
        }
        run("bash", "bash.run.sh.yaml.ftl", "job.yaml.ftl");
        // dbt, dask, ray : mode LOCAL (D1, v1.1), une ConfigMap run.sh puis le Job (LocalRuntimeMode).
        run("dask", "dask.run.sh.yaml.ftl", "job.yaml.ftl");
        run("database-migration", "database-migration.configuration.yaml.ftl",
                "database-migration.run.sh.yaml.ftl", "job.yaml.ftl");
        run("dbt", "dbt.run.sh.yaml.ftl", "job.yaml.ftl");
        // ADR 0118 : dbt tiré d'un dépôt git PRIVÉ (init-container git-clone), dbmate public puis privé.
        run("dbt-git", "dbt.run.sh.yaml.ftl", "job.yaml.ftl");
        run("dbmate", "dbmate.run.sh.yaml.ftl", "job.yaml.ftl");
        run("dbmate-git", "dbmate.run.sh.yaml.ftl", "job.yaml.ftl");
        // ADR 0110 : dlt tiré de git — dépôt public, puis privé (init-container git-clone, mot de passe au Secret du run).
        run("dlt", "dlt.run.sh.yaml.ftl", "job.yaml.ftl");
        run("dlt-git", "dlt.run.sh.yaml.ftl", "job.yaml.ftl");
        run("docker", "continuous.job.run.sh.yaml.ftl", "job.yaml.ftl");
        run("flink", "flink.run.sh.yaml.ftl", "job.yaml.ftl");
        run("jupyter", "job.yaml.ftl");
        run("knime", "knime.run.sh.yaml.ftl", "job.yaml.ftl");
        run("lowcode-pandas", "python.run.sh.yaml.ftl", "job.yaml.ftl");
        run("lowcode-pyspark", "spark.log4j.properties.yaml.ftl", "spark.log4j2.properties.yaml.ftl",
                "spark.run.sh.yaml.ftl", "job.yaml.ftl");
        // ADR 0048 : tensorflow, pytorch, xgboost, mxnet — run.sh, le Job INDEXÉ, puis son Service headless.
        run("mxnet", "mxnet.run.sh.yaml.ftl", "job.yaml.ftl", "distributed.service.yaml.ftl");
        run("python", "python.run.sh.yaml.ftl", "job.yaml.ftl");
        // notebook (ADR 0042 §4) : la ConfigMap run.sh (nbclient, notebook inline en base64), puis le Job.
        run("notebook", "notebook.run.sh.yaml.ftl", "job.yaml.ftl");
        run("pytorch", "pytorch.run.sh.yaml.ftl", "job.yaml.ftl", "distributed.service.yaml.ftl");
        run("ray", "ray.run.sh.yaml.ftl", "job.yaml.ftl");
        // Ray RÉPARTI (number_workers = 2 : tête + 2 workers, Job indexé et Service headless) ; « ray » ci-dessus : local.
        run("ray-distributed", "ray.run.sh.yaml.ftl", "job.yaml.ftl", "distributed.service.yaml.ftl");
        // runtime : construction d'image par kaniko RETIREE (dette 53, 2026-10-03), plus de golden.
        run("sas", "sas.run.sh.yaml.ftl", "job.yaml.ftl");
        // Projet SAS (2026-10-19) : archive + programme principal + autoexec + publication ; dépôt git privé.
        for (String template : List.of("sas.run.sh.yaml.ftl", "job.yaml.ftl")) {
            add(template, "sas-projet", () -> {
                // run() : le bucket de `output` autorisé (SasRunModel#bucket) — clés par secretKeyRef, endpoint en clair.
                Map<String, Object> root = TemplateModels.prepared(TemplateModels.job(TemplateModels.options("sas-projet")));
                root.put("lowcodeS3", true);
                root.put("lowcodeS3Endpoint", "http://10.0.40.10:7480");
                return root;
            });
        }
        run("sas-git", "sas.run.sh.yaml.ftl", "job.yaml.ftl");
        // spark : numberExecutors = 2 dans le modèle → mode DISTRIBUÉ (2026-10-10, ADR 0047) : master,
        // workers et Service du run en plus ; spark-local : numberExecutors = 1, un seul pod (D1).
        run("spark", "spark.log4j.properties.yaml.ftl", "spark.log4j2.properties.yaml.ftl",
                "spark.run.sh.yaml.ftl", "job.yaml.ftl", "spark.distributed.yaml.ftl");
        for (String template : List.of("spark.run.sh.yaml.ftl", "job.yaml.ftl")) {
            add(template, "spark-local", () -> {
                SparkOptions local = (SparkOptions) TemplateModels.options("spark");
                local.setNumberExecutors(1);
                return TemplateModels.prepared(TemplateModels.job(local));
            });
        }
        // ADR 0114, lot K1 (2026-11-22) : un run Spark local qui porte un ticket Kerberos — init-container kinit,
        // sidecar natif krb5-renew, cache en lecture seule, podFailurePolicy, core-site.xml de kerberos.hadoop.sh.ftl.
        for (String template : List.of("spark.run.sh.yaml.ftl", "job.yaml.ftl")) {
            add(template, "spark-kerberos", () -> {
                SparkOptions local = (SparkOptions) TemplateModels.options("spark");
                local.setNumberExecutors(1);
                Map<String, Object> root = TemplateModels.prepared(TemplateModels.job(local));
                root.put("runCredentialsSecret", "key-run-credentials");
                root.put(KerberosConnections.MODEL, Map.of("principal", "run/projet@ACME.GRAAL", "krb5Conf",
                        Krb5Conf.of("ACME.GRAAL", List.of("kdc-x.equipe-data.svc.cluster.local:88"))
                                .withDomainRealm(Map.of("nn.equipe-data.svc.cluster.local", "ACME.GRAAL")).render()));
                return root;
            });
        }
        // ADR 0114, lot K2 (PR 3) : le même run Spark local sous une identité `password` de l'AD — GRAAL_KRB5_PASSWORD
        // dans kinit seul, krb5.conf multi-realm (AD + realm géré par la confiance KG3 : [capaths], suffixe de domaine).
        add("job.yaml.ftl", "spark-kerberos-password", () -> {
            SparkOptions local = (SparkOptions) TemplateModels.options("spark");
            local.setNumberExecutors(1);
            Map<String, Object> root = TemplateModels.prepared(TemplateModels.job(local));
            root.put("runCredentialsSecret", "key-run-credentials");
            Map<String, Object> kerberos = new java.util.LinkedHashMap<>();
            kerberos.put("principal", "svc-graal@AD.ACME.FR");
            Map<String, String> domains = new java.util.LinkedHashMap<>();
            domains.put("nn.equipe-data.svc.cluster.local", "ACME.GRAAL");
            domains.put(".ad.acme.fr", "AD.ACME.FR");
            kerberos.put("krb5Conf", Krb5Conf.of("AD.ACME.FR", List.of("dc1.ad.acme.fr", "dc2.ad.acme.fr:88"))
                    .withRealms(Map.of("ACME.GRAAL", List.of("kdc-x.equipe-data.svc.cluster.local:88")))
                    .withDomainRealm(domains).withCapaths(Map.of("AD.ACME.FR", Map.of("ACME.GRAAL", ".")))
                    .withEnctypes(List.of("aes256-cts-hmac-sha1-96"), java.time.Duration.ofDays(7)).render());
            kerberos.put("password", true);
            root.put(KerberosConnections.MODEL, kerberos);
            return root;
        });
        // ADR 0114, lot K1, seconde partie (2026-11-23) : chaque moteur qui porte un ticket et cite un HDFS kerbérisé —
        // paire kinit + krb5-renew PAR POD (driver, master, workers, JobManager, TaskManagers), core-site.xml kerbérisé
        // et principal du namenode, jetons de délégation des workers de Spark réparti, login Flink par le cache.
        kerberized("spark", "spark-distribue-kerberos", "spark.run.sh.yaml.ftl", "spark.distributed.yaml.ftl");
        kerberized("hive-distribue", "hive-distribue-kerberos", "hive.run.sh.yaml.ftl", "spark.distributed.yaml.ftl");
        kerberized("apachesqoop", "apachesqoop-kerberos", "sqoop.run.sh.yaml.ftl");
        kerberized("flink", "flink-kerberos", "flink.run.sh.yaml.ftl");
        kerberized("flink-standalone", "flink-standalone-kerberos", "flink.cluster.configmap.yaml.ftl", "flink.run.sh.yaml.ftl",
                "flink.jobmanager.deployment.yaml.ftl", "flink.taskmanager.deployment.yaml.ftl");
        kerberized("spring-batch", "spring-batch-kerberos", "jvm.run.sh.yaml.ftl");
        kerberized("beam", "beam-kerberos", "jvm.run.sh.yaml.ftl");
        kerberized("apachemapreduce", "apachemapreduce-kerberos", "hadoop.jar.run.sh.yaml.ftl");
        kerberized("compare", "compare-kerberos", "compare.run.sh.yaml.ftl");
        kerberized("iceberg-migration", "iceberg-migration-kerberos", "iceberg-migration.run.sh.yaml.ftl");
        // ADR 0114, lot K3 : la keytab d'un Secret du cluster du client (kinit seul la monte, aucune clé au Secret du run),
        // puis les jetons de délégation fournis par le client (K3b : ni kinit, ni sidecar, ni krb5.conf ; hadoop-tokens
        // les pose en lecture seule dans CHAQUE pod qui parle à HDFS — driver, workers, JobManager, TaskManagers).
        inCluster("bash", "bash-cluster-secret", false, "job.yaml.ftl");
        inCluster("bash", "bash-delegation-token", true, "job.yaml.ftl");
        for (String template : List.of("spark.run.sh.yaml.ftl", "job.yaml.ftl")) {
            add(template, "spark-delegation-token", () -> {
                SparkOptions local = (SparkOptions) TemplateModels.options("spark");
                local.setNumberExecutors(1);
                return clusterSecret(TemplateModels.prepared(TemplateModels.job(local)), true);
            });
        }
        inCluster("spark", "spark-distribue-delegation-token", true, "spark.distributed.yaml.ftl");
        inCluster("flink-standalone", "flink-standalone-delegation-token", true, "flink.jobmanager.deployment.yaml.ftl",
                "flink.taskmanager.deployment.yaml.ftl");
        run("tensorflow", "tensorflow.run.sh.yaml.ftl", "job.yaml.ftl", "distributed.service.yaml.ftl");
        run("xgboost", "xgboost.run.sh.yaml.ftl", "job.yaml.ftl", "distributed.service.yaml.ftl");
        // Lot L04 (2026-10-10) : types JVM, flux et Hadoop, Flink et Beam sur le cluster standalone du run.
        for (String type : List.of("spring-batch", "spring-cloud-data-flow", "akka-data-pipeline", "beam")) {
            run(type, "jvm.run.sh.yaml.ftl", "job.yaml.ftl");
        }
        run("beam-flink", "flink.cluster.configmap.yaml.ftl", "jvm.run.sh.yaml.ftl", "job.yaml.ftl",
                "flink.jobmanager.service.yaml.ftl", "flink.jobmanager.deployment.yaml.ftl", "flink.taskmanager.deployment.yaml.ftl");
        // §3.22 (2026-11-09) : Beam PYTHON, pilote beam-python ; sur FlinkRunner, TaskManagers flink-beam.
        run("beam-python", "beam-python.run.sh.yaml.ftl", "job.yaml.ftl");
        run("beam-python-flink", "flink.cluster.configmap.yaml.ftl", "beam-python.run.sh.yaml.ftl", "job.yaml.ftl",
                "flink.jobmanager.deployment.yaml.ftl", "flink.taskmanager.deployment.yaml.ftl");
        run("flink-standalone", "flink.cluster.configmap.yaml.ftl", "flink.run.sh.yaml.ftl", "job.yaml.ftl",
                "flink.jobmanager.service.yaml.ftl", "flink.jobmanager.deployment.yaml.ftl", "flink.taskmanager.deployment.yaml.ftl");
        run("apachehadoop", "hadoop.jar.run.sh.yaml.ftl", "job.yaml.ftl");
        run("apachemapreduce", "hadoop.jar.run.sh.yaml.ftl", "job.yaml.ftl");
        run("apachesqoop", "sqoop.run.sh.yaml.ftl", "job.yaml.ftl");
        // 2026-10-19 : un s3a://<bucket> nommé par le job — clés par secretKeyRef, configuration S3A sans identifiant.
        for (String template : List.of("hadoop.jar.run.sh.yaml.ftl", "job.yaml.ftl")) {
            add(template, "apachemapreduce-s3a", () -> TemplateModels.hadoopS3(
                    TemplateModels.prepared(TemplateModels.job(TemplateModels.options("apachemapreduce")))));
        }
        // 2026-10-19 : Sqoop clé en main — --connect, --username et --password-env viennent de la connexion du projet.
        add("sqoop.run.sh.yaml.ftl", "apachesqoop-connexion", () -> TemplateModels.sqoopConnection(
                TemplateModels.prepared(TemplateModels.job(TemplateModels.options("apachesqoop-connexion")))));
        add("job.yaml.ftl", "apachesqoop-connexion", () -> TemplateModels.sqoopConnection(
                TemplateModels.prepared(TemplateModels.job(TemplateModels.options("apachesqoop-connexion")))));
        add("sqoop.run.sh.yaml.ftl", "apachesqoop-s3a", () -> TemplateModels.hadoopS3(
                TemplateModels.prepared(TemplateModels.job(TemplateModels.options("apachesqoop")))));
        run("hive", "hive.run.sh.yaml.ftl", "job.yaml.ftl");
        // ADR 0105, lot H7 : hive et apachesqoop sur le cluster Spark standalone du run (master, workers, Service).
        run("hive-distribue", "hive.run.sh.yaml.ftl", "job.yaml.ftl", "spark.distributed.yaml.ftl");
        run("apachesqoop-distribue", "sqoop.run.sh.yaml.ftl", "job.yaml.ftl", "spark.distributed.yaml.ftl");
        run("pulsar", "pulsar.run.sh.yaml.ftl", "job.yaml.ftl");
        run("docker-oneshot", "continuous.job.run.sh.yaml.ftl", "job.yaml.ftl");

        // run() d'un job continu : deployContinuousJob() n'accepte que docker. Plus d'Ingress depuis le 2026-11-26
        // (décision B, ADR 0018) : le Deployment et son Service, rien d'autre.
        for (String template : List.of("continuous.job.run.sh.yaml.ftl", "continuous.job.deployment.yaml.ftl",
                "continuous.job.service.yaml.ftl")) {
            add(template, "docker-continu",
                    () -> TemplateModels.prepared(TemplateModels.continuous(TemplateModels.options("docker"))));
        }
        // 2026-11-25 : pod.yaml.ftl ne rend plus que le pod docker (deployContinuousJob refuse tout autre type) ; les
        // cas « hors-production-<type> » des branches retirées sont partis avec elles.

        // run() : la NetworkPolicy du run (ADR 0019), rendue AVANT le Job par RunNetworkPolicies.
        // Un run ordinaire et un job continu : en entrée, leur run seul (le continu n'ouvre plus le namespace de
        // l'ingress depuis le 2026-11-26 : il n'a plus d'Ingress, ADR 0018).
        add("network-policies-run.yaml.ftl", "python", () -> TemplateModels.networkPolicy(
                TemplateModels.prepared(TemplateModels.job(TemplateModels.options("python"))), null));
        add("network-policies-run.yaml.ftl", "docker-continu", () -> TemplateModels.networkPolicy(
                TemplateModels.prepared(TemplateModels.continuous(TemplateModels.options("docker"))), null));

        // prepareJob() : un job planifie (CronSchedule), quel que soit son type.

        // getFile() : les fichiers que le pod rappelle a l'API.
        Supplier<Job> spark = () -> TemplateModels.job(TemplateModels.options("spark"));
        add("spark.log4j.properties.ftl", "spark", () -> TemplateModels.file(spark.get()));
        add("spark.log4j2.properties.ftl", "spark", () -> TemplateModels.file(spark.get()));
        add("unseal.properties.ftl", "bash", () -> TemplateModels.file(TemplateModels.job(TemplateModels.options("bash"))));

    }
}
