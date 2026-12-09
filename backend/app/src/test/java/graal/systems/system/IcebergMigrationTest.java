package graal.systems.system;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Collections;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class IcebergMigrationTest {

    static IcebergMigrationOptions options() {
        IcebergMigrationOptions o = new IcebergMigrationOptions();
        o.setMetastoreConnectionId("hms-1");
        o.setHdfsConnectionId("nn-1");
        o.setTables(List.of("ventes.commandes", "ventes.clients", "ventes.commandes"));
        return o;
    }

    private static Job job(IcebergMigrationOptions o) {
        Job job = new Job();
        job.setOptions(o);
        return job;
    }

    @Test
    @DisplayName("copy par défaut ; métastore puis HDFS deviennent options.connections ; doublons de tables retirés")
    void defaults() {
        IcebergMigrationOptions o = options();
        IcebergMigration.normalize(job(o));
        assertThat(IcebergMigration.action(o)).isEqualTo("copy");
        assertThat(o.getConnections()).containsExactly("hms-1", "nn-1");
        assertThat(IcebergMigration.tables(o)).containsExactly("ventes.commandes", "ventes.clients");
    }

    @Test
    @DisplayName("refus nommés : métastore absent, table hors forme, deux tables au même nom, action inconnue, migrate sans allow_migrate, namespace, bornes")
    void refusals() {
        IcebergMigrationOptions noMetastore = options();
        noMetastore.setMetastoreConnectionId(null);
        assertThatThrownBy(() -> IcebergMigration.normalize(job(noMetastore))).hasMessageContaining("metastore_connection_id");
        for (List<String> tables : List.of(List.<String>of(), List.of("commandes"), List.of("ventes.x`y"), List.of("a.b.c"),
                Collections.nCopies(101, "a.b"))) {
            IcebergMigrationOptions o = options();
            o.setTables(tables);
            assertThatThrownBy(() -> IcebergMigration.normalize(job(o))).as(tables.toString()).hasMessageContaining("tables");
        }
        IcebergMigrationOptions twins = options();
        twins.setTables(List.of("ventes.t", "achats.T"));
        assertThatThrownBy(() -> IcebergMigration.normalize(job(twins))).hasMessageContaining("same Iceberg table");
        IcebergMigrationOptions action = options();
        action.setAction("drop");
        assertThatThrownBy(() -> IcebergMigration.normalize(job(action))).hasMessageContaining("action");
        IcebergMigrationOptions migrate = options();
        migrate.setAction("migrate");
        assertThatThrownBy(() -> IcebergMigration.normalize(job(migrate))).hasMessageContaining("allow_migrate");
        migrate.setAllowMigrate(true);
        IcebergMigration.normalize(job(migrate));
        IcebergMigrationOptions namespace = options();
        // target_namespace est retiré : même une valeur bien formée, même celle du locataire, est refusée (400).
        namespace.setTargetNamespace("t_energie_demo");
        assertThatThrownBy(() -> IcebergMigration.normalize(job(namespace))).hasMessageContaining("target_namespace is retired");
    }
}
