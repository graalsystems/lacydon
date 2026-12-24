// SPDX-License-Identifier: Apache-2.0
package graal.systems.system.baremetal.k8s;

import graal.systems.system.TargetInfo;
import io.fabric8.kubernetes.api.model.Quantity;
import io.fabric8.kubernetes.api.model.ResourceQuotaBuilder;
import io.fabric8.kubernetes.api.model.ResourceQuotaListBuilder;
import io.fabric8.kubernetes.api.model.StatusBuilder;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.server.mock.KubernetesMockServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.util.unit.DataSize;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 2026-10-19: GET /capacity returned 500 on dev (graal-api does not have `list nodes`, rule 4). Without the
 * nodes, the capacity is that of the ResourceQuota of the execution namespace.
 */
class CapacityFromQuotaTest {

    private static final String PATH = "/api/v1/namespaces/graal-run/resourcequotas";
    private final KubernetesMockServer server = new KubernetesMockServer(false);
    private KubernetesClient client;

    @BeforeEach
    void start() {
        this.server.init();
        this.client = this.server.createClient();
    }

    @AfterEach
    void stop() {
        this.client.close();
        this.server.destroy();
    }

    private static io.fabric8.kubernetes.api.model.ResourceQuota quota(String cpuHard, String cpuUsed, String memHard, String memUsed) {
        return new ResourceQuotaBuilder().withNewMetadata().withName("q-" + cpuHard).endMetadata()
                .withNewStatus()
                .withHard(Map.of("limits.cpu", new Quantity(cpuHard), "limits.memory", new Quantity(memHard)))
                .withUsed(Map.of("limits.cpu", new Quantity(cpuUsed), "limits.memory", new Quantity(memUsed)))
                .endStatus().build();
    }

    @Test
    @DisplayName("the namespace quota gives the capacity: max = ceiling, current = consumed")
    void theQuotaGivesTheCapacity() {
        this.server.expect().get().withPath(PATH)
                .andReturn(200, new ResourceQuotaListBuilder().withItems(quota("32", "1500m", "96Gi", "3Gi")).build()).once();

        TargetInfo info = BareMetalKubernetesRemoteTargetEndpoint.fromQuota(this.client, "graal-run");

        assertThat(info.getTotalCpus().getMax()).isEqualTo(32.0);
        assertThat(info.getTotalCpus().getCurrent()).isEqualTo(1.5);
        assertThat(info.getTotalMemory().getMax()).isEqualTo(DataSize.ofGigabytes(96));
        assertThat(info.getTotalMemory().getCurrent()).isEqualTo(DataSize.ofGigabytes(3));
        assertThat(info.getTotalNodes()).as("the nodes are not visible: no made-up figure").isNull();
    }

    @Test
    @DisplayName("two quotas s'additionnent")
    void quotasAreSummed() {
        this.server.expect().get().withPath(PATH)
                .andReturn(200, new ResourceQuotaListBuilder().withItems(quota("8", "1", "16Gi", "1Gi"), quota("4", "2", "8Gi", "2Gi")).build()).once();

        TargetInfo info = BareMetalKubernetesRemoteTargetEndpoint.fromQuota(this.client, "graal-run");

        assertThat(info.getTotalCpus().getMax()).isEqualTo(12.0);
        assertThat(info.getTotalCpus().getCurrent()).isEqualTo(3.0);
    }

    @Test
    @DisplayName("unreadable quota (403): an empty capacity, never a 500")
    void anUnreadableQuotaGivesAnEmptyCapacity() {
        this.server.expect().get().withPath(PATH)
                .andReturn(403, new StatusBuilder().withCode(403).withReason("Forbidden").withMessage("forbidden").build()).once();

        TargetInfo info = BareMetalKubernetesRemoteTargetEndpoint.fromQuota(this.client, "graal-run");

        assertThat(info.getTotalCpus()).isNull();
        assertThat(info.getAvailabilityZones()).containsExactly("main");
    }
}
