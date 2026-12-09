// SPDX-License-Identifier: Apache-2.0
package graal.systems.system;

import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** ADR 0104 D3 : « le Trino du locataire » est le plus ancien Trino dédié ; ni un Starburst ni un Trino de plateforme. */
class TenantTrinoCandidatesTest {

    private static DataWarehouse dedicated(String id, Instant created, ManagedDataWarehouseOptions options) {
        options.setHost(id + ".engine.svc");
        DataWarehouse d = new DataWarehouse();
        d.setId(id);
        d.setType("managed");
        d.setInfrastructureId("infra-1");
        d.setOptions(options);
        d.setCreated(created);
        return d;
    }

    @Test
    @DisplayName("les Trino dédiés sont rendus du plus ancien au plus récent ; un Starburst et un Trino de plateforme sont écartés")
    void oldestFirst() {
        DataWarehouse recent = dedicated("b", Instant.parse("2026-11-02T10:00:00Z"), new TrinoOptions());
        DataWarehouse oldest = dedicated("c", Instant.parse("2026-10-01T10:00:00Z"), new TrinoOptions());
        DataWarehouse undated = dedicated("a", null, new TrinoOptions());
        DataWarehouse starburst = dedicated("s", Instant.parse("2026-09-01T10:00:00Z"), new StarburstOptions());
        DataWarehouse platform = new DataWarehouse();
        platform.setId("p");
        platform.setType("trino");
        platform.setOptions(new TrinoOptions());
        platform.setCreated(Instant.parse("2026-08-01T10:00:00Z"));

        List<DataWarehouse> ordered = DataWarehouseEngines.tenantTrinoCandidates(List.of(recent, undated, starburst, platform, oldest));

        assertThat(ordered).extracting(DataWarehouse::getId).containsExactly("c", "b", "a");
    }

    @Test
    @DisplayName("sans Trino dédié, aucun candidat")
    void none() {
        assertThat(DataWarehouseEngines.tenantTrinoCandidates(List.of())).isEmpty();
    }
}
