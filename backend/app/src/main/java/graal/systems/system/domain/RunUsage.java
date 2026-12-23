package graal.systems.system.domain;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.ProductType;
import graal.systems.core.Usage;
import graal.systems.system.Job;
import graal.systems.system.JobRun;
import graal.systems.system.RunInstanceType;
import org.apache.commons.lang3.StringUtils;

import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * The instance usage of a job run (2026-10-26, usage-based billing): ONE rule for its two ends,
 * the end event ({@code complete}/{@code failed}, {@link EventManager}) and cancellation
 * ({@code killed}, {@link JobManager}).
 *
 * <ul>
 *   <li><strong>Billed duration = effective start → end.</strong> The start is
 *       {@link JobRun#getStartedAt()} ({@code started} event); the queue, the image
 *       pull and Pending are no longer part of it. Before, it was {@code created → now}.</li>
 *   <li><strong>No known start = 0 minutes</strong>, and no usage line: a run that fails
 *       before starting (ImagePullBackOff, endless Pending) consumed nothing we know how to measure. We
 *       do not invent a duration.</li>
 *   <li><strong>Never negative</strong>: an end earlier than the start (clocks of the cluster and of
 *       graal-api) counts as 0 — {@link EventManager#computeUsageForDuration} took the absolute value.</li>
 *   <li>A run on a DEVICE without infrastructure (ADR 0085) and a SQL job (F3.3) have no platform
 *       instance to bill.</li>
 * </ul>
 */
final class RunUsage {

    /** The key of the workflow run in the metadata of a step run (= {@code WorkflowEngine.META_WORKFLOW_RUN}). */
    static final String META_WORKFLOW_RUN = "graal.systems/workflow-run";
    /** The key of the workflow in the metadata of a step run (= {@code WorkflowEngine.META_WORKFLOW}, 2026-10-26). */
    static final String META_WORKFLOW = "graal.systems/workflow";
    /** The usage dimensions of a step run, read by {@code GET /costs?for=workflow|workflowrun}. */
    static final String WORKFLOW_ID = "workflow_id";
    static final String WORKFLOW_RUN_ID = "workflow_run_id";

    private RunUsage() {
    }

    /** The billed minutes between start and end: 0 without a start, never negative. */
    static long billedMinutes(Instant started, Instant ended) {
        if (started == null || ended == null || !ended.isAfter(started)) {
            return 0L;
        }
        return EventManager.computeUsageForDuration(Duration.between(started, ended));
    }

    /** Does the run run on platform instances? (not a device alone) */
    static boolean onPlatformInstances(JobRun run) {
        return !(StringUtils.isNotBlank(run.getDeviceId()) && StringUtils.isBlank(run.getInfrastructureId()));
    }

    /**
     * The usage lines of a finished run at {@code ended}, started at {@code started}: one per instance
     * type, dated at the end. Empty if nothing is to be billed (0 minutes, no instance).
     */
    static List<Usage> usages(Job job, JobRun run, String jobId, String runId, Instant started, Instant ended) {
        long minutes = billedMinutes(started, ended);
        if (minutes == 0L || !onPlatformInstances(run)) {
            return List.of();
        }
        // Lot L05 (F4.2): a run launched on another instance type is billed at THAT type.
        Map<String, Integer> instanceTypes = EventManager.getInstanceTypes(RunInstanceType.applyTo(job, run));
        return instanceTypes.entrySet().stream().map(e -> {
            Usage usage = new Usage();
            usage.setCreated(ended);
            usage.setQuantity(minutes * e.getValue()); // usage in minutes
            usage.setProductType(ProductType.INSTANCE);
            usage.setProductReference(e.getKey());
            usage.setDimensions(dimensions(job, run, jobId, runId, e.getValue()));
            return usage;
        }).toList();
    }

    /** The dimension that distinguishes a YARN container of the run (ADR 0105, lot H7). */
    static final String SOURCE = "source";
    static final String YARN_CONTAINER = "yarn-container";
    static final String YARN_SLOT = "yarn_slot";

    /**
     * The usage lines of the YARN containers of a finished run (ADR 0105, lot H7): one per container, at the
     * instance type
     * chosen at its reservation, from {@code max(reservation, run start)} to the end of the run (a container lives
     * until
     * the end of the application, for the shuffle). Without a known instance type, nothing (the reservation said
     * so).
     */
    static List<Usage> containerUsages(Job job, JobRun run, String jobId, String runId,
                                       List<graal.systems.system.YarnContainer> containers, Instant started, Instant ended) {
        if (containers == null || containers.isEmpty() || !onPlatformInstances(run)) {
            return List.of();
        }
        List<Usage> usages = new java.util.ArrayList<>();
        for (graal.systems.system.YarnContainer container : containers) {
            if (container.instanceType() == null) {
                continue;
            }
            Instant from = started == null || container.created().isAfter(started) ? container.created() : started;
            long minutes = billedMinutes(from, ended);
            if (minutes == 0L) {
                continue;
            }
            Map<String, String> dimensions = new HashMap<>(dimensions(job, run, jobId, runId, 1));
            dimensions.put(SOURCE, YARN_CONTAINER);
            dimensions.put(YARN_SLOT, container.slot());
            Usage usage = new Usage();
            usage.setCreated(ended);
            usage.setQuantity(minutes);
            usage.setProductType(ProductType.INSTANCE);
            usage.setProductReference(container.instanceType());
            usage.setDimensions(Map.copyOf(dimensions));
            usages.add(usage);
        }
        return usages;
    }

    static Map<String, String> dimensions(Job job, JobRun run, String jobId, String runId, int instances) {
        Map<String, String> dimensions = new HashMap<>();
        put(dimensions, EventManager.PROJECT_ID, job.getProjectId());
        put(dimensions, EventManager.JOB_ID, jobId);
        put(dimensions, EventManager.RUN_ID, runId);
        // 2026-10-26: a workflow step run carries its workflow and its workflow run — without them,
        // GET /costs?for=workflow|workflowrun (JSON inclusion filter, no join) stayed at zero.
        put(dimensions, WORKFLOW_ID, metadata(run, META_WORKFLOW));
        put(dimensions, WORKFLOW_RUN_ID, metadata(run, META_WORKFLOW_RUN));
        dimensions.put("instances", Integer.toString(instances));
        return Map.copyOf(dimensions);
    }

    private static String metadata(JobRun run, String key) {
        if (run.getMetadata() == null || run.getMetadata().any() == null) {
            return null;
        }
        Object value = run.getMetadata().any().get(key);
        return value instanceof String text && !text.isBlank() ? text : null;
    }

    /** An absent dimension is not written (Map.of threw a NullPointerException: usage lost). */
    private static void put(Map<String, String> dimensions, String key, String value) {
        if (value != null) {
            dimensions.put(key, value);
        }
    }
}
