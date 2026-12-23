// SPDX-License-Identifier: Apache-2.0
package graal.systems.system.scheduler.k8s;

import io.fabric8.kubernetes.api.model.ContainerStatusBuilder;
import io.fabric8.kubernetes.api.model.Pod;
import io.fabric8.kubernetes.api.model.PodBuilder;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 2026-10-16 (live suite on dev): a workspace pod present but not yet ready was read as
 * {@code stopped}; the console stopped rereading the workspace and "Open" stayed greyed out once the pod
 * was ready. It is now {@code starting}, a state the console rereads.
 */
class WorkspaceStatusTest {

    private static Pod pod(String phase, Boolean started, Boolean ready) {
        PodBuilder builder = new PodBuilder().withNewMetadata().withName("ws").endMetadata()
                .withNewStatus().withPhase(phase).endStatus();
        if (started != null) {
            builder.editStatus().withContainerStatuses(new ContainerStatusBuilder().withName("workspace")
                    .withStarted(started).withReady(ready).build()).endStatus();
        }
        return builder.build();
    }

    @Test
    @DisplayName("no pod: stopped")
    void noPodIsStopped() {
        assertThat(KubernetesWorkspaceSchedulerAdapter.statusOf(null)).isEqualTo("stopped");
    }

    @Test
    @DisplayName("pending pod (image being pulled, no container): starting, not stopped or unknown")
    void aPendingPodIsStarting() {
        assertThat(KubernetesWorkspaceSchedulerAdapter.statusOf(pod("Pending", null, null))).isEqualTo("starting");
    }

    @Test
    @DisplayName("container started but not ready: starting")
    void aStartedButNotReadyContainerIsStarting() {
        assertThat(KubernetesWorkspaceSchedulerAdapter.statusOf(pod("Running", true, false))).isEqualTo("starting");
    }

    @Test
    @DisplayName("container started and ready: running")
    void aReadyContainerIsRunning() {
        assertThat(KubernetesWorkspaceSchedulerAdapter.statusOf(pod("Running", true, true))).isEqualTo("running");
    }

    @Test
    @DisplayName("pod being deleted: stopping; failed pod: failed")
    void deletionAndFailure() {
        Pod deleting = pod("Running", true, true);
        deleting.getMetadata().setDeletionTimestamp("2026-10-16T13:00:00Z");
        assertThat(KubernetesWorkspaceSchedulerAdapter.statusOf(deleting)).isEqualTo("stopping");
        assertThat(KubernetesWorkspaceSchedulerAdapter.statusOf(pod("Failed", true, false))).isEqualTo("failed");
    }
}
