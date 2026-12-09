package graal.systems.system.domain;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.FeatureDisabledException;
import graal.systems.core.Metadata;
import graal.systems.core.Tenant;
import graal.systems.system.DataWarehouse;
import graal.systems.system.DataWarehouseQueryResult;
import graal.systems.system.Event;
import graal.systems.system.Job;
import graal.systems.system.JobRun;
import graal.systems.system.PostgreSQLOptions;
import graal.systems.system.SqlOptions;
import graal.systems.system.TrinoOptions;
import graal.systems.system.adapter.DataWarehouseSqlAdapter;
import graal.systems.system.port.DataManagerInputPort;
import graal.systems.system.port.DataWarehouseManagerInputPort;
import graal.systems.system.port.EventManagerInputPort;
import graal.systems.system.port.SecretManagerInputPort;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * F3.3 (lot L05) : le job SQL — une LECTURE classée par le classifieur de la façade, des options
 * fermées, un entrepôt lisible, un résultat exporté sans injection (CSV) ni chemin arbitraire.
 */
class SqlJobRunnerTest {

    private final DataWarehouseManagerInputPort warehouses = mock(DataWarehouseManagerInputPort.class);
    private final DataWarehouseSqlAdapter sql = mock(DataWarehouseSqlAdapter.class);
    private final graal.systems.security.rbac.RbacService rbac = mock(graal.systems.security.rbac.RbacService.class);
    private final SqlJobRunner runner = new SqlJobRunner(this.warehouses, this.sql, mock(SecretManagerInputPort.class),
            mock(DataManagerInputPort.class), mock(EventManagerInputPort.class), this.rbac, "", 1000, 60);

    /** Le lanceur a (ou non) ces droits sur le locataire ; doIfPermission laisse passer ou refuse comme le vrai service. */
    @SuppressWarnings("unchecked")
    private void callerHolds(String... permissions) {
        java.util.Set<String> held = java.util.Set.of(permissions);
        when(this.rbac.doIfPermission(any(Tenant.class), anyString(), anyString(), anyString(), any(Mono.class)))
                .thenAnswer(i -> held.contains(i.<String>getArgument(3)) ? i.getArgument(4)
                        : Mono.error(new IllegalStateException("FORBIDDEN " + i.getArgument(3))));
        when(this.rbac.hasPermission(any(Tenant.class), anyString(), anyString(), anyString()))
                .thenAnswer(i -> Mono.just(held.contains(i.<String>getArgument(3))));
    }
    private final Tenant tenant = tenantOf("energie-demo");

    private static Tenant tenantOf(String id) {
        Tenant t = new Tenant();
        t.setId(id);
        return t;
    }

    @Test
    @DisplayName("une écriture, deux instructions ou un SHOW ne sont pas un job SQL : refusés AVANT tout entrepôt")
    void onlyReadsAreJobs() {
        for (String statement : List.of("DROP TABLE t", "SELECT 1; DROP TABLE t", "SHOW TABLES", "INSERT INTO t VALUES (1)")) {
            StepVerifier.create(this.runner.checkDefinition(this.tenant, job(options(statement))))
                    .expectErrorSatisfies(e -> assertThat(e.getMessage()).containsAnyOf("DATAWAREHOUSE_QUERY_FORBIDDEN", "DATAWAREHOUSE_QUERY_INVALID"))
                    .verify();
        }
    }

    @Test
    @DisplayName("options fermées : sortie, mode, format, table, chemin relatif sans .., plafond de lignes")
    void optionsAreClosed() {
        SqlOptions o = options("SELECT 1");
        assertThat(SqlJobRunner.invalid(o, 1000)).isNull();
        assertThat(o.getOutput()).isEqualTo("file");
        o.setOutput("stdout");
        assertThat(SqlJobRunner.invalid(o, 1000)).contains("output");
        o = options("SELECT 1");
        o.setOutput("table");
        o.setTable("t; drop");
        assertThat(SqlJobRunner.invalid(o, 1000)).contains("table");
        o = options("SELECT 1");
        o.setPath("../../autre-locataire");
        assertThat(SqlJobRunner.invalid(o, 1000)).contains("path");
        o.setPath("/absolu");
        assertThat(SqlJobRunner.invalid(o, 1000)).contains("path");
        o = options("SELECT 1");
        o.setMaxRows(5000);
        assertThat(SqlJobRunner.invalid(o, 1000)).contains("max_rows");
        o = options("SELECT 1");
        o.setGpu(true);
        assertThat(SqlJobRunner.invalid(o, 1000)).contains("GPU");
    }

