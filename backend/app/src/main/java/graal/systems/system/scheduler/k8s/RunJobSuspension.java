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
 * A run's Job is born SUSPENDED as long as its Secrets do not exist (2026-10-26, flag
 * {@code graal.run.suspend-until-secrets}).
 *
 * <p>{@code <key>-run-credentials} and {@code <key>-pull} carry an {@code ownerReference} to the Job: they
 * need its uid, so they are created AFTER it. Without suspension, the pod is scheduled before them — measured
 * on dev on 2026-10-26: {@code FailedToRetrieveImagePullSecret} on the first try, the kubelet only getting
 * through on retry, and a PRIVATE image in an init container would be pulled without credentials. Now: the Job
 * is created with {@code spec.suspend: true} (uid, no pod), the Secrets are set, then the Job resumes with a
 * {@code spec.suspend: false} patch (verb {@code patch} on {@code jobs}, Role {@code graal-scheduler}).
 * Kubernetes only
 * starts {@code activeDeadlineSeconds} on resume. If a Secret or the resume fails, the Job — which
 * never had a pod — is deleted and the error is returned: the run fails at launch.</p>
 *
 * <p>A continuous run (Deployment) is not concerned: it has no suspended state, and it keeps the previous
 * order.</p>
 */
@Slf4j
final class RunJobSuspension {

    static final String PROPERTY = "graal.run.suspend-until-secrets";

    private static final String RESUME = "{\"spec\":{\"suspend\":false}}";

    private RunJobSuspension() {
    }

    /** The rendered Job, to be created suspended. */
    static void suspend(Job job) {
        if (job.getSpec() != null) {
            job.getSpec().setSuspend(true);
        }
    }

    /** True if this owner is a Job created suspended, so one to be resumed. */
    static boolean isSuspended(HasMetadata owner) {
        return owner instanceof Job job && job.getSpec() != null && Boolean.TRUE.equals(job.getSpec().getSuspend());
    }

    /** Resumes the Job: its pods start only now, its Secrets exist. */
    static void resume(KubernetesClient client, String namespace, HasMetadata owner) {
        client.batch().v1().jobs().inNamespace(namespace).withName(owner.getMetadata().getName())
                .patch(PatchContext.of(PatchType.JSON_MERGE), RESUME);
    }

    /** The launch failed before the resume: the Job (without a pod) and what it owns go away with it. */
    static void abandon(KubernetesClient client, String namespace, HasMetadata owner, RuntimeException cause) {
        try {
            client.batch().v1().jobs().inNamespace(namespace).withName(owner.getMetadata().getName()).delete();
        } catch (RuntimeException e) {
            cause.addSuppressed(e);
            log.warn("Job {}: deletion after a failed launch impossible ({})", owner.getMetadata().getName(), e.getMessage());
        }
    }
}
