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

import java.util.Optional;

/**
 * Le cluster Flink STANDALONE d'un run (ADR 0044, seconde étape) : un JobManager et
 * {@code taskManagers} TaskManagers, créés par graal-api POUR le run (Deployments et Service du run,
 * possédés par son Job) et supprimés à sa fin. Le pod du run (le Job) n'est que le client qui soumet :
 * {@code flink run -m <jobmanager>} pour un job {@code flink}, le pilote Beam ({@code FlinkRunner})
 * pour un job {@code beam}.
 *
 * <p>Quand un run en a-t-il un ?</p>
 * <ul>
 *   <li>{@code flink} : {@code number_task_managers} ≥ 1. Absent ou 0 : mode LOCAL, un seul pod
 *       ({@code flink run -t local}) ;</li>
 *   <li>{@code beam} : {@code runner = flink} ({@code number_task_managers} absent = 1).</li>
 * </ul>
 * <p>Types d'instance : {@code job_manager_instance_type} et {@code task_manager_instance_type}, à
 * défaut {@code instance_type}. Le MÊME calcul sert à l'ordonnanceur, aux quotas
 * ({@link RunFootprint}) et à la facturation ({@code EventManager.getInstanceTypes}).</p>
 */
public record FlinkClusterSpec(String jobManagerInstanceType, String taskManagerInstanceType, int taskManagers) {

    /** Au-delà, un run réserverait une part déraisonnable du namespace : 400 à la création. */
    public static final int MAX_TASK_MANAGERS = 16;

    public static Optional<FlinkClusterSpec> of(Options options) {
        if (options instanceof FlinkOptions flink) {
            int count = taskManagers(flink.getNumberTaskManagers());
            return count <= 0 ? Optional.empty() : Optional.of(new FlinkClusterSpec(
                    first(flink.getJobManagerInstanceType(), flink.getInstanceType()),
                    first(flink.getTaskManagerInstanceType(), flink.getInstanceType()), count));
        }
        if (options instanceof BeamOptions beam && BeamOptions.FLINK.equalsIgnoreCase(StringUtils.trimToEmpty(beam.getRunner()))) {
            int count = beam.getNumberTaskManagers() == null ? 1 : beam.getNumberTaskManagers();
            return Optional.of(new FlinkClusterSpec(
                    first(beam.getJobManagerInstanceType(), beam.getInstanceType()),
                    first(beam.getTaskManagerInstanceType(), beam.getInstanceType()), Math.max(1, count)));
        }
        return Optional.empty();
    }

    /**
     * {@code number_task_managers} est une chaîne dans {@code FlinkOptions} (héritage) et un nombre au
     * contrat : vide = 0 (mode local). Une valeur qui n'est pas un entier lève
     * {@link IllegalArgumentException}, que la création du job rend en 400.
     */
    public static int taskManagers(String value) {
        if (StringUtils.isBlank(value)) {
            return 0;
        }
        String trimmed = value.trim();
        // Le contrat le déclare « number » : un client JSON peut envoyer 2.0.
        if (trimmed.endsWith(".0")) {
            trimmed = trimmed.substring(0, trimmed.length() - 2);
        }
        try {
            return Integer.parseInt(trimmed);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("number_task_managers : un entier est attendu, reçu « " + value + " »");
        }
    }

    private static String first(String preferred, String fallback) {
        return StringUtils.isNotBlank(preferred) ? preferred : fallback;
    }
}
