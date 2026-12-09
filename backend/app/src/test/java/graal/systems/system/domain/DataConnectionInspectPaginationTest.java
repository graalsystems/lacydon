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

/** Pagination de l'inspection d'une connexion (2026-11-05) : {@code skipRows} écarte les {@code offset} premières lignes. */
class DataConnectionInspectPaginationTest {

    private static ConnectionInspection rows(int count) {
        ConnectionInspection inspection = new ConnectionInspection();
        List<List<Object>> rows = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            rows.add(new ArrayList<>(List.of((Object) ("ligne " + i))));
        }
        inspection.setRows(rows);
        return inspection;
    }

    @Test
    @DisplayName("offset 0 : les lignes sont rendues telles quelles")
    void offsetZero() {
        assertThat(DataConnectionManager.skipRows(rows(5), 0).getRows()).hasSize(5);
    }

    @Test
    @DisplayName("offset 2 : les deux premières lignes sont écartées, l'ordre est gardé")
    void offsetSkips() {
        List<List<Object>> kept = DataConnectionManager.skipRows(rows(5), 2).getRows();
        assertThat(kept).hasSize(3);
        assertThat(kept.get(0).get(0)).isEqualTo("ligne 2");
        assertThat(kept.get(2).get(0)).isEqualTo("ligne 4");
    }

    @Test
    @DisplayName("offset au-delà du nombre de lignes : page vide, pas d'erreur")
    void offsetBeyond() {
        assertThat(DataConnectionManager.skipRows(rows(3), 50).getRows()).isEmpty();
    }

    @Test
    @DisplayName("sans lignes (inspection de la liste des objets) : rien à écarter")
    void noRows() {
        ConnectionInspection inspection = new ConnectionInspection();
        assertThat(DataConnectionManager.skipRows(inspection, 10).getRows()).isNullOrEmpty();
    }

    @Test
    @DisplayName("la borne totale de la pagination est 1000 lignes")
    void maxOffset() {
        assertThat(DataConnectionManager.MAX_OFFSET).isEqualTo(1000);
    }
}
