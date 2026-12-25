package graal.systems.meta.domain;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Tenant;
import graal.systems.core.catalog.EngineColumn;
import graal.systems.core.catalog.EngineTable;
import graal.systems.core.catalog.TableEngine;
import graal.systems.meta.CatalogSynchronization;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static graal.systems.meta.domain.CatalogGovernanceDatabaseTest.block;
import static graal.systems.meta.domain.CatalogGovernanceDatabaseTest.tables;
import static org.assertj.core.api.Assertions.assertThat;

/** ADR 0136: which tables keep, or kept, their files in the same place, asked of a real PostgreSQL. */
class TableDirectoriesDatabaseTest {

    CatalogGovernanceDatabaseTest catalog;
    Tenant tenant;
    String ns;
    String root;

    @BeforeAll
    static void base() throws Exception {
        CatalogGovernanceDatabaseTest.base();
    }

    @BeforeEach
    void tenant() {
        this.catalog = new CatalogGovernanceDatabaseTest();
        this.catalog.tenant();
        this.tenant = this.catalog.tenant;
        this.ns = new CatalogGovernanceDatabaseTest.FakeEngine().namespace(this.tenant);
        this.root = "s3://graal-iceberg/" + this.ns + "/";
    }

    private EngineTable table(String name, String location, String... writePaths) {
        Map<String, String> properties = new java.util.HashMap<>(Map.of("write.format.default", "parquet"));
        for (int i = 0; i < writePaths.length; i += 2) {
            properties.put(writePaths[i], writePaths[i + 1]);
        }
        return new EngineTable(this.ns, name, location, "parquet", List.of(new EngineColumn(1, "k", "long", "bigint", false, 0, null)), 42L,
                Instant.parse("2026-12-25T10:00:00Z"), "m-" + name, properties, UUID.randomUUID().toString());
    }

    private void pass(EngineTable... listed) {
        CatalogGovernanceDatabaseTest.FakeEngine engine = new CatalogGovernanceDatabaseTest.FakeEngine();
        engine.tables.addAll(List.of(listed));
        assertThat(block(this.catalog.manager(engine).reconcile(this.tenant, CatalogSynchronization.MANUAL)).status())
                .isEqualTo(CatalogSynchronization.COMPLETED);
    }

    /** {@code "<table> <directory under the root>"} of each. */
    private List<String> sharing(String table, String place) {
        return block(tables.findSharing(this.tenant, new TableEngine("iceberg", this.ns, table), place)
                .map(d -> d.table().name() + " " + d.directory().replace(this.root, "")));
    }

    @Test
    @DisplayName("the same directory, one above it, one under it: of a live table or of a dropped one, wherever its write paths say")
    void sharing() {
        EngineTable left = table("left_here", this.root + "orders-1");
        EngineTable[] live = {
                table("open", this.root + "open"),
                table("openly", this.root + "openly"),
                table("nested", this.root + "open/inside/nested/"),
                table("apart", "s3a://graal-iceberg/" + this.ns + "/apart", "write.data.path", "s3a://graal-iceberg/" + this.ns + "/archive/apart",
                        "write.metadata.path", this.root + "journal//"),
                table("stored", this.root + "stored", "write.object-storage.path", this.root + "objects", "write.folder-storage.path", this.root + "folders")};
        EngineTable[] all = java.util.Arrays.copyOf(live, live.length + 1);
        all[live.length] = left;
        pass(all);
        pass(live);

        assertThat(sharing("open", null)).containsExactly("nested open/inside/nested/");
        assertThat(sharing("nested", null)).containsExactly("open open/");
        assertThat(sharing("openly", null)).isEmpty();
        assertThat(sharing("nobody", null)).isEmpty();
        assertThat(sharing("", null)).isEmpty();

        // The start of a path: the directory of a name, a file, or less than a directory.
        assertThat(sharing("", this.root + "orders-1/")).as("dropped, its files may still be there").containsExactly("left_here orders-1/");
        assertThat(sharing("", this.root + "orders-1/data/x.parquet")).containsExactly("left_here orders-1/");
        assertThat(sharing("", this.root + "archive/")).containsExactly("apart archive/apart/");
        assertThat(sharing("", this.root + "journal/x")).containsExactly("apart journal/");
        assertThat(sharing("", this.root + "objects/a/b")).containsExactly("stored objects/");
        assertThat(sharing("", this.root + "folders/a/b")).containsExactly("stored folders/");
        assertThat(sharing("", this.root + "ope")).containsExactly("nested open/inside/nested/", "open open/", "openly openly/");
        assertThat(sharing("", this.root + "o_en/")).as("a path, not a pattern").isEmpty();
        // Its own directories, and those of the place, at once; its own are not among the answers.
        assertThat(sharing("open", this.root + "orders-1/")).containsExactly("left_here orders-1/", "nested open/inside/nested/");
        assertThat(sharing("left_here", this.root + "orders-1/")).isEmpty();
    }

    @Test
    @DisplayName("neither the tables of another organization, nor those of another engine catalog or namespace")
    void onlyItsOwn() {
        pass(table("open", this.root + "open"));
        Tenant neighbour = new Tenant();
        neighbour.setId(this.tenant.getId() + "-2");
        assertThat(sharing("", this.root)).containsExactly("open open/");
        assertThat(block(tables.findSharing(neighbour, new TableEngine("iceberg", this.ns, ""), this.root))).isEmpty();
        assertThat(block(tables.findSharing(this.tenant, new TableEngine("another", this.ns, ""), this.root))).isEmpty();
        assertThat(block(tables.findSharing(this.tenant, new TableEngine("iceberg", this.ns + "_2", ""), this.root))).isEmpty();
    }
}
