// SPDX-License-Identifier: Apache-2.0
package graal.systems.system.scheduler.k8s;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 2026-10-19 (dev): Metabase on the D0 instance (250m / 512M) had 121 MB of heap and never became
 * ready. JVM tools have a floor; everything stays under the LimitRange (2 CPU / 4096 MB per container).
 */
class WorkspaceResourcesTest {

    @Test
    @DisplayName("metabase and zeppelin are raised to 1 CPU / 2048 MB on a small instance")
    void jvmToolsHaveAFloor() {
        assertThat(KubernetesWorkspaceSchedulerAdapter.resources("metabase", 0.25, 512)).containsExactly(1, 2048);
        assertThat(KubernetesWorkspaceSchedulerAdapter.resources("zeppelin", 0.25, 512)).containsExactly(1, 2048);
        assertThat(KubernetesWorkspaceSchedulerAdapter.resources("superset", 0.25, 512)).containsExactly(0.5, 1024);
    }

    @Test
    @DisplayName("the other tools keep their instance type; a large instance is never lowered")
    void otherToolsKeepTheirInstanceType() {
        assertThat(KubernetesWorkspaceSchedulerAdapter.resources("vscode", 0.25, 512)).containsExactly(0.25, 512);
        assertThat(KubernetesWorkspaceSchedulerAdapter.resources("grafana", 0.25, 512)).containsExactly(0.25, 512);
        assertThat(KubernetesWorkspaceSchedulerAdapter.resources("metabase", 1.5, 3072)).containsExactly(1.5, 3072);
    }

    @Test
    @DisplayName("never beyond the LimitRange: 2 CPU / 4096 MB per container")
    void neverAboveTheLimitRange() {
        assertThat(KubernetesWorkspaceSchedulerAdapter.resources("jupyter", 8, 16384)).containsExactly(2, 4096);
    }
}
