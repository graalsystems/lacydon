package graal.systems.system.sql;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.ForbiddenException;
import graal.systems.core.InternalException;
import graal.systems.core.Secret;
import graal.systems.core.ServiceUnavailableException;
import graal.systems.core.Tenant;
import graal.systems.core.catalog.TableEngine;
import graal.systems.core.catalog.TableMaintenance;
import graal.systems.security.rbac.CallerIdentity;
import graal.systems.security.rbac.RbacService;
import graal.systems.system.DataWarehouse;
import graal.systems.system.TrinoOptions;
import graal.systems.system.adapter.EngineWriterCredentialsAdapter;
import graal.systems.system.domain.sql.ReadOnlySqlClassifier;
import graal.systems.system.port.DataWarehouseManagerInputPort;
import graal.systems.system.port.LakeAccessInputPort;
import io.trino.jdbc.TrinoConnection;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.ObjectProvider;
import reactor.core.publisher.Mono;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** ADR 0133: who the sessions of the engine are opened for, and when graal-api refuses to open one. */
class LakeSessionSqlAdapterTest {

    private static final TableEngine ORDERS = new TableEngine("iceberg", "t_x", "orders");

    private final Tenant tenant = new Tenant();
    private final LakeAccessInputPort lake = mock(LakeAccessInputPort.class);
    private final RbacService rbac = mock(RbacService.class);
    private final TrinoConnection engine = mock(TrinoConnection.class);
    private final EngineWriterCredentialsAdapter accounts = mock(EngineWriterCredentialsAdapter.class);
    private JdbcDataWarehouseSqlAdapter adapter;

    @SuppressWarnings("unchecked")
    private static <T> ObjectProvider<T> provider(T bean) {
        ObjectProvider<T> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(bean);
        when(provider.getObject()).thenReturn(bean);
        return provider;
    }

    @BeforeEach
    void setUp() throws SQLException {
        this.tenant.setId("x");
        this.adapter = spy(new JdbcDataWarehouseSqlAdapter("jdbc:trino://unused:8443", "", "483", "iceberg", "key", "graal-api", "trino", 30));
        this.adapter.setLakeAccess(provider(this.lake), provider(this.rbac));
        when(this.accounts.catalog()).thenReturn("iceberg");
        when(this.accounts.readerUser()).thenReturn("graal_reader");
        when(this.accounts.writerUser()).thenReturn("graal_writer");
        when(this.accounts.readerPasswords(any(), anyString())).thenReturn(Mono.just(List.of("pw")));
        when(this.accounts.writerPasswords(any(), anyString())).thenReturn(Mono.just(List.of("pw")));
        this.adapter.setWriterCredentials(provider(this.accounts));
        connections();
    }

    private void connections() throws SQLException {
        Statement statement = mock(Statement.class);
        ResultSet rows = mock(ResultSet.class);
        ResultSetMetaData columns = mock(ResultSetMetaData.class);
        when(rows.getMetaData()).thenReturn(columns);
        when(statement.executeQuery(anyString())).thenReturn(rows);
        doAnswer(call -> {
            Connection connection = mock(Connection.class);
            when(connection.createStatement()).thenReturn(statement);
            when(connection.unwrap(TrinoConnection.class)).thenReturn(this.engine);
            return connection;
        }).when(this.adapter).dedicatedConnection(any(), anyString(), any(), anyInt());
    }

    private static DataWarehouse dedicated(boolean asks) {
        DataWarehouse warehouse = new DataWarehouse();
        warehouse.setId("dw");
        warehouse.setType("managed");
        warehouse.setInfrastructureId("infra");
        TrinoOptions options = new TrinoOptions();
        options.setHost("trino.test");
        warehouse.setOptions(options);
        warehouse.setEngineDecisions(asks);
        return warehouse;
    }

    private void calledBy(String type, String id, boolean administrator, boolean platform) {
        when(this.rbac.callerIdentity()).thenReturn(Mono.just(new CallerIdentity(type, id, administrator, platform)));
    }

    private Mono<?> query(DataWarehouse warehouse, String sql) {
        return this.adapter.query(this.tenant, warehouse, new Secret(), ReadOnlySqlClassifier.classify(sql), 0, 10);
    }

    private List<String> sessions() throws SQLException {
        ArgumentCaptor<String> users = ArgumentCaptor.forClass(String.class);
        verify(this.engine, org.mockito.Mockito.atLeast(0)).setSessionUser(users.capture());
        return users.getAllValues();
    }

