package graal.systems.system.scheduler.k8s;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.system.DaskOptions;
import graal.systems.system.DbtCommands;
import graal.systems.system.DbtOptions;
import graal.systems.system.FlinkOptions;
import graal.systems.system.InstanceType;
import graal.systems.system.Options;
import graal.systems.system.RayOptions;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * dbt, Dask, Ray et Flink en mode <strong>local</strong> : un seul pod, un seul conteneur, dimensionné par
 * {@code instanceType} (décision D1, vague v1.1 ; fiche {@code docs/design/orchestrateur-runs.md}
 * §3.6 à §3.8, « mode local »). Même principe que {@link SparkLocalMode} : aucun pod ne parle à
 * l'apiserver, ni ServiceAccount par job, ni CRD, ni cluster {@code KubeCluster} ou KubeRay
 * (ADR 0018, règles 8 et 9 de {@code backend/CLAUDE.md}).
 *
 * <h2>Ce que le modèle {@code localRuntime} pose</h2>
 * <ul>
 *   <li>{@code cpus} : les cœurs de l'instance, arrondis au supérieur, au moins 1 — jamais « tous les
 *       cœurs » : Dask et Ray liraient ceux du NŒUD, pas la limite du conteneur ;</li>
 *   <li>{@code memoryMb} : la mémoire de l'instance, en Mio (la limite du conteneur est posée en
 *       {@code M} par {@code job.yaml.ftl} : {@code toMegabytes()} est en Mio, l'écart joue en notre
 *       faveur) ;</li>
 *   <li>{@code daskMemoryMb} : {@value #DASK_MEMORY_RATIO} de la mémoire, la limite du worker Dask.
 *       Le nanny le met en pause à 80 % et le tue à 95 % de SA limite, soit ≈ 86 % de celle du conteneur :
 *       avant que le noyau ne tue le pod (fiche §3.7) ;</li>
 *   <li>{@code rayObjectStoreMb} : {@value #RAY_OBJECT_STORE_RATIO} de la mémoire, le magasin d'objets de
 *       Ray, servi par {@code /dev/shm} ; {@code shmMb} : la taille de ce volume en mémoire (un peu
 *       plus que le magasin, Ray y pose aussi ses verrous) ;</li>
 *   <li>pour dbt : {@code dbtCommands} (la suite de commandes, {@link DbtCommands}) et
 *       {@code dbtProfilesDir} (vide = le dossier du projet) ;</li>
 *   <li>pour Flink (ADR 0044, {@code flink run -t local} : un mini-cluster dans la JVM du client) :
 *       {@code flinkHeapMb} ({@value #FLINK_HEAP_RATIO} de la mémoire, le {@code -Xmx} du client, qui
 *       porte JobManager et TaskManager), {@code flinkConf} (la {@code conf} de l'utilisateur, triée,
 *       sans les clés de déploiement) et {@code flinkIgnoredConf} (les clés écartées, nommées dans le
 *       journal du run). Slots et parallélisme = {@code cpus}.</li>
 * </ul>
 *
 * <p>Options devenues sans objet, <strong>acceptées et ignorées</strong> (contrat inchangé) :
 * {@code numberWorkers}, {@code numberWorkersMax}, {@code driverInstanceType},
 * {@code workerInstanceType} (Dask et Ray), {@code jobManagerInstanceType} (sauf en repli),
 * {@code taskManagerInstanceType}, {@code numberTaskManagers} (Flink), {@code dockerImage} (l'image vient de
 * {@code graal.runtime.images.<type>}). Le mode distribué (scheduler/tête + workers + driver, fiches
 * §3.7 et §3.8) viendra avec l'orchestrateur de runs.</p>
 */
@Slf4j
final class LocalRuntimeMode {

    static final double DASK_MEMORY_RATIO = 0.9;
    static final double RAY_OBJECT_STORE_RATIO = 0.3;
    /** Le minimum que Ray accepte pour son magasin d'objets (75 Mio, {@code ray_constants}). */
    static final long RAY_OBJECT_STORE_MIN_MB = 80;
    static final long SHM_MARGIN_MB = 64;
    /** La part de la mémoire du pod donnée au tas du client Flink (le reste : métaspace, réseau, hors tas). */
    static final double FLINK_HEAP_RATIO = 0.7;

    /**
     * Les clés de {@code conf} Flink qu'un run local écarte : elles choisiraient un autre déploiement
     * (natif Kubernetes, cluster distant, haute disponibilité) ou contrediraient la taille du pod.
     */
    private static final Set<String> FLINK_IGNORED_KEYS = Set.of(
            "execution.target",
            "taskmanager.numberOfTaskSlots",
            "parallelism.default");
    private static final List<String> FLINK_IGNORED_PREFIXES = List.of(
            "kubernetes.",
            "jobmanager.rpc.",
            "high-availability");

    private LocalRuntimeMode() {
    }

    /** Le modèle {@code localRuntime} des gabarits {@code dbt}, {@code dask} et {@code ray}. */
    static Map<String, Object> model(Options options, Map<String, InstanceType> instanceTypes) {
        if (options.getInstanceType() == null) {
            String fallback = options instanceof DaskOptions dask ? dask.getDriverInstanceType()
                    : options instanceof RayOptions ray ? ray.getDriverInstanceType()
                    : options instanceof FlinkOptions flink ? flink.getJobManagerInstanceType() : null;
            if (fallback != null) {
                options.setInstanceType(fallback);
            }
        }
        InstanceType instance = instanceTypes == null || options.getInstanceType() == null
                ? null : instanceTypes.get(options.getInstanceType());
        int cpus = instance == null ? 1 : Math.max(1, (int) Math.ceil(instance.getCpus()));
        long memoryMb = instance == null || instance.getMemory() == null ? 1024 : instance.getMemory().toMegabytes();

        Map<String, Object> model = new LinkedHashMap<>();
        model.put("cpus", cpus);
        model.put("memoryMb", memoryMb);
        if (options instanceof DaskOptions dask) {
            model.put("daskMemoryMb", Math.max(256, (long) (memoryMb * DASK_MEMORY_RATIO)));
            if (dask.getNumberWorkers() != null && dask.getNumberWorkers() > 1) {
                log.info("Dask local : numberWorkers={} ignoré, un seul pod (1 worker, {} thread(s))", dask.getNumberWorkers(), cpus);
            }
        } else if (options instanceof RayOptions ray) {
            long objectStore = Math.max(RAY_OBJECT_STORE_MIN_MB, (long) (memoryMb * RAY_OBJECT_STORE_RATIO));
            model.put("rayObjectStoreMb", objectStore);
            model.put("shmMb", objectStore + SHM_MARGIN_MB);
            if (ray.getNumberWorkers() != null && ray.getNumberWorkers() > 1) {
                log.info("Ray local : numberWorkers={} ignoré, un seul pod ({} CPU)", ray.getNumberWorkers(), cpus);
            }
        } else if (options instanceof FlinkOptions flink) {
            model.put("flinkHeapMb", Math.max(256, (long) (memoryMb * FLINK_HEAP_RATIO)));
            Map<String, String> conf = new TreeMap<>();
            List<String> ignoredConf = new ArrayList<>();
            if (flink.getConf() != null) {
                flink.getConf().forEach((key, value) -> {
                    if (key == null) {
                        return;
                    }
                    if (flinkIgnored(key)) {
                        ignoredConf.add(key);
                    } else {
                        conf.put(key, value == null ? "" : value);
                    }
                });
            }
            ignoredConf.sort(String::compareTo);
            if (!ignoredConf.isEmpty()) {
                log.info("Flink local : clés de conf ignorées {}", ignoredConf);
            }
            model.put("flinkConf", conf);
            model.put("flinkIgnoredConf", ignoredConf);
        } else if (options instanceof DbtOptions dbt) {
            model.put("dbtCommands", DbtCommands.parse(dbt.getCommand()));
            model.put("dbtProfilesDir", profilesDir(dbt.getProfile()));
            model.put("dbtProjectDir", dbt.getProjectDir() == null ? "" : dbt.getProjectDir().trim());
            // ADR 0118 : projet tiré de git. Les chemins sont relatifs au dépôt (profil compris) ; "." = la racine.
            model.put("dbtGit", dbt.getRepository() != null);
        }
        return model;
    }

    /** Une clé de {@code conf} Flink qu'un run local écarte. */
    static boolean flinkIgnored(String key) {
        return FLINK_IGNORED_KEYS.contains(key) || FLINK_IGNORED_PREFIXES.stream().anyMatch(key::startsWith);
    }

    /**
     * Le dossier de {@code profiles.yml}. Vide, ou l'ancien défaut {@code /root/.dbt} (un chemin de
     * l'image legacy, qui tournait en root) : le dossier du projet. Relatif : relatif au projet.
     */
    static String profilesDir(String profile) {
        if (StringUtils.isBlank(profile) || profile.trim().startsWith("/root")) {
            return "";
        }
        return profile.trim();
    }
}
