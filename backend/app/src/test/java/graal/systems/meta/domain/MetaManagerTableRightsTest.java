package graal.systems.meta.domain;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Database;
import graal.systems.core.Field;
import graal.systems.core.Layer;
import graal.systems.core.Table;
import graal.systems.core.Tenant;
import graal.systems.meta.adapter.DatabaseRepositoryAdapter;
import graal.systems.meta.adapter.FieldRepositoryAdapter;
import graal.systems.meta.adapter.GlossaryRepositoryAdapter;
import graal.systems.meta.adapter.LayerRepositoryAdapter;
import graal.systems.meta.adapter.TableRepositoryAdapter;
import graal.systems.security.rbac.GrantedResources;
import graal.systems.security.rbac.RbacService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Rights by database and by table (ADR 0131): what a write asks for, and what a deletion forgets. */
class MetaManagerTableRightsTest {

    private final Tenant tenant = new Tenant();
    private final Layer layer = new Layer();
    private final Database database = new Database();
    private final Table table = new Table();

    private final LayerRepositoryAdapter layers = mock(LayerRepositoryAdapter.class);
    private final DatabaseRepositoryAdapter databases = mock(DatabaseRepositoryAdapter.class);
    private final TableRepositoryAdapter tables = mock(TableRepositoryAdapter.class);
    private final FieldRepositoryAdapter fields = mock(FieldRepositoryAdapter.class);
    private final RbacService rbac = mock(RbacService.class);
    private MetaManager manager;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        this.tenant.setId("t-a");
        this.layer.setId("layer");
        this.database.setId("db");
        this.table.setId("table");
        this.table.setTechnicalName("orders");
        // What is not covered is refused (the real service: AbstractRbacService).
        when(this.rbac.doIfPermission(any(Tenant.class), anyString(), anyString(), anyString(), any(Mono.class)))
                .thenReturn(Mono.error(new SecurityException("refused")));
        when(this.rbac.forgetResource(any(), anyString(), anyString())).thenReturn(Mono.just(1L));
        when(this.tables.createTable(any(), any(), any(), any())).thenAnswer(i -> Mono.just(i.getArgument(3)));
        when(this.tables.updateTable(any(), any(), any(), any())).thenAnswer(i -> Mono.just(i.getArgument(3)));
        when(this.tables.findTableByIdOrName(any(), any(), any(), anyString())).thenReturn(Mono.just(this.table));
        when(this.tables.deleteTableByIdOrName(any(), any(), any(), anyString())).thenReturn(Mono.empty());
        when(this.tables.findTables(any(), any(), any())).thenReturn(Flux.just(this.table));
        when(this.databases.findDatabaseByIdOrName(any(), any(), anyString())).thenReturn(Mono.just(this.database));
        when(this.databases.findDatabases(any(), any())).thenReturn(Flux.just(this.database));
        when(this.databases.updateDatabase(any(), any(), any())).thenAnswer(i -> Mono.just(i.getArgument(2)));
        when(this.databases.deleteDatabaseById(any(), any(), anyString())).thenReturn(Mono.empty());
        when(this.layers.findLayerByIdOrName(any(), anyString())).thenReturn(Mono.just(this.layer));
        when(this.layers.deleteLayerByIdOrName(any(), anyString())).thenReturn(Mono.empty());
        this.manager = new MetaManager(this.layers, this.databases, this.tables, this.fields, () -> Instant.EPOCH, this.rbac,
                mock(GlossaryRepositoryAdapter.class));
    }

    private void holds(String... ids) {
        when(this.rbac.grantedResources(any(Tenant.class), anyString(), anyString()))
                .thenReturn(Mono.just(GrantedResources.of(List.of(ids))));
    }

    private static void assertRefused(Mono<?> work) {
        assertThatThrownBy(work::block).isInstanceOf(SecurityException.class);
    }

    @Test
    @DisplayName("a table is edited with a right on the table, its database or its layer; not on a neighbour")
    void editATable() {
        for (String id : List.of("table", "db", "layer")) {
            holds(id);
            assertThat(this.manager.updateTable(this.tenant, this.layer, this.database, this.table, new Table()).block()).isNotNull();
            assertThat(this.manager.deleteTableByIdOrName(this.tenant, this.layer, this.database, "table").block()).isNotNull();
        }
        holds("other-table");
        assertRefused(this.manager.updateTable(this.tenant, this.layer, this.database, this.table, new Table()));
        assertRefused(this.manager.deleteTableByIdOrName(this.tenant, this.layer, this.database, "table"));
        assertRefused(this.manager.createField(this.tenant, this.layer, this.database, this.table, new Field()));
    }

    @Test
    @DisplayName("creating a table needs the database or above; a right on a table of it is not enough")
    void createATable() {
        holds("table");
        assertRefused(this.manager.createTable(this.tenant, this.layer, this.database, new Table()));
        assertRefused(this.manager.updateDatabase(this.tenant, this.layer, this.database, new Database()));
        assertRefused(this.manager.deleteDatabaseByIdOrName(this.tenant, this.layer, "db"));
        verify(this.tables, never()).createTable(any(), any(), any(), any());
        holds("db");
        assertThat(this.manager.createTable(this.tenant, this.layer, this.database, new Table()).block()).isNotNull();
    }

    @Test
    @DisplayName("a deleted table, database or layer forgets the assignments on it and on what it contained")
    void forgetsAssignments() {
        holds("layer");
        this.manager.deleteTableByIdOrName(this.tenant, this.layer, this.database, "table").block();
        verify(this.rbac).forgetResource(this.tenant, "catalog", "table");

        org.mockito.Mockito.clearInvocations(this.rbac);
        this.manager.deleteDatabaseByIdOrName(this.tenant, this.layer, "db").block();
        verify(this.rbac).forgetResource(this.tenant, "catalog", "db");
        verify(this.rbac).forgetResource(this.tenant, "catalog", "table");

        org.mockito.Mockito.clearInvocations(this.rbac);
        // Deleting the layer is checked on the layer alone (/catalog/delete).
        when(this.rbac.doIfPermission(any(Tenant.class), anyString(), anyString(), anyString(), any(Mono.class)))
                .thenAnswer(i -> i.getArgument(4));
        this.manager.deleteLayerByIdOrName(this.tenant, "layer").block();
        for (String id : List.of("layer", "db", "table")) {
            verify(this.rbac).forgetResource(this.tenant, "catalog", id);
        }
    }

    @Test
    @DisplayName("an unknown table: not found for who reads the database, the same refusal as an existing one otherwise")
    void unknownTable() {
        when(this.tables.findVisibleTables(any(), any(), any(), any())).thenReturn(Flux.empty());
        when(this.tables.findTableByIdOrName(any(), any(), any(), anyString())).thenReturn(Mono.empty());
        holds("db");
        assertThat(this.manager.findTableByIdOrName(this.tenant, this.layer, this.database, "nope").block()).isNull();
        holds("other");
        for (String name : List.of("nope", "table")) {
            assertThatThrownBy(() -> this.manager.findTableByIdOrName(this.tenant, this.layer, this.database, name).block())
                    .isInstanceOf(SecurityException.class);
        }
    }
}
