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
 * F3.3 (lot L05): the SQL job — a READ classified by the facade's classifier, closed
 * options, a readable warehouse, an exported result without injection (CSV) or arbitrary path.
 */
class SqlJobRunnerTest {

    private final DataWarehouseManagerInputPort warehouses = mock(DataWarehouseManagerInputPort.class);
    private final DataWarehouseSqlAdapter sql = mock(DataWarehouseSqlAdapter.class);
    private final graal.systems.security.rbac.RbacService rbac = mock(graal.systems.security.rbac.RbacService.class);
    private final SqlJobRunner runner = new SqlJobRunner(this.warehouses, this.sql, mock(SecretManagerInputPort.class),
            mock(DataManagerInputPort.class), mock(EventManagerInputPort.class), this.rbac, "", 1000, 60);

    /**
     * The launcher has (or not) these permissions on the tenant; doIfPermission lets through or refuses like the real
     * service.
     */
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
    @DisplayName("a write, two statements or a SHOW are not an SQL job: refused BEFORE any warehouse")
    void onlyReadsAreJobs() {
        for (String statement : List.of("DROP TABLE t", "SELECT 1; DROP TABLE t", "SHOW TABLES", "INSERT INTO t VALUES (1)")) {
            StepVerifier.create(this.runner.checkDefinition(this.tenant, job(options(statement))))
                    .expectErrorSatisfies(e -> assertThat(e.getMessage()).containsAnyOf("DATAWAREHOUSE_QUERY_FORBIDDEN", "DATAWAREHOUSE_QUERY_INVALID"))
                    .verify();
        }
    }

    @Test
    @DisplayName("closed options: output, mode, format, table, relative path without .., row cap")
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
        o.setPath("../../other-tenant");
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
    @DisplayName("a table output is written through the tenant's Trino (ADR 0104 D3): without it explicit 400; a named warehouse that is not a dedicated one is refused")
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

        // Item 7 of the review: an external warehouse is no longer silently replaced by the tenant's Trino.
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
    @DisplayName("security review: the table is written under the engine's principal, so the launcher must hold /catalog/read AND /catalog/edit (definition AND launch)")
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
    @DisplayName("security review: replace mode on the dedicated Trino drops a lake table: explicit 400 without /catalog/delete")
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
    @DisplayName("at launch: an unreachable engine (missing driver, Trino not configured) answers explicit 501; otherwise the run goes to running")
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
    @DisplayName("security review: prepare FREEZES the validated warehouse in the run (start rereads it by id, without calling findTenantTrino again)")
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
    @DisplayName("security review: a file output on a dedicated Trino reads the lake under graal_reader: /catalog/read required")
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
    @DisplayName("CSV: RFC 4180, and a cell that starts with = + - @ is neutralized (formula injection)")
    void csvIsSafe() {
        DataWarehouseQueryResult result = new DataWarehouseQueryResult();
        result.getColumns().add(new DataWarehouseQueryResult.Column("region", "varchar"));
        result.getColumns().add(new DataWarehouseQueryResult.Column("conso", "double"));
        result.getRows().add(new ArrayList<>(List.of("Bretagne, Ouest", -12.5)));
        result.getRows().add(new ArrayList<>(List.of("=HYPERLINK(\"x\")", 3)));
        List<Object> nulls = new ArrayList<>();
        nulls.add(null);
        nulls.add("\"quoted\"");
        result.getRows().add(nulls);
        String csv = new String(SqlJobRunner.csv(result), StandardCharsets.UTF_8);
        assertThat(csv).isEqualTo("region,conso\r\n\"Bretagne, Ouest\",-12.5\r\n\"'=HYPERLINK(\"\"x\"\")\",3\r\n,\"\"\"quoted\"\"\"\r\n");
    }

    @Test
    @DisplayName("the lake folder: sql-results/<job>/<run> by default, otherwise the user's relative path")
    void folder() {
        Job job = job(options("SELECT 1"));
        JobRun run = new JobRun();
        run.setId("run");
        assertThat(SqlJobRunner.folder((SqlOptions) job.getOptions(), job, run)).isEqualTo("sql-results/job/run");
        ((SqlOptions) job.getOptions()).setPath("exports/conso/");
        assertThat(SqlJobRunner.folder((SqlOptions) job.getOptions(), job, run)).isEqualTo("exports/conso");
    }

    @Test
    @DisplayName("prod 2026-10-30 (job 3767838d): file output without a provisioned lake → run failed that NAMES the metadata, without launching the query")
    void aFileOutputWithoutDataLakeSaysWhatIsMissing() {
        EventManagerInputPort events = mock(EventManagerInputPort.class);
        DataManagerInputPort data = mock(DataManagerInputPort.class);
        when(events.createEventForObjectTypeAndId(any(), any())).thenAnswer(i -> Mono.just(i.getArgument(1)));
        SqlJobRunner runner = new SqlJobRunner(this.warehouses, this.sql, mock(SecretManagerInputPort.class), data, events, mock(graal.systems.security.rbac.RbacService.class), "", 1000, 60);
        when(this.warehouses.findDataWarehouseById(any(), anyString())).thenReturn(Mono.just(warehouse(new TrinoOptions())));
        Tenant tenant = new Tenant();
        tenant.setId("graal-admin");
        Metadata metadata = new Metadata();
        // What graal-admin carries in prod: libraries-* and projects-*, no datalake-*.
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
        verify(this.sql, never()).queryForJob(any(), any(), any(), any(), anyInt(), anyInt(), any());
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
