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
 * The topology of a distributed TensorFlow, PyTorch, XGBoost or MXNet training, without an operator
 * or CRD (ADR 0018, records §3.10 to §3.13 of {@code docs/design/run-orchestrator.md}, ADR 0048).
 *
 * <h2>A single indexed Job</h2>
 * <p>A run is ONE {@code completionMode: Indexed} Job of {@link #pods()} pods, plus a headless
 * Service for the DNS rendezvous. Index 0 is the coordinator: {@code torchrun} master
 * (rank 0), Rabit tracker and rank 0 of XGBoost, chief ({@code worker 0}) of TensorFlow, ps-lite
 * scheduler of MXNet. Why a single Job and not a "master" Job beside it: {@code RunEventWatcher}
 * ends a run on the {@code Completed} of ANY Job that carries its labels; an indexed
 * Job, however, is only {@code Complete} when ALL its indexes are, and {@code Failed} as soon as one
 * pod fails ({@code backoffLimit: 0}). This is exactly the rule of ADR 0018: "a run fails if
 * a member fails, and it can be rerun".</p>
 *
 * <h2>The instance type of the members</h2>
 * <p>A Job has only one pod template: all members have the same size. It comes from the instance
 * type of the WORKERS ({@code replicaInstanceType} for TensorFlow, {@code workerInstanceType}
 * otherwise), then, failing that, from that of the master / server / scheduler, then from {@code instanceType}.
 * The other instance types of the contract are accepted and ignored (neither required nor billed).</p>
 *
 * <table>
 *   <caption>Members by framework (N = {@code numberReplicas})</caption>
 *   <tr><th>Framework</th><th>Pods</th><th>Index 0</th><th>Port</th></tr>
 *   <tr><td>tensorflow</td><td>N</td><td>worker 0 (chief)</td><td>2222</td></tr>
 *   <tr><td>pytorch</td><td>N + 1</td><td>torchrun master, rank 0</td><td>29500</td></tr>
 *   <tr><td>xgboost</td><td>N + 1</td><td>Rabit tracker + rank 0</td><td>9091</td></tr>
 *   <tr><td>mxnet</td><td>N + 2</td><td>ps-lite scheduler (index 1: the server)</td><td>9092</td></tr>
 *   <tr><td>ray</td><td>N + 1</td><td>Ray head (GCS) and user program; the workers join</td><td>6379</td></tr>
 * </table>
 *
 * <p>Ray (N = {@code numberWorkers}) is only distributed from {@value #RAY_MIN_WORKERS} workers on (like Spark,
 * ADR 0047); below that, it is local mode (one pod, {@code LocalRuntimeMode}). {@code numberWorkersMax} is
 * ignored: no autoscaler, the size of the run is fixed at launch.</p>
 *
 * @param framework   {@code tensorflow}, {@code pytorch}, {@code xgboost} or {@code mxnet}
 * @param workers     the members that execute the user's module
 * @param pods        the number of pods of the indexed Job
 * @param port        the rendezvous port of index 0
 * @param instanceType the instance type of EACH pod (may be null: that of the job)
 */
public record DistributedTraining(String framework, int workers, int pods, int port, String instanceType) {

    /** Beyond this, it is no longer a reasonable run for a namespace bounded by its ResourceQuota. */
    public static final int MAX_REPLICAS = 32;

    public static final int TENSORFLOW_PORT = 2222;
    public static final int PYTORCH_PORT = 29500;
    public static final int XGBOOST_PORT = 9091;
    public static final int MXNET_PORT = 9092;
    public static final int RAY_PORT = 6379;
    /** Below this number of workers, a Ray job stays in local mode (one pod). */
    public static final int RAY_MIN_WORKERS = 2;

    /** True if these options are those of a distributed training. */
    public static boolean isDistributed(Options options) {
        return options instanceof TensorflowOptions || options instanceof PytorchOptions
                || options instanceof XgboostOptions || options instanceof MxnetOptions
                || (options instanceof RayOptions ray && ray.getNumberWorkers() != null && ray.getNumberWorkers() >= RAY_MIN_WORKERS);
    }

    /**
     * The topology, or empty if it is not a distributed type.
     *
     * @throws IllegalArgumentException if {@code numberReplicas} is outside [min, {@value #MAX_REPLICAS}]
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

    /** The number of pods per instance type (usage, quotas): all members have the same size. */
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
