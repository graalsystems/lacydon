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

import java.util.List;
import java.util.Map;

/**
 * Le type d'instance choisi AU LANCEMENT d'un run ({@code JobRun.instance_type}, F4.2, lot L05).
 *
 * <p>Il remplace, pour CE run seulement, le type d'instance du job et ceux de ses rôles (workers,
 * maître, serveur, scheduler d'un entraînement distribué ; driver et exécuteurs de Spark ; driver et
 * workers de Dask et de Ray ; JobManager et TaskManagers de Flink) : un seul gabarit de pod, une seule
 * taille. Le job stocké n'est pas modifié. Le MÊME remplacement sert au lancement (limites du pod), au
 * quota ({@code RunFootprint}) et à l'usage facturé ({@code EventManager}) : un run est compté à la
 * taille qu'il a réellement demandée.</p>
 */
public final class RunInstanceType {

    private RunInstanceType() {
    }

    /**
     * Pose le type choisi sur les options du job EN MÉMOIRE (le job du lancement ou de l'événement,
     * relu de la base à chaque fois). Sans choix, ne fait rien.
     */
    public static Job applyTo(Job job, JobRun run) {
        String chosen = run == null ? null : StringUtils.trimToNull(run.getInstanceType());
        if (chosen == null || job == null || job.getOptions() == null) {
            return job;
        }
        Options options = job.getOptions();
        options.setInstanceType(chosen);
        switch (options) {
            case TensorflowOptions o -> o.setReplicaInstanceType(chosen);
            case PytorchOptions o -> {
                o.setMasterInstanceType(chosen);
                o.setWorkerInstanceType(chosen);
            }
            case XgboostOptions o -> {
                o.setMasterInstanceType(chosen);
                o.setWorkerInstanceType(chosen);
            }
            case MxnetOptions o -> {
                o.setSchedulerInstanceType(chosen);
                o.setServerInstanceType(chosen);
                o.setWorkerInstanceType(chosen);
            }
            case SparkOptions o -> {
                o.setDriverInstanceType(chosen);
                o.setExecutorInstanceType(chosen);
            }
            case DaskOptions o -> {
                o.setDriverInstanceType(chosen);
                o.setWorkerInstanceType(chosen);
            }
            case RayOptions o -> {
                o.setDriverInstanceType(chosen);
                o.setWorkerInstanceType(chosen);
            }
            case FlinkOptions o -> {
                o.setJobManagerInstanceType(chosen);
                o.setTaskManagerInstanceType(chosen);
            }
            case LowCodeOptions o -> o.setExecutorInstanceType(chosen);
            default -> {
            }
        }
        return job;
    }

    /**
     * Le refus d'un type choisi, ou {@code null} s'il est recevable : il doit exister au catalogue,
     * figurer dans les types autorisés de la cible quand elle en déclare, et porter des cartes si le
     * job en demande.
     */
    public static RuntimeException refusal(String chosen, Map<String, InstanceType> catalogue, WithTargetAndMetadata target, Job job) {
        if (StringUtils.isBlank(chosen)) {
            return null;
        }
        InstanceType type = catalogue == null ? null : catalogue.get(chosen.trim());
        if (type == null) {
            return StandardErrorCodes.INSTANCE_TYPE_NOT_FOUND.wrapAsException(chosen);
        }
        List<String> allowed = allowedOn(target);
        if (allowed != null && !allowed.isEmpty() && !allowed.contains(type.getId())) {
            return StandardErrorCodes.INSTANCE_TYPE_NOT_ALLOWED.wrapAsException(type.getId(), target.getId());
        }
        if (job != null && job.getOptions() != null && job.getOptions().isGpu() && type.getGpus() < 1) {
            return StandardErrorCodes.INVALID_DEFINITION.wrapAsException("instance type " + type.getId() + " has no GPU, the job asks for one");
        }
        return null;
    }

    private static List<String> allowedOn(WithTargetAndMetadata target) {
        if (target instanceof Infrastructure infrastructure) {
            return infrastructure.getAllowedInstanceTypes();
        }
        if (target instanceof Device device) {
            return device.getAllowedInstanceTypes();
        }
        return null;
    }
}