    @Test
    @DisplayName("each kind of caller has its own session name; an EXPLAIN is only a plan")
    void theSessionSaysWhoReads() throws SQLException {
        calledBy("user", "u1", false, false);
        query(dedicated(true), "SELECT 1").block();
        query(dedicated(true), "EXPLAIN SELECT 1").block();
        calledBy("client", "app", false, false);
        query(dedicated(true), "SELECT 1").block();
        calledBy("user", "root", true, false);
        query(dedicated(true), "SELECT 1").block();
        calledBy("client", null, false, true);
        query(dedicated(true), "SELECT 1").block();

        assertThat(sessions()).containsExactly("lake~user~u1", "plan~user~u1", "lake~client~app", "lake~admin~root",
                "lake~system~graal-internal");
    }

    @Test
    @DisplayName("a plan is made without the statistics of the tables, a read with them")
    void plansWithoutStatistics() throws SQLException {
        calledBy("user", "u1", false, false);
        query(dedicated(true), "SELECT 1").block();
        verify(this.engine, never()).setSessionProperty(anyString(), anyString());

        query(dedicated(true), "EXPLAIN SELECT 1").block();
        verify(this.engine).setSessionProperty("iceberg.statistics_enabled", "false");
    }

    @Test
    @DisplayName("the maintenance of a table says its name to an engine that asks, and is the account to one that does not")
    void theMaintenanceSaysItsName() throws SQLException {
        DataWarehouseManagerInputPort warehouses = mock(DataWarehouseManagerInputPort.class);
        TrinoTableMaintenance maintenance = new TrinoTableMaintenance(provider(this.adapter), provider(this.accounts),
                provider(warehouses), provider(null), "");
        for (boolean asks : List.of(true, false)) {
            when(warehouses.findDataWarehouseById(any(), anyString())).thenReturn(Mono.just(dedicated(asks)));
            maintenance.execute(this.tenant, "dw", "orders", TableMaintenance.Operation.OPTIMIZE, 30, null, Duration.ofSeconds(5)).block();
        }

        assertThat(sessions()).containsExactly("lakew~system~maintenance");
        verify(this.adapter, times(2)).dedicatedConnection(any(), eq("graal_writer"), any(), anyInt());
    }

    @Test
    @DisplayName("an identity the engine cannot carry, or none, opens nothing")
    void nobodyReadsNothing() throws SQLException {
        for (String id : new String[]{"a~b", "a b", "", null}) {
            calledBy("user", id, false, false);
            assertThatThrownBy(() -> query(dedicated(true), "SELECT 1").block()).isInstanceOf(ForbiddenException.class);
        }
        calledBy("group", "g", false, false);
        assertThatThrownBy(() -> query(dedicated(true), "SELECT 1").block()).isInstanceOf(ForbiddenException.class);
        when(this.rbac.callerIdentity()).thenReturn(Mono.empty());
        assertThatThrownBy(() -> query(dedicated(true), "SELECT 1").block()).isInstanceOf(ForbiddenException.class);

        verify(this.adapter, never()).dedicatedConnection(any(), anyString(), any(), anyInt());
    }

    @Test
    @DisplayName("an engine that does not ask reads nothing of a governed lake, and is told to restart")
    void startedBeforeTheRules() throws SQLException {
        when(this.lake.isGoverned()).thenReturn(true);
        calledBy("user", "u1", false, false);

        for (Mono<?> read : List.of(query(dedicated(false), "SELECT 1"),
                this.adapter.queryForJob(this.tenant, dedicated(false), new Secret(), ReadOnlySqlClassifier.classify("SELECT 1"), 10, 5, "j1"),
                this.adapter.createTableAs(this.tenant, dedicated(false), ReadOnlySqlClassifier.classify("SELECT 1"), "t", true, 5, "j1"),
                this.adapter.queryRestricted(this.tenant, dedicated(false), new Secret(),
                        ReadOnlySqlClassifier.classify("SELECT * FROM iceberg.t_x.orders"), 0, 10, Set.of(ORDERS)))) {
            assertThatThrownBy(read::block).isInstanceOf(InternalException.class).hasMessageContaining("restart it");
        }
        verify(this.adapter, never()).dedicatedConnection(any(), anyString(), any(), anyInt());
    }

    @Test
    @DisplayName("without decisions nor a module, the sessions are the accounts themselves")
    void unchanged() throws SQLException {
        query(dedicated(false), "SELECT 1").block();

        assertThat(sessions()).isEmpty();
        verify(this.rbac, never()).callerIdentity();
    }