    @Test
    @DisplayName("une sortie table s'écrit par le Trino du locataire (ADR 0104 D3) : sans lui 400 nommé ; un entrepôt nommé qui n'est pas un dédié est refusé")
    void tableOutputNeedsTheTenantTrino() {
        callerHolds("/catalog/read", "/catalog/edit");
        SqlOptions o = options("SELECT * FROM conso");
        o.setOutput("table");
        o.setTable("conso_agregee");
        when(this.warehouses.findDataWarehouseById(any(), anyString())).thenReturn(Mono.just(dedicatedTrino()));
        when(this.warehouses.findTenantTrino(any())).thenReturn(Mono.empty());
        StepVerifier.create(this.runner.checkDefinition(this.tenant, job(o)))
                .expectErrorSatisfies(e -> assertThat(e).hasMessageContaining("tenant's Trino")).verify();

        when(this.warehouses.findTenantTrino(any())).thenReturn(Mono.just(dedicatedTrino()));
        StepVerifier.create(this.runner.checkDefinition(this.tenant, job(o))).verifyComplete();

        // Point 7 de la revue : un entrepôt externe n'est plus remplacé en silence par le Trino du locataire.
        when(this.warehouses.findDataWarehouseById(any(), anyString())).thenReturn(Mono.just(warehouse(new PostgreSQLOptions())));
        StepVerifier.create(this.runner.checkDefinition(this.tenant, job(o)))
                .expectErrorSatisfies(e -> assertThat(e).hasMessageContaining("dedicated Trino")).verify();

        when(this.warehouses.findDataWarehouseById(any(), anyString())).thenReturn(Mono.just(warehouse(new TrinoOptions())));
        StepVerifier.create(this.runner.checkDefinition(this.tenant, job(o))).verifyComplete();

        when(this.warehouses.findDataWarehouseById(any(), anyString())).thenReturn(Mono.empty());
        StepVerifier.create(this.runner.checkDefinition(this.tenant, job(o)))
                .expectErrorSatisfies(e -> assertThat(e).hasMessageContaining("DATAWAREHOUSE_NOT_FOUND")).verify();
    }

    @Test
    @DisplayName("revue sécurité : la table s'écrit sous le principal du moteur, donc le lanceur doit tenir /catalog/read ET /catalog/edit (définition ET lancement)")
    void tableOutputNeedsTheCallersCatalogRights() {
        SqlOptions o = options("SELECT * FROM conso");
        o.setOutput("table");
        o.setTable("conso_agregee");
        when(this.warehouses.findDataWarehouseById(any(), anyString())).thenReturn(Mono.just(dedicatedTrino()));
        when(this.warehouses.findTenantTrino(any())).thenReturn(Mono.just(dedicatedTrino()));
        when(this.sql.missingFeature(any())).thenReturn(null);
        for (String[] held : new String[][]{{}, {"/catalog/read"}, {"/catalog/edit"}}) {
            callerHolds(held);
            StepVerifier.create(this.runner.checkDefinition(this.tenant, job(o)))
                    .expectErrorSatisfies(e -> assertThat(e).hasMessageContaining("FORBIDDEN")).verify();
            StepVerifier.create(this.runner.prepare(this.tenant, job(o), new JobRun()))
                    .expectErrorSatisfies(e -> assertThat(e).hasMessageContaining("FORBIDDEN")).verify();
        }
        callerHolds("/catalog/read", "/catalog/edit");
        StepVerifier.create(this.runner.prepare(this.tenant, job(o), new JobRun())).expectNextCount(1).verifyComplete();
    }

