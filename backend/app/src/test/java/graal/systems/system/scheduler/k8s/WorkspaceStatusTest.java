// SPDX-License-Identifier: Apache-2.0
package graal.systems.system.scheduler.k8s;

import io.fabric8.kubernetes.api.model.ContainerStatusBuilder;
import io.fabric8.kubernetes.api.model.Pod;
import io.fabric8.kubernetes.api.model.PodBuilder;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 2026-10-16 (suite live sur dev) : un pod d'espace présent mais pas encore prêt était lu
 * {@code stopped} ; la console cessait de relire l'espace et « Ouvrir » restait grisé une fois le pod
 * prêt. Il est désormais {@code starting}, un état que la console relit.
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
    @DisplayName("aucun pod : stopped")
    void noPodIsStopped() {
        assertThat(KubernetesWorkspaceSchedulerAdapter.statusOf(null)).isEqualTo("stopped");
    }

    @Test
    @DisplayName("pod en attente (image en cours de tirage, aucun conteneur) : starting, pas stopped ni unknown")
    void aPendingPodIsStarting() {
        assertThat(KubernetesWorkspaceSchedulerAdapter.statusOf(pod("Pending", null, null))).isEqualTo("starting");
    }

    @Test
    @DisplayName("conteneur démarré mais pas prêt : starting")
    void aStartedButNotReadyContainerIsStarting() {
        assertThat(KubernetesWorkspaceSchedulerAdapter.statusOf(pod("Running", true, false))).isEqualTo("starting");
    }

    @Test
    @DisplayName("conteneur démarré et prêt : running")
    void aReadyContainerIsRunning() {
        assertThat(KubernetesWorkspaceSchedulerAdapter.statusOf(pod("Running", true, true))).isEqualTo("running");
    }

    @Test
    @DisplayName("pod en cours de suppression : stopping ; pod en échec : failed")
    void deletionAndFailure() {
        Pod deleting = pod("Running", true, true);
        deleting.getMetadata().setDeletionTimestamp("2026-10-16T13:00:00Z");
        assertThat(KubernetesWorkspaceSchedulerAdapter.statusOf(deleting)).isEqualTo("stopping");
        assertThat(KubernetesWorkspaceSchedulerAdapter.statusOf(pod("Failed", true, false))).isEqualTo("failed");
    }
}
