package graal.systems.system.sql;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.SystemAuthentications;
import graal.systems.core.Tenant;
import graal.systems.core.catalog.TableMaintenance;
import graal.systems.core.reactive.Blocking;
import graal.systems.system.DataWarehouse;
import graal.systems.system.DataWarehouseEngines;
import graal.systems.system.LakeSession;
import graal.systems.system.TenantSchemas;
import graal.systems.system.adapter.EngineWriterCredentialsAdapter;
import graal.systems.system.adapter.IcebergCatalogAccessAdapter;
import graal.systems.system.adapter.IcebergMaintenanceEngineAdapter;
import graal.systems.system.port.DataWarehouseManagerInputPort;
import org.springframework.beans.factory.ObjectProvider;
import reactor.core.publisher.Mono;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.regex.Pattern;

/**
 * The table procedures of Trino on the tenant's dedicated engine (ADR 0135), under {@code graal_writer}: the engine
 * rules bound it to the tenant's schema of the lake, and allow {@code ALTER TABLE ... EXECUTE} to the owner as
 * written (table procedures are not the {@code procedures} of the rules). Statements are composed here from
 * validated values only.
 */
public class TrinoTableMaintenance implements IcebergMaintenanceEngineAdapter {

    /** A commit refused because the table moved: Trino's error, or Iceberg's words in it. */
    private static final Pattern CONFLICT = Pattern.compile(
            "ICEBERG_COMMIT_ERROR|Failed to commit|Cannot commit|CommitFailedException|Found conflicting|conflicting files",
            Pattern.CASE_INSENSITIVE);

    private final ObjectProvider<JdbcDataWarehouseSqlAdapter> jdbc;
    private final ObjectProvider<EngineWriterCredentialsAdapter> writers;
    private final ObjectProvider<DataWarehouseManagerInputPort> warehouses;
    private final ObjectProvider<IcebergCatalogAccessAdapter> catalog;
    private final String issuerOrigin;

    public TrinoTableMaintenance(ObjectProvider<JdbcDataWarehouseSqlAdapter> jdbc, ObjectProvider<EngineWriterCredentialsAdapter> writers,
                                 ObjectProvider<DataWarehouseManagerInputPort> warehouses,
                                 ObjectProvider<IcebergCatalogAccessAdapter> catalog, String issuerOrigin) {
        this.jdbc = jdbc;
        this.writers = writers;
        this.warehouses = warehouses;
        this.catalog = catalog;
        this.issuerOrigin = issuerOrigin;
    }

    @Override
    public boolean supported() {
        IcebergCatalogAccessAdapter lake = this.catalog.getIfAvailable();
        return lake != null && lake.enabled() && lake.rest() && this.writers.getIfAvailable() != null && this.jdbc.getIfAvailable() != null;
    }

    @Override
    public Mono<String> runningEngine(Tenant tenant) {
        return SystemAuthentications.runAsSystem(Mono.defer(() -> this.warehouses.getObject().findTenantTrino(tenant)),
                        tenant.getId(), this.issuerOrigin)
                .map(DataWarehouse::getId);
    }

    @Override
    public Mono<TableMaintenance.Measure> measure(Tenant tenant, String engineId, String table, Duration timeout) {
        return onEngine(tenant, engineId, timeout, (statement, writer) -> {
            long files;
            long bytes;
            // content 0: data files (1 and 2 are delete files).
            try (ResultSet rs = statement.executeQuery("SELECT count(*), coalesce(sum(file_size_in_bytes), 0) FROM "
                    + qualified(writer, tenant, table + "$files") + " WHERE content = 0")) {
                rs.next();
                files = rs.getLong(1);
                bytes = rs.getLong(2);
            }
            try (ResultSet rs = statement.executeQuery("SELECT count(*) FROM " + qualified(writer, tenant, table + "$snapshots"))) {
                rs.next();
                return TableMaintenance.Measure.of(files, bytes, rs.getLong(1));
            }
        });
    }