    @Test
    @DisplayName("revue sécurité : mode replace sur le Trino dédié supprime une table du lac : 400 nommé sans /catalog/delete")
    void replaceNeedsCatalogDelete() {
        SqlOptions o = options("SELECT * FROM conso");
        o.setOutput("table");
        o.setTable("conso_agregee");
        o.setMode("replace");
        when(this.warehouses.findDataWarehouseById(any(), anyString())).thenReturn(Mono.just(dedicatedTrino()));
        when(this.warehouses.findTenantTrino(any())).thenReturn(Mono.just(dedicatedTrino()));
        callerHolds("/catalog/read", "/catalog/edit");
        StepVerifier.create(this.runner.checkDefinition(this.tenant, job(o)))
                .expectErrorSatisfies(e -> assertThat(e).hasMessageContaining("/catalog/delete")).verify();
        callerHolds("/catalog/read", "/catalog/edit", "/catalog/delete");
        StepVerifier.create(this.runner.checkDefinition(this.tenant, job(o))).verifyComplete();
    }

    @Test
    @DisplayName("au lancement : un moteur injoignable (pilote absent, Trino non configuré) répond 501 nommé ; sinon le run part en running")
    void prepareChecksTheEngine() {
        SqlOptions o = options("SELECT 1");
        when(this.warehouses.findDataWarehouseById(any(), anyString())).thenReturn(Mono.just(warehouse(new TrinoOptions())));
        when(this.sql.missingFeature(any())).thenReturn("datawarehouse.trino");
        StepVerifier.create(this.runner.prepare(this.tenant, job(o), new JobRun()))
                .expectError(FeatureDisabledException.class).verify();
        when(this.sql.missingFeature(any())).thenReturn(null);
        StepVerifier.create(this.runner.prepare(this.tenant, job(o), new JobRun()))
                .assertNext(r -> assertThat(r.getStatus()).isEqualTo("running")).verifyComplete();
    }

    @Test
    @DisplayName("revue sécurité : prepare FIGE l'entrepôt validé dans le run (start le relit par identifiant, sans refaire findTenantTrino)")
    void prepareFreezesTheValidatedWarehouse() {
        SqlOptions o = options("SELECT 1");
        when(this.warehouses.findDataWarehouseById(any(), anyString())).thenReturn(Mono.just(dedicatedTrino()));
        when(this.warehouses.findTenantTrino(any())).thenReturn(Mono.just(dedicatedTrino()));
        when(this.sql.missingFeature(any())).thenReturn(null);
        callerHolds("/catalog/read");
        JobRun run = new JobRun();
        StepVerifier.create(this.runner.prepare(this.tenant, job(o), run)).expectNextCount(1).verifyComplete();
        assertThat(run.getMetadata().any()).containsEntry(SqlJobRunner.WAREHOUSE_KEY, "dwh");
    }

    @Test
    @DisplayName("revue sécurité : une sortie fichier sur un Trino dédié lit le lac sous graal_reader : /catalog/read exigé")
    void fileOutputOnDedicatedTrinoNeedsCatalogRead() {
        SqlOptions o = options("SELECT 1");
        when(this.warehouses.findDataWarehouseById(any(), anyString())).thenReturn(Mono.just(dedicatedTrino()));
        when(this.sql.missingFeature(any())).thenReturn(null);
        callerHolds();
        StepVerifier.create(this.runner.prepare(this.tenant, job(o), new JobRun()))
                .expectErrorSatisfies(e -> assertThat(e).hasMessageContaining("FORBIDDEN")).verify();
        callerHolds("/catalog/read");
        StepVerifier.create(this.runner.prepare(this.tenant, job(o), new JobRun())).expectNextCount(1).verifyComplete();
    }

    @Test
    @DisplayName("CSV : RFC 4180, et une cellule qui commence par = + - @ est neutralisée (injection de formule)")
    void csvIsSafe() {
        DataWarehouseQueryResult result = new DataWarehouseQueryResult();
        result.getColumns().add(new DataWarehouseQueryResult.Column("region", "varchar"));
        result.getColumns().add(new DataWarehouseQueryResult.Column("conso", "double"));
        result.getRows().add(new ArrayList<>(List.of("Bretagne, Ouest", -12.5)));
        result.getRows().add(new ArrayList<>(List.of("=HYPERLINK(\"x\")", 3)));
        List<Object> nulls = new ArrayList<>();
        nulls.add(null);
        nulls.add("\"cité\"");
        result.getRows().add(nulls);
        String csv = new String(SqlJobRunner.csv(result), StandardCharsets.UTF_8);
        assertThat(csv).isEqualTo("region,conso\r\n\"Bretagne, Ouest\",-12.5\r\n\"'=HYPERLINK(\"\"x\"\")\",3\r\n,\"\"\"cité\"\"\"\r\n");
    }

