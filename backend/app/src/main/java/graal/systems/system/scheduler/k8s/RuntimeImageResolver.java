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
 * La table <em>type de job → image de runtime</em>, et la seule porte par laquelle une image entre
 * dans un gabarit du scheduler.
 *
 * <h2>Pourquoi cette classe existe</h2>
 * <p>Avant elle, les images étaient <strong>en dur</strong> dans {@code KubernetesJobSchedulerAdapter}
 * ({@code graalsystems/python:3.9-release-2}, {@code graalsystems/spark:python-3.3.1-release-2}…,
 * chacune suivie d'un {@code // TODO}) et dans les gabarits ({@code dwdraju/alpine-curl-jq:latest},
 * {@code bitnami/kubectl:1.24.3-debian-11-r9}, {@code amazon/aws-cli:2.7.32}). Toutes sur Docker Hub,
 * toutes vouées à disparaître ({@code docs/plan-relance.md}), et aucune admissible sur le paved road
 * (Kyverno {@code only-harbor-images}). Un run réel n'avait jamais tourné : rien ne l'avait vu.</p>
 *
 * <h2>Le contrat</h2>
 * <ul>
 *   <li>une image se lit dans {@code graal.runtime.images.<nom>} ({@code GRAAL_RUNTIME_IMAGE_<NOM>},
 *       {@code backend/app/src/main/resources/application.yml}), <strong>sans défaut</strong> (DP-1,
 *       2026-11-12 : avant, le registre d'un exploitant). C'est le chart qui les émet
 *       ({@code api.runtimeImages}, relatives à {@code global.imageRegistry}), et le contrôle de dérive
 *       {@code deploy/check-env-contract.py} qui garantit que les deux côtés parlent le même nom ;</li>
 *   <li>un {@code docker_image} <strong>explicite</strong> dans le job gagne, <strong>s'il vient d'un
 *       registre autorisé</strong> ({@code graal.runtime.allowed-registries}, VIDE par défaut : aucun ;
 *       le chart pose {@code <global.imageRegistry>/}, R0.5 de la revue du 2026-09-28) ; sinon 400
 *       {@code IMAGE_REGISTRY_NOT_ALLOWED}. L'admission du cluster reste un second filet ;</li>
 *   <li>un type sans image configurée répond <strong>501 {@code feature_disabled}</strong>
 *       ({@code runtime-image/<nom>}), règle 2 de {@code CLAUDE.md} — jamais un pull de Docker Hub
 *       par défaut.</li>
 * </ul>
 *
 * <p>Sur k3d, les mêmes noms Harbor sont importés dans containerd ({@code k3d image import}, pull
 * policy {@code IfNotPresent}) : le rendu local vise donc exactement les images de {@code dev}.</p>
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
    /** Lot L04 (2026-10-10) : JRE générique (Spring Batch, Spring Cloud Data Flow, Pekko). */
    public static final String JVM = "jvm";
    /** Pilote Beam Java (DirectRunner, FlinkRunner). */
    public static final String BEAM_JAVA = "beam-java";
    /**
     * Beam Python : le low-code {@code beam} (DirectRunner) et le pilote d'un job {@code beam} en
     * {@code language: python} (DirectRunner, ou FlinkRunner avec le serveur de jobs préchargé, §3.22).
     */
    public static final String BEAM_PYTHON = "beam-python";
    /**
     * Les TaskManagers Flink d'un job {@code beam} Python sur FlinkRunner (§3.22, 2026-11-09) : l'image
     * {@code runtime-images/flink-beam} (= {@code flink} + Python + apache-beam + {@code boot}, harnais SDK
     * en mode PROCESS). Le JobManager reste sur {@code flink}. Vide = 501 {@code runtime-image/flink-beam}.
     */
    public static final String FLINK_BEAM = "flink-beam";
    /**
     * Low-code {@code polars} et {@code duckdb} (2026-10-27) : {@code runtime-images/polars-duckdb}, polars,
     * duckdb et l'extension httpfs préinstallée. Vide = 501 {@code runtime-image/polars-duckdb}.
     */
    public static final String POLARS_DUCKDB = "polars-duckdb";
    /** {@code hadoop jar} local (apachehadoop, apachemapreduce). */
    public static final String HADOOP = "hadoop";
    /** Pulsar standalone dans le pod du run, et le flux Pulsar GÉRÉ (un Deployment standalone). */
    public static final String PULSAR = "pulsar";
    /** Le flux Kafka GÉRÉ : un nœud KRaft (broker + contrôleur), sans ZooKeeper. */
    public static final String KAFKA = "kafka";
    /** Job notebook (ADR 0042 §4) : l'image jupyter de la plateforme (nbclient, nbconvert, mlflow). */
    public static final String NOTEBOOK = "notebook";
    /** La variante GPU d'un type : {@code graal.runtime.images.<type>-gpu}. */
    public static final String GPU_SUFFIX = "-gpu";
    /** graal-sas (ADR 0052) : sous-ensemble publié du langage SAS, sans licence SAS. */
    public static final String SAS = "sas";
    /** ADR 0105, lot H6 : l'évaluation d'un parc Hadoop (image de la plateforme). */
    public static final String HADOOP_ASSESS = "hadoop-assess";
    /** ADR 0110 : le type dlt tiré de git (image de la plateforme runtime-images/dlt, qui porte aussi git). */
    public static final String DLT = "dlt";
    /** ADR 0118 : le type dbmate (migrations SQL tirées de git, image de la plateforme runtime-images/dbmate). */
    public static final String DBMATE = "dbmate";
    /** Espaces de travail dont l'image vient de {@code graal.runtime.images.<type>} (D1, v1). */
    public static final String VSCODE = "vscode";
    public static final String JUPYTER = "jupyter";
    public static final String RSTUDIO = "rstudio";
    /** Le noyau d'une session interactive (ADR 0042 §5) : graal_kernel_server.py dans l'image jupyter. */
    public static final String KERNEL = "kernel";
    /**
     * L'outil de construction d'image du locataire (ADR 0097) : {@code runtime-images/image-builder} (toolbox +
     * crane). Sans clé : 501 {@code runtime-image/image-builder}.
     */
    public static final String IMAGE_BUILDER = "image-builder";
    /**
     * Espaces de visualisation et de notebooks repris sur le modèle de l'ADR 0028 (2026-10-19) : un
     * conteneur Harbor, port 8080, et un outil qui n'admet QUE le relais (identifiant dérivé).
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

    /** Un résolveur sur une table fixe, sans Spring (tests, construction manuelle). */
    public static RuntimeImageResolver of(Map<String, String> images) {
        Map<String, Object> source = new HashMap<>();
        images.forEach((name, image) -> source.put(PREFIX + name, image));
        StandardEnvironment environment = new StandardEnvironment();
        environment.getPropertySources().addFirst(new MapPropertySource("runtime-images", source));
        return new RuntimeImageResolver(environment);
    }

    /**
     * Un résolveur sans AUCUNE image (DP-1, 2026-11-12) : le défaut d'un adaptateur construit à la main.
     * Il n'y a plus de table par défaut — elle nommait le registre d'un exploitant ; tout type répond
     * 501 {@code runtime-image/<nom>} tant que l'installation ne pose pas ses images.
     */
    public static RuntimeImageResolver empty() {
        return of(Map.of());
    }

    @Override
    public Optional<String> image(String name) {
        return find(name);
    }

    /** L'image configurée pour un nom logique ; vide si aucune ne l'est. */
    public Optional<String> find(String name) {
        String value = this.environment.getProperty(PREFIX + name);
        return StringUtils.isBlank(value) ? Optional.empty() : Optional.of(value.trim());
    }

    /**
     * L'image configurée pour un nom logique, ou 501 {@code feature_disabled}.
     *
     * @throws FeatureDisabledException {@code runtime-image/<nom>} — c'est ce que voit l'appelant
     *                                  REST, avec le nom de la clé à poser.
     */
    public String require(String name) {
        return find(name).orElseThrow(() -> {
            log.warn("Aucune image de runtime pour « {} » : poser {}{} (GRAAL_RUNTIME_IMAGE_{})",
                    name, PREFIX, name, name.toUpperCase(Locale.ROOT).replace('-', '_'));
            return new FeatureDisabledException("runtime-image/" + name);
        });
    }

    /** L'image des init-containers (téléchargement des fichiers, secrets, bibliothèques). */
    public String toolbox() {
        return require(TOOLBOX);
    }

    /**
     * L'image du conteneur principal d'un job : le {@code docker_image} explicite s'il y en a un (celle
     * de l'utilisateur, telle quelle), sinon celle du type — et, pour un job {@code gpu}, celle de la
     * clé {@code <type>-gpu} ({@code tensorflow-gpu}, {@code pytorch-gpu}, {@code xgboost-gpu} ; F4.3,
     * lot L05). Avant : le suffixe {@code -gpu} collé à la RÉFÉRENCE de l'image CPU, soit un tag qui
     * n'existe pas ({@code python-ml:<sha>-gpu}) — le pod restait en {@code ImagePullBackOff}. Une
     * variante GPU non configurée répond 501 {@code runtime-image/<type>-gpu} : les images CUDA sont
     * sous licence NVIDIA et ne sont pas publiées.
     */
    @Override
    public String resolve(Job job) {
        Options options = job.getOptions();
        if (options == null) {
            throw new IllegalArgumentException("Le job " + job.getId() + " n'a pas d'options");
        }
        // Construction d'image de runtime (ADR 0097, 2026-10-27 ; le chemin kaniko de la dette 53 reste retiré) :
        // le conteneur principal est TOUJOURS l'outil de la plateforme (crane, `image-builder`), jamais un
        // docker_image porté par le job — 501 runtime-image/image-builder s'il n'est pas configuré.
        if (options instanceof RuntimeOptions) {
            return require(IMAGE_BUILDER);
        }
        // docker_image et, pour un job docker, options.image : grammaire + registre autorisé.
        ImageRegistryAllowlist.checkJob(job, allowedRegistries());
        // Un job docker tourne SON image (options.image), vérifiée ci-dessus contre les registres
        // autorisés : il n'y a pas d'image de runtime « docker » à configurer.
        if (StringUtils.isNotBlank(options.getDockerImage())) {
            return options.getDockerImage().trim();
        }
        if (options instanceof DockerOptions docker && StringUtils.isNotBlank(docker.getImage())) {
            return docker.getImage().trim();
        }
        // Variante GPU (F4.3, lot L05) : la clé graal.runtime.images.<type>-gpu, 501 si elle est vide.
        return require(options.isGpu() ? typeOf(options) + GPU_SUFFIX : typeOf(options));
    }

    /** Les préfixes de registre qu'un {@code docker_image} explicite doit porter. */
    public java.util.List<String> allowedRegistries() {
        return ImageRegistryAllowlist.parse(
                this.environment.getProperty(ImageRegistryAllowlist.PROPERTY, ImageRegistryAllowlist.DEFAULT));
    }

    /** Le nom logique d'un type d'options — celui de la clé {@code graal.runtime.images.<nom>}. */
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
            // §3.22 : le pilote Python tourne dans beam-python, le Java dans beam-java.
            return beam.usesPython() ? BEAM_PYTHON : BEAM_JAVA;
        } else if (options instanceof PulsarJobOptions) {
            return PULSAR;
        } else if (options instanceof ApacheHadoopOptions || options instanceof MapReduceOptions
                || options instanceof graal.systems.system.HdfsCopyOptions) {
            // hdfs-copy (ADR 0105, H3) : `hadoop distcp` de la même image.
            return HADOOP;
        } else if (options instanceof HiveOptions || options instanceof SqoopOptions
                || options instanceof graal.systems.system.IcebergMigrationOptions
                || options instanceof graal.systems.system.CompareOptions) {
            // HiveQL par spark-sql, et la façade Sqoop par Spark JDBC (ADR 0045) : la MÊME image que Spark.
            return SPARK;
        } else if (options instanceof JvmOptions) {
            // spring-batch, spring-cloud-data-flow, akka-data-pipeline (Pekko).
            return JVM;
        } else if (options instanceof graal.systems.system.NotebookOptions) {
            return NOTEBOOK;
        } else if (options instanceof SASOptions) {
            return SAS;
        } else if (options instanceof graal.systems.system.KafkaMirrorOptions) {
            // ADR 0105, lot H10 : MirrorMaker 2 de l'image du flux Kafka géré.
            return KAFKA;
        } else if (options instanceof graal.systems.system.HadoopAssessOptions) {
            // ADR 0105, lot H6 : l'image de la plateforme runtime-images/hadoop-assess.
            return HADOOP_ASSESS;
        } else if (options instanceof graal.systems.system.DltOptions) {
            // ADR 0110 : l'image de la plateforme runtime-images/dlt (aucune image de client).
            return DLT;
        } else if (options instanceof graal.systems.system.DbmateOptions) {
            // ADR 0118 : l'image de la plateforme runtime-images/dbmate (aucune image de client).
            return DBMATE;
        }
        // Les autres types (tensorflow, pytorch, knime, airflow…) : leur nom de
        // classe, en minuscules, sans le suffixe. Aucun n'a d'image configurée → 501.
        return options.getClass().getSimpleName().replace("Options", "").toLowerCase(Locale.ROOT);
    }
}
