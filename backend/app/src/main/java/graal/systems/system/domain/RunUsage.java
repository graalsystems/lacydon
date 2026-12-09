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
 * L'usage d'instance d'un run de job (2026-10-26, facturation à l'usage) : UNE règle pour ses deux fins,
 * l'événement de fin ({@code complete}/{@code failed}, {@link EventManager}) et l'annulation
 * ({@code killed}, {@link JobManager}).
 *
 * <ul>
 *   <li><strong>Durée facturée = démarrage effectif → fin.</strong> Le démarrage est
 *       {@link JobRun#getStartedAt()} (événement {@code started}) ; la file d'attente, le tirage de
 *       l'image et le Pending n'en font plus partie. Avant, c'était {@code created → maintenant}.</li>
 *   <li><strong>Aucun démarrage connu = 0 minute</strong>, et aucune ligne d'usage : un run qui échoue
 *       avant de démarrer (ImagePullBackOff, Pending sans fin) n'a rien consommé qu'on sache mesurer. On
 *       n'invente pas de durée.</li>
 *   <li><strong>Jamais négative</strong> : une fin antérieure au démarrage (horloges du cluster et de
 *       graal-api) vaut 0 — {@link EventManager#computeUsageForDuration} prenait la valeur absolue.</li>
 *   <li>Un run sur DEVICE sans infrastructure (ADR 0085) et un job SQL (F3.3) n'ont aucune instance de la
 *       plateforme à facturer.</li>
 * </ul>
 */
final class RunUsage {

    /** La clé du run de workflow dans les métadonnées d'un run d'étape (= {@code WorkflowEngine.META_WORKFLOW_RUN}). */
    static final String META_WORKFLOW_RUN = "graal.systems/workflow-run";
    /** La clé du workflow dans les métadonnées d'un run d'étape (= {@code WorkflowEngine.META_WORKFLOW}, 2026-10-26). */
    static final String META_WORKFLOW = "graal.systems/workflow";
    /** Les dimensions d'usage d'un run d'étape, lues par {@code GET /costs?for=workflow|workflowrun}. */
    static final String WORKFLOW_ID = "workflow_id";
    static final String WORKFLOW_RUN_ID = "workflow_run_id";

    private RunUsage() {
    }

    /** Les minutes facturées entre le démarrage et la fin : 0 sans démarrage, jamais négatives. */
    static long billedMinutes(Instant started, Instant ended) {
        if (started == null || ended == null || !ended.isAfter(started)) {
            return 0L;
        }
        return EventManager.computeUsageForDuration(Duration.between(started, ended));
    }

    /** Le run tourne-t-il sur des instances de la plateforme ? (pas un device seul) */
    static boolean onPlatformInstances(JobRun run) {
        return !(StringUtils.isNotBlank(run.getDeviceId()) && StringUtils.isBlank(run.getInfrastructureId()));
    }

    /**
     * Les lignes d'usage d'un run fini à {@code ended}, démarré à {@code started} : une par type
     * d'instance, datées de la fin. Vide si rien n'est à facturer (0 minute, aucune instance).
     */
    static List<Usage> usages(Job job, JobRun run, String jobId, String runId, Instant started, Instant ended) {
        long minutes = billedMinutes(started, ended);
        if (minutes == 0L || !onPlatformInstances(run)) {
            return List.of();
        }
        // Lot L05 (F4.2) : un run lancé sur un autre type d'instance est facturé à CE type.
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

    /** La dimension qui distingue un conteneur YARN du run (ADR 0105, lot H7). */
    static final String SOURCE = "source";
    static final String YARN_CONTAINER = "yarn-container";
    static final String YARN_SLOT = "yarn_slot";

    /**
     * Les lignes d'usage des conteneurs YARN d'un run fini (ADR 0105, lot H7) : une par conteneur, au type d'instance
     * choisi à sa réservation, de {@code max(réservation, démarrage du run)} à la fin du run (un conteneur vit jusqu'à
     * la fin de l'application, pour le shuffle). Sans type d'instance connu, rien (la réservation l'a dit).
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
        // 2026-10-26 : le run d'une étape de workflow porte son workflow et son run de workflow — sans eux,
        // GET /costs?for=workflow|workflowrun (filtre par inclusion JSON, aucune jointure) restait à zéro.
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

    /** Une dimension absente n'est pas écrite (Map.of levait une NullPointerException : usage perdu). */
    private static void put(Map<String, String> dimensions, String key, String value) {
        if (value != null) {
            dimensions.put(key, value);
        }
    }
}
