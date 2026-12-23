package graal.systems.system.scheduler.k8s;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import tools.jackson.databind.node.JsonNodeFactory;
import graal.systems.system.AirflowOptions;
import graal.systems.system.ApacheHadoopOptions;
import graal.systems.system.BeamOptions;
import graal.systems.system.FlinkClusterSpec;
import graal.systems.system.HiveOptions;
import graal.systems.system.JvmOptions;
import graal.systems.system.MapReduceOptions;
import graal.systems.system.PekkoOptions;
import graal.systems.system.PulsarJobOptions;
import graal.systems.system.SpringBatchOptions;
import graal.systems.system.SpringCloudDataFlowOptions;
import graal.systems.system.SqoopOptions;
import graal.systems.system.BashOptions;
import graal.systems.system.ConditionTask;
import graal.systems.system.CronSchedule;
import graal.systems.system.Crons;
import graal.systems.system.DaskOptions;
import graal.systems.system.DataWarehouse;
import graal.systems.system.DatabaseMigrationOptions;
import graal.systems.system.DbtOptions;
import graal.systems.system.DockerOptions;
import graal.systems.system.EndTask;
import graal.systems.system.ErrorTask;
import graal.systems.system.FileLibrary;
import graal.systems.system.FlinkOptions;
import graal.systems.system.GitLibrary;
import graal.systems.system.HadoopOptions;
import graal.systems.system.Infrastructure;
import graal.systems.system.InstanceType;
import graal.systems.system.Job;
import graal.systems.system.JobRun;
import graal.systems.system.JobTask;
import graal.systems.system.JupyterOptions;
import graal.systems.system.KnimeOptions;
import graal.systems.system.LowCodeOptions;
import graal.systems.system.MxnetOptions;
import graal.systems.system.Options;
import graal.systems.system.PostgreSQLOptions;
import graal.systems.system.PythonOptions;
import graal.systems.system.PytorchOptions;
import graal.systems.system.RayOptions;
import graal.systems.system.ResolvedLibrary;
import graal.systems.system.RuntimeOptions;
import graal.systems.system.SASOptions;
import graal.systems.system.ScriptTask;
import graal.systems.system.SparkOptions;
import graal.systems.system.StartTask;
import graal.systems.system.Task;
import graal.systems.system.TensorflowOptions;
import graal.systems.system.TimeTask;
import graal.systems.system.VirtualLibrary;
import graal.systems.system.Workflow;
import graal.systems.system.WorkflowRun;
import graal.systems.system.WorkflowTask;
import graal.systems.system.XgboostOptions;
import graal.systems.core.Identity;
import graal.systems.core.KubernetesTarget;
import graal.systems.core.Metadata;
import graal.systems.core.Secret;
import graal.systems.core.Tenant;
import org.springframework.util.unit.DataSize;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * The SHARED factory of the Kubernetes scheduler's FreeMarker models.
 *
 * <p>It rebuilds, without cluster or database, the model that {@link KubernetesJobSchedulerAdapter} passes to the
 * templates: <strong>every key</strong> that {@code run()} sets, then those that {@code preRun()} and its
 * {@code pre<Type>()} add for the job type, at the time the deployment template is rendered. The values are dummy but
 * realistic, and <strong>deterministic</strong>: no date, no randomness, ordered maps.</p>
 *
 * <p>It does NOT go through {@code KubernetesJobSchedulerAdapterTests} (red at 30/47): it does not
 * build the adapter, it only makes the model. The keys that production sets and that
 * this factory reproduces are cited method by method; a missing key would make the rendering fail
 * (FreeMarker is configured in {@code RETHROW}), not pass a partial rendering.</p>
 *
 * <p>What it does NOT reproduce, and why:</p>
 * <ul>
 *   <li>{@code metadataServiceLocalIp} and {@code videoBrokerServiceLocalIp}: set only for
 *       a {@code Device} (read from the cluster's Endpoints);</li>
 *   <li>{@code runnerImagePullSecret}: production never sets it, it is an override;</li>
 *   <li>the Spark and Flink pod templates: they no longer exist. Spark ({@link SparkLocalMode}, D1) and
 *       Flink ({@link LocalRuntimeMode}, ADR 0044) run in local mode, in a single pod.</li>
 * </ul>
 */
final class TemplateModels {

    static final String INSTANCE_TYPE = "Standard_General_G4_v1";
    static final String BIG_INSTANCE_TYPE = "Standard_General_G8_v1";
    static final String KEY = "runkey";
    /** The image of the polars and duckdb low-code runs, by digest as the chart sets it (2026-10-27). */
    static final String POLARS_DUCKDB_IMAGE = "registry.example.com/graal-runtime/polars-duckdb:"
            + "0000000000000000000000000000000000000000@sha256:" + "0".repeat(64);

    private TemplateModels() {
    }

    // --- the run() model ------------------------------------------------------------------------

    /**
     * The model of {@code KubernetesJobSchedulerAdapter.run()} as it is when the deployment template is rendered:
     * the keys of {@code run()} (the "root.put" lines), {@code runnerServiceAccount}
     * ({@code prepareServiceAccount}), {@code initContainers} ({@code enrichWithInitContainers}, the job has a file
     * library), {@code apiserver} ({@code NetworkUtils.prepareNetworkPolicies}), {@code image}
     * (the {@code RuntimeImageResolver}, after {@code preRun}) and {@code jobType}, set by the SAME
     * code as production ({@link TemplateTypes#withJobType}).
     */
    static Map<String, Object> run(Job job) {
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("tenant", tenant());
        root.put("target", target());
        root.put("infrastructureOrDevice", infrastructure());
        root.put("job", job);
        root.put("identity", identity());
        root.put("run", jobRun());
        // What run() sets since R0.3: the init containers read the identity from this Secret.
        root.put("runCredentialsSecret", "key-run-credentials");
        // Counter-review of 2026-10-24 (C): the datalake keys of a hadoop job arrive through the run's Secret.
        root.put("datalakeS3Secret", true);
        // SEC-4: the infrastructure carries metrics credentials, which run() stores in this same Secret.
        if (!KubernetesJobSchedulerAdapter.metricsCredentials(infrastructure()).isEmpty()) {
            root.put("metricsCredentials", true);
        }
        root.put("authUrl", "http://keycloak.graal.svc.cluster.local:8080");
        root.put("namespace", "graal-run");
        root.put("platformIps", List.of("10.0.200.10", "10.0.200.11"));
        root.put("kubeConfig", Map.of("masterUrl", "https://10.43.0.1:443"));
        root.put("firewallRules", List.of());
        root.put("instanceTypes", instanceTypes());
        // Neither `ingressNamespace` nor `publicHost`: run() no longer sets them since 2026-11-26 (no Ingress for a
        // continuous job, ADR 0018) — a run template that read them would fail here as in production.
        root.put("key", KEY);
        root.put("toolboxImage", TestRuntimeImages.resolver().toolbox());
        root.put("apiInternalUrl", "http://graal-api.graal.svc.cluster.local:8080");
        root.put("runnerServiceAccount", "graal-runner");
        root.put("initContainers", """
                - name: prepare-s3
                  image: registry.example.com/graal-runtime/toolbox:1
                  command:
                  - /bin/sh
                  - -c
                  args:
                  - aws s3 cp s3://libraries/lib-key "/workspace/lib.whl" --no-progress;
                """);
        root.put("apiserver", Map.of("ip", "10.43.0.1/32", "ip_raw", "10.43.0.1", "protocol", "TCP", "port", 443));
        root.put("image", TestRuntimeImages.resolver().resolve(job));
        return TemplateTypes.withJobType(root);
    }

    /**
     * The per-run NetworkPolicy settings of dev (policy of the reference host platform:
     * RGW on 80/443 and S3 VIP on 7480), so that the golden file also pins the rendering of egress by CIDR.
     */
    static final RunNetworkPolicies NETWORK_POLICIES = new RunNetworkPolicies(true, "kube-system", "graal", "8080",
            "10.0.40.1/32:80+443,10.0.40.10/32:7480", "app=graal-api");

    /** The model of {@code network-policies-run.yaml.ftl} as {@link RunNetworkPolicies#render} sets it. */
    static Map<String, Object> networkPolicy(Map<String, Object> root, String ingressNamespace) {
        root.put("networkPolicy", NETWORK_POLICIES.model(RunNetworkPolicies.bootName(KEY), ingressNamespace));
        return root;
    }

    /**
     * The model of {@code run()} after the type's {@code pre<Type>()}: the keys that each
     * {@code pre*} adds ({@code main_file}, {@code py_files}, {@code libraries}, {@code archive},
     * {@code dataWarehouse}, {@code driver}, {@code url}, {@code password}). For {@code lowcode}, the
     * model's job is REPLACED by its translation, as in {@code preLowCode}.
     */
    static Map<String, Object> prepared(Job job) {
        Options options = job.getOptions();
        if (options instanceof LowCodeOptions lowCode) {
            return lowCode(job, lowCode);
        }
        Map<String, Object> root = run(job);
        if (options instanceof SparkOptions spark) {
            preSpark(root, spark, "src/main.py");
        } else if (options instanceof FlinkOptions flink) {
            ResolvedLibrary main = resolved(flink.getMainLibrary(), "target/pipeline.jar");
            root.put("main_file", main);
            // KubernetesJobSchedulerAdapter.preFlink: the run's standalone cluster, if there is one.
            FlinkClusterSpec.of(flink).ifPresent(spec -> root.put(RunFlinkCluster.MODEL, RunFlinkCluster.model(
                    KEY, spec, instanceTypes(), flink.getConf(), String.valueOf(root.get("image")))));
            root.put("libraries", root.containsKey(RunFlinkCluster.MODEL) ? List.of() : List.of(resolved(new FileLibrary(), "lib/extra.jar")));
            // KubernetesJobSchedulerAdapter.createFlinkLocalResources: the SAME computation as production.
            root.put("localRuntime", LocalRuntimeMode.model(options, instanceTypes()));
        } else if (options instanceof JvmOptions || options instanceof HiveOptions || options instanceof SqoopOptions
                || options instanceof graal.systems.system.HdfsCopyOptions || options instanceof graal.systems.system.IcebergMigrationOptions
                || options instanceof graal.systems.system.CompareOptions
                || options instanceof graal.systems.system.KafkaMirrorOptions) {
            // KubernetesJobSchedulerAdapter.preJvmFamily / createJvmFamilyResources: the SAME computation.
            if (options instanceof BeamOptions beam && beam.usesPython()) {
                // KubernetesJobSchedulerAdapter.createJvmFamilyResources: no jar, the pipeline is a library.
                root.put("libraries", List.of(resolved(new FileLibrary(), "pipelines/count.py")));
            } else if (options instanceof JvmOptions jvm) {
                root.put("main_file", resolved(jvm.getMainLibrary(), "app/main.jar"));
                root.put("libraries", List.of(resolved(new FileLibrary(), "lib/extra.jar")));
            } else {
                root.put("libraries", List.of());
            }
            if (options instanceof BeamOptions beam) {
                // KubernetesJobSchedulerAdapter.preJvmFamily: flink-beam TaskManagers for a Python pipeline.
                FlinkClusterSpec.of(beam).ifPresent(spec -> root.put(RunFlinkCluster.MODEL, beam.usesPython()
                        ? RunFlinkCluster.pythonModel(KEY, spec, instanceTypes(), "registry.example.com/graal-runtime/flink:1",
                                "registry.example.com/graal-runtime/flink-beam:1")
                        : RunFlinkCluster.model(KEY, spec, instanceTypes(), Map.of(), "registry.example.com/graal-runtime/flink:1")));
            }
            root.put(JvmRuntimeMode.MODEL, JvmRuntimeMode.model(KEY, options, instanceTypes()));
            if (options instanceof HiveOptions || options instanceof SqoopOptions) {
                // KubernetesJobSchedulerAdapter.prepareSparkDistributed (ADR 0105, H7): the SAME model, and the run's Secret.
                SparkDistributedMode.model(options, instanceTypes(), KEY, "graal-run").ifPresent(model -> {
                    root.put("sparkDistributed", model);
                    root.putIfAbsent("runCredentialsSecret", KEY + "-run-credentials");
                    root.putIfAbsent("ownerApiVersion", "batch/v1");
                    root.putIfAbsent("ownerKind", "Job");
                    root.putIfAbsent("ownerName", KEY + "-job");
                    root.putIfAbsent("ownerUid", "00000000-0000-4000-8000-00000000c0de");
                });
            }
            if (options instanceof graal.systems.system.IcebergMigrationOptions migration) {
                // KubernetesJobSchedulerAdapter.platformJobModel: the SAME computation (IcebergMigrationSources).
                graal.systems.system.DataConnection hms = new graal.systems.system.DataConnection();
                hms.setId("conn-hms");
                hms.setType(graal.systems.system.DataConnection.HIVE_METASTORE);
                hms.setHost("hms.corp.example");
                root.put(IcebergMigrationSources.MODEL, IcebergMigrationSources.build(migration, Map.of("conn-hms", hms), "project-id"));
            }
            if (options instanceof graal.systems.system.KafkaMirrorOptions mirror) {
                // KubernetesJobSchedulerAdapter.platformJobModel: the SAME computation (KafkaMirrorSources).
                root.put(KafkaMirrorSources.MODEL, KafkaMirrorSources.build(mirror, KafkaMirrorSourcesTest.externalSasl(),
                        KafkaMirrorSourcesTest.managed()));
            }
            if (options instanceof graal.systems.system.CompareOptions compare) {
                // KubernetesJobSchedulerAdapter.platformJobModel: the SAME computation (CompareSources).
                graal.systems.system.DataConnection hms = new graal.systems.system.DataConnection();
                hms.setId("conn-hms");
                hms.setType(graal.systems.system.DataConnection.HIVE_METASTORE);
                hms.setHost("hms.corp.example");
                root.put(CompareSources.MODEL, CompareSources.build(compare, Map.of("conn-hms", hms), "project-id"));
            }
            if (options instanceof graal.systems.system.HdfsCopyOptions copy) {
                // KubernetesJobSchedulerAdapter.platformJobModel: the SAME computation (HdfsCopySources), kerberized connection.
                graal.systems.system.DataConnection nn = new graal.systems.system.DataConnection();
                nn.setId("conn-nn");
                nn.setType(graal.systems.system.DataConnection.HDFS);
                nn.setHost("nn.corp.example");
                nn.setKerberosPrincipal("graal-svc@CORP.EXAMPLE");
                nn.setKerberosKdcs(List.of("kdc.corp.example"));
                nn.setSecretId("keytab");
                Map<String, Object> model = HdfsCopySources.build(copy, Map.of("conn-nn", nn), "project-id");
                root.put(HdfsCopySources.MODEL, model);
                root.put(HdfsCopySources.CONF_MODEL, model.get("conf"));
            }
        } else if (options instanceof DaskOptions || (options instanceof RayOptions && !graal.systems.system.DistributedTraining.isDistributed(options)) || options instanceof DbtOptions) {
            // KubernetesJobSchedulerAdapter.createLocalRuntimeResources: the SAME computation as production.
            root.put("localRuntime", LocalRuntimeMode.model(options, instanceTypes()));
            if (options instanceof DbtOptions dbt && dbt.getRepository() != null) {
                // KubernetesJobSchedulerAdapter.preDbt (ADR 0118): the repository is cloned by the platform's init container.
                boolean password = graal.systems.system.GitRepositories.password(options).isPresent();
                if (password) {
                    root.putIfAbsent("runCredentialsSecret", KEY + "-run-credentials");
                }
                root.put(GitCloneModel.MODEL, GitCloneModel.model(dbt.getRepository(), password, gitImage()));
            }
        } else if (options instanceof graal.systems.system.DbmateOptions dbmate) {
            // KubernetesJobSchedulerAdapter.preDbmate (ADR 0118): the SAME model.
            boolean password = graal.systems.system.GitRepositories.password(options).isPresent();
            if (password) {
                root.putIfAbsent("runCredentialsSecret", KEY + "-run-credentials");
            }
            root.put(DbmateRunModel.MODEL, DbmateRunModel.model(dbmate));
            root.put(GitCloneModel.MODEL, GitCloneModel.model(dbmate.getRepository(), password, gitImage()));
            root.put("localRuntime", LocalRuntimeMode.model(options, instanceTypes()));
        } else if (options instanceof graal.systems.system.NotebookOptions notebook) {
            // KubernetesJobSchedulerAdapter.preNotebook: the SAME model as production.
            root.putAll(KubernetesJobSchedulerAdapter.notebookModel(notebook));
        } else if (graal.systems.system.DistributedTraining.isDistributed(options)) {
            // KubernetesJobSchedulerAdapter.createDistributedResources: the SAME computation (ADR 0048).
            root.put(DistributedTrainingMode.MODEL, DistributedTrainingMode.model(options, KEY, "graal-run", instanceTypes()));
        } else if (options instanceof graal.systems.system.DltOptions) {
            // KubernetesJobSchedulerAdapter.preDlt: the SAME model; the git password goes to the run's Secret.
            boolean password = graal.systems.system.GitRepositories.password(options).isPresent();
            if (password) {
                root.putIfAbsent("runCredentialsSecret", KEY + "-run-credentials");
            }
            root.put(DltRunModel.MODEL, DltRunModel.model(job, (JobRun) root.get("run"), password,
                    TestRuntimeImages.resolver().find(RuntimeImageResolver.DLT)
                            .orElse("registry.example.com/graal-runtime/dlt:test")));
            root.put(GitCloneModel.MODEL, GitCloneModel.model(((graal.systems.system.DltOptions) options).getRepository(),
                    password, gitImage()));
            root.put("localRuntime", LocalRuntimeMode.model(options, instanceTypes()));
        } else if (options instanceof SASOptions sas) {
            // KubernetesJobSchedulerAdapter.preSAS: the SAME model (the git password goes to the run's Secret).
            List<ResolvedLibrary> libraries = sas.getArchive() == null ? List.of() : List.of(resolved(sas.getArchive(), "project energie.zip"));
            root.put(SasRunModel.MODEL, SasRunModel.model(job, (JobRun) root.get("run"), libraries,
                    graal.systems.system.SasPrograms.gitPassword(sas).isPresent()));
        } else if (options instanceof KnimeOptions knime) {
            root.put("archive", resolved(knime.getArchive(), "workflow.knwf"));
            root.put("libraries", List.of());
        } else if (options instanceof DatabaseMigrationOptions) {
            DataWarehouse dataWarehouse = new DataWarehouse();
            dataWarehouse.setId("dwh-id");
            dataWarehouse.setName("warehouse");
            dataWarehouse.setType("postgresql");
            dataWarehouse.setUsername("graal");
            dataWarehouse.setPassword("secret-id");
            dataWarehouse.setOptions(new PostgreSQLOptions());
            root.put("dataWarehouse", dataWarehouse);
            root.put("driver", "org.postgresql.Driver");
            root.put("url", "jdbc:postgresql://warehouse.graal-run.svc:5432/graal");
            // The password is no longer in the model: it goes through the run's Secret (preDatabaseMigration).
        }
        return root;
    }

    private static void preSpark(Map<String, Object> root, SparkOptions spark, String mainName) {
        root.put("main_file", resolved(spark.getMainLibrary(), mainName));
        if (spark.getPyFiles() != null) {
            List<ResolvedLibrary> pyFiles = new ArrayList<>();
            for (int i = 0; i < spark.getPyFiles().size(); i++) {
                pyFiles.add(resolved(spark.getPyFiles().get(i), "src/module" + i + ".py"));
            }
            root.put("py_files", pyFiles);
        }
        root.put("libraries", List.of(resolved(new FileLibrary(), "lib/extra.jar")));
        // KubernetesJobSchedulerAdapter.createSparkLocalResources: the SAME computation as production.
        root.put("sparkLocal", SparkLocalMode.model(spark, instanceTypes()));
        // DISTRIBUTED Spark (numberExecutors >= 2, ADR 0047): the SAME model as preSpark, and the run's Secret.
        SparkDistributedMode.model(spark, instanceTypes(), KEY, "graal-run").ifPresent(model -> {
            root.put("sparkDistributed", model);
            root.putIfAbsent("runCredentialsSecret", KEY + "-run-credentials");
            root.putIfAbsent("ownerApiVersion", "batch/v1");
            root.putIfAbsent("ownerKind", "Job");
            root.putIfAbsent("ownerName", KEY + "-job");
            root.putIfAbsent("ownerUid", "00000000-0000-4000-8000-00000000c0de");
        });
    }

    /**
     * {@code preLowCode}: the job is translated (pyspark, pandas…) by the SAME method as production
     * ({@code lowCodeTranslation}) — its model no longer carries the definition (fix/lowcode-definition,
     * 2026-09-29). The DAG reads S3: {@code run()} then sets {@code lowcodeS3} and the bucket's endpoint.
     */
    private static Map<String, Object> lowCode(Job original, LowCodeOptions options) {
        Job translated = KubernetesJobSchedulerAdapter.lowCodeTranslation(original, options);

        Map<String, Object> root;
        switch (options.getMode()) {
            case "pyspark" -> {
                SparkOptions spark = new SparkOptions();
                spark.setDockerImage("registry.example.com/graal-runtime/spark-py:3.5.9");
                spark.setInstanceType(options.getInstanceType());
                spark.setDriverInstanceType(options.getInstanceType());
                spark.setExecutorInstanceType(options.getExecutorInstanceType());
                spark.setNumberExecutors(options.getNumberExecutors());
                spark.setMainLibrary(new VirtualLibrary());
                translated.setOptions(spark);
                root = run(original);
                root.put("job", translated);
                preSpark(root, spark, "src/code.py");
            }
            case "pandas" -> {
                PythonOptions pandas = new PythonOptions();
                pandas.setDockerImage("registry.example.com/graal-runtime/python:3.11");
                pandas.setInstanceType(options.getInstanceType());
                pandas.setFile("src/code.py");
                translated.setOptions(pandas);
                root = run(original);
                root.put("job", translated);
            }
            // 2026-10-27: same path as pandas, polars-duckdb image (KubernetesJobSchedulerAdapter).
            case "polars", "duckdb" -> {
                PythonOptions export = new PythonOptions();
                export.setDockerImage(POLARS_DUCKDB_IMAGE);
                export.setInstanceType(options.getInstanceType());
                export.setFile("src/code.py");
                translated.setOptions(export);
                root = run(original);
                root.put("job", translated);
            }
            default -> throw new IllegalArgumentException("mode low-code non couvert: " + options.getMode());
        }
        root.put("lowcodeImage", "registry.example.com/graal-runtime/lowcode:1");
        root.put("lowcodeS3", true);
        root.put("lowcodeS3Endpoint", "http://host.k3d.internal:8333");
        // Debt 34: a SQL connector that references ${secret:4f2a9c1e-…}; run() only sets the NAME.
        root.put("lowcodeSecrets", List.of("LOWCODE_SECRET_4F2A9C1E_0B7D_4E55_9A3F_7C2D1E8B6A40"));
        // run() resolves the image AFTER preRun, so on the translated job.
        root.put("image", TestRuntimeImages.resolver().resolve(translated));
        return root;
    }

    /**
     * What {@code run()} adds for a Hadoop or Sqoop run that names an allowed {@code s3a://<bucket>}
     * ({@link HadoopS3Access}): the keys go to the run's Secret (absent from the model), the endpoint and the S3A
     * configuration to the model — computed by the SAME method as production.
     */
    static Map<String, Object> hadoopS3(Map<String, Object> root) {
        String endpoint = "http://10.0.40.10:7480";
        root.put("lowcodeS3", true);
        root.put("lowcodeS3Endpoint", endpoint);
        root.put(HadoopS3Access.MODEL, HadoopS3Access.properties(
                new LowCodeS3Credentials.Resolved("not-rendered", "not-rendered", endpoint, null, null)));
        return root;
    }

    /**
     * What {@code run()} adds for a Sqoop job with a connection ({@link SqoopConnections}): the URL and user to the
     * model, the NAME of the password variable into {@code lowcodeSecrets} (its value goes to the run's Secret).
     */
    static Map<String, Object> sqoopConnection(Map<String, Object> root) {
        root.put(SqoopConnections.MODEL, Map.of("url", "jdbc:postgresql://warehouse.example:5432/demo?connectTimeout=10&loginTimeout=30",
                "username", "reader", "passwordEnv", SqoopConnections.PASSWORD_ENV));
        root.put("lowcodeSecrets", List.of(SqoopConnections.PASSWORD_ENV));
        return root;
    }

    /** {@code getFile()}: the model of the files served to the pod ({@code unseal.properties}, log4j). */
    static Map<String, Object> file(Job job) {
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("tenant", tenant());
        root.put("target", target());
        root.put("namespace", "graal-run");
        root.put("platformIps", List.of("10.0.200.10", "10.0.200.11"));
        root.put("job", job);
        root.put("identity", identity());
        root.put("run", jobRun());
        root.put("kubeConfig", Map.of("masterUrl", "https://10.43.0.1:443"));
        root.put("key", KEY);
        Secret first = new Secret();
        first.setName("DB_USER");
        first.setData("graal");
        Secret second = new Secret();
        second.setName("DB_PASSWORD");
        second.setData("password-dummy");
        root.put("secrets", List.of(first, second));
        return TemplateTypes.withJobType(root);
    }

    // --- the jobs, one per type -----------------------------------------------------------------

    /** A full job around options: metadata (labels, affinity, toleration), parameters. */
    static Job job(Options options) {
        Job job = new Job();
        job.setId("job-id");
        job.setProjectId("project-id");
        job.setBridgeId("bridge-id");
        job.setName("Test job");
        job.setIdentityId("identity-id");
        job.setParameters(List.of("arg0", "arg1"));
        job.setTimeoutSeconds(7200L);
        job.setMaxRetries(2);
        Map<String, String> labels = new LinkedHashMap<>();
        labels.put("graal.systems/x-hadoop-job-id", "job_1700000000000_0001");
        job.setLabels(labels);
        Metadata metadata = new Metadata();
        metadata.any().put("labels", new TreeMap<>(Map.of("team", "data")));
        metadata.any().put("affinity", new TreeMap<>(Map.of("graal.systems/pool", "compute")));
        metadata.any().put("toleration", new TreeMap<>(Map.of("graal.systems/dedie", "oui")));
        metadata.any().put("hadoop-user", "graal");
        job.setMetadata(metadata);
        job.setOptions(options);
        return job;
    }

    static Job continuous(Options options) {
        Job job = job(options);
        job.setContinuous(true);
        return job;
    }

    /** The platform's git image (the dlt one), like {@code preDlt}. */
    static String gitImage() {
        return TestRuntimeImages.resolver().find(RuntimeImageResolver.DLT)
                .orElse("registry.example.com/graal-runtime/dlt:test");
    }

    /** The (dummy) password of a {@code dlt-git} job's private git repository: it must appear in NO rendering. */
    static final String DLT_GIT_PASSWORD = "password-du-depot-that-must-not-leak";

    /** The options of each type, all fields set (at least those the templates read). */
    static Options options(String type) {
        Options options = switch (type) {
            case "airflow" -> {
                AirflowOptions o = new AirflowOptions();
                o.setDagId("dag_daily");
                yield o;
            }
            case "kafka-mirror" -> {
                graal.systems.system.KafkaMirrorOptions o = new graal.systems.system.KafkaMirrorOptions();
                o.setSourceStreamId("src");
                o.setTargetStreamId("dst");
                o.setTopics(List.of("ventes\\..*", "orders"));
                o.setSourcePasswordEnv("KAFKA_SRC_PASSWORD");
                yield o;
            }
            case "compare" -> {
                graal.systems.system.CompareOptions o = new graal.systems.system.CompareOptions();
                o.setLeft("hive:ventes.orders");
                o.setRight("graal:lac.orders");
                o.setKeys(List.of("id"));
                o.setMetastoreConnectionId("conn-hms");
                o.setConnections(List.of("conn-hms"));
                yield o;
            }
            case "iceberg-migration" -> {
                graal.systems.system.IcebergMigrationOptions o = new graal.systems.system.IcebergMigrationOptions();
                o.setMetastoreConnectionId("conn-hms");
                o.setTables(List.of("ventes.orders", "ventes.clients"));
                o.setConnections(List.of("conn-hms"));
                yield o;
            }
            case "hdfs-copy" -> {
                graal.systems.system.HdfsCopyOptions o = new graal.systems.system.HdfsCopyOptions();
                o.setHdfsConnectionId("conn-nn");
                o.setSources(List.of("/data/raw", "/user/hive/warehouse/ventes.db"));
                o.setTarget("s3a://lac-project/hdfs");
                o.setConnections(List.of("conn-nn"));
                yield o;
            }
            case "dlt", "dlt-git" -> {
                // ADR 0110: a dlt pipeline pulled from a git repository; "dlt-git": PRIVATE repository, the password must
                // appear nowhere in the rendering (it goes to the run's Secret, read by the init container only).
                graal.systems.system.DltOptions o = new graal.systems.system.DltOptions();
                graal.systems.system.GitLibrary repository = new graal.systems.system.GitLibrary();
                repository.setUrl("https://git.example.com/data/client360.git");
                repository.setRevision("main");
                if (type.equals("dlt-git")) {
                    repository.setUsername("graal-ci");
                    repository.setPassword(DLT_GIT_PASSWORD);
                }
                o.setRepository(repository);
                o.setProjectDir("extract");
                o.setPythonPath("extract/src");
                o.setModule("pipelines.entra");
                o.setParameters(List.of("--since", "2026-11-01"));
                o.setPipelineName("entra");
                o.setConnections(List.of("conn-git"));
                yield o;
            }
            case "hadoop-assess" -> {
                graal.systems.system.HadoopAssessOptions o = new graal.systems.system.HadoopAssessOptions();
                o.setResourceManagerConnectionId("conn-rm");
                o.setHdfsConnectionId("conn-nn");
                o.setHdfsPaths(List.of("/data"));
                o.setConnections(List.of("conn-rm", "conn-nn"));
                yield o;
            }
            case "bash" -> {
                BashOptions o = new BashOptions();
                o.setLines(List.of("echo bonjour", "ls -al /workspace"));
                yield o;
            }
            case "dask" -> {
                DaskOptions o = new DaskOptions();
                o.setFile("src/main.py");
                o.setPackageName("pipeline");
                o.setModuleName("pipeline.main");
                o.setFunctionName("run");
                o.setNumberWorkers(2);
                o.setNumberWorkersMax(4);
                o.setDriverInstanceType(INSTANCE_TYPE);
                o.setWorkerInstanceType(BIG_INSTANCE_TYPE);
                yield o;
            }
            case "database-migration" -> {
                DatabaseMigrationOptions o = new DatabaseMigrationOptions();
                o.setDataWarehouseId("dwh-id");
                GitLibrary repository = new GitLibrary();
                repository.setUrl("https://git.example/team/migrations.git");
                repository.setPath("changelogs");
                repository.setRevision("main");
                repository.setUsername("reader");
                repository.setPassword("token-dummy");
                o.setRepository(repository);
                yield o;
            }
            case "notebook" -> {
                graal.systems.system.NotebookOptions o = new graal.systems.system.NotebookOptions();
                // A hostile value: an apostrophe and a `$(…)`, which must NEVER be interpreted.
                o.setSource("{\"cells\":[{\"cell_type\":\"code\",\"metadata\":{\"tags\":[\"parameters\"]},\"source\":\"x = 1 # l'$(id)\",\"outputs\":[],\"execution_count\":null}],\"metadata\":{},\"nbformat\":4,\"nbformat_minor\":5}");
                o.setParameters(new java.util.LinkedHashMap<>(Map.of("threshold", 0.5)));
                o.setExperiment("reports'$(id)");
                o.setCellTimeoutSeconds(120);
                yield o;
            }
            case "dbt" -> {
                DbtOptions o = new DbtOptions();
                o.setAdapter("postgres");
                o.setCommand("run");
                yield o;
            }
            case "dbt-git" -> {
                // ADR 0118: a dbt project pulled from a PRIVATE repository; project_dir and profile relative to the repository.
                DbtOptions o = new DbtOptions();
                o.setAdapter("postgres");
                o.setCommand("build");
                graal.systems.system.GitLibrary repository = new graal.systems.system.GitLibrary();
                repository.setUrl("https://git.example.com/data/client360.git");
                repository.setRevision("main");
                repository.setUsername("graal-ci");
                repository.setPassword(DLT_GIT_PASSWORD);
                o.setRepository(repository);
                o.setProjectDir("transform");
                o.setProfile("transform/profiles");
                o.setTarget("dev");
                yield o;
            }
            case "dbmate", "dbmate-git" -> {
                // ADR 0118: dbmate up from a git repository, then an `after` script; "dbmate-git": PRIVATE repository.
                graal.systems.system.DbmateOptions o = new graal.systems.system.DbmateOptions();
                graal.systems.system.GitLibrary repository = new graal.systems.system.GitLibrary();
                repository.setUrl("https://git.example.com/data/client360.git");
                repository.setRevision("main");
                if (type.equals("dbmate-git")) {
                    repository.setUsername("graal-ci");
                    repository.setPassword(DLT_GIT_PASSWORD);
                }
                o.setRepository(repository);
                o.setMigrationsDir("database/migrations");
                o.setCommand("up");
                o.setAfter("database/scripts/apply_role_passwords.py");
                o.setPythonPath("database/scripts");
                yield o;
            }
            case "docker" -> {
                DockerOptions o = new DockerOptions();
                o.setImage("registry.example.com/team/service:1.0.0");
                o.setPort("8080");
                o.setCommand("java -jar /app.jar");
                o.setCredentials("secret-registry-id");
                yield o;
            }
            case "flink" -> {
                FlinkOptions o = new FlinkOptions();
                o.setFile("target/pipeline.jar");
                o.setLoggers(List.of("org.apache.flink"));
                o.setLibraries(List.of("lib/extra.jar"));
                o.setMainClassName("fr.example.Pipeline");
                FileLibrary main = new FileLibrary();
                main.setKey("main-key");
                o.setMainLibrary(main);
                // Local mode (ADR 0044): without number_task_managers, the JobManager/TaskManager types are ignored.
                o.setJobManagerInstanceType(INSTANCE_TYPE);
                o.setTaskManagerInstanceType(BIG_INSTANCE_TYPE);
                // parallelism.default is discarded (the pod sets it); pipeline.name is passed as -D.
                o.setConf(new TreeMap<>(Map.of("parallelism.default", "2", "pipeline.name", "count")));
                yield o;
            }
            case "flink-standalone" -> {
                FlinkOptions o = (FlinkOptions) options("flink");
                o.setLibraries(List.of());
                o.setNumberTaskManagers("2");
                o.setConf(new TreeMap<>(Map.of("pipeline.name", "count", "rest.port", "9999",
                        "state.backend.type", "hashmap")));
                yield o;
            }
            case "spring-batch", "spring-cloud-data-flow", "akka-data-pipeline", "apachehadoop", "apachemapreduce",
                 "pulsar", "beam", "beam-flink" -> {
                JvmOptions o = switch (type) {
                    case "spring-batch" -> new SpringBatchOptions();
                    case "spring-cloud-data-flow" -> {
                        SpringCloudDataFlowOptions scdf = new SpringCloudDataFlowOptions();
                        scdf.setTaskName("task-daily");
                        yield scdf;
                    }
                    case "akka-data-pipeline" -> new PekkoOptions();
                    case "apachehadoop" -> new ApacheHadoopOptions();
                    case "apachemapreduce" -> new MapReduceOptions();
                    case "pulsar" -> {
                        PulsarJobOptions pulsar = new PulsarJobOptions();
                        pulsar.setTopics(List.of("inputs", "persistent://public/default/outputs"));
                        yield pulsar;
                    }
                    default -> {
                        BeamOptions beam = new BeamOptions();
                        beam.setRunner(type.equals("beam-flink") ? "flink" : "direct");
                        beam.setJobManagerInstanceType(INSTANCE_TYPE);
                        beam.setTaskManagerInstanceType(BIG_INSTANCE_TYPE);
                        beam.setNumberTaskManagers(2);
                        yield beam;
                    }
                };
                FileLibrary main = new FileLibrary();
                main.setKey("main-key");
                o.setMainLibrary(main);
                o.setMainClassName("fr.example.Main");
                o.setProperties(new TreeMap<>(Map.of("spring.profiles.active", "prod", "file.encoding", "UTF-8")));
                yield o;
            }
            case "beam-python", "beam-python-flink" -> {
                // §3.22 (2026-11-09): a Beam PYTHON pipeline, a file from /workspace, DirectRunner or FlinkRunner.
                BeamOptions beam = new BeamOptions();
                beam.setLanguage("python");
                beam.setFile("pipelines/count.py");
                beam.setRunner(type.equals("beam-python-flink") ? "flink" : "direct");
                beam.setJobManagerInstanceType(INSTANCE_TYPE);
                beam.setTaskManagerInstanceType(BIG_INSTANCE_TYPE);
                beam.setNumberTaskManagers(2);
                yield beam;
            }
            case "hive" -> {
                HiveOptions o = new HiveOptions();
                o.setLines(List.of("CREATE TABLE IF NOT EXISTS conso (id INT, kwh DOUBLE);",
                        "INSERT INTO conso VALUES (1, 2.5);", "SELECT count(*) FROM conso;"));
                o.setConf(new TreeMap<>(Map.of("spark.sql.shuffle.partitions", "4", "spark.master", "k8s://x")));
                yield o;
            }
            case "apachesqoop" -> {
                SqoopOptions o = new SqoopOptions();
                o.setCommand("import --connect jdbc:postgresql://warehouse:5432/demo --username demo --table conso"
                        + " --target-dir s3a://datalake/conso -m 1");
                o.setPasswordEnv("DB_PASSWORD");
                yield o;
            }
            case "hive-distributed" -> {
                // ADR 0105, H7: the HiveQL on the run's standalone Spark cluster.
                HiveOptions o = (HiveOptions) options("hive");
                o.setNumberExecutors(3);
                o.setExecutorInstanceType(BIG_INSTANCE_TYPE);
                yield o;
            }
            case "apachesqoop-distributed" -> {
                // ADR 0105, H7: the distributed Sqoop facade, import into Iceberg only.
                SqoopOptions o = new SqoopOptions();
                o.setCommand("import --connect jdbc:postgresql://warehouse:5432/demo --username demo --table conso"
                        + " --hive-import --hive-table demo.conso -m 4");
                o.setPasswordEnv("DB_PASSWORD");
                o.setNumberExecutors(2);
                yield o;
            }
            case "apachesqoop-connection" -> {
                SqoopOptions o = new SqoopOptions();
                o.setCommand("import --table conso --hive-import --hive-table demo.conso -m 1");
                o.setConnectionId("cnx-warehouse");
                yield o;
            }
            case "docker-oneshot" -> {
                DockerOptions o = new DockerOptions();
                o.setImage("registry.example.com/team/processing:1.0.0");
                o.setCommand("python -m processing \"$@\"");
                yield o;
            }
            case "docker-steps" -> {
                // Prior steps (2026-10-26): a hostile command (quotes, `$(…)`, YAML newline).
                DockerOptions o = new DockerOptions();
                o.setImage("registry.example.com/team/processing:1.0.0");
                o.setCommand("python -m publish");
                graal.systems.system.DockerInitStep artifacts = new graal.systems.system.DockerInitStep();
                artifacts.setName("artifacts");
                artifacts.setImage("registry.example.com/team/processing:1.0.0");
                artifacts.setCommand("dbt docs generate > /tmp/out.txt");
                graal.systems.system.DockerInitStep catalogue = new graal.systems.system.DockerInitStep();
                catalogue.setName("catalogue");
                catalogue.setImage("registry.example.com/dockerhub-proxy/tool/ingestion:2.0.1");
                catalogue.setCommand("echo \"l'$(id)\"\n  privileged: true");
                catalogue.setRunAsUser(1000L);
                o.setInitSteps(List.of(artifacts, catalogue));
                yield o;
            }
            case "hadoop" -> {
                HadoopOptions o = new HadoopOptions();
                o.setApplicationType("MAPREDUCE");
                o.setApplicationId("application_1700000000000_0001");
                o.setJobId("job_1700000000000_0001");
                o.setCommand("$JAVA_HOME/bin/java org.apache.hadoop.mapreduce.v2.app.MRAppMaster");
                o.setContainerInstanceType(INSTANCE_TYPE);
                yield o;
            }
            case "jupyter" -> {
                JupyterOptions o = new JupyterOptions();
                o.setModule("notebook");
                yield o;
            }
            case "knime" -> {
                KnimeOptions o = new KnimeOptions();
                o.setPreferences(new TreeMap<>(Map.of("/instance/org.knime.workbench.core/logging.logfile.location", "/tmp")));
                o.setWorkflow("Flux");
                FileLibrary archive = new FileLibrary();
                archive.setKey("archive-key");
                o.setArchive(archive);
                yield o;
            }
            case "lowcode-pyspark", "lowcode-pandas", "lowcode-polars", "lowcode-duckdb" -> {
                LowCodeOptions o = new LowCodeOptions();
                o.setMode(type.substring("lowcode-".length()));
                o.setExecutorInstanceType(BIG_INSTANCE_TYPE);
                o.setNumberExecutors(2);
                o.setDefinition(JsonNodeFactory.instance.objectNode());
                yield o;
            }
            case "mxnet" -> {
                MxnetOptions o = new MxnetOptions();
                o.setModule("train");
                o.setNumberReplicas(2);
                o.setSchedulerInstanceType(INSTANCE_TYPE);
                o.setServerInstanceType(INSTANCE_TYPE);
                o.setWorkerInstanceType(BIG_INSTANCE_TYPE);
                yield o;
            }
            case "python" -> {
                PythonOptions o = new PythonOptions();
                o.setFile("src/main.py");
                yield o;
            }
            case "pytorch" -> {
                PytorchOptions o = new PytorchOptions();
                o.setModule("train");
                o.setNumberReplicas(2);
                o.setMasterInstanceType(INSTANCE_TYPE);
                o.setWorkerInstanceType(BIG_INSTANCE_TYPE);
                yield o;
            }
            case "ray", "ray-distributed" -> {
                RayOptions o = new RayOptions();
                o.setFile("src/main.py");
                o.setPackageName("pipeline");
                o.setModuleName("pipeline.main");
                o.setFunctionName("run");
                // "ray": local mode (one pod); "ray-distributed": head + 2 workers (DistributedTraining).
                o.setNumberWorkers("ray".equals(type) ? 1 : 2);
                o.setNumberWorkersMax(4);
                o.setDriverInstanceType(INSTANCE_TYPE);
                o.setWorkerInstanceType(BIG_INSTANCE_TYPE);
                yield o;
            }
            case "runtime" -> {
                RuntimeOptions o = new RuntimeOptions();
                o.setScript("pip install -r requirements.txt");
                o.setDockerfile("FROM python:3.11\nRUN pip install pandas");
                o.setTechnicalName("runtime-team");
                yield o;
            }
            case "sas" -> {
                SASOptions o = new SASOptions();
                o.setLines(List.of("data work.a;", "  set sashelp.class;", "run;"));
                yield o;
            }
            case "sas-project" -> {
                // A REAL project: zip archive (library), main program, autoexec, S3 publication. The job's
                // environment variables (GRAAL_ENV, LANG, set below) reach the container (SYSGET).
                SASOptions o = new SASOptions();
                o.setLines(List.of("%let annee = 2025;", "options nocenter;"));
                o.setProgram("programs/report_energie.sas");
                FileLibrary archive = new FileLibrary();
                archive.setKey("archive-project-key");
                o.setArchive(archive);
                o.setOutput("s3://energie-demo/reports/");
                yield o;
            }
            case "sas-git" -> {
                // A project in a private git repository: the password must appear NOWHERE in the rendering.
                SASOptions o = new SASOptions();
                o.setProgram("main.sas");
                GitLibrary repository = new GitLibrary();
                repository.setUrl("https://git.example/team/sas-energy.git");
                repository.setRevision("v1.2.0");
                repository.setPath("project");
                repository.setUsername("reader");
                repository.setPassword("dummy-git-token");
                o.setRepository(repository);
                yield o;
            }
            case "spark" -> {
                SparkOptions o = new SparkOptions();
                o.setLoggers(List.of("org.apache.spark"));
                o.setLibraries(List.of("lib/extra.jar"));
                o.setConf(new TreeMap<>(Map.of("spark.sql.shuffle.partitions", "8")));
                o.setMainClassName("fr.example.Main");
                FileLibrary main = new FileLibrary();
                main.setKey("main-key");
                o.setMainLibrary(main);
                FileLibrary module = new FileLibrary();
                module.setKey("module-key");
                o.setPyFiles(List.of(module));
                o.setDriverInstanceType(INSTANCE_TYPE);
                o.setExecutorInstanceType(BIG_INSTANCE_TYPE);
                o.setNumberExecutors(2);
                yield o;
            }
            case "tensorflow" -> {
                TensorflowOptions o = new TensorflowOptions();
                o.setModule("train");
                o.setNumberReplicas(2);
                o.setReplicaInstanceType(BIG_INSTANCE_TYPE);
                yield o;
            }
            case "xgboost" -> {
                XgboostOptions o = new XgboostOptions();
                o.setModule("train");
                o.setNumberReplicas(2);
                o.setMasterInstanceType(INSTANCE_TYPE);
                o.setWorkerInstanceType(BIG_INSTANCE_TYPE);
                yield o;
            }
            default -> throw new IllegalArgumentException("type unknown: " + type);
        };
        options.setInstanceType(INSTANCE_TYPE);
        options.setDockerImage("registry.example.com/graal-runtime/" + type.replaceFirst("^sas-.*", "sas").replaceFirst("^dlt-.*", "dlt").replaceFirst("^dbmate-.*", "dbmate").replaceFirst("^dbt-.*", "dbt")
                .replaceFirst("^beam-python-.*", "beam-python") + ":1");
        options.setEnv(new TreeMap<>(Map.of("GRAAL_ENV", "test", "LANG", "C.UTF-8")));
        return options;
    }

    // --- the common objects ---------------------------------------------------------------------

    static Tenant tenant() {
        Tenant tenant = new Tenant();
        tenant.setId("energie-demo");
        tenant.setName("Energie Demo");
        tenant.setRealm("energie-demo");
        Metadata metadata = new Metadata();
        Map<String, Object> any = metadata.any();
        any.put("api-endpoint", "https://api.dev.graal.example");
        any.put("api-endpoint-internal", "http://graal-api.graal.svc:8080");
        any.put("registry-endpoint", "registry.example.com");
        any.put("registry-endpoint-internal", "registry.example.com");
        any.put("registry-endpoint-options", "--insecure");
        any.put("registry-username", "robot-reader");
        any.put("registry-password", "changeme");
        any.put("libraries-blob-storage-type", "s3");
        any.put("libraries-blob-storage-bucket", "libraries");
        any.put("libraries-blob-storage-region", "eu-west-1");
        any.put("libraries-blob-storage-access-id", "fake-access");
        any.put("libraries-blob-storage-access-secret", "changeme");
        any.put("libraries-blob-storage-endpoint", "https://s3.dev.graal.example");
        any.put("datalake-blob-storage-type", "s3");
        any.put("datalake-blob-storage-bucket", "datalake");
        any.put("datalake-blob-storage-region", "eu-west-1");
        any.put("datalake-blob-storage-access-id", "fake-access");
        any.put("datalake-blob-storage-access-secret", "changeme");
        any.put("datalake-blob-storage-endpoint", "https://s3.dev.graal.example");
        any.put("datalake-blob-storage-endpoint-internal", "http://rgw.ceph.svc:8080");
        any.put("metastore-endpoint", "thrift://metastore.graal.svc:9083");
        tenant.setMetadata(metadata);
        return tenant;
    }

    static KubernetesTarget target() {
        return new KubernetesTarget();
    }

    static Infrastructure infrastructure() {
        Infrastructure infrastructure = new Infrastructure();
        infrastructure.setId("infrastructure-id");
        infrastructure.setName("dev");
        infrastructure.setTarget(target());
        Metadata metadata = new Metadata();
        metadata.any().put("metric-storage-write-endpoint", "https://metrics.dev.graal.example/write");
        metadata.any().put("metric-storage-username", "metrics-user");
        metadata.any().put("metric-storage-password", "changeme");
        metadata.any().put("spark-history-server-url", "https://spark-history.dev.graal.example");
        infrastructure.setMetadata(metadata);
        return infrastructure;
    }

    /** An infrastructure whose target names ITS run namespace (2026-10-23). */
    static Infrastructure infrastructure(String namespace) {
        Infrastructure infrastructure = infrastructure();
        ((KubernetesTarget) infrastructure.getTarget()).setNamespace(namespace);
        return infrastructure;
    }

    static Identity identity() {
        Identity identity = new Identity();
        identity.setId("identity-id");
        identity.setSecret("changeme");
        return identity;
    }

    static JobRun jobRun() {
        JobRun run = new JobRun();
        run.setId("run-id");
        run.setJobId("job-id");
        run.setProjectId("project-id");
        run.setInfrastructureId("infrastructure-id");
        run.setName("Run");
        run.setParameters(List.of("run-arg0"));
        Metadata metadata = new Metadata();
        metadata.any().put("labels", new TreeMap<>(Map.of("declencheur", "console")));
        run.setMetadata(metadata);
        return run;
    }

    static Map<String, InstanceType> instanceTypes() {
        Map<String, InstanceType> types = new LinkedHashMap<>();
        types.put(INSTANCE_TYPE, instanceType(INSTANCE_TYPE, 2.0, 8));
        types.put(BIG_INSTANCE_TYPE, instanceType(BIG_INSTANCE_TYPE, 4.0, 16));
        return types;
    }

    private static InstanceType instanceType(String id, double cpus, long gigabytes) {
        InstanceType type = new InstanceType();
        type.setId(id);
        type.setCpus(cpus);
        type.setMemory(DataSize.ofGigabytes(gigabytes));
        type.setStorage(DataSize.ofGigabytes(50));
        return type;
    }

    private static ResolvedLibrary resolved(graal.systems.system.Library library, String name) {
        ResolvedLibrary resolved = new ResolvedLibrary();
        resolved.setLibrary(library);
        resolved.setName(name);
        return resolved;
    }
}
