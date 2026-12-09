package graal.systems.system.scheduler.k8s;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.system.InstanceType;
import graal.systems.system.SparkOptions;
import lombok.extern.slf4j.Slf4j;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * Spark en mode <strong>local</strong> : un seul pod, un seul processus JVM, {@code spark-submit
 * --master local[N]} (décision D1 de Vincent du 2026-09-29, fiche {@code docs/design/orchestrateur-runs.md}
 * §3.3, « mode local »).
 *
 * <h2>Pourquoi plus de mode cluster</h2>
 * <p>L'ancienne soumission {@code --master k8s:// --deploy-mode cluster} demandait au pod de créer
 * lui-même un pod driver puis des pods executors, avec un ServiceAccount {@code <jobId>-sa}, son jeton
 * monté et deux pod templates. Or le Role {@code graal-scheduler} interdit de créer des SA et des
 * RoleBindings (règle 8 de {@code backend/CLAUDE.md}), le jeton n'est plus monté
 * ({@code automountServiceAccountToken: false}), et les pod templates ne se rendaient même pas
 * ({@code metrics.yaml.ftl} exige {@code infrastructureOrDevice}, absent de leur modèle — famille F de
 * la revue du 2026-09-27). Aucun run Spark ne pouvait aboutir.</p>
 *
 * <h2>Ce que le modèle pose</h2>
 * <ul>
 *   <li>{@code cores} : les cœurs de l'instance du pod ({@code instanceType}, à défaut
 *       {@code driverInstanceType}), arrondis au supérieur, au moins 1. Jamais {@code local[*]} : la JVM
 *       y lirait les cœurs du NŒUD, pas la limite du conteneur (règle 2 de {@code deploy/CLAUDE.md}) ;</li>
 *   <li>{@code driverMemoryMb} : {@value #HEAP_RATIO} de la mémoire de l'instance — le reste va aux
 *       workers Python de PySpark, au métaspace et à la mémoire hors tas, sans quoi le pod finit
 *       {@code OOMKilled} à sa limite ;</li>
 *   <li>{@code conf} : {@code options.conf} privé des clés qu'un seul pod rend sans objet ou
 *       contradictoires ({@link #ignored(String)}), trié pour un rendu stable ;</li>
 *   <li>{@code ignoredConf} : les clés écartées, écrites dans le journal du run ;</li>
 *   <li>{@code reservedConf} : les clés réservées à la plateforme ({@link #reserved(String)}), écartées
 *       elles aussi et nommées dans le journal.</li>
 * </ul>
 *
 * <h2>Options de {@link SparkOptions} devenues sans objet</h2>
 * <p>Le contrat REST ne change pas : elles sont <strong>acceptées et ignorées</strong>, jamais
 * refusées. {@code numberExecutors} et {@code executorInstanceType} (pas d'executor Kubernetes : les
 * tâches tournent dans la JVM du driver), {@code dockerImage} (l'image vient de
 * {@code graal.runtime.images.spark}, {@link RuntimeImageResolver}), et les clés de {@code conf}
 * listées par {@link #ignored(String)}. Le mode distribué (master, workers, driver en mode client,
 * fiche §3.3) viendra avec l'orchestrateur de runs.</p>
 */
@Slf4j
final class SparkLocalMode {

    /** La part de la mémoire du pod donnée au tas du driver. */
    static final double HEAP_RATIO = 0.6;

    /** Où Spark écrit : le seul chemin inscriptible d'un rootfs en lecture seule (emptyDir). */
    static final String SCRATCH = "/tmp";

    private static final List<String> IGNORED_PREFIXES = List.of("spark.kubernetes.");

    private static final Set<String> IGNORED_KEYS = Set.of(
            "spark.master",
            "spark.submit.deployMode",
            "spark.executor.instances",
            "spark.driver.host",
            "spark.driver.bindAddress",
            "spark.driver.memory",
            "spark.local.dir",
            "spark.jars.ivy");

    /**
     * Clés que la conf de l'utilisateur ne redéfinit JAMAIS, en local comme en distribué (et pour hive) :
     * {@code spark.redaction.regex} masque dans les journaux du run (conf affichée par {@code --verbose} et
     * {@code spark.logConf}, interface) le jeton du catalogue et {@code spark.authenticate.secret}. La
     * conf de l'utilisateur est appliquée après celle de la plateforme : sans ce filtre, une regex qui ne
     * reconnaît plus « token » publierait le jeton du run en clair. Écartées et nommées dans le journal.
     */
    private static final Set<String> RESERVED_KEYS = Set.of("spark.redaction.regex");

    /**
     * ADR 0105, lot H9 : la configuration de l'écouteur OpenLineage (transport {@code file}, emplacement, namespace)
     * appartient à la plateforme ({@code lineage.spark.sh.ftl}) : une conf de l'utilisateur l'enverrait vers le réseau
     * ou hors du fichier relu. Écartée et nommée dans le journal.
     */
    private static final List<String> RESERVED_PREFIXES = List.of("spark.openlineage.");

    /**
     * Les écouteurs de l'utilisateur : FUSIONNÉS avec celui d'OpenLineage en un seul {@code --conf}
     * ({@code lineage.spark.sh.ftl}) — un {@code --conf spark.extraListeners} de l'utilisateur écraserait sinon celui
     * du fichier de propriétés.
     */
    static final String EXTRA_LISTENERS = "spark.extraListeners";

    private SparkLocalMode() {
    }

    /** Une clé de {@code conf} réservée à la plateforme (protection des secrets du run), jamais rendue. */
    static boolean reserved(String key) {
        String k = key.strip();
        return RESERVED_KEYS.contains(k) || RESERVED_PREFIXES.stream().anyMatch(k::startsWith);
    }

    /** Une clé de {@code conf} qu'un run local écarte : elle contredirait le mode local ou le pod. */
    static boolean ignored(String key) {
        return IGNORED_KEYS.contains(key) || IGNORED_PREFIXES.stream().anyMatch(key::startsWith);
    }

    /**
     * Le modèle {@code sparkLocal} de {@code spark.run.sh.ftl}. Pose aussi {@code instanceType} à
     * {@code driverInstanceType} quand il manque : le pod unique prend la taille du driver.
     */
    static Map<String, Object> model(SparkOptions options, Map<String, InstanceType> instanceTypes) {
        if (options.getInstanceType() == null && options.getDriverInstanceType() != null) {
            options.setInstanceType(options.getDriverInstanceType());
        }
        InstanceType instance = instanceTypes == null || options.getInstanceType() == null
                ? null : instanceTypes.get(options.getInstanceType());

        int cores = instance == null ? 1 : Math.max(1, (int) Math.ceil(instance.getCpus()));
        long memoryMb = instance == null || instance.getMemory() == null ? 1024 : instance.getMemory().toMegabytes();
        long driverMemoryMb = Math.max(256, (long) (memoryMb * HEAP_RATIO));

        Map<String, String> conf = new TreeMap<>();
        List<String> ignoredConf = new ArrayList<>();
        List<String> reservedConf = new ArrayList<>();
        StringBuilder listeners = new StringBuilder();
        if (options.getConf() != null) {
            options.getConf().forEach((key, value) -> {
                if (key == null) {
                    return;
                }
                if (EXTRA_LISTENERS.equals(key.strip())) {
                    listeners.append(listeners(value));
                } else if (reserved(key)) {
                    reservedConf.add(key);
                } else if (ignored(key)) {
                    ignoredConf.add(key);
                } else {
                    conf.put(key, value == null ? "" : String.valueOf(value));
                }
            });
        }
        ignoredConf.sort(String::compareTo);
        reservedConf.sort(String::compareTo);
        if (!ignoredConf.isEmpty()) {
            log.info("Spark local : clés de conf ignorées {}", ignoredConf);
        }
        if (!reservedConf.isEmpty()) {
            log.info("Spark : clés de conf réservées à la plateforme, ignorées {}", reservedConf);
        }
        if (options.getNumberExecutors() != null && options.getNumberExecutors() > 1) {
            log.info("Spark local : numberExecutors={} ignoré, un seul pod (local[{}])", options.getNumberExecutors(), cores);
        }

        Map<String, Object> model = new LinkedHashMap<>();
        model.put("cores", cores);
        model.put("driverMemoryMb", driverMemoryMb);
        model.put("scratch", SCRATCH);
        model.put("conf", conf);
        model.put("ignoredConf", ignoredConf);
        model.put("reservedConf", reservedConf);
        model.put("extraListeners", listeners.toString());
        return model;
    }

    /** Les écouteurs d'un {@code spark.extraListeners} : noms séparés par des virgules, blancs et vides retirés. */
    static String listeners(Object value) {
        if (value == null) {
            return "";
        }
        return java.util.Arrays.stream(String.valueOf(value).split(","))
                .map(String::strip).filter(s -> !s.isEmpty()).collect(java.util.stream.Collectors.joining(","));
    }
}
