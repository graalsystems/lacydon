package graal.systems.system.scheduler.k8s;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.system.RunNamespaceQuota;
import io.fabric8.kubernetes.api.model.Quantity;
import io.fabric8.kubernetes.api.model.ResourceQuota;
import io.fabric8.kubernetes.api.model.ResourceQuotaBuilder;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** ADR 0089 : le plafond CPU du namespace des runs, lu sur ses ResourceQuota ({@link RunNamespaceQuotas#of}). */
class RunNamespaceQuotasTest {

    static ResourceQuota quota(Map<String, String> hard, Map<String, String> used) {
        ResourceQuotaBuilder builder = new ResourceQuotaBuilder().withNewMetadata().withName("q").endMetadata()
                .withNewStatus().endStatus();
        ResourceQuota quota = builder.build();
        quota.getStatus().setHard(hard.entrySet().stream().collect(java.util.stream.Collectors.toMap(Map.Entry::getKey, e -> new Quantity(e.getValue()))));
        quota.getStatus().setUsed(used.entrySet().stream().collect(java.util.stream.Collectors.toMap(Map.Entry::getKey, e -> new Quantity(e.getValue()))));
        return quota;
    }

    @Test
    @DisplayName("la clé CPU la plus stricte, le plus petit des quotas ; l'alloué courant de cette clé")
    void strictestCpuCeiling() {
        RunNamespaceQuota q = RunNamespaceQuotas.of("graal-run", List.of(
                quota(Map.of("limits.cpu", "64", "requests.cpu", "48", "limits.memory", "256Gi"), Map.of("limits.cpu", "10", "requests.cpu", "7500m")),
                quota(Map.of("pods", "100"), Map.of())));
        assertThat(q.status()).isEqualTo(RunNamespaceQuota.OK);
        assertThat(q.key()).isEqualTo("requests.cpu");
        assertThat(q.hardVcpu()).isEqualTo(48d);
        assertThat(q.usedVcpu()).isEqualTo(7.5d);
    }

    @Test
    @DisplayName("aucun quota CPU : absent, plafond inconnu (null)")
    void noCpuQuota() {
        RunNamespaceQuota q = RunNamespaceQuotas.of("graal-run", List.of(quota(Map.of("pods", "100"), Map.of())));
        assertThat(q.status()).isEqualTo(RunNamespaceQuota.ABSENT);
        assertThat(q.hardVcpu()).isNull();
        assertThat(RunNamespaceQuotas.of("graal-run", List.of()).status()).isEqualTo(RunNamespaceQuota.ABSENT);
    }
}
