// SPDX-License-Identifier: Apache-2.0
package graal.systems.system;

import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** ADR 0104 D3: "the tenant's Trino" is the oldest dedicated Trino; neither a Starburst nor a platform Trino. */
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
    @DisplayName("the dedicated Trinos are returned from the oldest to the most recent; a Starburst and a platform Trino are excluded")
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
    @DisplayName("without a dedicated Trino, no candidate")
    void none() {
        assertThat(DataWarehouseEngines.tenantTrinoCandidates(List.of())).isEmpty();
    }
}
