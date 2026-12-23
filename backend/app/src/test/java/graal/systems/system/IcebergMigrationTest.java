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
        o.setTables(List.of("ventes.orders", "ventes.clients", "ventes.orders"));
        return o;
    }

    private static Job job(IcebergMigrationOptions o) {
        Job job = new Job();
        job.setOptions(o);
        return job;
    }

    @Test
    @DisplayName("copy by default; metastore then HDFS become options.connections; duplicate tables removed")
    void defaults() {
        IcebergMigrationOptions o = options();
        IcebergMigration.normalize(job(o));
        assertThat(IcebergMigration.action(o)).isEqualTo("copy");
        assertThat(o.getConnections()).containsExactly("hms-1", "nn-1");
        assertThat(IcebergMigration.tables(o)).containsExactly("ventes.orders", "ventes.clients");
    }

    @Test
    @DisplayName("explicit refusals: missing metastore, malformed table, two tables with the same name, unknown action, migrate without allow_migrate, namespace, bounds")
    void refusals() {
        IcebergMigrationOptions noMetastore = options();
        noMetastore.setMetastoreConnectionId(null);
        assertThatThrownBy(() -> IcebergMigration.normalize(job(noMetastore))).hasMessageContaining("metastore_connection_id");
        for (List<String> tables : List.of(List.<String>of(), List.of("orders"), List.of("ventes.x`y"), List.of("a.b.c"),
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
        // target_namespace is removed: even a well-formed value, even the tenant's, is refused (400).
        namespace.setTargetNamespace("t_energie_demo");
        assertThatThrownBy(() -> IcebergMigration.normalize(job(namespace))).hasMessageContaining("target_namespace is retired");
    }
}