    @Test
    @DisplayName("le dossier du lac : sql-results/<job>/<run> par défaut, sinon le chemin relatif de l'utilisateur")
    void folder() {
        Job job = job(options("SELECT 1"));
        JobRun run = new JobRun();
        run.setId("run");
        assertThat(SqlJobRunner.folder((SqlOptions) job.getOptions(), job, run)).isEqualTo("sql-results/job/run");
        ((SqlOptions) job.getOptions()).setPath("exports/conso/");
        assertThat(SqlJobRunner.folder((SqlOptions) job.getOptions(), job, run)).isEqualTo("exports/conso");
    }

    @Test
    @DisplayName("prod 2026-10-30 (job 3767838d) : sortie fichier sans lac provisionné → run failed qui NOMME la métadonnée, sans lancer la requête")
    void aFileOutputWithoutDataLakeSaysWhatIsMissing() {
        EventManagerInputPort events = mock(EventManagerInputPort.class);
        DataManagerInputPort data = mock(DataManagerInputPort.class);
        when(events.createEventForObjectTypeAndId(any(), any())).thenAnswer(i -> Mono.just(i.getArgument(1)));
        SqlJobRunner runner = new SqlJobRunner(this.warehouses, this.sql, mock(SecretManagerInputPort.class), data, events, mock(graal.systems.security.rbac.RbacService.class), "", 1000, 60);
        when(this.warehouses.findDataWarehouseById(any(), anyString())).thenReturn(Mono.just(warehouse(new TrinoOptions())));
        Tenant tenant = new Tenant();
        tenant.setId("graal-admin");
        Metadata metadata = new Metadata();
        // Ce que porte graal-admin en prod : libraries-* et projects-*, aucun datalake-*.
        metadata.set("projects-blob-storage-type", "s3");
        metadata.set("projects-blob-storage-bucket", "graal-admin-projects");
        tenant.setMetadata(metadata);
        JobRun run = new JobRun();
        run.setId("run");

        runner.start(tenant, job(options("SELECT 1")), run);

        ArgumentCaptor<Event> captor = ArgumentCaptor.forClass(Event.class);
        verify(events, timeout(5_000).times(2)).createEventForObjectTypeAndId(any(), captor.capture());
        Event failed = captor.getAllValues().get(1);
        assertThat(failed.getType()).isEqualTo("failed");
        String error = String.valueOf(((java.util.Map<?, ?>) failed.getMetadata().any().get("results")).get("error"));
        assertThat(error).contains("TENANT_CONFIGURATION_ERROR")
                .contains("object storage 'datalake'")
                .contains("datalake-blob-storage-type")
                .contains("output=table");
        verify(this.sql, never()).queryForJob(any(), any(), any(), any(), anyInt(), anyInt());
        verify(data, never()).uploadFile(any(), any(), any());
    }

    private static SqlOptions options(String statement) {
        SqlOptions o = new SqlOptions();
        o.setDatawarehouseId("dwh");
        o.setStatement(statement);
        return o;
    }

    private static Job job(SqlOptions options) {
        Job job = new Job();
        job.setId("job");
        job.setOptions(options);
        return job;
    }

    private static DataWarehouse dedicatedTrino() {
        TrinoOptions options = new TrinoOptions();
        options.setHost("dw-abc.graal-demo.svc");
        DataWarehouse dataWarehouse = warehouse(options);
        dataWarehouse.setType("managed");
        dataWarehouse.setInfrastructureId("infra");
        return dataWarehouse;
    }

    private static DataWarehouse warehouse(graal.systems.system.DataWarehouseOptions options) {
        DataWarehouse dataWarehouse = new DataWarehouse();
        dataWarehouse.setId("dwh");
        dataWarehouse.setOptions(options);
        dataWarehouse.setMetadata(new Metadata());
        return dataWarehouse;
    }
}
