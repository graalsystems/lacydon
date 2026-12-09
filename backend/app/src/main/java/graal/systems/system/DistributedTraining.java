package graal.systems.system;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import org.apache.commons.lang3.StringUtils;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/**
 * La topologie d'un entraînement distribué TensorFlow, PyTorch, XGBoost ou MXNet, sans opérateur
 * ni CRD (ADR 0018, fiches §3.10 à §3.13 de {@code docs/design/orchestrateur-runs.md}, ADR 0048).
 *
 * <h2>Un seul Job indexé</h2>
 * <p>Un run est UN Job {@code completionMode: Indexed} de {@link #pods()} pods, plus un Service
 * headless pour le rendez-vous DNS. L'index 0 est le coordinateur : maître {@code torchrun}
 * (rang 0), tracker Rabit et rang 0 d'XGBoost, chef ({@code worker 0}) de TensorFlow, scheduler
 * ps-lite de MXNet. Pourquoi un seul Job et pas un Job « maître » à côté : {@code RunEventWatcher}
 * termine un run sur le {@code Completed} de N'IMPORTE QUEL Job qui porte ses labels ; un Job
 * indexé, lui, n'est {@code Complete} que quand TOUS ses index le sont, et {@code Failed} dès qu'un
 * pod échoue ({@code backoffLimit: 0}). C'est exactement la règle d'ADR 0018 : « un run échoue si
 * un membre échoue, et il est relançable ».</p>
 *
 * <h2>Le type d'instance des membres</h2>
 * <p>Un Job n'a qu'un gabarit de pod : tous les membres ont la même taille. Elle vient du type
 * d'instance des WORKERS ({@code replicaInstanceType} pour TensorFlow, {@code workerInstanceType}
 * sinon), puis, à défaut, de celui du maître / du serveur / du scheduler, puis d'{@code instanceType}.
 * Les autres types d'instance du contrat sont acceptés et ignorés (ni exigés, ni facturés).</p>
 *
 * <table>
 *   <caption>Membres par framework (N = {@code numberReplicas})</caption>
 *   <tr><th>Framework</th><th>Pods</th><th>Index 0</th><th>Port</th></tr>
 *   <tr><td>tensorflow</td><td>N</td><td>worker 0 (chef)</td><td>2222</td></tr>
 *   <tr><td>pytorch</td><td>N + 1</td><td>maître torchrun, rang 0</td><td>29500</td></tr>
 *   <tr><td>xgboost</td><td>N + 1</td><td>tracker Rabit + rang 0</td><td>9091</td></tr>
 *   <tr><td>mxnet</td><td>N + 2</td><td>scheduler ps-lite (index 1 : le serveur)</td><td>9092</td></tr>
 *   <tr><td>ray</td><td>N + 1</td><td>tête Ray (GCS) et programme de l'utilisateur ; les workers rejoignent</td><td>6379</td></tr>
 * </table>
 *
 * <p>Ray (N = {@code numberWorkers}) n'est réparti qu'à partir de {@value #RAY_MIN_WORKERS} workers (comme Spark,
 * ADR 0047) ; en dessous, c'est le mode local (un pod, {@code LocalRuntimeMode}). {@code numberWorkersMax} est
 * ignoré : pas d'autoscaler, la taille du run est fixée au lancement.</p>
 *
 * @param framework   {@code tensorflow}, {@code pytorch}, {@code xgboost} ou {@code mxnet}
 * @param workers     les membres qui exécutent le module de l'utilisateur
 * @param pods        le nombre de pods du Job indexé
 * @param port        le port de rendez-vous de l'index 0
 * @param instanceType le type d'instance de CHAQUE pod (peut être nul : celui du job)
 */
public record DistributedTraining(String framework, int workers, int pods, int port, String instanceType) {

    /** Au-delà, ce n'est plus un run raisonnable pour un namespace borné par son ResourceQuota. */
    public static final int MAX_REPLICAS = 32;

    public static final int TENSORFLOW_PORT = 2222;
    public static final int PYTORCH_PORT = 29500;
    public static final int XGBOOST_PORT = 9091;
    public static final int MXNET_PORT = 9092;
    public static final int RAY_PORT = 6379;
    /** Sous ce nombre de workers, un job Ray reste en mode local (un pod). */
    public static final int RAY_MIN_WORKERS = 2;

    /** Vrai si ces options sont celles d'un entraînement distribué. */
    public static boolean isDistributed(Options options) {
        return options instanceof TensorflowOptions || options instanceof PytorchOptions
                || options instanceof XgboostOptions || options instanceof MxnetOptions
                || (options instanceof RayOptions ray && ray.getNumberWorkers() != null && ray.getNumberWorkers() >= RAY_MIN_WORKERS);
    }

    /**
     * La topologie, ou vide si ce n'est pas un type distribué.
     *
     * @throws IllegalArgumentException si {@code numberReplicas} sort de [min, {@value #MAX_REPLICAS}]
     */
    public static Optional<DistributedTraining> of(Options options) {
        if (options instanceof TensorflowOptions tf) {
            int n = replicas(tf.getNumberReplicas(), 1);
            return Optional.of(new DistributedTraining("tensorflow", n, n, TENSORFLOW_PORT,
                    first(tf.getReplicaInstanceType(), tf.getInstanceType())));
        } else if (options instanceof PytorchOptions torch) {
            int n = replicas(torch.getNumberReplicas(), 0);
            return Optional.of(new DistributedTraining("pytorch", n + 1, n + 1, PYTORCH_PORT,
                    first(torch.getWorkerInstanceType(), torch.getMasterInstanceType(), torch.getInstanceType())));
        } else if (options instanceof XgboostOptions xgb) {
            int n = replicas(xgb.getNumberReplicas(), 0);
            return Optional.of(new DistributedTraining("xgboost", n + 1, n + 1, XGBOOST_PORT,
                    first(xgb.getWorkerInstanceType(), xgb.getMasterInstanceType(), xgb.getInstanceType())));
        } else if (options instanceof MxnetOptions mx) {
            int n = replicas(mx.getNumberReplicas(), 1);
            return Optional.of(new DistributedTraining("mxnet", n, n + 2, MXNET_PORT,
                    first(mx.getWorkerInstanceType(), mx.getServerInstanceType(), mx.getSchedulerInstanceType(), mx.getInstanceType())));
        } else if (options instanceof RayOptions ray && isDistributed(ray)) {
            int n = replicas("number_workers", ray.getNumberWorkers(), RAY_MIN_WORKERS);
            return Optional.of(new DistributedTraining("ray", n, n + 1, RAY_PORT,
                    first(ray.getWorkerInstanceType(), ray.getDriverInstanceType(), ray.getInstanceType())));
        }
        return Optional.empty();
    }

    /** Le nombre de pods par type d'instance (usage, quotas) : tous les membres ont la même taille. */
    public Map<String, Integer> instanceTypes() {
        Map<String, Integer> counts = new LinkedHashMap<>();
        counts.put(this.instanceType, this.pods);
        return counts;
    }

    private static int replicas(Integer value, int min) {
        return replicas("number_replicas", value, min);
    }

    private static int replicas(String field, Integer value, int min) {
        int n = value == null ? 2 : value;
        if (n < min || n > MAX_REPLICAS) {
            throw new IllegalArgumentException(field + " must be between " + min + " and " + MAX_REPLICAS + ", got " + n);
        }
        return n;
    }

    private static String first(String... values) {
        for (String value : values) {
            if (StringUtils.isNotBlank(value)) {
                return value.trim();
            }
        }
        return null;
    }
}
