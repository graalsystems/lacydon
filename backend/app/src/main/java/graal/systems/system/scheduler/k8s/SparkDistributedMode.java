package graal.systems.system.scheduler.k8s;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.system.InstanceType;
import graal.systems.system.SparkOptions;
import lombok.extern.slf4j.Slf4j;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/**
 * Spark DISTRIBUÉ (2026-10-10, registre F4.1, ADR 0018 et fiche {@code docs/design/orchestrateur-runs.md}
 * §3.3) : un master et des workers Spark <em>standalone</em> créés par graal-api pour le run, le driver
 * en mode CLIENT dans le pod du Job du run. Aucun opérateur, aucune CRD, aucun pod créé par un pod :
 * uniquement des objets standard que le Role {@code graal-scheduler} accorde (Job, Service).
 *
 * <p>Choisi quand {@code numberExecutors} ≥ {@value #MIN_EXECUTORS} ; sinon le mode local
 * ({@link SparkLocalMode}). Les objets, possédés par le Job du driver (le GC les supprime avec lui) :
 * <ul>
 *   <li>un Service SANS IP {@code r-<clé>} ({@code publishNotReadyAddresses}) qui donne au master son nom
 *   DNS {@code master.r-<clé>.<namespace>.svc.cluster.local} ;</li>
 *   <li>le Job {@code <clé>-master} (1 pod, {@code hostname: master}), taille fixe ;</li>
 *   <li>le Job indexé {@code <clé>-worker} ({@code numberExecutors} pods), à la taille de
 *   {@code executorInstanceType} (à défaut {@code instanceType}) ; chaque worker héberge UN exécuteur ;</li>
 * </ul>
 * Le driver ({@code spark-submit --master spark://master… --deploy-mode client}) attend le master,
 * puis tourne à la taille de {@code instanceType} (à défaut {@code driverInstanceType}). Fin du run =
 * fin du driver ; master et workers sont alors supprimés ({@code RunEventWatcher}). Un worker ou le
 * master qui échoue fait échouer le run.
 *
 * <p><b>Authentification.</b> {@code spark.authenticate=true} partout, secret tiré au hasard PAR RUN,
 * porté par le Secret du run ({@code <clé>-run-credentials}, ADR 0025) sous {@value #AUTH_SECRET_KEY} et
 * lu par {@code secretKeyRef} dans la variable {@code _SPARK_AUTH_SECRET} que Spark lit à défaut de
 * {@code spark.authenticate.secret} (jamais en ligne de commande) ; le worker le transmet à ses
 * exécuteurs. La NetworkPolicy du run (ADR 0019) n'admet que les pods du run ; le secret couvre le cas où
 * la politique de base de la plateforme ouvre l'intra-namespace. Décision : ADR 0047.
 */
@Slf4j
final class SparkDistributedMode {

    static final int MIN_EXECUTORS = graal.systems.system.SparkClusterSpec.MIN_EXECUTORS;
    /** Plafond des workers d'un run : au-delà, la demande est ramenée (journal du run). */
    static final int MAX_EXECUTORS = graal.systems.system.SparkClusterSpec.MAX_EXECUTORS;
    static final String AUTH_SECRET_KEY = "SPARK_AUTH_SECRET";
    static final int MASTER_PORT = 7077;
    static final int MASTER_UI_PORT = 8080;
    static final int DRIVER_PORT = 7078;
    static final int BLOCK_MANAGER_PORT = 7079;
    /** Mémoire du démon worker (sa JVM, pas l'exécuteur). */
    static final long WORKER_DAEMON_MB = 256;

    static final java.util.Set<String> RESERVED = new java.util.TreeSet<>(java.util.Set.of(
            "spark.authenticate", "spark.authenticate.secret", "spark.network.crypto.enabled",
            "spark.driver.port", "spark.blockManager.port", "spark.executor.cores", "spark.executor.memory",
            "spark.cores.max", "spark.scheduler.minRegisteredResourcesRatio", "spark.scheduler.maxRegisteredResourcesWaitingTime"));

    private SparkDistributedMode() {
    }

    /** Vrai si les options demandent le mode distribué. */
    static boolean requested(SparkOptions options) {
        return options != null && options.getNumberExecutors() != null && options.getNumberExecutors() >= MIN_EXECUTORS;
    }

    /** Le nom du Service sans IP du run : un label DNS-1035 (une lettre d'abord). */
    static String serviceName(String key) {
        return "r-" + key;
    }

    /** Le nom DNS complet du master. */
    static String masterHost(String key, String namespace) {
        return "master." + serviceName(key) + "." + namespace + ".svc.cluster.local";
    }

    /**
     * Le modèle {@code sparkDistributed} de {@code spark.run.sh.ftl} et {@code spark.distributed.yaml.ftl},
     * vide si le mode distribué n'est pas demandé.
     */
    static Optional<Map<String, Object>> model(graal.systems.system.Options options, Map<String, InstanceType> instanceTypes,
                                               String key, String namespace) {
        // Spark, et depuis l'ADR 0105 (lot H7) hive et apachesqoop : la MÊME spec que les quotas et la facturation.
        Optional<graal.systems.system.SparkClusterSpec> spec = graal.systems.system.SparkClusterSpec.of(options);
        if (spec.isEmpty()) {
            return Optional.empty();
        }
        int workers = spec.get().executors();
        if (workers < spec.get().requested()) {
            log.info("Spark distribué : numberExecutors={} ramené à {}", spec.get().requested(), workers);
        }
        String executorType = spec.get().executorInstanceType();
        InstanceType executor = instanceTypes == null || executorType == null ? null : instanceTypes.get(executorType);
        int cores = executor == null ? 1 : Math.max(1, (int) Math.ceil(executor.getCpus()));
        long workerMemoryMb = executor == null || executor.getMemory() == null ? 1024 : executor.getMemory().toMegabytes();
        // Le conteneur porte la JVM du worker ET celle de l'exécuteur : tas de l'exécuteur à 55 % de la
        // limite, le reste au démon, au surcoût hors tas et aux workers Python de PySpark.
        long executorMemoryMb = Math.max(384, workerMemoryMb * 55 / 100);
        long offeredMemoryMb = executorMemoryMb + 64;

        Map<String, Object> model = new LinkedHashMap<>();
        model.put("workers", workers);
        model.put("executorInstanceType", executorType);
        model.put("workerCores", cores);
        model.put("workerMemoryMb", workerMemoryMb);
        model.put("workerOfferedMemoryMb", offeredMemoryMb);
        model.put("workerDaemonMb", WORKER_DAEMON_MB);
        model.put("executorMemoryMb", executorMemoryMb);
        model.put("coresMax", workers * cores);
        model.put("service", serviceName(key));
        model.put("masterHost", masterHost(key, namespace));
        model.put("masterUrl", "spark://" + masterHost(key, namespace) + ":" + MASTER_PORT);
        model.put("masterPort", MASTER_PORT);
        model.put("masterUiPort", MASTER_UI_PORT);
        model.put("driverPort", DRIVER_PORT);
        model.put("blockManagerPort", BLOCK_MANAGER_PORT);
        model.put("authSecretKey", AUTH_SECRET_KEY);
        // Clés posées par le mode distribué : celles de options.conf qui les contrediraient sont écartées.
        model.put("reserved", java.util.List.copyOf(RESERVED));
        return Optional.of(model);
    }
}
