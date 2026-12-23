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
import graal.systems.system.BashOptions;
import graal.systems.system.BeamOptions;
import graal.systems.system.HiveOptions;
import graal.systems.system.JvmOptions;
import graal.systems.system.MapReduceOptions;
import graal.systems.system.PulsarJobOptions;
import graal.systems.system.SqoopOptions;
import graal.systems.system.DaskOptions;
import graal.systems.system.DatabaseMigrationOptions;
import graal.systems.system.DbtOptions;
import graal.systems.system.DockerOptions;
import graal.systems.system.FlinkOptions;
import graal.systems.system.ImageRegistryAllowlist;
import graal.systems.system.Job;
import graal.systems.system.LowCodeOptions;
import graal.systems.system.Options;
import graal.systems.system.SASOptions;
import graal.systems.system.PythonOptions;
import graal.systems.system.RayOptions;
import graal.systems.system.RuntimeOptions;
import graal.systems.system.SparkOptions;
import graal.systems.core.FeatureDisabledException;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.env.Environment;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.stereotype.Component;

import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * The <em>job type → runtime image</em> table, and the only door through which an image enters
 * a scheduler template.
 *
 * <h2>Why this class exists</h2>
 * <p>Before it, images were <strong>hard-coded</strong> in {@code KubernetesJobSchedulerAdapter}
 * ({@code graalsystems/python:3.9-release-2}, {@code graalsystems/spark:python-3.3.1-release-2}…,
 * each followed by a {@code // TODO}) and in the templates ({@code dwdraju/alpine-curl-jq:latest},
 * {@code bitnami/kubectl:1.24.3-debian-11-r9}, {@code amazon/aws-cli:2.7.32}). All on Docker Hub,
 * all doomed to disappear ({@code docs/relaunch-plan.md}), and none admissible on the paved road
 * (Kyverno {@code only-harbor-images}). A real run had never happened: nothing had noticed.</p>
 *
 * <h2>The contract</h2>
 * <ul>
 *   <li>an image is read from {@code graal.runtime.images.<name>} ({@code GRAAL_RUNTIME_IMAGE_<NAME>},
 *       {@code backend/app/src/main/resources/application.yml}), <strong>with no default</strong> (DP-1,
 *       2026-11-12: before, an operator's registry). The chart emits them
 *       ({@code api.runtimeImages}, relative to {@code global.imageRegistry}), and the drift check
 *       {@code deploy/check-env-contract.py} guarantees that both sides use the same name;</li>
 *   <li>an <strong>explicit</strong> {@code docker_image} in the job wins, <strong>if it comes from an
 *       allowed registry</strong> ({@code graal.runtime.allowed-registries}, EMPTY by default: none;
 *       the chart sets {@code <global.imageRegistry>/}, R0.5 of the review of 2026-09-28); otherwise 400
 *       {@code IMAGE_REGISTRY_NOT_ALLOWED}. The cluster's admission remains a second safety net;</li>
 *   <li>a type without a configured image answers <strong>501 {@code feature_disabled}</strong>
 *       ({@code runtime-image/<name>}), rule 2 of {@code CLAUDE.md} — never a pull from Docker Hub
 *       by default.</li>
 * </ul>
 *
 * <p>On k3d, the same Harbor names are imported into containerd ({@code k3d image import}, pull
 * policy {@code IfNotPresent}): the local rendering therefore targets exactly the {@code dev} images.</p>
 */
@Slf4j
@Component
public class RuntimeImageResolver implements graal.systems.system.adapter.RuntimeImageAdapter {

    public static final String PREFIX = "graal.runtime.images.";

    public static final String PYTHON = "python";
    public static final String SPARK = "spark";
    public static final String BASH = "bash";
    public static final String TOOLBOX = "toolbox";
    public static final String LOWCODE = "lowcode";
    public static final String FLINK = "flink";
    public static final String RAY = "ray";
    public static final String DASK = "dask";
    public static final String DBT = "dbt";
    public static final String LIQUIBASE = "liquibase";
    public static final String DOCKER = "docker";
    /** Lot L04 (2026-10-10): generic JRE (Spring Batch, Spring Cloud Data Flow, Pekko). */
    public static final String JVM = "jvm";
    /** Driver Beam Java (DirectRunner, FlinkRunner). */
    public static final String BEAM_JAVA = "beam-java";
    /**
     * Python Beam: the {@code beam} low-code (DirectRunner) and the driver of a {@code beam} job with
     * {@code language: python} (DirectRunner, or FlinkRunner with the preloaded job server, §3.22).
     */
    public static final String BEAM_PYTHON = "beam-python";
    /**
     * The Flink TaskManagers of a Python {@code beam} job on FlinkRunner (§3.22, 2026-11-09): the
     * {@code runtime-images/flink-beam} image (= {@code flink} + Python + apache-beam + {@code boot}, SDK harness
     * in PROCESS mode). The JobManager stays on {@code flink}. Empty = 501 {@code runtime-image/flink-beam}.
     */
    public static final String FLINK_BEAM = "flink-beam";
    /**
     * Low-code {@code polars} and {@code duckdb} (2026-10-27): {@code runtime-images/polars-duckdb}, polars,
     * duckdb and the httpfs extension preinstalled. Empty = 501 {@code runtime-image/polars-duckdb}.
     */
    public static final String POLARS_DUCKDB = "polars-duckdb";
    /** {@code hadoop jar} local (apachehadoop, apachemapreduce). */
    public static final String HADOOP = "hadoop";
    /** Pulsar standalone in the run's pod, and the MANAGED Pulsar stream (a standalone Deployment). */
    public static final String PULSAR = "pulsar";
    /** The MANAGED Kafka stream: one KRaft node (broker + controller), without ZooKeeper. */
    public static final String KAFKA = "kafka";
    /** Notebook job (ADR 0042 §4): the platform's jupyter image (nbclient, nbconvert, mlflow). */
    public static final String NOTEBOOK = "notebook";
    /** The GPU variant of a type: {@code graal.runtime.images.<type>-gpu}. */
    public static final String GPU_SUFFIX = "-gpu";
    /** graal-sas (ADR 0052): published subset of the SAS language, without a SAS license. */
    public static final String SAS = "sas";
    /** ADR 0105, lot H6: the assessment of a Hadoop estate (platform image). */
    public static final String HADOOP_ASSESS = "hadoop-assess";
    /** ADR 0110: the dlt type pulled from git (platform image runtime-images/dlt, which also carries git). */
    public static final String DLT = "dlt";
    /** ADR 0118: the dbmate type (SQL migrations pulled from git, platform image runtime-images/dbmate). */
    public static final String DBMATE = "dbmate";
    /** Workspaces whose image comes from {@code graal.runtime.images.<type>} (D1, v1). */
    public static final String VSCODE = "vscode";
    public static final String JUPYTER = "jupyter";
    public static final String RSTUDIO = "rstudio";
    /** The kernel of an interactive session (ADR 0042 §5): graal_kernel_server.py in the jupyter image. */
    public static final String KERNEL = "kernel";
    /**
     * The tenant's image build tool (ADR 0097): {@code runtime-images/image-builder} (toolbox +
     * crane). Without a key: 501 {@code runtime-image/image-builder}.
     */
    public static final String IMAGE_BUILDER = "image-builder";
    /**
     * Visualization and notebook workspaces reworked on the model of ADR 0028 (2026-10-19): one
     * Harbor container, port 8080, and a tool that admits ONLY the relay (derived ID).
     */
    public static final String GRAFANA = "grafana";
    public static final String SUPERSET = "superset";
    public static final String METABASE = "metabase";
    public static final String ZEPPELIN = "zeppelin";
    public static final java.util.Set<String> MANAGED_WORKSPACES = java.util.Set.of(VSCODE, JUPYTER, RSTUDIO, KERNEL,
            GRAFANA, SUPERSET, METABASE, ZEPPELIN);

    private final Environment environment;

    @Autowired
    public RuntimeImageResolver(Environment environment) {
        this.environment = environment;
    }

    /** A resolver on a fixed table, without Spring (tests, manual construction). */
    public static RuntimeImageResolver of(Map<String, String> images) {
        Map<String, Object> source = new HashMap<>();
        images.forEach((name, image) -> source.put(PREFIX + name, image));
        StandardEnvironment environment = new StandardEnvironment();
        environment.getPropertySources().addFirst(new MapPropertySource("runtime-images", source));
        return new RuntimeImageResolver(environment);
    }

    /**
     * A resolver with NO image at all (DP-1, 2026-11-12): the default of an adapter built by hand.
     * There is no default table any more — it named an operator's registry; every type answers
     * 501 {@code runtime-image/<name>} as long as the installation does not set its images.
     */
    public static RuntimeImageResolver empty() {
        return of(Map.of());
    }

    @Override
    public Optional<String> image(String name) {
        return find(name);
    }

    /** The image configured for a logical name; empty if none is. */
    public Optional<String> find(String name) {
        String value = this.environment.getProperty(PREFIX + name);
        return StringUtils.isBlank(value) ? Optional.empty() : Optional.of(value.trim());
    }

    /**
     * The image configured for a logical name, or 501 {@code feature_disabled}.
     *
     * @throws FeatureDisabledException {@code runtime-image/<name>} — this is what the REST
     *                                  caller sees, with the name of the key to set.
     */
    public String require(String name) {
        return find(name).orElseThrow(() -> {
            log.warn("No runtime image for '{}': set {}{} (GRAAL_RUNTIME_IMAGE_{})",
                    name, PREFIX, name, name.toUpperCase(Locale.ROOT).replace('-', '_'));
            return new FeatureDisabledException("runtime-image/" + name);
        });
    }

    /** The image of the init containers (download of files, secrets, libraries). */
    public String toolbox() {
        return require(TOOLBOX);
    }

    /**
     * The image of the main container of a job: the explicit {@code docker_image} if there is one (the
     * user's, as is), otherwise the type's — and, for a {@code gpu} job, that of the
     * {@code <type>-gpu} key ({@code tensorflow-gpu}, {@code pytorch-gpu}, {@code xgboost-gpu}; F4.3,
     * lot L05). Before: the {@code -gpu} suffix glued to the REFERENCE of the CPU image, that is a tag that
     * does not exist ({@code python-ml:<sha>-gpu}) — the pod stayed in {@code ImagePullBackOff}. A
     * GPU variant that is not configured answers 501 {@code runtime-image/<type>-gpu}: the CUDA images are
     * under NVIDIA license and are not published.
     */
    @Override
    public String resolve(Job job) {
        Options options = job.getOptions();
        if (options == null) {
            throw new IllegalArgumentException("Job " + job.getId() + " has no options");
        }
        // Runtime image build (ADR 0097, 2026-10-27; the kaniko path of debt 53 stays removed):
        // the main container is ALWAYS the platform's tool (crane, `image-builder`), never a
        // docker_image carried by the job — 501 runtime-image/image-builder if it is not configured.
        if (options instanceof RuntimeOptions) {
            return require(IMAGE_BUILDER);
        }
        // docker_image and, for a docker job, options.image: grammar + allowed registry.
        ImageRegistryAllowlist.checkJob(job, allowedRegistries());
        // A docker job runs ITS image (options.image), checked above against the allowed
        // registries: there is no "docker" runtime image to configure.
        if (StringUtils.isNotBlank(options.getDockerImage())) {
            return options.getDockerImage().trim();
        }
        if (options instanceof DockerOptions docker && StringUtils.isNotBlank(docker.getImage())) {
            return docker.getImage().trim();
        }
        // GPU variant (F4.3, lot L05): the key graal.runtime.images.<type>-gpu, 501 if it is empty.
        return require(options.isGpu() ? typeOf(options) + GPU_SUFFIX : typeOf(options));
    }

    /** The registry prefixes that an explicit {@code docker_image} must carry. */
    public java.util.List<String> allowedRegistries() {
        return ImageRegistryAllowlist.parse(
                this.environment.getProperty(ImageRegistryAllowlist.PROPERTY, ImageRegistryAllowlist.DEFAULT));
    }

    /** The logical name of an options type — that of the {@code graal.runtime.images.<name>} key. */
    public static String typeOf(Options options) {
        if (options instanceof PythonOptions) {
            return PYTHON;
        } else if (options instanceof SparkOptions) {
            return SPARK;
        } else if (options instanceof BashOptions) {
            return BASH;
        } else if (options instanceof LowCodeOptions) {
            return LOWCODE;
        } else if (options instanceof FlinkOptions) {
            return FLINK;
        } else if (options instanceof RayOptions) {
            return RAY;
        } else if (options instanceof DaskOptions) {
            return DASK;
        } else if (options instanceof DbtOptions) {
            return DBT;
        } else if (options instanceof DatabaseMigrationOptions) {
            return LIQUIBASE;
        } else if (options instanceof DockerOptions) {
            return DOCKER;
        } else if (options instanceof BeamOptions beam) {
            // §3.22: the Python driver runs in beam-python, the Java one in beam-java.
            return beam.usesPython() ? BEAM_PYTHON : BEAM_JAVA;
        } else if (options instanceof PulsarJobOptions) {
            return PULSAR;
        } else if (options instanceof ApacheHadoopOptions || options instanceof MapReduceOptions
                || options instanceof graal.systems.system.HdfsCopyOptions) {
            // hdfs-copy (ADR 0105, H3): `hadoop distcp` from the same image.
            return HADOOP;
        } else if (options instanceof HiveOptions || options instanceof SqoopOptions
                || options instanceof graal.systems.system.IcebergMigrationOptions
                || options instanceof graal.systems.system.CompareOptions) {
            // HiveQL through spark-sql, and the Sqoop facade through Spark JDBC (ADR 0045): the SAME image as Spark.
            return SPARK;
        } else if (options instanceof JvmOptions) {
            // spring-batch, spring-cloud-data-flow, akka-data-pipeline (Pekko).
            return JVM;
        } else if (options instanceof graal.systems.system.NotebookOptions) {
            return NOTEBOOK;
        } else if (options instanceof SASOptions) {
            return SAS;
        } else if (options instanceof graal.systems.system.KafkaMirrorOptions) {
            // ADR 0105, lot H10: MirrorMaker 2 from the image of the managed Kafka stream.
            return KAFKA;
        } else if (options instanceof graal.systems.system.HadoopAssessOptions) {
            // ADR 0105, lot H6: the platform image runtime-images/hadoop-assess.
            return HADOOP_ASSESS;
        } else if (options instanceof graal.systems.system.DltOptions) {
            // ADR 0110: the platform image runtime-images/dlt (no customer image).
            return DLT;
        } else if (options instanceof graal.systems.system.DbmateOptions) {
            // ADR 0118: the platform image runtime-images/dbmate (no customer image).
            return DBMATE;
        }
        // The other types (tensorflow, pytorch, knime, airflow…): their class
        // name, in lowercase, without the suffix. None has a configured image → 501.
        return options.getClass().getSimpleName().replace("Options", "").toLowerCase(Locale.ROOT);
    }
}