    @Test
    @DisplayName("the platform's engine asks nobody: nothing of a governed lake goes through it")
    void thePlatformEngine() {
        when(this.lake.isGoverned()).thenReturn(true);
        DataWarehouse platform = dedicated(false);
        platform.setInfrastructureId(null);

        for (Mono<?> read : List.of(query(platform, "SELECT 1"),
                this.adapter.queryForJob(this.tenant, platform, new Secret(), ReadOnlySqlClassifier.classify("SELECT 1"), 10, 5, "j1"),
                this.adapter.createTableAs(this.tenant, platform, ReadOnlySqlClassifier.classify("SELECT 1"), "t", true, 5, "j1"))) {
            assertThatThrownBy(read::block).isInstanceOf(InternalException.class).hasMessageContaining("need a dedicated engine");
        }
    }

    @Test
    @DisplayName("an unattended job reads and writes under its own name")
    void jobs() throws SQLException {
        this.adapter.queryForJob(this.tenant, dedicated(true), new Secret(), ReadOnlySqlClassifier.classify("SELECT 1"), 10, 5, "j1").block();
        this.adapter.createTableAs(this.tenant, dedicated(true), ReadOnlySqlClassifier.classify("SELECT 1"), "t", false, 5, "j2").block();

        assertThat(sessions()).containsExactly("lake~job~j1", "lakew~job~j2");
        verify(this.rbac, never()).callerIdentity();
        assertThatThrownBy(() -> this.adapter.queryForJob(this.tenant, dedicated(true), new Secret(),
                ReadOnlySqlClassifier.classify("SELECT 1"), 10, 5, null).block()).isInstanceOf(ForbiddenException.class);
    }

    @Test
    @DisplayName("rights by table: the plan is looked at as a plan, for its schema only; then the reader reads")
    void restrictedReader() throws SQLException {
        calledBy("user", "u1", false, false);
        doNothing().when(this.adapter).checkTablesRead(any(), anyString(), anyString());

        this.adapter.queryRestricted(this.tenant, dedicated(true), new Secret(),
                ReadOnlySqlClassifier.classify("SELECT * FROM iceberg.t_x.orders"), 0, 10, Set.of(ORDERS)).block();

        assertThat(sessions()).containsExactly("plan~user~u1", "lake~user~u1");
        verify(this.adapter, times(1)).checkTablesRead(any(), anyString(), org.mockito.ArgumentMatchers.eq("t_x"));
    }

    @Test
    @DisplayName("what the engine refused or could not ask is said in the platform's words, never the engine's")
    void refusals() {
        SQLException denied = new SQLException("Access Denied: Cannot select from columns [iban] in table iceberg.t_x.secret_table");
        assertThat(JdbcDataWarehouseSqlAdapter.decidedFailure(dedicated(true), denied, "lake~user~u1").orElseThrow())
                .isInstanceOf(ForbiddenException.class)
                .satisfies(e -> assertThat(e.getMessage()).doesNotContain("iban", "secret_table"));
        assertThat(JdbcDataWarehouseSqlAdapter.decidedFailure(dedicated(true), denied, "lakew~job~j1").orElseThrow().getMessage())
                .contains("this job").doesNotContain("iban", "secret_table");
        // A job is told why in its own words and keeps its code: still a refusal for the action log.
        assertThat(JdbcDataWarehouseSqlAdapter.decidedFailure(dedicated(true), denied, "lakew~job~j1").orElseThrow())
                .isInstanceOf(graal.systems.core.RefusedException.class);
        for (String outage : List.of("OPA server returned status 500 when processing policy http://graal-api:8080/api/v1/lake-decisions/x",
                "OPA policy named http://graal-api:8080/api/v1/lake-decisions/x did not return a value",
                "Failed to deserialize OPA policy response")) {
            assertThat(JdbcDataWarehouseSqlAdapter.decidedFailure(dedicated(true), new SQLException(outage), "lake~user~u1").orElseThrow())
                    .as(outage)
                    .isInstanceOf(ServiceUnavailableException.class)
                    .satisfies(e -> assertThat(e.getMessage()).doesNotContain("http", "OPA"));
        }
        assertThat(JdbcDataWarehouseSqlAdapter.decidedFailure(dedicated(true),
                new SQLException("Access Denied: User graal_reader cannot impersonate user lake~user~u1"), "lake~user~u1").orElseThrow()
                .getMessage()).contains("restart it");
        assertThat(JdbcDataWarehouseSqlAdapter.decidedFailure(dedicated(true), new SQLException("line 1:8: mismatched input"),
                "lake~user~u1")).isEmpty();
    }
}