    @Override
    public Mono<Void> execute(Tenant tenant, String engineId, String table, TableMaintenance.Operation operation, int retentionDays,
                              Integer mergeBelowMb, Duration timeout) {
        return onEngine(tenant, engineId, timeout, (statement, writer) -> {
            statement.execute(sql(qualified(writer, tenant, table), operation, retentionDays, mergeBelowMb));
            // Returns once the procedure has committed. Whatever rows it leaves are drained, not kept.
            try (ResultSet rs = statement.getResultSet()) {
                while (rs != null && rs.next()) {
                    // nothing kept: before and after are measured on the table itself
                }
            }
            return Boolean.TRUE;
        }).then();
    }

    static String sql(String table, TableMaintenance.Operation operation, int retentionDays, Integer mergeBelowMb) {
        String procedure = switch (operation) {
            case OPTIMIZE -> mergeBelowMb == null ? "optimize" : "optimize(file_size_threshold => '" + mergeBelowMb.intValue() + "MB')";
            case EXPIRE_SNAPSHOTS -> "expire_snapshots(retention_threshold => '" + retentionDays + "d')";
            case REMOVE_ORPHAN_FILES -> "remove_orphan_files(retention_threshold => '" + retentionDays + "d')";
        };
        return "ALTER TABLE " + table + " EXECUTE " + procedure;
    }

    private static String qualified(EngineWriterCredentialsAdapter writer, Tenant tenant, String table) {
        return quote(writer.catalog()) + "." + quote(TenantSchemas.of(tenant)) + "." + quote(table);
    }

    private static String quote(String identifier) {
        return '"' + identifier.replace("\"", "\"\"") + '"';
    }

    private interface OnEngine<T> {
        T run(Statement statement, EngineWriterCredentialsAdapter writer) throws SQLException;
    }

    private <T> Mono<T> onEngine(Tenant tenant, String engineId, Duration timeout, OnEngine<T> work) {
        EngineWriterCredentialsAdapter writer = this.writers.getObject();
        Mono<DataWarehouse> engine = SystemAuthentications.runAsSystem(
                Mono.defer(() -> this.warehouses.getObject().findDataWarehouseById(tenant, engineId)), tenant.getId(), this.issuerOrigin);
        return engine.filter(DataWarehouseEngines::isDedicatedTrino)
                .switchIfEmpty(Mono.error(() -> new EngineUnavailable("the SQL engine no longer exists")))
                .flatMap(warehouse -> writer.writerPasswords(tenant, engineId)
                        .filter(passwords -> !passwords.isEmpty())
                        .switchIfEmpty(Mono.error(() -> new EngineUnavailable("the SQL engine has no write account on the lake")))
                        .flatMap(passwords -> Blocking.call(() -> {
                            int seconds = (int) Math.max(1, timeout.toSeconds());
                            // An engine that asks before each read (ADR 0133) answers to a name, never to the account itself.
                            String session = warehouse.isEngineDecisions() ? LakeSession.MAINTENANCE.user() : null;
                            try {
                                return JdbcDataWarehouseSqlAdapter.withCandidates(passwords, password -> {
                                    try (Connection c = JdbcDataWarehouseSqlAdapter.as(this.jdbc.getObject().dedicatedConnection(warehouse,
                                            writer.writerUser(), JdbcDataWarehouseSqlAdapter.secretOf(password), seconds), session);
                                         Statement statement = c.createStatement()) {
                                        statement.setQueryTimeout(seconds);
                                        return work.run(statement, writer);
                                    }
                                });
                            } catch (SQLException e) {
                                throw classify(warehouse, e);
                            }
                        })));
    }

    private RuntimeException classify(DataWarehouse warehouse, SQLException e) {
        String message = JdbcDataWarehouseSqlAdapter.cleanMessage(e);
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof java.net.ConnectException || t instanceof java.net.UnknownHostException) {
                return new EngineUnavailable(message);
            }
            if (CONFLICT.matcher(String.valueOf(t.getMessage())).find()) {
                return new CommitConflict(message);
            }
        }
        if (TrinoStartup.isStartupError(e) || this.jdbc.getObject().engineStartingNow(warehouse)) {
            return new EngineUnavailable(message);
        }
        return new IllegalStateException(message);
    }
}
