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
 * Le modèle {@code distributed} des gabarits d'un entraînement distribué ({@link DistributedTraining},
 * ADR 0048) : un Job indexé {@code <clé>-job} de {@code pods} pods et le Service headless
 * {@code r-<clé>} qui donne à chacun un nom DNS stable, {@code <clé>-job-<index>.r-<clé>.<ns>.svc}.
 *
 * <p>Aucun pod ne parle à l'apiserver (ADR 0018, règle 8) : le rendez-vous passe par ces noms, et
 * l'index de chaque pod par {@code JOB_COMPLETION_INDEX}, que le contrôleur de Job pose lui-même.</p>
 *
 * <h2>Ce que le modèle pose</h2>
 * <ul>
 *   <li>{@code framework}, {@code pods}, {@code workers}, {@code port} : la topologie ;</li>
 *   <li>{@code service} : le nom du Service headless, label DNS-1035 ({@code r-} d'abord : la clé peut
 *       commencer par un chiffre, {@code ServiceNamesAreDns1035Test}) ;</li>
 *   <li>{@code coordinator} : le nom DNS de l'index 0, {@code peers} : ceux de tous les pods ;</li>
 *   <li>{@code instanceType} : le type d'instance de CHAQUE pod (limites du conteneur) ;</li>
 *   <li>{@code cpus}, {@code memoryMb} : ses cœurs (arrondis au supérieur, au moins 1) et sa mémoire,
 *       jamais ceux du nœud ; {@code shmMb} : la taille de {@code /dev/shm} (un quart de la mémoire,
 *       64 Mio au moins), dont les DataLoader de PyTorch ont besoin ;</li>
 *   <li>{@code nproc} : les processus par pod ({@code torchrun --nproc-per-node}) — 1 sur CPU.</li>
 * </ul>
 */
final class DistributedTrainingMode {

    static final String MODEL = "distributed";
    static final long SHM_MIN_MB = 64;

    private DistributedTrainingMode() {
    }

    /** Le nom du Service headless d'un run : un label DNS-1035, la clé en suffixe. */
    static String serviceName(String key) {
        return "r-" + key;
    }

    /** Le nom DNS d'un pod indexé, joignable dans le namespace du run (domaine du cluster non supposé). */
    static String podHost(String key, int index, String namespace) {
        return key + "-job-" + index + "." + serviceName(key) + "." + namespace + ".svc";
    }

    /** Le modèle, ou {@code null} si les options ne sont pas celles d'un entraînement distribué. */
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
