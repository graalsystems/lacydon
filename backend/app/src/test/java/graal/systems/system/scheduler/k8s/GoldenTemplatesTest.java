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
import graal.systems.test.elsewhere.SparkOptionsElsewhere;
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
 * The scheduler's FreeMarker templates, rendered byte for byte against committed
 * <strong>golden</strong> files ({@code src/test/resources/golden/<template>/<case>.golden}).
 *
 * <h2>Why</h2>
 * <p>The templates choose their branches on strings the compiler does not see: a package
 * rename ({@code fr.layer4} to {@code graal.systems}, workstream C5) or a module merge
 * (C8) can let everything compile, start the image, and produce Spark, Hadoop or
 * workflow manifests without their blocks — which would only show at run time, at the customer's. This test pins
 * the CURRENT output, bugs included: it does not say the rendering is right, it says it has not
 * changed.</p>
 *
 * <h2>Coverage</h2>
 * <p>Each template that {@link KubernetesJobSchedulerAdapter} ({@code run}, {@code prepareJob},
 * {@code getFile}) render, for each job type that
 * renders it in production — including {@code continuous.job.deployment.yaml.ftl} (and {@code pod.yaml.ftl}
 * that it includes) for {@code docker}, the only type it renders since 2026-11-25. The model comes from
 * {@link TemplateModels}, without going through {@code KubernetesJobSchedulerAdapterTests} (red).</p>
 *
 * <h2>Updating the golden files</h2>
 * <p>A DELIBERATE template change is regenerated, then reviewed in the diff:
 * {@code GOLDEN_UPDATE=true ./mvnw -pl system/extensions/kubernetes-scheduler -am test
 * -Dtest=GoldenTemplatesTest -Dsurefire.failIfNoSpecifiedTests=false}. A change that should not have
 * changed anything (rename, merge, discriminator) regenerates NOTHING.</p>
 */
class GoldenTemplatesTest {

    private static final Path TEMPLATES = Path.of("src/main/resources/templates");
    private static final Path GOLDEN = Path.of("src/test/resources/golden");
    private static final boolean UPDATE = Boolean.getBoolean("golden.update")
            || Boolean.parseBoolean(System.getenv("GOLDEN_UPDATE"));

    /** The templates that choose a branch on the job or task type. */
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
    @DisplayName("the rendering is identical to the golden")
    void rendersExactlyItsGolden(GoldenCase golden) throws IOException {
        String rendered = this.renderer.renderFromTemplateAsString(golden.template(), golden.model().get());

        if (UPDATE) {
            Files.createDirectories(golden.golden().getParent());
            Files.writeString(golden.golden(), rendered, StandardCharsets.UTF_8);
            return;
        }

        assertThat(golden.golden()).as("golden of %s (GOLDEN_UPDATE=true to create it)", golden).exists();
        String expected = Files.readString(golden.golden(), StandardCharsets.UTF_8);
        if (!expected.equals(rendered)) {
            fail(firstDifference(golden, expected, rendered));
        }
    }

    @Test
    @DisplayName("no orphan golden: each file has its case")
    void noGoldenIsOrphan() throws IOException {
        Set<Path> expected = CASES.stream().map(GoldenCase::golden).collect(Collectors.toCollection(TreeSet::new));
        Set<Path> present;
        try (Stream<Path> files = Files.walk(GOLDEN)) {
            present = files.filter(p -> p.toString().endsWith(".golden")).collect(Collectors.toCollection(TreeSet::new));
        }
        assertThat(present).as("goldens on disk").containsExactlyInAnyOrderElementsOf(expected);
    }

