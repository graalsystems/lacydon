package graal.systems.system.scheduler.k8s;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.system.DistributedTraining;
import graal.systems.system.InstanceType;
import graal.systems.system.Options;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The {@code distributed} model of the templates of a distributed training ({@link DistributedTraining},
 * ADR 0048): an indexed Job {@code <key>-job} of {@code pods} pods and the headless Service
 * {@code r-<key>} which gives each one a stable DNS name, {@code <key>-job-<index>.r-<key>.<ns>.svc}.
 *
 * <p>No pod talks to the apiserver (ADR 0018, rule 8): rendezvous goes through these names, and
 * each pod's index through {@code JOB_COMPLETION_INDEX}, which the Job controller sets itself.</p>
 *
 * <h2>What the model sets</h2>
 * <ul>
 *   <li>{@code framework}, {@code pods}, {@code workers}, {@code port}: the topology;</li>
 *   <li>{@code service}: the name of the headless Service, a DNS-1035 label ({@code r-} first: the key can
 *       start with a digit, {@code ServiceNamesAreDns1035Test});</li>
 *   <li>{@code coordinator}: the DNS name of index 0, {@code peers}: those of all the pods;</li>
 *   <li>{@code instanceType}: the instance type of EACH pod (container limits);</li>
 *   <li>{@code cpus}, {@code memoryMb}: its cores (rounded up, at least 1) and its memory,
 *       never the node's; {@code shmMb}: the size of {@code /dev/shm} (a quarter of the memory,
 *       64 MiB at least), which PyTorch's DataLoaders need;</li>
 *   <li>{@code nproc}: the processes per pod ({@code torchrun --nproc-per-node}) — 1 on CPU.</li>
 * </ul>
 */
final class DistributedTrainingMode {

    static final String MODEL = "distributed";
    static final long SHM_MIN_MB = 64;

    private DistributedTrainingMode() {
    }

    /** The name of a run's headless Service: a DNS-1035 label, the key as suffix. */
    static String serviceName(String key) {
        return "r-" + key;
    }

    /** The DNS name of an indexed pod, reachable in the run's namespace (no assumption about the cluster domain). */
    static String podHost(String key, int index, String namespace) {
        return key + "-job-" + index + "." + serviceName(key) + "." + namespace + ".svc";
    }

    /** The model, or {@code null} if the options are not those of a distributed training. */
    static Map<String, Object> model(Options options, String key, String namespace, Map<String, InstanceType> instanceTypes) {
        DistributedTraining training = DistributedTraining.of(options).orElse(null);
        if (training == null) {
            return null;
        }
        String instanceTypeId = training.instanceType() != null ? training.instanceType() : options.getInstanceType();
        InstanceType instance = instanceTypes == null || instanceTypeId == null ? null : instanceTypes.get(instanceTypeId);
        int cpus = instance == null ? 1 : Math.max(1, (int) Math.ceil(instance.getCpus()));
        long memoryMb = instance == null || instance.getMemory() == null ? 1024 : instance.getMemory().toMegabytes();

        List<String> peers = new ArrayList<>();
        for (int i = 0; i < training.pods(); i++) {
            peers.add(podHost(key, i, namespace));
        }
        Map<String, Object> model = new LinkedHashMap<>();
        model.put("framework", training.framework());
        model.put("pods", training.pods());
        model.put("workers", training.workers());
        model.put("port", training.port());
        model.put("service", serviceName(key));
        model.put("coordinator", peers.get(0));
        model.put("peers", peers);
        model.put("instanceType", instanceTypeId);
        model.put("cpus", cpus);
        model.put("memoryMb", memoryMb);
        model.put("shmMb", Math.max(SHM_MIN_MB, memoryMb / 4));
        model.put("nproc", 1);
        return model;
    }
}
