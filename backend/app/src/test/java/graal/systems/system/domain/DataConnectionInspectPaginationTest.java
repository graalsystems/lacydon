package graal.systems.system.domain;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.system.ConnectionInspection;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** Pagination of a connection's inspection (2026-11-05): {@code skipRows} discards the first {@code offset} rows. */
class DataConnectionInspectPaginationTest {

    private static ConnectionInspection rows(int count) {
        ConnectionInspection inspection = new ConnectionInspection();
        List<List<Object>> rows = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            rows.add(new ArrayList<>(List.of((Object) ("row " + i))));
        }
        inspection.setRows(rows);
        return inspection;
    }

    @Test
    @DisplayName("offset 0: the rows are returned as they are")
    void offsetZero() {
        assertThat(DataConnectionManager.skipRows(rows(5), 0).getRows()).hasSize(5);
    }

    @Test
    @DisplayName("offset 2: the first two rows are dropped, the order is kept")
    void offsetSkips() {
        List<List<Object>> kept = DataConnectionManager.skipRows(rows(5), 2).getRows();
        assertThat(kept).hasSize(3);
        assertThat(kept.get(0).get(0)).isEqualTo("row 2");
        assertThat(kept.get(2).get(0)).isEqualTo("row 4");
    }

    @Test
    @DisplayName("offset beyond the number of rows: empty page, no error")
    void offsetBeyond() {
        assertThat(DataConnectionManager.skipRows(rows(3), 50).getRows()).isEmpty();
    }

    @Test
    @DisplayName("no rows (inspection of the object list): nothing to drop")
    void noRows() {
        ConnectionInspection inspection = new ConnectionInspection();
        assertThat(DataConnectionManager.skipRows(inspection, 10).getRows()).isNullOrEmpty();
    }

    @Test
    @DisplayName("the total pagination bound is 1000 rows")
    void maxOffset() {
        assertThat(DataConnectionManager.MAX_OFFSET).isEqualTo(1000);
    }
}
