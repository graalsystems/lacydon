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
 * La fabrique PARTAGEE des modeles FreeMarker de l'ordonnanceur Kubernetes.
 *
 * <p>Elle reconstruit, sans cluster ni base, le modele que {@link KubernetesJobSchedulerAdapter} passent aux gabarits : <strong>chaque cle</strong> que
 * {@code run()} pose, puis celles que {@code preRun()} et ses {@code pre<Type>()} ajoutent pour le
 * type du job, au moment ou le gabarit de deploiement est rendu. Les valeurs sont factices mais
 * realistes, et <strong>deterministes</strong> : aucune date, aucun aleatoire, des cartes ordonnees.</p>
 *
 * <p>Elle ne passe PAS par {@code KubernetesJobSchedulerAdapterTests} (rouge a 30/47) : elle ne
 * construit pas l'adaptateur, elle ne fait que le modele. Les cles que la production pose et que
 * cette fabrique reproduit sont citees methode par methode ; une cle qui manquerait ferait echouer
 * le rendu (FreeMarker est configure en {@code RETHROW}), pas passer un rendu partiel.</p>
 *
 * <p>Ce qu'elle ne reproduit PAS, et pourquoi :</p>
 * <ul>
 *   <li>{@code metadataServiceLocalIp} et {@code videoBrokerServiceLocalIp} : poses seulement pour
 *       un {@code Device} (lecture d'Endpoints du cluster) ;</li>
 *   <li>{@code runnerImagePullSecret} : la production ne le pose jamais, c'est une surcharge ;</li>
 *   <li>les gabarits de pod Spark et Flink : ils n'existent plus. Spark ({@link SparkLocalMode}, D1) et
 *       Flink ({@link LocalRuntimeMode}, ADR 0044) tournent en mode local, dans un seul pod.</li>
 * </ul>
 */
final class TemplateModels {

    static final String INSTANCE_TYPE = "Standard_General_G4_v1";
    static final String BIG_INSTANCE_TYPE = "Standard_General_G8_v1";
    static final String KEY = "runkey";
    /** L'image des runs low-code polars et duckdb, par digest comme le pose le chart (2026-10-27). */
    static final String POLARS_DUCKDB_IMAGE = "registry.example.com/graal-runtime/polars-duckdb:"
            + "0000000000000000000000000000000000000000@sha256:" + "0".repeat(64);

    private TemplateModels() {
    }

    // --- le modele de run() ---------------------------------------------------------------------

    /**
     * Le modele de {@code KubernetesJobSchedulerAdapter.run()} tel qu'il est au moment de rendre le
     * gabarit de deploiement : les cles de {@code run()} (l. « root.put »), {@code runnerServiceAccount}
     * ({@code prepareServiceAccount}), {@code initContainers} ({@code enrichWithInitContainers}, le job a une librairie
     * fichier), {@code apiserver} ({@code NetworkUtils.prepareNetworkPolicies}), {@code image}
     * (le {@code RuntimeImageResolver}, apres {@code preRun}) et {@code jobType}, pose par le MEME
     * code que la production ({@link TemplateTypes#withJobType}).
     */
    static Map<String, Object> run(Job job) {
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("tenant", tenant());
        root.put("target", target());
        root.put("infrastructureOrDevice", infrastructure());
        root.put("job", job);
        root.put("identity", identity());
        root.put("run", jobRun());
        // Ce que run() pose depuis R0.3 : les init-containers lisent l'identité dans ce Secret.
        root.put("runCredentialsSecret", "key-run-credentials");
        // Contre-revue du 2026-10-24 (C) : les clés du datalake d'un job hadoop arrivent par le Secret du run.
        root.put("datalakeS3Secret", true);
        // SEC-4 : l'infrastructure porte des identifiants de métriques, que run() range dans ce même Secret.
        if (!KubernetesJobSchedulerAdapter.metricsCredentials(infrastructure()).isEmpty()) {
            root.put("metricsCredentials", true);
        }
        root.put("authUrl", "http://keycloak.graal.svc.cluster.local:8080");
        root.put("namespace", "graal-run");
        root.put("platformIps", List.of("10.0.200.10", "10.0.200.11"));
        root.put("kubeConfig", Map.of("masterUrl", "https://10.43.0.1:443"));
        root.put("firewallRules", List.of());
        root.put("instanceTypes", instanceTypes());
        // Ni `ingressNamespace` ni `publicHost` : run() ne les pose plus depuis le 2026-11-26 (aucun Ingress d'un job
        // continu, ADR 0018) — un gabarit de run qui les lirait échouerait ici comme en production.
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
     * Les réglages de NetworkPolicy par run de la dev (politique de la plateforme hôte de référence :
     * RGW en 80/443 et VIP S3 en 7480), pour que le golden fige aussi le rendu des sorties par CIDR.
     */
    static final RunNetworkPolicies NETWORK_POLICIES = new RunNetworkPolicies(true, "kube-system", "graal", "8080",
            "10.0.40.1/32:80+443,10.0.40.10/32:7480", "app=graal-api");

    /** Le modèle de {@code network-policies-run.yaml.ftl} tel que {@link RunNetworkPolicies#render} le pose. */
    static Map<String, Object> networkPolicy(Map<String, Object> root, String ingressNamespace) {
        root.put("networkPolicy", NETWORK_POLICIES.model(RunNetworkPolicies.bootName(KEY), ingressNamespace));
        return root;
    }

    /**
     * Le modele de {@code run()} apres le {@code pre<Type>()} du type : les cles que chaque
     * {@code pre*} ajoute ({@code main_file}, {@code py_files}, {@code libraries}, {@code archive},
     * {@code dataWarehouse}, {@code driver}, {@code url}, {@code password}). Pour {@code lowcode}, le
     * job du modele est REMPLACE par sa traduction, comme dans {@code preLowCode}.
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
            // KubernetesJobSchedulerAdapter.preFlink : le cluster standalone du run, s'il y en a un.
            FlinkClusterSpec.of(flink).ifPresent(spec -> root.put(RunFlinkCluster.MODEL, RunFlinkCluster.model(
                    KEY, spec, instanceTypes(), flink.getConf(), String.valueOf(root.get("image")))));
            root.put("libraries", root.containsKey(RunFlinkCluster.MODEL) ? List.of() : List.of(resolved(new FileLibrary(), "lib/extra.jar")));
            // KubernetesJobSchedulerAdapter.createFlinkLocalResources : le MÊME calcul que la production.
            root.put("localRuntime", LocalRuntimeMode.model(options, instanceTypes()));
        } else if (options instanceof JvmOptions || options instanceof HiveOptions || options instanceof SqoopOptions
                || options instanceof graal.systems.system.HdfsCopyOptions || options instanceof graal.systems.system.IcebergMigrationOptions
                || options instanceof graal.systems.system.CompareOptions
                || options instanceof graal.systems.system.KafkaMirrorOptions) {
            // KubernetesJobSchedulerAdapter.preJvmFamily / createJvmFamilyResources : le MÊME calcul.
            if (options instanceof BeamOptions beam && beam.usesPython()) {
                // KubernetesJobSchedulerAdapter.createJvmFamilyResources : pas de jar, le pipeline est une bibliothèque.
                root.put("libraries", List.of(resolved(new FileLibrary(), "pipelines/comptage.py")));
            } else if (options instanceof JvmOptions jvm) {
                root.put("main_file", resolved(jvm.getMainLibrary(), "app/main.jar"));
                root.put("libraries", List.of(resolved(new FileLibrary(), "lib/extra.jar")));
            } else {
                root.put("libraries", List.of());
            }
            if (options instanceof BeamOptions beam) {
                // KubernetesJobSchedulerAdapter.preJvmFamily : TaskManagers flink-beam pour un pipeline Python.
                FlinkClusterSpec.of(beam).ifPresent(spec -> root.put(RunFlinkCluster.MODEL, beam.usesPython()
                        ? RunFlinkCluster.pythonModel(KEY, spec, instanceTypes(), "registry.example.com/graal-runtime/flink:1",
                                "registry.example.com/graal-runtime/flink-beam:1")
                        : RunFlinkCluster.model(KEY, spec, instanceTypes(), Map.of(), "registry.example.com/graal-runtime/flink:1")));
            }
            root.put(JvmRuntimeMode.MODEL, JvmRuntimeMode.model(KEY, options, instanceTypes()));
            if (options instanceof HiveOptions || options instanceof SqoopOptions) {
                // KubernetesJobSchedulerAdapter.prepareSparkDistributed (ADR 0105, H7) : le MÊME modèle, et le Secret du run.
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
                // KubernetesJobSchedulerAdapter.platformJobModel : le MÊME calcul (IcebergMigrationSources).
                graal.systems.system.DataConnection hms = new graal.systems.system.DataConnection();
                hms.setId("conn-hms");
                hms.setType(graal.systems.system.DataConnection.HIVE_METASTORE);
                hms.setHost("hms.corp.example");
                root.put(IcebergMigrationSources.MODEL, IcebergMigrationSources.build(migration, Map.of("conn-hms", hms), "project-id"));
            }
            if (options instanceof graal.systems.system.KafkaMirrorOptions mirror) {
                // KubernetesJobSchedulerAdapter.platformJobModel : le MÊME calcul (KafkaMirrorSources).
                root.put(KafkaMirrorSources.MODEL, KafkaMirrorSources.build(mirror, KafkaMirrorSourcesTest.externalSasl(),
                        KafkaMirrorSourcesTest.managed()));
            }
            if (options instanceof graal.systems.system.CompareOptions compare) {
                // KubernetesJobSchedulerAdapter.platformJobModel : le MÊME calcul (CompareSources).
                graal.systems.system.DataConnection hms = new graal.systems.system.DataConnection();
                hms.setId("conn-hms");
                hms.setType(graal.systems.system.DataConnection.HIVE_METASTORE);
                hms.setHost("hms.corp.example");
                root.put(CompareSources.MODEL, CompareSources.build(compare, Map.of("conn-hms", hms), "project-id"));
            }
            if (options instanceof graal.systems.system.HdfsCopyOptions copy) {
                // KubernetesJobSchedulerAdapter.platformJobModel : le MÊME calcul (HdfsCopySources), connexion kerbérisée.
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
            // KubernetesJobSchedulerAdapter.createLocalRuntimeResources : le MÊME calcul que la production.
            root.put("localRuntime", LocalRuntimeMode.model(options, instanceTypes()));
            if (options instanceof DbtOptions dbt && dbt.getRepository() != null) {
                // KubernetesJobSchedulerAdapter.preDbt (ADR 0118) : le dépôt est cloné par l'init-container de la plateforme.
                boolean password = graal.systems.system.GitRepositories.password(options).isPresent();
                if (password) {
                    root.putIfAbsent("runCredentialsSecret", KEY + "-run-credentials");
                }
                root.put(GitCloneModel.MODEL, GitCloneModel.model(dbt.getRepository(), password, gitImage()));
            }
        } else if (options instanceof graal.systems.system.DbmateOptions dbmate) {
            // KubernetesJobSchedulerAdapter.preDbmate (ADR 0118) : le MÊME modèle.
            boolean password = graal.systems.system.GitRepositories.password(options).isPresent();
            if (password) {
                root.putIfAbsent("runCredentialsSecret", KEY + "-run-credentials");
            }
            root.put(DbmateRunModel.MODEL, DbmateRunModel.model(dbmate));
            root.put(GitCloneModel.MODEL, GitCloneModel.model(dbmate.getRepository(), password, gitImage()));
            root.put("localRuntime", LocalRuntimeMode.model(options, instanceTypes()));
        } else if (options instanceof graal.systems.system.NotebookOptions notebook) {
            // KubernetesJobSchedulerAdapter.preNotebook : le MÊME modèle que la production.
            root.putAll(KubernetesJobSchedulerAdapter.notebookModel(notebook));
        } else if (graal.systems.system.DistributedTraining.isDistributed(options)) {
            // KubernetesJobSchedulerAdapter.createDistributedResources : le MÊME calcul (ADR 0048).
            root.put(DistributedTrainingMode.MODEL, DistributedTrainingMode.model(options, KEY, "graal-run", instanceTypes()));
        } else if (options instanceof graal.systems.system.DltOptions) {
            // KubernetesJobSchedulerAdapter.preDlt : le MÊME modèle ; le mot de passe git va au Secret du run.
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
            // KubernetesJobSchedulerAdapter.preSAS : le MÊME modèle (le mot de passe git, lui, va au Secret du run).
            List<ResolvedLibrary> libraries = sas.getArchive() == null ? List.of() : List.of(resolved(sas.getArchive(), "projet energie.zip"));
            root.put(SasRunModel.MODEL, SasRunModel.model(job, (JobRun) root.get("run"), libraries,
                    graal.systems.system.SasPrograms.gitPassword(sas).isPresent()));
        } else if (options instanceof KnimeOptions knime) {
            root.put("archive", resolved(knime.getArchive(), "workflow.knwf"));
            root.put("libraries", List.of());
        } else if (options instanceof DatabaseMigrationOptions) {
            DataWarehouse dataWarehouse = new DataWarehouse();
            dataWarehouse.setId("dwh-id");
            dataWarehouse.setName("entrepot");
            dataWarehouse.setType("postgresql");
            dataWarehouse.setUsername("graal");
            dataWarehouse.setPassword("secret-id");
            dataWarehouse.setOptions(new PostgreSQLOptions());
            root.put("dataWarehouse", dataWarehouse);
            root.put("driver", "org.postgresql.Driver");
            root.put("url", "jdbc:postgresql://entrepot.graal-run.svc:5432/graal");
            // Le mot de passe n'est plus dans le modèle : il part par le Secret du run (preDatabaseMigration).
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
        // KubernetesJobSchedulerAdapter.createSparkLocalResources : le MEME calcul que la production.
        root.put("sparkLocal", SparkLocalMode.model(spark, instanceTypes()));
        // Spark DISTRIBUÉ (numberExecutors >= 2, ADR 0047) : le MÊME modèle que preSpark, et le Secret du run.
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
     * {@code preLowCode} : le job est traduit (pyspark, pandas…) par la MÊME méthode que la production
     * ({@code lowCodeTranslation}) — son modèle ne porte plus la définition (fix/lowcode-definition,
     * 2026-09-29). Le DAG lit S3 : {@code run()} pose alors {@code lowcodeS3} et l'endpoint du bucket.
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
            // 2026-10-27 : même chemin que pandas, image polars-duckdb (KubernetesJobSchedulerAdapter).
            case "polars", "duckdb" -> {
                PythonOptions export = new PythonOptions();
                export.setDockerImage(POLARS_DUCKDB_IMAGE);
                export.setInstanceType(options.getInstanceType());
                export.setFile("src/code.py");
                translated.setOptions(export);
                root = run(original);
                root.put("job", translated);
            }
            default -> throw new IllegalArgumentException("mode low-code non couvert : " + options.getMode());
        }
        root.put("lowcodeImage", "registry.example.com/graal-runtime/lowcode:1");
        root.put("lowcodeS3", true);
        root.put("lowcodeS3Endpoint", "http://host.k3d.internal:8333");
        // Dette 34 : un connecteur SQL qui référence ${secret:4f2a9c1e-…} ; run() ne pose que le NOM.
        root.put("lowcodeSecrets", List.of("LOWCODE_SECRET_4F2A9C1E_0B7D_4E55_9A3F_7C2D1E8B6A40"));
        // run() resout l'image APRES preRun, donc sur le job traduit.
        root.put("image", TestRuntimeImages.resolver().resolve(translated));
        return root;
    }

    /**
     * Ce que {@code run()} ajoute pour un run Hadoop ou Sqoop qui nomme un {@code s3a://<bucket>} autorisé
     * ({@link HadoopS3Access}) : les clés vont au Secret du run (absentes du modèle), l'endpoint et la configuration
     * S3A au modèle — calculée par la MÊME méthode que la production.
     */
    static Map<String, Object> hadoopS3(Map<String, Object> root) {
        String endpoint = "http://10.0.40.10:7480";
        root.put("lowcodeS3", true);
        root.put("lowcodeS3Endpoint", endpoint);
        root.put(HadoopS3Access.MODEL, HadoopS3Access.properties(
                new LowCodeS3Credentials.Resolved("non-rendue", "non-rendue", endpoint, null, null)));
        return root;
    }

    /**
     * Ce que {@code run()} ajoute pour un job Sqoop à connexion ({@link SqoopConnections}) : l'URL et l'utilisateur au
     * modèle, le NOM de la variable du mot de passe dans {@code lowcodeSecrets} (sa valeur va au Secret du run).
     */
    static Map<String, Object> sqoopConnection(Map<String, Object> root) {
        root.put(SqoopConnections.MODEL, Map.of("url", "jdbc:postgresql://entrepot.example:5432/demo?connectTimeout=10&loginTimeout=30",
                "username", "lecteur", "passwordEnv", SqoopConnections.PASSWORD_ENV));
        root.put("lowcodeSecrets", List.of(SqoopConnections.PASSWORD_ENV));
        return root;
    }

    /** {@code getFile()} : le modele des fichiers servis au pod ({@code unseal.properties}, log4j). */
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
        second.setData("mot-de-passe-factice");
        root.put("secrets", List.of(first, second));
        return TemplateTypes.withJobType(root);
    }

    // --- les jobs, un par type ------------------------------------------------------------------

    /** Un job complet autour d'options : metadonnees (labels, affinite, tolerance), parametres. */
    static Job job(Options options) {
        Job job = new Job();
        job.setId("job-id");
        job.setProjectId("project-id");
        job.setBridgeId("bridge-id");
        job.setName("Job de test");
        job.setIdentityId("identity-id");
        job.setParameters(List.of("arg0", "arg1"));
        job.setTimeoutSeconds(7200L);
        job.setMaxRetries(2);
        Map<String, String> labels = new LinkedHashMap<>();
        labels.put("graal.systems/x-hadoop-job-id", "job_1700000000000_0001");
        job.setLabels(labels);
        Metadata metadata = new Metadata();
        metadata.any().put("labels", new TreeMap<>(Map.of("equipe", "data")));
        metadata.any().put("affinity", new TreeMap<>(Map.of("graal.systems/pool", "calcul")));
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

    /** L'image git de la plateforme (celle de dlt), comme {@code preDlt}. */
    static String gitImage() {
        return TestRuntimeImages.resolver().find(RuntimeImageResolver.DLT)
                .orElse("registry.example.com/graal-runtime/dlt:test");
    }

    /** Le mot de passe (factice) du dépôt git privé d'un job {@code dlt-git} : il ne doit apparaître dans AUCUN rendu. */
    static final String DLT_GIT_PASSWORD = "mot-de-passe-du-depot-qui-ne-doit-pas-sortir";

    /** Les options de chaque type, tous champs poses (ceux que les gabarits lisent au moins). */
    static Options options(String type) {
        Options options = switch (type) {
            case "airflow" -> {
                AirflowOptions o = new AirflowOptions();
                o.setDagId("dag_quotidien");
                yield o;
            }
            case "kafka-mirror" -> {
                graal.systems.system.KafkaMirrorOptions o = new graal.systems.system.KafkaMirrorOptions();
                o.setSourceStreamId("src");
                o.setTargetStreamId("dst");
                o.setTopics(List.of("ventes\\..*", "commandes"));
                o.setSourcePasswordEnv("KAFKA_SRC_PASSWORD");
                yield o;
            }
            case "compare" -> {
                graal.systems.system.CompareOptions o = new graal.systems.system.CompareOptions();
                o.setLeft("hive:ventes.commandes");
                o.setRight("graal:lac.commandes");
                o.setKeys(List.of("id"));
                o.setMetastoreConnectionId("conn-hms");
                o.setConnections(List.of("conn-hms"));
                yield o;
            }
            case "iceberg-migration" -> {
                graal.systems.system.IcebergMigrationOptions o = new graal.systems.system.IcebergMigrationOptions();
                o.setMetastoreConnectionId("conn-hms");
                o.setTables(List.of("ventes.commandes", "ventes.clients"));
                o.setConnections(List.of("conn-hms"));
                yield o;
            }
            case "hdfs-copy" -> {
                graal.systems.system.HdfsCopyOptions o = new graal.systems.system.HdfsCopyOptions();
                o.setHdfsConnectionId("conn-nn");
                o.setSources(List.of("/data/raw", "/user/hive/warehouse/ventes.db"));
                o.setTarget("s3a://lac-projet/hdfs");
                o.setConnections(List.of("conn-nn"));
                yield o;
            }
            case "dlt", "dlt-git" -> {
                // ADR 0110 : un pipeline dlt tiré d'un dépôt git ; « dlt-git » : dépôt PRIVÉ, le mot de passe ne doit
                // apparaître nulle part dans le rendu (il va au Secret du run, lu par le seul init-container).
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
                repository.setUrl("https://git.example/equipe/migrations.git");
                repository.setPath("changelogs");
                repository.setRevision("main");
                repository.setUsername("lecteur");
                repository.setPassword("jeton-factice");
                o.setRepository(repository);
                yield o;
            }
            case "notebook" -> {
                graal.systems.system.NotebookOptions o = new graal.systems.system.NotebookOptions();
                // Une valeur hostile : une apostrophe et un `$(…)`, qui ne doivent JAMAIS être interprétés.
                o.setSource("{\"cells\":[{\"cell_type\":\"code\",\"metadata\":{\"tags\":[\"parameters\"]},\"source\":\"x = 1 # l'$(id)\",\"outputs\":[],\"execution_count\":null}],\"metadata\":{},\"nbformat\":4,\"nbformat_minor\":5}");
                o.setParameters(new java.util.LinkedHashMap<>(Map.of("seuil", 0.5)));
                o.setExperiment("rapports'$(id)");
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
                // ADR 0118 : un projet dbt tiré d'un dépôt PRIVÉ ; project_dir et profile relatifs au dépôt.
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
                // ADR 0118 : dbmate up depuis un dépôt git, puis un script `after` ; « dbmate-git » : dépôt PRIVÉ.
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
                o.setImage("registry.example.com/equipe/service:1.0.0");
                o.setPort("8080");
                o.setCommand("java -jar /app.jar");
                o.setCredentials("secret-registre-id");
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
                // Mode local (ADR 0044) : sans number_task_managers, les types JobManager/TaskManager sont ignorés.
                o.setJobManagerInstanceType(INSTANCE_TYPE);
                o.setTaskManagerInstanceType(BIG_INSTANCE_TYPE);
                // parallelism.default est écartée (le pod la fixe) ; pipeline.name passe en -D.
                o.setConf(new TreeMap<>(Map.of("parallelism.default", "2", "pipeline.name", "comptage")));
                yield o;
            }
            case "flink-standalone" -> {
                FlinkOptions o = (FlinkOptions) options("flink");
                o.setLibraries(List.of());
                o.setNumberTaskManagers("2");
                o.setConf(new TreeMap<>(Map.of("pipeline.name", "comptage", "rest.port", "9999",
                        "state.backend.type", "hashmap")));
                yield o;
            }
            case "spring-batch", "spring-cloud-data-flow", "akka-data-pipeline", "apachehadoop", "apachemapreduce",
                 "pulsar", "beam", "beam-flink" -> {
                JvmOptions o = switch (type) {
                    case "spring-batch" -> new SpringBatchOptions();
                    case "spring-cloud-data-flow" -> {
                        SpringCloudDataFlowOptions scdf = new SpringCloudDataFlowOptions();
                        scdf.setTaskName("tache-quotidienne");
                        yield scdf;
                    }
                    case "akka-data-pipeline" -> new PekkoOptions();
                    case "apachehadoop" -> new ApacheHadoopOptions();
                    case "apachemapreduce" -> new MapReduceOptions();
                    case "pulsar" -> {
                        PulsarJobOptions pulsar = new PulsarJobOptions();
                        pulsar.setTopics(List.of("entrees", "persistent://public/default/sorties"));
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
                // §3.22 (2026-11-09) : un pipeline Beam PYTHON, fichier de /workspace, DirectRunner ou FlinkRunner.
                BeamOptions beam = new BeamOptions();
                beam.setLanguage("python");
                beam.setFile("pipelines/comptage.py");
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
                o.setCommand("import --connect jdbc:postgresql://entrepot:5432/demo --username demo --table conso"
                        + " --target-dir s3a://datalake/conso -m 1");
                o.setPasswordEnv("DB_PASSWORD");
                yield o;
            }
            case "hive-distribue" -> {
                // ADR 0105, H7 : le HiveQL sur le cluster Spark standalone du run.
                HiveOptions o = (HiveOptions) options("hive");
                o.setNumberExecutors(3);
                o.setExecutorInstanceType(BIG_INSTANCE_TYPE);
                yield o;
            }
            case "apachesqoop-distribue" -> {
                // ADR 0105, H7 : la façade Sqoop distribuée, import vers Iceberg seulement.
                SqoopOptions o = new SqoopOptions();
                o.setCommand("import --connect jdbc:postgresql://entrepot:5432/demo --username demo --table conso"
                        + " --hive-import --hive-table demo.conso -m 4");
                o.setPasswordEnv("DB_PASSWORD");
                o.setNumberExecutors(2);
                yield o;
            }
            case "apachesqoop-connexion" -> {
                SqoopOptions o = new SqoopOptions();
                o.setCommand("import --table conso --hive-import --hive-table demo.conso -m 1");
                o.setConnectionId("cnx-entrepot");
                yield o;
            }
            case "docker-oneshot" -> {
                DockerOptions o = new DockerOptions();
                o.setImage("registry.example.com/equipe/traitement:1.0.0");
                o.setCommand("python -m traitement \"$@\"");
                yield o;
            }
            case "docker-steps" -> {
                // Étapes préalables (2026-10-26) : une commande hostile (guillemets, `$(…)`, saut de ligne YAML).
                DockerOptions o = new DockerOptions();
                o.setImage("registry.example.com/equipe/traitement:1.0.0");
                o.setCommand("python -m publier");
                graal.systems.system.DockerInitStep artefacts = new graal.systems.system.DockerInitStep();
                artefacts.setName("artefacts");
                artefacts.setImage("registry.example.com/equipe/traitement:1.0.0");
                artefacts.setCommand("dbt docs generate > /tmp/out.txt");
                graal.systems.system.DockerInitStep catalogue = new graal.systems.system.DockerInitStep();
                catalogue.setName("catalogue");
                catalogue.setImage("registry.example.com/dockerhub-proxy/outil/ingestion:2.0.1");
                catalogue.setCommand("echo \"l'$(id)\"\n  privileged: true");
                catalogue.setRunAsUser(1000L);
                o.setInitSteps(List.of(artefacts, catalogue));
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
                // « ray » : mode local (un pod) ; « ray-distributed » : tête + 2 workers (DistributedTraining).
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
                o.setTechnicalName("runtime-equipe");
                yield o;
            }
            case "sas" -> {
                SASOptions o = new SASOptions();
                o.setLines(List.of("data work.a;", "  set sashelp.class;", "run;"));
                yield o;
            }
            case "sas-projet" -> {
                // Un VRAI projet : archive zip (bibliothèque), programme principal, autoexec, publication S3. Les
                // variables d'environnement du job (GRAAL_ENV, LANG, posées plus bas) arrivent au conteneur (SYSGET).
                SASOptions o = new SASOptions();
                o.setLines(List.of("%let annee = 2025;", "options nocenter;"));
                o.setProgram("programmes/rapport_energie.sas");
                FileLibrary archive = new FileLibrary();
                archive.setKey("archive-projet-key");
                o.setArchive(archive);
                o.setOutput("s3://energie-demo/rapports/");
                yield o;
            }
            case "sas-git" -> {
                // Un projet en dépôt git privé : le mot de passe ne doit apparaître NULLE PART dans le rendu.
                SASOptions o = new SASOptions();
                o.setProgram("main.sas");
                GitLibrary repository = new GitLibrary();
                repository.setUrl("https://git.example/equipe/sas-energie.git");
                repository.setRevision("v1.2.0");
                repository.setPath("projet");
                repository.setUsername("lecteur");
                repository.setPassword("jeton-git-factice");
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
            default -> throw new IllegalArgumentException("type inconnu : " + type);
        };
        options.setInstanceType(INSTANCE_TYPE);
        options.setDockerImage("registry.example.com/graal-runtime/" + type.replaceFirst("^sas-.*", "sas").replaceFirst("^dlt-.*", "dlt").replaceFirst("^dbmate-.*", "dbmate").replaceFirst("^dbt-.*", "dbt")
                .replaceFirst("^beam-python-.*", "beam-python") + ":1");
        options.setEnv(new TreeMap<>(Map.of("GRAAL_ENV", "test", "LANG", "C.UTF-8")));
        return options;
    }

    // --- les objets communs ---------------------------------------------------------------------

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
        any.put("registry-username", "robot-lecteur");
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
        metadata.any().put("metric-storage-username", "metriques");
        metadata.any().put("metric-storage-password", "changeme");
        metadata.any().put("spark-history-server-url", "https://spark-history.dev.graal.example");
        infrastructure.setMetadata(metadata);
        return infrastructure;
    }

    /** Une infrastructure dont la cible nomme SON namespace d'exécution (2026-10-23). */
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
