package graal.systems.meta.domain;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.*;
import graal.systems.meta.adapter.DatabaseRepositoryAdapter;
import graal.systems.meta.adapter.FieldRepositoryAdapter;
import graal.systems.meta.adapter.LayerRepositoryAdapter;
import graal.systems.meta.adapter.TableRepositoryAdapter;
import graal.systems.security.rbac.RbacService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import reactor.core.publisher.Mono;

import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Revue sécurité du 2026-10-02, point (4) : un {@code PATCH} JSON Patch
 * {@code {"op":"replace","path":"/id","value":"<autre>"}} faisait écrire une AUTRE ressource — le
 * droit était vérifié sur l'ancienne (la couche du chemin), l'écriture partait sur l'identifiant
 * patché. Après correctif, l'identifiant et la date de création écrits sont ceux de la ressource
 * du chemin, quoi que dise le patch.
 */
class MetaManagerPatchIdentityTest {

    private static final Instant CREATED = Instant.parse("2026-01-01T00:00:00Z");
    private static final Instant NOW = Instant.parse("2026-10-02T12:00:00Z");

    private final LayerRepositoryAdapter layers = mock(LayerRepositoryAdapter.class);
    private final DatabaseRepositoryAdapter databases = mock(DatabaseRepositoryAdapter.class);
    private final TableRepositoryAdapter tables = mock(TableRepositoryAdapter.class);
    private final FieldRepositoryAdapter fields = mock(FieldRepositoryAdapter.class);
    private final RbacService rbac = mock(RbacService.class);
    private MetaManager manager;

    private final Tenant tenant = new Tenant();
    private final Layer layer = new Layer();
    private final Database database = new Database();
    private final Table table = new Table();

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        tenant.setId("t-a");
        layer.setId("layer-mine");
        database.setId("db-mine");
        table.setId("table-mine");
        // Le droit est accordé sur la couche du CHEMIN : on regarde où l'écriture part ensuite.
        when(rbac.doIfPermission(any(Tenant.class), anyString(), anyString(), anyString(), any(Mono.class)))
                .thenAnswer(inv -> inv.getArgument(4));
        when(layers.updateLayer(any(), any())).thenAnswer(inv -> Mono.just(inv.getArgument(1)));
        when(databases.updateDatabase(any(), any(), any())).thenAnswer(inv -> Mono.just(inv.getArgument(2)));
        when(tables.updateTable(any(), any(), any(), any())).thenAnswer(inv -> Mono.just(inv.getArgument(3)));
        when(fields.updateField(any(), any(), any(), any(), any())).thenAnswer(inv -> Mono.just(inv.getArgument(4)));
        manager = new MetaManager(layers, databases, tables, fields, () -> NOW, rbac, mock(graal.systems.meta.adapter.GlossaryRepositoryAdapter.class));
    }

    @Test
    @DisplayName("REFUS : un patch de /id sur une couche n'écrit pas une autre couche")
    void layerIdIsNotPatchable() {
        Layer old = new Layer();
        old.setId("layer-mine");
        old.setCreated(CREATED);
        Layer patched = new Layer();
        patched.setId("layer-of-someone-else");
        patched.setCreated(NOW);
        patched.setName("renamed");

        Layer saved = manager.updateLayer(tenant, old, patched).block();

        ArgumentCaptor<Layer> written = ArgumentCaptor.forClass(Layer.class);
        verify(layers).updateLayer(eq(tenant), written.capture());
        assertThat(written.getValue().getId()).isEqualTo("layer-mine");
        assertThat(written.getValue().getCreated()).isEqualTo(CREATED);
        assertThat(written.getValue().getName()).isEqualTo("renamed");
        assertThat(saved.getId()).isEqualTo("layer-mine");
    }

    @Test
    @DisplayName("REFUS : un patch de /id sur une base n'écrit pas une autre base")
    void databaseIdIsNotPatchable() {
        Database old = new Database();
        old.setId("db-mine");
        old.setCreated(CREATED);
        Database patched = new Database();
        patched.setId("db-other");

        manager.updateDatabase(tenant, layer, old, patched).block();

        ArgumentCaptor<Database> written = ArgumentCaptor.forClass(Database.class);
        verify(databases).updateDatabase(eq(tenant), eq(layer), written.capture());
        assertThat(written.getValue().getId()).isEqualTo("db-mine");
        assertThat(written.getValue().getCreated()).isEqualTo(CREATED);
    }

    @Test
    @DisplayName("REFUS : un patch de /id sur une table n'écrit pas une autre table")
    void tableIdIsNotPatchable() {
        Table old = new Table();
        old.setId("table-mine");
        old.setCreated(CREATED);
        Table patched = new Table();
        patched.setId("table-other");

        manager.updateTable(tenant, layer, database, old, patched).block();

        ArgumentCaptor<Table> written = ArgumentCaptor.forClass(Table.class);
        verify(tables).updateTable(eq(tenant), eq(layer), eq(database), written.capture());
        assertThat(written.getValue().getId()).isEqualTo("table-mine");
        assertThat(written.getValue().getCreated()).isEqualTo(CREATED);
    }

    @Test
    @DisplayName("REFUS : un patch de /id sur un champ n'écrit pas un autre champ")
    void fieldIdIsNotPatchable() {
        Field old = new Field();
        old.setId("field-mine");
        old.setCreated(CREATED);
        Field patched = new Field();
        patched.setId("field-other");

        manager.updateField(tenant, layer, database, table, old, patched).block();

        ArgumentCaptor<Field> written = ArgumentCaptor.forClass(Field.class);
        verify(fields).updateField(eq(tenant), eq(layer), eq(database), eq(table), written.capture());
        assertThat(written.getValue().getId()).isEqualTo("field-mine");
        assertThat(written.getValue().getCreated()).isEqualTo(CREATED);
    }
}