    /**
     * A template that dispatches on the type (class name yesterday, discriminator today) and that no
     * case renders, directly or through {@code <#include>}, would slip through the net: this test names it.
     */
    @Test
    @DisplayName("each template that switches on the type is rendered by at least one case")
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
        assertThat(dispatching).as("templates that switch on the type").isNotEmpty();
        assertThat(covered).as("templates rendered by the golden cases").containsAll(dispatching);
    }

    /**
     * The rename will move each options class to another package. A Spark options class
     * living ELSEWHERE, under another name, must render exactly the Spark golden file: that was
     * false as long as the templates compared {@code job.options.class.name} to an FQCN.
     */
    @Test
    @DisplayName("an options class moved to another package renders the same manifest")
    void aMovedOptionsClassRendersTheSameManifest() throws IOException {
        SparkOptions moved = new SparkOptionsElsewhere();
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
        return String.format("%s: the rendering differs from golden %s at line %d (%d lines expected, %d rendered)%n"
                        + "  expected: %s%n  rendered: %s%n"
                        + "Intended change? Regenerate (GOLDEN_UPDATE=true) and review the diff. Otherwise, it is a regression.",
                golden, golden.golden(), line + 1, want.length, got.length,
                line < want.length ? want[line] : "<fin>", line < got.length ? got[line] : "<fin>");
    }

    // --- the cases ----------------------------------------------------------------------------

    private static final List<GoldenCase> CASES = new ArrayList<>();

    private static void add(String template, String variant, Supplier<Map<String, Object>> model) {
        CASES.add(new GoldenCase(template, variant, model));
    }

    /**
     * The model of a run that carries a Kerberos ticket and references a kerberized {@code hdfs} connection (lot K1): what
     * {@code KerberosConnections.Resolved#model} sets, with its namenode and namenode principal.
     */
    static Map<String, Object> kerberos(Map<String, Object> root) {
        root.put("runCredentialsSecret", "key-run-credentials");
        Map<String, Object> model = new java.util.LinkedHashMap<>();
        model.put("principal", "run/project@ACME.GRAAL");
        model.put("krb5Conf", Krb5Conf.of("ACME.GRAAL", List.of("kdc-x.team-data.svc.cluster.local:88"))
                .withDomainRealm(Map.of("nn.team-data.svc.cluster.local", "ACME.GRAAL")).render());
        model.put("namenodes", List.of("hdfs://nn.team-data.svc.cluster.local:8020"));
        model.put("namenodePrincipal", "nn/_HOST@ACME.GRAAL");
        root.put(KerberosConnections.MODEL, model);
        return root;
    }

    /**
     * ADR 0114, lot K3: a {@code cluster-secret} identity — the keytab (content {@code keytab}) or the delegation
     * tokens ({@code delegationTokens}) of a Secret in the infrastructure's namespace, which graal never reads.
     */
    static Map<String, Object> clusterSecret(Map<String, Object> root, boolean delegationTokens) {
        root.put("runCredentialsSecret", "key-run-credentials");
        Map<String, Object> model = new java.util.LinkedHashMap<>();
        model.put("principal", "svc-graal@AD.ACME.FR");
        model.put("krb5Conf", delegationTokens ? KerberosConnections.realmOnly("AD.ACME.FR")
                : Krb5Conf.of("AD.ACME.FR", List.of("dc1.ad.acme.fr")).render());
        model.put("clusterSecret", Map.of("name", delegationTokens ? "hdfs-tokens" : "svc-graal-keytab",
                "key", delegationTokens ? "tokens.dt" : "svc-graal.keytab"));
        if (delegationTokens) {
            model.put("delegationTokens", true);
        }
        model.put("namenodes", List.of("hdfs://nn.team-data.svc.cluster.local:8020"));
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

    /** A type that goes through {@code run()}: its {@code pre<Type>()} templates then the deployment one. */
    private static void run(String type, String... templates) {
        for (String template : templates) {
            add(template, type, () -> TemplateModels.prepared(TemplateModels.job(TemplateModels.options(type))));
        }
    }

    static {
        // run(): preRun() renders the type's ConfigMaps, deployJob() the Job (or the CRD), in that order.
        run("airflow", "airflow.run.sh.yaml.ftl", "job.yaml.ftl");
        // ADR 0105, lot H4: spark-submit of the conversion script, session catalog on the customer's metastore.
        run("iceberg-migration", "iceberg-migration.run.sh.yaml.ftl", "job.yaml.ftl");
        run("compare", "compare.run.sh.yaml.ftl", "job.yaml.ftl");
        run("kafka-mirror", "kafka-mirror.run.sh.yaml.ftl", "job.yaml.ftl");
        // ADR 0105, lot H3: distcp + verification, kerberized connection, run bucket (S3A).
        for (String template : List.of("hdfs-copy.run.sh.yaml.ftl", "job.yaml.ftl")) {
            add(template, "hdfs-copy", () -> TemplateModels.hadoopS3(
                    TemplateModels.prepared(TemplateModels.job(TemplateModels.options("hdfs-copy")))));
        }
        // ADR 0105, lot H6: the assessment configuration, computed at launch (HadoopAssessSources).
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
        // dbt, dask, ray: LOCAL mode (D1, v1.1), a run.sh ConfigMap then the Job (LocalRuntimeMode).
        run("dask", "dask.run.sh.yaml.ftl", "job.yaml.ftl");
        run("database-migration", "database-migration.configuration.yaml.ftl",
                "database-migration.run.sh.yaml.ftl", "job.yaml.ftl");
        run("dbt", "dbt.run.sh.yaml.ftl", "job.yaml.ftl");
        // ADR 0118: dbt pulled from a PRIVATE git repository (git-clone init container), dbmate public then private.
        run("dbt-git", "dbt.run.sh.yaml.ftl", "job.yaml.ftl");
        run("dbmate", "dbmate.run.sh.yaml.ftl", "job.yaml.ftl");
        run("dbmate-git", "dbmate.run.sh.yaml.ftl", "job.yaml.ftl");
        // ADR 0110: dlt pulled from git — public repository, then private (git-clone init container, password in the run's Secret).
        run("dlt", "dlt.run.sh.yaml.ftl", "job.yaml.ftl");
        run("dlt-git", "dlt.run.sh.yaml.ftl", "job.yaml.ftl");
        run("docker", "continuous.job.run.sh.yaml.ftl", "job.yaml.ftl");
        run("flink", "flink.run.sh.yaml.ftl", "job.yaml.ftl");
        run("jupyter", "job.yaml.ftl");
        run("knime", "knime.run.sh.yaml.ftl", "job.yaml.ftl");
        run("lowcode-pandas", "python.run.sh.yaml.ftl", "job.yaml.ftl");
        run("lowcode-pyspark", "spark.log4j.properties.yaml.ftl", "spark.log4j2.properties.yaml.ftl",
                "spark.run.sh.yaml.ftl", "job.yaml.ftl");
        // ADR 0048: tensorflow, pytorch, xgboost, mxnet — run.sh, the INDEXED Job, then its headless Service.
        run("mxnet", "mxnet.run.sh.yaml.ftl", "job.yaml.ftl", "distributed.service.yaml.ftl");
        run("python", "python.run.sh.yaml.ftl", "job.yaml.ftl");
        // notebook (ADR 0042 §4): the run.sh ConfigMap (nbclient, inline notebook in base64), then the Job.
        run("notebook", "notebook.run.sh.yaml.ftl", "job.yaml.ftl");
        run("pytorch", "pytorch.run.sh.yaml.ftl", "job.yaml.ftl", "distributed.service.yaml.ftl");
        run("ray", "ray.run.sh.yaml.ftl", "job.yaml.ftl");
        // DISTRIBUTED Ray (number_workers = 2: head + 2 workers, indexed Job and headless Service); "ray" above: local.
        run("ray-distributed", "ray.run.sh.yaml.ftl", "job.yaml.ftl", "distributed.service.yaml.ftl");
        // runtime: kaniko image build REMOVED (debt 53, 2026-10-03), no more golden files.
        run("sas", "sas.run.sh.yaml.ftl", "job.yaml.ftl");
        // SAS project (2026-10-19): archive + main program + autoexec + publication; private git repository.
        for (String template : List.of("sas.run.sh.yaml.ftl", "job.yaml.ftl")) {
            add(template, "sas-project", () -> {
                // run(): the `output` bucket allowed (SasRunModel#bucket) — keys by secretKeyRef, endpoint in clear text.
                Map<String, Object> root = TemplateModels.prepared(TemplateModels.job(TemplateModels.options("sas-project")));
                root.put("lowcodeS3", true);
                root.put("lowcodeS3Endpoint", "http://10.0.40.10:7480");
                return root;
            });
        }
        run("sas-git", "sas.run.sh.yaml.ftl", "job.yaml.ftl");
        // spark: numberExecutors = 2 in the model → DISTRIBUTED mode (2026-10-10, ADR 0047): master,
        // workers and run Service in addition; spark-local: numberExecutors = 1, a single pod (D1).
        run("spark", "spark.log4j.properties.yaml.ftl", "spark.log4j2.properties.yaml.ftl",
                "spark.run.sh.yaml.ftl", "job.yaml.ftl", "spark.distributed.yaml.ftl");
        for (String template : List.of("spark.run.sh.yaml.ftl", "job.yaml.ftl")) {
            add(template, "spark-local", () -> {
                SparkOptions local = (SparkOptions) TemplateModels.options("spark");
                local.setNumberExecutors(1);
                return TemplateModels.prepared(TemplateModels.job(local));
            });
        }
        // ADR 0114, lot K1 (2026-11-22): a local Spark run carrying a Kerberos ticket — kinit init container,
        // native krb5-renew sidecar, read-only cache, podFailurePolicy, core-site.xml from kerberos.hadoop.sh.ftl.
        for (String template : List.of("spark.run.sh.yaml.ftl", "job.yaml.ftl")) {
            add(template, "spark-kerberos", () -> {
                SparkOptions local = (SparkOptions) TemplateModels.options("spark");
                local.setNumberExecutors(1);
                Map<String, Object> root = TemplateModels.prepared(TemplateModels.job(local));
                root.put("runCredentialsSecret", "key-run-credentials");
                root.put(KerberosConnections.MODEL, Map.of("principal", "run/project@ACME.GRAAL", "krb5Conf",
                        Krb5Conf.of("ACME.GRAAL", List.of("kdc-x.team-data.svc.cluster.local:88"))
                                .withDomainRealm(Map.of("nn.team-data.svc.cluster.local", "ACME.GRAAL")).render()));
                return root;
            });
        }
        // ADR 0114, lot K2 (PR 3): the same local Spark run under an AD `password` identity — GRAAL_KRB5_PASSWORD
        // in kinit only, multi-realm krb5.conf (AD + realm managed by the KG3 trust: [capaths], domain suffix).
        add("job.yaml.ftl", "spark-kerberos-password", () -> {
            SparkOptions local = (SparkOptions) TemplateModels.options("spark");
            local.setNumberExecutors(1);
            Map<String, Object> root = TemplateModels.prepared(TemplateModels.job(local));
            root.put("runCredentialsSecret", "key-run-credentials");
            Map<String, Object> kerberos = new java.util.LinkedHashMap<>();
            kerberos.put("principal", "svc-graal@AD.ACME.FR");
            Map<String, String> domains = new java.util.LinkedHashMap<>();
            domains.put("nn.team-data.svc.cluster.local", "ACME.GRAAL");
            domains.put(".ad.acme.fr", "AD.ACME.FR");
            kerberos.put("krb5Conf", Krb5Conf.of("AD.ACME.FR", List.of("dc1.ad.acme.fr", "dc2.ad.acme.fr:88"))
                    .withRealms(Map.of("ACME.GRAAL", List.of("kdc-x.team-data.svc.cluster.local:88")))
                    .withDomainRealm(domains).withCapaths(Map.of("AD.ACME.FR", Map.of("ACME.GRAAL", ".")))
                    .withEnctypes(List.of("aes256-cts-hmac-sha1-96"), java.time.Duration.ofDays(7)).render());
            kerberos.put("password", true);
            root.put(KerberosConnections.MODEL, kerberos);
            return root;
        });
        // ADR 0114, lot K1, second part (2026-11-23): each engine that carries a ticket and references a kerberized HDFS —
        // kinit + krb5-renew pair PER POD (driver, master, workers, JobManager, TaskManagers), kerberized core-site.xml
        // and namenode principal, delegation tokens for distributed Spark workers, Flink login through the cache.
        kerberized("spark", "spark-distributed-kerberos", "spark.run.sh.yaml.ftl", "spark.distributed.yaml.ftl");
        kerberized("hive-distributed", "hive-distributed-kerberos", "hive.run.sh.yaml.ftl", "spark.distributed.yaml.ftl");
        kerberized("apachesqoop", "apachesqoop-kerberos", "sqoop.run.sh.yaml.ftl");
        kerberized("flink", "flink-kerberos", "flink.run.sh.yaml.ftl");
        kerberized("flink-standalone", "flink-standalone-kerberos", "flink.cluster.configmap.yaml.ftl", "flink.run.sh.yaml.ftl",
                "flink.jobmanager.deployment.yaml.ftl", "flink.taskmanager.deployment.yaml.ftl");
        kerberized("spring-batch", "spring-batch-kerberos", "jvm.run.sh.yaml.ftl");
        kerberized("beam", "beam-kerberos", "jvm.run.sh.yaml.ftl");
        kerberized("apachemapreduce", "apachemapreduce-kerberos", "hadoop.jar.run.sh.yaml.ftl");
        kerberized("compare", "compare-kerberos", "compare.run.sh.yaml.ftl");
        kerberized("iceberg-migration", "iceberg-migration-kerberos", "iceberg-migration.run.sh.yaml.ftl");
        // ADR 0114, lot K3: the keytab from a Secret of the customer's cluster (only kinit mounts it, no key in the run's
        // Secret), then delegation tokens provided by the customer (K3b: no kinit, sidecar or krb5.conf; hadoop-tokens
        // puts them read-only in EVERY pod that talks to HDFS — driver, workers, JobManager, TaskManagers).
        inCluster("bash", "bash-cluster-secret", false, "job.yaml.ftl");
        inCluster("bash", "bash-delegation-token", true, "job.yaml.ftl");
        for (String template : List.of("spark.run.sh.yaml.ftl", "job.yaml.ftl")) {
            add(template, "spark-delegation-token", () -> {
                SparkOptions local = (SparkOptions) TemplateModels.options("spark");
                local.setNumberExecutors(1);
                return clusterSecret(TemplateModels.prepared(TemplateModels.job(local)), true);
            });
        }
        inCluster("spark", "spark-distributed-delegation-token", true, "spark.distributed.yaml.ftl");
        inCluster("flink-standalone", "flink-standalone-delegation-token", true, "flink.jobmanager.deployment.yaml.ftl",
                "flink.taskmanager.deployment.yaml.ftl");
        run("tensorflow", "tensorflow.run.sh.yaml.ftl", "job.yaml.ftl", "distributed.service.yaml.ftl");
        run("xgboost", "xgboost.run.sh.yaml.ftl", "job.yaml.ftl", "distributed.service.yaml.ftl");
        // Lot L04 (2026-10-10): JVM, streaming and Hadoop types, Flink and Beam on the run's standalone cluster.
        for (String type : List.of("spring-batch", "spring-cloud-data-flow", "akka-data-pipeline", "beam")) {
            run(type, "jvm.run.sh.yaml.ftl", "job.yaml.ftl");
        }
        run("beam-flink", "flink.cluster.configmap.yaml.ftl", "jvm.run.sh.yaml.ftl", "job.yaml.ftl",
                "flink.jobmanager.service.yaml.ftl", "flink.jobmanager.deployment.yaml.ftl", "flink.taskmanager.deployment.yaml.ftl");
        // §3.22 (2026-11-09) : Beam PYTHON, beam-python driver; on FlinkRunner, flink-beam TaskManagers.
        run("beam-python", "beam-python.run.sh.yaml.ftl", "job.yaml.ftl");
        run("beam-python-flink", "flink.cluster.configmap.yaml.ftl", "beam-python.run.sh.yaml.ftl", "job.yaml.ftl",
                "flink.jobmanager.deployment.yaml.ftl", "flink.taskmanager.deployment.yaml.ftl");
        run("flink-standalone", "flink.cluster.configmap.yaml.ftl", "flink.run.sh.yaml.ftl", "job.yaml.ftl",
                "flink.jobmanager.service.yaml.ftl", "flink.jobmanager.deployment.yaml.ftl", "flink.taskmanager.deployment.yaml.ftl");
        run("apachehadoop", "hadoop.jar.run.sh.yaml.ftl", "job.yaml.ftl");
        run("apachemapreduce", "hadoop.jar.run.sh.yaml.ftl", "job.yaml.ftl");
        run("apachesqoop", "sqoop.run.sh.yaml.ftl", "job.yaml.ftl");
        // 2026-10-19: an s3a://<bucket> named by the job — keys by secretKeyRef, S3A configuration without credentials.
        for (String template : List.of("hadoop.jar.run.sh.yaml.ftl", "job.yaml.ftl")) {
            add(template, "apachemapreduce-s3a", () -> TemplateModels.hadoopS3(
                    TemplateModels.prepared(TemplateModels.job(TemplateModels.options("apachemapreduce")))));
        }
        // 2026-10-19: turnkey Sqoop — --connect, --username and --password-env come from the project's connection.
        add("sqoop.run.sh.yaml.ftl", "apachesqoop-connection", () -> TemplateModels.sqoopConnection(
                TemplateModels.prepared(TemplateModels.job(TemplateModels.options("apachesqoop-connection")))));
        add("job.yaml.ftl", "apachesqoop-connection", () -> TemplateModels.sqoopConnection(
                TemplateModels.prepared(TemplateModels.job(TemplateModels.options("apachesqoop-connection")))));
        add("sqoop.run.sh.yaml.ftl", "apachesqoop-s3a", () -> TemplateModels.hadoopS3(
                TemplateModels.prepared(TemplateModels.job(TemplateModels.options("apachesqoop")))));
        run("hive", "hive.run.sh.yaml.ftl", "job.yaml.ftl");
        // ADR 0105, lot H7: hive and apachesqoop on the run's standalone Spark cluster (master, workers, Service).
        run("hive-distributed", "hive.run.sh.yaml.ftl", "job.yaml.ftl", "spark.distributed.yaml.ftl");
        run("apachesqoop-distributed", "sqoop.run.sh.yaml.ftl", "job.yaml.ftl", "spark.distributed.yaml.ftl");
        run("pulsar", "pulsar.run.sh.yaml.ftl", "job.yaml.ftl");
        run("docker-oneshot", "continuous.job.run.sh.yaml.ftl", "job.yaml.ftl");

        // run() of a continuous job: deployContinuousJob() accepts only docker. No more Ingress since 2026-11-26
        // (decision B, ADR 0018): the Deployment and its Service, nothing else.
        for (String template : List.of("continuous.job.run.sh.yaml.ftl", "continuous.job.deployment.yaml.ftl",
                "continuous.job.service.yaml.ftl")) {
            add(template, "docker-continu",
                    () -> TemplateModels.prepared(TemplateModels.continuous(TemplateModels.options("docker"))));
        }
        // 2026-11-25: pod.yaml.ftl now renders only the docker pod (deployContinuousJob refuses any other type); the
        // "non-production-<type>" cases of the removed branches went with them.

        // run(): the run's NetworkPolicy (ADR 0019), rendered BEFORE the Job by RunNetworkPolicies.
        // An ordinary run and a continuous job: ingress from their own run only (the continuous one no longer opens the
        // ingress namespace since 2026-11-26: it no longer has an Ingress, ADR 0018).
        add("network-policies-run.yaml.ftl", "python", () -> TemplateModels.networkPolicy(
                TemplateModels.prepared(TemplateModels.job(TemplateModels.options("python"))), null));
        add("network-policies-run.yaml.ftl", "docker-continu", () -> TemplateModels.networkPolicy(
                TemplateModels.prepared(TemplateModels.continuous(TemplateModels.options("docker"))), null));

        // prepareJob(): a scheduled job (CronSchedule), whatever its type.

        // getFile(): the files the pod calls back to the API for.
        Supplier<Job> spark = () -> TemplateModels.job(TemplateModels.options("spark"));
        add("spark.log4j.properties.ftl", "spark", () -> TemplateModels.file(spark.get()));
        add("spark.log4j2.properties.ftl", "spark", () -> TemplateModels.file(spark.get()));
        add("unseal.properties.ftl", "bash", () -> TemplateModels.file(TemplateModels.job(TemplateModels.options("bash"))));

    }
}
