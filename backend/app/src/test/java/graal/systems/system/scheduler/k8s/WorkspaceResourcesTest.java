// SPDX-License-Identifier: Apache-2.0
package graal.systems.system.scheduler.k8s;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 2026-10-19 (dev) : Metabase sur l'instance D0 (250m / 512M) avait 121 Mo de tas et ne devenait jamais
 * prêt. Les outils JVM ont un plancher ; tout reste sous le LimitRange (2 CPU / 4096 Mo par conteneur).
 */
class WorkspaceResourcesTest {

    @Test
    @DisplayName("metabase et zeppelin sont relevés à 1 CPU / 2048 Mo sur une petite instance")
    void jvmToolsHaveAFloor() {
        assertThat(KubernetesWorkspaceSchedulerAdapter.resources("metabase", 0.25, 512)).containsExactly(1, 2048);
        assertThat(KubernetesWorkspaceSchedulerAdapter.resources("zeppelin", 0.25, 512)).containsExactly(1, 2048);
        assertThat(KubernetesWorkspaceSchedulerAdapter.resources("superset", 0.25, 512)).containsExactly(0.5, 1024);
    }

    @Test
    @DisplayName("les autres outils gardent leur type d'instance ; une grande instance n'est jamais rabaissée")
    void otherToolsKeepTheirInstanceType() {
        assertThat(KubernetesWorkspaceSchedulerAdapter.resources("vscode", 0.25, 512)).containsExactly(0.25, 512);
        assertThat(KubernetesWorkspaceSchedulerAdapter.resources("grafana", 0.25, 512)).containsExactly(0.25, 512);
        assertThat(KubernetesWorkspaceSchedulerAdapter.resources("metabase", 1.5, 3072)).containsExactly(1.5, 3072);
    }

    @Test
    @DisplayName("jamais au-delà du LimitRange : 2 CPU / 4096 Mo par conteneur")
    void neverAboveTheLimitRange() {
        assertThat(KubernetesWorkspaceSchedulerAdapter.resources("jupyter", 8, 16384)).containsExactly(2, 4096);
    }
}
