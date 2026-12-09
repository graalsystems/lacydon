package graal.systems.system.scheduler.k8s;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import io.fabric8.kubernetes.api.model.HasMetadata;
import io.fabric8.kubernetes.api.model.batch.v1.Job;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.dsl.base.PatchContext;
import io.fabric8.kubernetes.client.dsl.base.PatchType;
import lombok.extern.slf4j.Slf4j;

/**
 * Le Job d'un run naît SUSPENDU tant que ses Secrets n'existent pas (2026-10-26, drapeau
 * {@code graal.run.suspend-until-secrets}).
 *
 * <p>{@code <clé>-run-credentials} et {@code <clé>-pull} portent une {@code ownerReference} vers le Job : il leur
 * faut son uid, donc ils sont créés APRÈS lui. Sans suspension, le pod est planifié avant eux — mesuré sur dev le
 * 2026-10-26 : {@code FailedToRetrieveImagePullSecret} au premier essai, le kubelet ne passant qu'au réessai, et
 * une image PRIVÉE dans un init-container partirait sans identifiant. Désormais : le Job est créé avec
 * {@code spec.suspend: true} (uid, aucun pod), les Secrets sont posés, puis le Job reprend par un patch
 * {@code spec.suspend: false} (verbe {@code patch} sur {@code jobs}, Role {@code graal-scheduler}). Kubernetes ne
 * fait courir {@code activeDeadlineSeconds} qu'à la reprise. Si un Secret ou la reprise échoue, le Job — qui n'a
 * jamais eu de pod — est supprimé et l'erreur remonte : le run échoue au lancement.</p>
 *
 * <p>Un run continu (Deployment) n'est pas concerné : il n'a pas d'état suspendu, et il garde l'ordre d'avant.</p>
 */
@Slf4j
final class RunJobSuspension {

    static final String PROPERTY = "graal.run.suspend-until-secrets";

    private static final String RESUME = "{\"spec\":{\"suspend\":false}}";

    private RunJobSuspension() {
    }

    /** Le Job rendu, à créer suspendu. */
    static void suspend(Job job) {
        if (job.getSpec() != null) {
            job.getSpec().setSuspend(true);
        }
    }

    /** Vrai si ce propriétaire est un Job créé suspendu, donc à reprendre. */
    static boolean isSuspended(HasMetadata owner) {
        return owner instanceof Job job && job.getSpec() != null && Boolean.TRUE.equals(job.getSpec().getSuspend());
    }

    /** Reprend le Job : ses pods partent seulement maintenant, ses Secrets existent. */
    static void resume(KubernetesClient client, String namespace, HasMetadata owner) {
        client.batch().v1().jobs().inNamespace(namespace).withName(owner.getMetadata().getName())
                .patch(PatchContext.of(PatchType.JSON_MERGE), RESUME);
    }

    /** Le lancement a échoué avant la reprise : le Job (sans pod) et ce qu'il possède partent avec lui. */
    static void abandon(KubernetesClient client, String namespace, HasMetadata owner, RuntimeException cause) {
        try {
            client.batch().v1().jobs().inNamespace(namespace).withName(owner.getMetadata().getName()).delete();
        } catch (RuntimeException e) {
            cause.addSuppressed(e);
            log.warn("Job {} : suppression après un lancement manqué impossible ({})", owner.getMetadata().getName(), e.getMessage());
        }
    }
}
