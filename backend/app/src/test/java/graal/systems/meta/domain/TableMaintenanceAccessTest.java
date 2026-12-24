package graal.systems.meta.domain;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static graal.systems.security.rbac.CommonActions.CATALOG_DELETE;
import static graal.systems.security.rbac.CommonActions.CATALOG_EDIT;
import static org.assertj.core.api.Assertions.assertThat;

class TableMaintenanceAccessTest {

    @Test
    @DisplayName("ADR 0135: edit to merge files, delete for what destroys, both when both are asked")
    void permissions() {
        assertThat(TableMaintenanceAccess.permissions(List.of("optimize"))).containsExactly(CATALOG_EDIT);
        assertThat(TableMaintenanceAccess.permissions(List.of("expire_snapshots", "remove_orphan_files")))
                .containsExactly(CATALOG_DELETE);
        assertThat(TableMaintenanceAccess.permissions(List.of("optimize", "expire_snapshots")))
                .containsExactlyInAnyOrder(CATALOG_EDIT, CATALOG_DELETE);
        // nothing readable asks for a right all the same: the refusal comes before the validation
        assertThat(TableMaintenanceAccess.permissions(null)).containsExactly(CATALOG_EDIT);
        assertThat(TableMaintenanceAccess.permissions(List.of("drop"))).containsExactly(CATALOG_EDIT);
    }
}
