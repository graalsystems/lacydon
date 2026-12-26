package graal.systems.system.scheduler.k8s;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.InternalException;
import graal.systems.core.Secret;
import graal.systems.core.Tenant;
import graal.systems.security.rbac.CommonActions;
import graal.systems.security.rbac.RbacService;
import graal.systems.security.rbac.Scope;
import graal.systems.system.BashOptions;
import graal.systems.system.Bucket;
import graal.systems.system.ConnectionBinding;
import graal.systems.system.ConnectionBindingRules;
import graal.systems.system.ConnectionBindingRules.Kind;
import graal.systems.system.DataConnection;
import graal.systems.system.DataWarehouse;
import graal.systems.system.Job;
import graal.systems.system.JobRun;
import graal.systems.system.LowCodeCredentials;
import graal.systems.system.ManagedS3Uri;
import graal.systems.system.MySQLOptions;
import graal.systems.system.PostgreSQLOptions;
import graal.systems.system.port.BucketManagerInputPort;
import graal.systems.system.port.DataConnectionManagerInputPort;
import graal.systems.system.port.DataWarehouseManagerInputPort;
import graal.systems.system.port.SecretManagerInputPort;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.beans.factory.ObjectProvider;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * {@link ConnectionBindings} (ADR 0109): each family of bound connection (databases, MANAGED database, http, s3),
 * the names and place of each value (plaintext, run Secret, file), and the refusals — identity without
 * permission, secret bound elsewhere, connection of another project, device. The real {@link LowCodeSecrets} and
 * the real {@link LowCodeS3Credentials} decide (RBAC and vault doubled): it is the job identity rule that is
 * exercised, not a sham.
 */
class ConnectionBindingsTest {

    private static final String PASSWORD = "m0t de/pass@:?";
    private static final String TOKEN = "very-secret-token";

    private final Tenant tenant = new Tenant();
    private final RbacService rbac = Mockito.mock(RbacService.class);
    private final SecretManagerInputPort secrets = Mockito.mock(SecretManagerInputPort.class);
    private final BucketManagerInputPort buckets = Mockito.mock(BucketManagerInputPort.class);
    private final DataConnectionManagerInputPort connections = Mockito.mock(DataConnectionManagerInputPort.class);
    private final DataWarehouseManagerInputPort dataWarehouses = Mockito.mock(DataWarehouseManagerInputPort.class);
    private final List<DataConnection> projectConnections = new ArrayList<>();

    {
        this.tenant.setId("t");
        when(this.rbac.hasPermission(any(), any(Scope.class), anyString(), anyString())).thenReturn(Mono.just(false));
        when(this.connections.internalFindConnections(any(), eq("project"))).thenAnswer(i -> Flux.fromIterable(this.projectConnections));
    }

    @SuppressWarnings("unchecked")
    private ConnectionBindings resolver() {
        ObjectProvider<DataConnectionManagerInputPort> c = Mockito.mock(ObjectProvider.class);
        when(c.getIfAvailable()).thenReturn(this.connections);
        ObjectProvider<DataWarehouseManagerInputPort> d = Mockito.mock(ObjectProvider.class);
        when(d.getIfAvailable()).thenReturn(this.dataWarehouses);
        return new ConnectionBindings(c, d, new LowCodeSecrets(this.secrets, this.rbac, "", null),
                new LowCodeS3Credentials(this.buckets, this.secrets, this.rbac, ""), this.rbac, "");
    }

    private static Job job(ConnectionBinding... bindings) {
        BashOptions options = new BashOptions();
        options.setLines(List.of("true"));
        options.setConnectionBindings(List.of(bindings));
        Job job = new Job();
        job.setId("j");
        job.setProjectId("project");
        job.setIdentityId("identity");
        job.setOptions(options);
        return job;
    }

    private ConnectionBindings.Resolved resolve(Job job) {
        return resolver().resolve(this.tenant, job, new JobRun()).block(Duration.ofSeconds(5));
    }

    private void grant(Scope scope) {
        when(this.rbac.hasPermission(eq(this.tenant), eq(scope), eq("client"), eq("identity"))).thenReturn(Mono.just(true));
    }

    private void grantSecret(String id) {
        grant(Scope.of(CommonActions.SECRET, id, CommonActions.SECRET_READ));
    }

    private void storeSecret(String id, String value, String host) {
        Secret s = new Secret();
        s.setId(id);
        s.setData(Base64.getEncoder().encodeToString(value.getBytes(StandardCharsets.UTF_8)));
        s.setLabels(Map.of(LowCodeCredentials.PROJECT_LABEL, "project", LowCodeCredentials.SECRET_HOST_LABEL, host));
        when(this.secrets.findSecretById(any(), eq(id))).thenReturn(Mono.just(s));
    }

    /**
     * The secret of an OAuth connection (ADR 0112): bound to the host of token_url AND, through a second label, to
     * that of base_url.
     */
    private void storeOAuthSecret(String id, String value, String tokenHost, String apiHost) {
        Secret s = new Secret();
        s.setId(id);
        s.setData(Base64.getEncoder().encodeToString(value.getBytes(StandardCharsets.UTF_8)));
        Map<String, String> labels = new HashMap<>(Map.of(LowCodeCredentials.PROJECT_LABEL, "project", LowCodeCredentials.SECRET_HOST_LABEL, tokenHost));
        if (apiHost != null) {
            labels.put(LowCodeCredentials.SECRET_API_HOST_LABEL, apiHost);
        }
        s.setLabels(labels);
        when(this.secrets.findSecretById(any(), eq(id))).thenReturn(Mono.just(s));
    }

    private DataConnection database(String id, String type, String host, Integer port) {
        DataConnection c = new DataConnection();
        c.setId(id);
        c.setType(type);
        c.setProjectId("project");
        c.setHost(host);
        c.setPort(port);
        c.setDatabase("analytics");
        c.setUsername("dbt");
        c.setSecretId("s-" + id);
        this.projectConnections.add(c);
        return c;
    }

    private static Map<String, ConnectionBindings.Variable> byName(ConnectionBindings.Resolved r) {
        return r.variables().stream().collect(Collectors.toMap(ConnectionBindings.Variable::name, v -> v, (a, b) -> b, LinkedHashMap::new));
    }

    // ── Rules ──────────────────────────────────────────────────────────────────────────────────

    @Test
    @DisplayName("form: at most 16, role, prefix pattern, reserved prefixes, duplicate and nesting refused with JOB_INVALID")
    void shapeRules() {
        ConnectionBindingRules.validate(List.of(new ConnectionBinding("c", "source", "SOURCE_PG"),
                new ConnectionBinding("c", "destination", "DESTINATION__POSTGRES")));
        List<ConnectionBinding> many = new ArrayList<>();
        for (int i = 0; i < 17; i++) {
            many.add(new ConnectionBinding("c", "source", "P" + i));
        }
        for (List<ConnectionBinding> bad : List.of(many,
                List.of(new ConnectionBinding("c", "read", "A")),
                List.of(new ConnectionBinding(" ", "source", "A")),
                List.of(new ConnectionBinding("c", "source", "a_minuscule")),
                List.of(new ConnectionBinding("c", "source", "_A")),
                List.of(new ConnectionBinding("c", "source", "A".repeat(49))),
                List.of(new ConnectionBinding("c", "source", "GRAAL")),
                List.of(new ConnectionBinding("c", "source", "AWS_S3")),
                List.of(new ConnectionBinding("c", "source", "PG"), new ConnectionBinding("d", "source", "PG")),
                List.of(new ConnectionBinding("c", "source", "A"), new ConnectionBinding("d", "source", "A_BASE")))) {
            assertThatThrownBy(() -> ConnectionBindingRules.validate(bad)).as(String.valueOf(bad))
                    .isInstanceOf(InternalException.class).hasMessageContaining("JOB_INVALID");
        }
        assertThat(ConnectionBindingRules.name("SOURCE_PG", "PASSWORD")).isEqualTo("SOURCE_PG_PASSWORD");
        assertThat(ConnectionBindingRules.name("DESTINATION__POSTGRES", "CREDENTIALS")).isEqualTo("DESTINATION__POSTGRES__CREDENTIALS");
    }

    @Test
    @DisplayName("at write time: unsupported type, database without a host, variable already set by options.env → JOB_INVALID")
    void connectionRules() {
        DataConnection sftp = new DataConnection();
        sftp.setId("sftp");
        sftp.setType("sftp");
        sftp.setHost("h");
        ConnectionBinding b = new ConnectionBinding("sftp", "source", "SRC");
        assertThatThrownBy(() -> ConnectionBindingRules.check(0, b, sftp, Map.of())).hasMessageContaining("JOB_INVALID").hasMessageContaining("sftp");
        DataConnection pg = database("pg", "postgresql", "pg.example", null);
        ConnectionBindingRules.check(0, new ConnectionBinding("pg", "source", "SRC"), pg, Map.of("OTHER", "x"));
        assertThatThrownBy(() -> ConnectionBindingRules.check(0, new ConnectionBinding("pg", "source", "SRC"), pg, Map.of("SRC_HOST", "x")))
                .hasMessageContaining("SRC_HOST");
        pg.setHost(null);
        assertThatThrownBy(() -> ConnectionBindingRules.check(0, new ConnectionBinding("pg", "source", "SRC"), pg, Map.of())).hasMessageContaining("no host");
    }

    // ── Bases ──────────────────────────────────────────────────────────────────────────────────

    @Test
    @DisplayName("postgresql: host, port, database, user in clear; password, encoded DSN in the run Secret; JDBC without a password")
    void postgresql() {
        DataConnection pg = database("pg", "postgresql", "PG.example", 5433);
        pg.setSslMode("require");
        pg.setSchema("ventes");
        grantSecret("s-pg");
        storeSecret("s-pg", PASSWORD, "pg.example:5433");

        ConnectionBindings.Resolved r = resolve(job(new ConnectionBinding("pg", "source", "SOURCE_PG")));
        Map<String, ConnectionBindings.Variable> v = byName(r);
        assertThat(v.get("SOURCE_PG_HOST").value()).isEqualTo("PG.example");
        assertThat(v.get("SOURCE_PG_PORT").value()).isEqualTo("5433");
        assertThat(v.get("SOURCE_PG_DATABASE").value()).isEqualTo("analytics");
        assertThat(v.get("SOURCE_PG_SCHEMA").value()).isEqualTo("ventes");
        assertThat(v.get("SOURCE_PG_USER").value()).isEqualTo("dbt");
        assertThat(v.get("SOURCE_PG_SSLMODE").value()).isEqualTo("require");
        assertThat(v.get("SOURCE_PG_ROLE").value()).isEqualTo("source");
        assertThat(v.get("SOURCE_PG_TYPE").value()).isEqualTo("postgresql");
        assertThat(v.get("SOURCE_PG_PASSWORD")).satisfies(p -> {
            assertThat(p.kind()).isEqualTo(Kind.SECRET);
            assertThat(p.value()).isEqualTo(PASSWORD);
        });
        String dsn = "postgresql://dbt:m0t%20de%2Fpass%40%3A%3F@PG.example:5433/analytics?sslmode=require";
        assertThat(v.get("SOURCE_PG_URL").value()).isEqualTo(dsn);
        assertThat(v.get("SOURCE_PG_URL").kind()).isEqualTo(Kind.SECRET);
        assertThat(v.get("SOURCE_PG_CREDENTIALS").value()).isEqualTo(dsn);
        assertThat(v.get("SOURCE_PG_JDBC_URL").kind()).isEqualTo(Kind.PLAIN);
        assertThat(v.get("SOURCE_PG_JDBC_URL").value()).startsWith("jdbc:postgresql://PG.example:5433/analytics?").contains("sslmode=require")
                .doesNotContain("pass");
        assertThat(v).doesNotContainKey("SOURCE_PG_SSLROOTCERT");
        // No secret value in plaintext: neither in the PLAIN variables, nor in the templates' model, nor in a log.
        assertThat(r.variables()).filteredOn(x -> x.kind() == Kind.PLAIN).allSatisfy(x -> assertThat(x.value()).doesNotContain("pass"));
        assertThat(String.valueOf(r.model())).doesNotContain("pass").contains("binding.SOURCE_PG_PASSWORD");
        assertThat(r.toString()).doesNotContain("pass");
        assertThat(r.secretData()).containsEntry("binding.SOURCE_PG_PASSWORD", PASSWORD).containsEntry("binding.SOURCE_PG_URL", dsn)
                .allSatisfy((k, x) -> assertThat(k).startsWith(ConnectionBindings.SECRET_KEY_PREFIX));
        assertThat(r.hosts()).as("an external database: its network egress comes from the cited connection").isEmpty();
    }

    @Test
    @DisplayName("dlt convention: DESTINATION__POSTGRES gives DESTINATION__POSTGRES__CREDENTIALS, the DSN")
    void dltConvention() {
        database("pg", "postgresql", "pg.example", null);
        grantSecret("s-pg");
        storeSecret("s-pg", "pw", "pg.example:5432");
        Map<String, ConnectionBindings.Variable> v = byName(resolve(job(new ConnectionBinding("pg", "destination", "DESTINATION__POSTGRES"))));
        assertThat(v.get("DESTINATION__POSTGRES__CREDENTIALS").value()).isEqualTo("postgresql://dbt:pw@pg.example:5432/analytics");
        assertThat(v.get("DESTINATION__POSTGRES__HOST").value()).isEqualTo("pg.example");
        assertThat(v.keySet()).allSatisfy(n -> assertThat(n).startsWith("DESTINATION__POSTGRES__"));
    }

    @Test
    @DisplayName("the other databases: DSN scheme per engine; pinned TLS for MySQL/MariaDB with certificate (SQLAlchemy MySQLdb/PyMySQL form)")
    void otherDatabases() {
        assertThat(ConnectionBindings.dsn("mysql", "my.example", 3306, "d", "u", "p", "require", null)).isEqualTo("mysql://u:p@my.example:3306/d");
        String pem = ConnectionBindings.MOUNT + "/WH_SSLROOTCERT.pem";
        assertThat(ConnectionBindings.dsn("mysql", "my.example", 3306, "d", "u", "p", "verify-full", pem))
                .isEqualTo("mysql://u:p@my.example:3306/d?ssl_ca=" + pem + "&ssl_check_hostname=true");
        assertThat(ConnectionBindings.dsn("mariadb", "ma.example", 3306, null, "u", "p", "verify-full", pem))
                .isEqualTo("mariadb://u:p@ma.example:3306?ssl_ca=" + pem + "&ssl_check_hostname=true");
        assertThat(ConnectionBindings.dsn("sqlserver", "ms.example", 1433, "d", "u", "p", "verify-full", pem)).doesNotContain("ssl");
        assertThat(ConnectionBindings.dsn("mariadb", "ma.example", 3306, "d", "u", null, null, null)).isEqualTo("mariadb://u@ma.example:3306/d");
        assertThat(ConnectionBindings.dsn("sqlserver", "ms.example", 1433, "d", "u", "p", null, null)).isEqualTo("mssql://u:p@ms.example:1433/d");
        assertThat(ConnectionBindings.dsn("oracle", "ora.example", 1521, "svc", "u", "p", null, null)).isEqualTo("oracle://u:p@ora.example:1521/svc");
        assertThat(ConnectionBindings.dsn("oracle", "ora.example", 2484, "svc", "u", "p", "require", null)).isEqualTo("tcps://u:p@ora.example:2484/svc");
        assertThat(ConnectionBindings.dsn("oracle", "ora.example", 2484, "svc", "u", "p", "verify-full", null)).isEqualTo("tcps://u:p@ora.example:2484/svc");
        assertThat(ConnectionBindings.dsn("oracle", "ora.example", 1521, "svc", "u", "p", "disable", null)).startsWith("oracle://");
        assertThat(ConnectionBindings.dsn("postgresql", "::1", 5432, null, null, null, null, null)).isEqualTo("postgresql://[::1]:5432");
        assertThat(ConnectionBindings.libpqSslMode("verify")).isEqualTo("verify-full");
        assertThat(ConnectionBindings.libpqSslMode(null)).isNull();
    }

    @Test
    @DisplayName("database without a secret: no identity required, the DSN without a password stays in the run Secret")
    void databaseWithoutSecret() {
        DataConnection pg = database("pg", "postgresql", "pg.example", null);
        pg.setSecretId(null);
        Job job = job(new ConnectionBinding("pg", "source", "PG"));
        job.setIdentityId(null);
        Map<String, ConnectionBindings.Variable> v = byName(resolve(job));
        assertThat(v).doesNotContainKey("PG_PASSWORD");
        assertThat(v.get("PG_URL").value()).isEqualTo("postgresql://dbt@pg.example:5432/analytics");
        assertThat(v.get("PG_URL").kind()).isEqualTo(Kind.SECRET);
    }

    @Test
    @DisplayName("MANAGED database (ADR 0108): host and port of the WAREHOUSE, certificate mounted, verify-full; /datawarehouse/read AND /secret/read of the identity")
    void managedWarehouse() {
        DataConnection pg = database("pg", "postgresql", "old.host", 5432);
        pg.setDataWarehouseId("dw-1");
        pg.setManaged(true);
        pg.setUsername("graal_ro");
        pg.setSslMode("require");
        DataWarehouse dw = new DataWarehouse();
        dw.setId("dw-1");
        dw.setType("managed");
        PostgreSQLOptions o = new PostgreSQLOptions();
        o.setHost("dw-abc.graal-c360.svc");
        o.setPort(5432);
        o.setDatabase("analytics");
        o.setTlsCertificate("-----BEGIN CERTIFICATE-----\nMIIB\n-----END CERTIFICATE-----");
        dw.setOptions(o);
        when(this.dataWarehouses.findDataWarehouseById(any(), eq("dw-1"))).thenReturn(Mono.just(dw));
        storeSecret("s-pg", "read-alone", "dw-abc.graal-c360.svc:5432");

        // Without any permission: refused on the warehouse, BEFORE reading it (no host, certificate or secret).
        assertThatThrownBy(() -> resolve(job(new ConnectionBinding("pg", "source", "WH"))))
                .hasMessageContaining("RUN_CONNECTION_INVALID").hasMessageContaining("/datawarehouse/read on datawarehouse dw-1");
        verify(this.dataWarehouses, never()).findDataWarehouseById(any(), anyString());
        verify(this.secrets, never()).findSecretById(any(), anyString());

        // Only /datawarehouse/read (option A of the 2026-11-05 review): the graal_ro password is NOT handed out.
        grant(Scope.of(CommonActions.DATAWAREHOUSE, "dw-1", CommonActions.DATAWAREHOUSE_READ));
        assertThatThrownBy(() -> resolve(job(new ConnectionBinding("pg", "source", "WH"))))
                .hasMessageContaining("RUN_CONNECTION_INVALID").hasMessageContaining("/secret/read on secret s-pg")
                .hasMessageNotContaining("read-alone");
        verify(this.secrets, never()).findSecretById(any(), anyString());

        grantSecret("s-pg");
        ConnectionBindings.Resolved r = resolve(job(new ConnectionBinding("pg", "source", "WH")));
        Map<String, ConnectionBindings.Variable> v = byName(r);
        assertThat(v.get("WH_HOST").value()).isEqualTo("dw-abc.graal-c360.svc");
        assertThat(v.get("WH_SSLMODE").value()).isEqualTo("verify-full");
        assertThat(v.get("WH_SSLROOTCERT").kind()).isEqualTo(Kind.FILE);
        assertThat(v.get("WH_SSLROOTCERT").value()).contains("BEGIN CERTIFICATE");
        String path = ConnectionBindings.MOUNT + "/WH_SSLROOTCERT.pem";
        assertThat(v.get("WH_URL").value()).isEqualTo("postgresql://graal_ro:read-alone@dw-abc.graal-c360.svc:5432/analytics?sslmode=verify-full&sslrootcert=" + path);
        assertThat(v.get("WH_JDBC_URL").value()).contains("sslmode=verify-full").endsWith("&sslrootcert=" + path);
        assertThat(r.hosts()).containsExactly("dw-abc.graal-c360.svc:5432");
        @SuppressWarnings("unchecked")
        List<Map<String, String>> env = (List<Map<String, String>>) r.model().get("env");
        assertThat(env).contains(Map.of("name", "WH_SSLROOTCERT", "value", path));
        assertThat(r.model().get("files")).isEqualTo(List.of(Map.of("key", "binding.WH_SSLROOTCERT", "path", "WH_SSLROOTCERT.pem")));
    }

    @Test
    @DisplayName("MANAGED MySQL database: _URL and _CREDENTIALS pinned (ssl_ca + ssl_check_hostname), never without TLS")
    void managedMysqlIsPinned() {
        DataConnection my = database("my", "mysql", "old.host", 3306);
        my.setDataWarehouseId("dw-my");
        my.setManaged(true);
        my.setUsername("graal_ro");
        DataWarehouse dw = new DataWarehouse();
        dw.setId("dw-my");
        dw.setType("managed");
        MySQLOptions o = new MySQLOptions();
        o.setHost("dw-my.graal-c360.svc");
        o.setPort(3306);
        o.setDatabase("ventes");
        o.setTlsCertificate("-----BEGIN CERTIFICATE-----\nMIIB\n-----END CERTIFICATE-----");
        dw.setOptions(o);
        when(this.dataWarehouses.findDataWarehouseById(any(), eq("dw-my"))).thenReturn(Mono.just(dw));
        storeSecret("s-my", "pw", "dw-my.graal-c360.svc:3306");
        grant(Scope.of(CommonActions.DATAWAREHOUSE, "dw-my", CommonActions.DATAWAREHOUSE_READ));
        grantSecret("s-my");

        Map<String, ConnectionBindings.Variable> v = byName(resolve(job(new ConnectionBinding("my", "source", "SRC"))));
        String path = ConnectionBindings.MOUNT + "/SRC_SSLROOTCERT.pem";
        String dsn = "mysql://graal_ro:pw@dw-my.graal-c360.svc:3306/analytics?ssl_ca=" + path + "&ssl_check_hostname=true";
        assertThat(v.get("SRC_URL").value()).isEqualTo(dsn);
        assertThat(v.get("SRC_CREDENTIALS").value()).isEqualTo(dsn);
        assertThat(v.get("SRC_SSLMODE").value()).isEqualTo("verify-full");
        assertThat(v.get("SRC_JDBC_URL").value()).endsWith("&serverSslCert=" + path);
    }

    @Test
    @DisplayName("any connection that designates a warehouse (even unmanaged, even without a secret) requires /datawarehouse/read of the identity")
    void anyWarehouseConnectionNeedsWarehouseRead() {
        DataConnection pg = database("pg", "postgresql", "h", 5432);
        pg.setDataWarehouseId("dw-external");
        pg.setSecretId(null);
        assertThatThrownBy(() -> resolve(job(new ConnectionBinding("pg", "source", "WH")))).hasMessageContaining("RUN_CONNECTION_INVALID")
                .hasMessageContaining("/datawarehouse/read on datawarehouse dw-external");
        Job anonymous = job(new ConnectionBinding("pg", "source", "WH"));
        anonymous.setIdentityId(null);
        assertThatThrownBy(() -> resolve(anonymous)).hasMessageContaining("/datawarehouse/read").hasMessageContaining("identity_id absent");
        verify(this.dataWarehouses, never()).findDataWarehouseById(any(), anyString());

        // Readable but not MANAGED by graal: still refused (no host read back from an external warehouse).
        DataWarehouse external = new DataWarehouse();
        external.setId("dw-external");
        external.setType("external");
        PostgreSQLOptions o = new PostgreSQLOptions();
        o.setHost("x");
        external.setOptions(o);
        when(this.dataWarehouses.findDataWarehouseById(any(), eq("dw-external"))).thenReturn(Mono.just(external));
        grant(Scope.of(CommonActions.DATAWAREHOUSE, "dw-external", CommonActions.DATAWAREHOUSE_READ));
        assertThatThrownBy(() -> resolve(job(new ConnectionBinding("pg", "source", "WH")))).hasMessageContaining("RUN_CONNECTION_INVALID")
                .hasMessageContaining("not a data warehouse managed by graal");
    }

    @Test
    @DisplayName("warehouse of another tenant, external or of another engine: refused")
    void managedWarehouseRefusals() {
        DataConnection pg = database("pg", "postgresql", "h", 5432);
        pg.setDataWarehouseId("dw-elsewhere");
        when(this.dataWarehouses.findDataWarehouseById(any(), eq("dw-elsewhere"))).thenReturn(Mono.empty());
        grant(Scope.of(CommonActions.DATAWAREHOUSE, "dw-elsewhere", CommonActions.DATAWAREHOUSE_READ));
        assertThatThrownBy(() -> resolve(job(new ConnectionBinding("pg", "source", "WH")))).hasMessageContaining("RUN_CONNECTION_INVALID")
                .hasMessageContaining("not a data warehouse managed by graal of this tenant");
        DataWarehouse external = new DataWarehouse();
        external.setType("external");
        PostgreSQLOptions o = new PostgreSQLOptions();
        o.setHost("x");
        external.setOptions(o);
        assertThat(ConnectionBindings.managedEngine(external, "postgresql")).isFalse();
        external.setType("managed");
        assertThat(ConnectionBindings.managedEngine(external, "postgresql")).isTrue();
        assertThat(ConnectionBindings.managedEngine(external, "mysql")).isFalse();
    }

    // ── Refusals: the job's identity decides ──────────────────────────────────────────────────────

    @Test
    @DisplayName("the job identity does not have /secret/read, does not exist, or the secret is bound elsewhere: RUN_CONNECTION_INVALID, nothing is opened")
    void identityDecides() {
        database("pg", "postgresql", "pg.example", null);
        storeSecret("s-pg", PASSWORD, "pg.example:5432");
        assertThatThrownBy(() -> resolve(job(new ConnectionBinding("pg", "source", "PG"))))
                .isInstanceOf(InternalException.class).hasMessageContaining("RUN_CONNECTION_INVALID").hasMessageContaining("/secret/read")
                .hasMessageNotContaining(PASSWORD);
        verify(this.secrets, never()).findSecretById(any(), anyString());

        Job anonymous = job(new ConnectionBinding("pg", "source", "PG"));
        anonymous.setIdentityId(null);
        assertThatThrownBy(() -> resolve(anonymous)).hasMessageContaining("identity_id absent");

        grantSecret("s-pg");
        storeSecret("s-pg", PASSWORD, "other.host:5432");
        assertThatThrownBy(() -> resolve(job(new ConnectionBinding("pg", "source", "PG")))).hasMessageContaining("RUN_CONNECTION_INVALID");
    }

    @Test
    @DisplayName("connection of another project, run on a device: refused")
    void scopeRefusals() {
        assertThatThrownBy(() -> resolve(job(new ConnectionBinding("elsewhere", "source", "PG"))))
                .hasMessageContaining("RUN_CONNECTION_INVALID").hasMessageContaining("not a data connection of project project");
        database("pg", "postgresql", "pg.example", null);
        JobRun onDevice = new JobRun();
        onDevice.setDeviceId("device-1");
        assertThatThrownBy(() -> resolver().resolve(this.tenant, job(new ConnectionBinding("pg", "source", "PG")), onDevice).block())
                .hasMessageContaining("device");
        assertThat(resolver().resolve(this.tenant, new Job() {{
            setOptions(new BashOptions());
        }}, new JobRun()).block()).isSameAs(ConnectionBindings.Resolved.NONE);
    }

    // ── API REST ───────────────────────────────────────────────────────────────────────────────

    private DataConnection http(String auth) {
        DataConnection c = new DataConnection();
        c.setId("api-" + auth);
        c.setType("http");
        c.setProjectId("project");
        c.setBaseUrl("https://graph.microsoft.com");
        c.setAuthType(auth);
        c.setUsername("account");
        c.setAuthHeader("X-Api-Key");
        c.setSecretId("none".equals(auth) ? null : "s-api-" + auth);
        this.projectConnections.add(c);
        if (!"none".equals(auth)) {
            grantSecret("s-api-" + auth);
            storeSecret("s-api-" + auth, TOKEN, "graph.microsoft.com:443");
        }
        return c;
    }

    @Test
    @DisplayName("http: BASE_URL in clear; bearer, basic, named header → token and ready-to-send header, in the run Secret")
    void httpFamilies() {
        http("none");
        http("bearer");
        http("basic");
        http("header");
        ConnectionBindings.Resolved r = resolve(job(new ConnectionBinding("api-none", "source", "NONE"),
                new ConnectionBinding("api-bearer", "source", "BEARER"),
                new ConnectionBinding("api-basic", "source", "BASIC"),
                new ConnectionBinding("api-header", "source", "HDR")));
        Map<String, ConnectionBindings.Variable> v = byName(r);
        assertThat(v.get("NONE_BASE_URL").value()).isEqualTo("https://graph.microsoft.com");
        // <P>_URL: the same value, the name that a customer's programs read (BOOND_API_URL…)
        assertThat(v.get("NONE_URL").value()).isEqualTo("https://graph.microsoft.com");
        assertThat(v.get("NONE_URL").kind()).isEqualTo(Kind.PLAIN);
        assertThat(v.keySet()).filteredOn(n -> n.startsWith("NONE_")).containsExactlyInAnyOrder("NONE_TYPE", "NONE_ROLE", "NONE_BASE_URL", "NONE_URL");
        assertThat(v.keySet()).contains("BEARER_URL", "BASIC_URL", "HDR_URL");
        assertThat(v.get("BEARER_TOKEN").value()).isEqualTo(TOKEN);
        assertThat(v.get("BEARER_AUTH_HEADER").value()).isEqualTo("Bearer " + TOKEN);
        assertThat(v.get("BEARER_AUTH_HEADER_NAME").value()).isEqualTo("Authorization");
        assertThat(v.get("BASIC_USER").value()).isEqualTo("account");
        assertThat(v.get("BASIC_PASSWORD").value()).isEqualTo(TOKEN);
        assertThat(v.get("BASIC_AUTH_HEADER").value()).isEqualTo("Basic " + Base64.getEncoder().encodeToString(("account:" + TOKEN).getBytes(StandardCharsets.UTF_8)));
        assertThat(v.get("HDR_AUTH_HEADER_NAME").value()).isEqualTo("X-Api-Key");
        assertThat(v.get("HDR_AUTH_HEADER").value()).isEqualTo(TOKEN);
        assertThat(r.variables()).filteredOn(x -> x.kind() == Kind.PLAIN).allSatisfy(x -> assertThat(x.value()).doesNotContain(TOKEN));
        assertThat(r.variables()).filteredOn(x -> x.value().contains(TOKEN)).allSatisfy(x -> assertThat(x.kind()).isEqualTo(Kind.SECRET));
    }

    @Test
    @DisplayName("http: <P>_URL = base_url; BOOND_API provides BOOND_API_URL, reserved against options.env, without collision")
    void httpUrlAlias() {
        DataConnection c = http("none");
        c.setBaseUrl(" https://ui.boondmanager.com/api ");
        Map<String, ConnectionBindings.Variable> v = byName(resolve(job(new ConnectionBinding("api-none", "source", "BOOND_API"))));
        assertThat(v.get("BOOND_API_URL").value()).isEqualTo("https://ui.boondmanager.com/api");
        assertThat(v.get("BOOND_API_URL").value()).isEqualTo(v.get("BOOND_API_BASE_URL").value());
        assertThat(v.get("BOOND_API_URL").kind()).isEqualTo(Kind.PLAIN);
        // dlt's separator: the same suffix
        assertThat(ConnectionBindingRules.names("http", "SOURCES__BOOND")).contains("SOURCES__BOOND__URL", "SOURCES__BOOND__BASE_URL");
        // a binding never sets the same name twice (URL, BASE_URL, TOKEN_URL remain distinct)
        List<String> names = ConnectionBindingRules.names("http", "BOOND_API");
        assertThat(names).doesNotHaveDuplicates().contains("BOOND_API_URL");
        // two bindings whose names would overlap (BOOND and BOOND_API → BOOND_API_URL): refused by the nesting
        assertThatThrownBy(() -> ConnectionBindingRules.validate(List.of(new ConnectionBinding("a", "source", "BOOND"),
                new ConnectionBinding("b", "source", "BOOND_API")))).hasMessageContaining("JOB_INVALID").hasMessageContaining("overlap");
        // reserved against options.env: the binding would overwrite it without saying so
        assertThatThrownBy(() -> ConnectionBindingRules.check(0, new ConnectionBinding("api-none", "source", "BOOND_API"), c,
                Map.of("BOOND_API_URL", "https://other")))
                .hasMessageContaining("JOB_INVALID").hasMessageContaining("BOOND_API_URL");
    }

    // ── API REST en mode OAuth (ADR 0112) ──────────────────────────────────────────────────────

    private DataConnection oauth(String id, String auth, String tokenUrl) {
        DataConnection c = new DataConnection();
        c.setId(id);
        c.setType("http");
        c.setProjectId("project");
        c.setBaseUrl("https://graph.microsoft.com");
        c.setAuthType(auth);
        c.setTokenUrl(tokenUrl);
        c.setSecretId("s-" + id);
        this.projectConnections.add(c);
        return c;
    }

    @Test
    @DisplayName("oauth2-client-credentials: nothing secret in a variable; the client secret under token.<P>, for the init-container only")
    void oauthClientCredentials() {
        DataConnection c = oauth("graph", DataConnection.OAUTH2_CLIENT_CREDENTIALS, "https://login.microsoftonline.com/t-1/oauth2/v2.0/token");
        c.setClientId("client-graph");
        c.setScope("https://graph.microsoft.com/.default");
        grantSecret("s-graph");
        // Bound to the host of token_url, where the secret goes, and to that of base_url, where the token goes.
        storeOAuthSecret("s-graph", TOKEN, "login.microsoftonline.com:443", "graph.microsoft.com:443");

        ConnectionBindings.Resolved r = resolve(job(new ConnectionBinding("graph", "source", "GRAPH")));
        Map<String, ConnectionBindings.Variable> v = byName(r);
        assertThat(v.keySet()).containsExactly("GRAPH_TYPE", "GRAPH_ROLE", "GRAPH_BASE_URL", "GRAPH_URL", "GRAPH_AUTH_HEADER_NAME", "GRAPH_TOKEN_URL",
                "GRAPH_CLIENT_ID", "GRAPH_SCOPE", "GRAPH_TOKEN_FILE", "GRAPH_AUTH_HEADER_FILE");
        assertThat(r.variables()).allSatisfy(x -> {
            assertThat(x.kind()).isEqualTo(Kind.PLAIN);
            assertThat(x.value()).doesNotContain(TOKEN);
        });
        assertThat(v.get("GRAPH_TOKEN_FILE").value()).isEqualTo("/var/run/graal-connection-tokens/GRAPH_TOKEN");
        assertThat(v.get("GRAPH_AUTH_HEADER_FILE").value()).isEqualTo("/var/run/graal-connection-tokens/GRAPH_AUTH_HEADER");
        assertThat(r.tokens()).singleElement().satisfies(t -> {
            assertThat(t.grant()).isEqualTo("client_credentials");
            assertThat(t.clientId()).isEqualTo("client-graph");
            assertThat(t.credential()).isEqualTo(TOKEN);
            assertThat(t.toString()).doesNotContain(TOKEN);
        });
        assertThat(r.hasSecretMaterial()).isTrue();
        assertThat(r.secretData()).containsExactly(Map.entry("token.GRAPH", TOKEN));
        assertThat(r.toString()).doesNotContain(TOKEN);
        // No variable of the main container comes from the run's Secret.
        assertThat((List<?>) r.model().get("secretEnv")).isEmpty();
        assertThat(String.valueOf(r.model().get("tokens"))).contains("GRAPH_TOKEN", "GRAPH_AUTH_HEADER", "GRAPH_TOKEN_EXPIRES_AT", "token.GRAPH")
                .doesNotContain(TOKEN);
    }

    @Test
    @DisplayName("oauth: a secret bound to base_url (and not to token_url) or without /secret/read of the identity → explicit refusal")
    void oauthSecretMustBeBoundToTheTokenHost() {
        DataConnection c = oauth("graph", DataConnection.OAUTH2_CLIENT_CREDENTIALS, "https://login.microsoftonline.com/t-1/oauth2/v2.0/token");
        c.setClientId("client-graph");
        storeOAuthSecret("s-graph", TOKEN, "graph.microsoft.com:443", "graph.microsoft.com:443");
        assertThatThrownBy(() -> resolve(job(new ConnectionBinding("graph", "source", "GRAPH"))))
                .hasMessageContaining("RUN_CONNECTION_INVALID").hasMessageContaining("/secret/read")
                .hasMessageContaining("lowcode-host=login.microsoftonline.com:443").hasMessageContaining("token_url")
                .hasMessageContaining("lowcode-api-host=graph.microsoft.com:443")
                .satisfies(e -> assertThat(e.getMessage()).doesNotContain(TOKEN));
        grantSecret("s-graph");
        assertThatThrownBy(() -> resolve(job(new ConnectionBinding("graph", "source", "GRAPH"))))
                .hasMessageContaining("lowcode-host=login.microsoftonline.com:443");
        // Review of 2026-11-05: bound to token_url but not to base_url (label absent, or ANOTHER API host) → refusal:
        // whoever modifies base_url without reading the secret does not send the token elsewhere.
        storeOAuthSecret("s-graph", TOKEN, "login.microsoftonline.com:443", null);
        assertThatThrownBy(() -> resolve(job(new ConnectionBinding("graph", "source", "GRAPH"))))
                .hasMessageContaining("lowcode-api-host=graph.microsoft.com:443");
        storeOAuthSecret("s-graph", TOKEN, "login.microsoftonline.com:443", "evil.example:443");
        assertThatThrownBy(() -> resolve(job(new ConnectionBinding("graph", "source", "GRAPH"))))
                .hasMessageContaining("lowcode-api-host=graph.microsoft.com:443");
        storeOAuthSecret("s-graph", TOKEN, "login.microsoftonline.com:443", "graph.microsoft.com:443");
        assertThat(resolve(job(new ConnectionBinding("graph", "source", "GRAPH"))).tokens()).hasSize(1);
    }

    @Test
    @DisplayName("oauth2-jwt-bearer: the key stays in graal-api; token.<P> = the RS256 assertion signed now, verified with the public key")
    void oauthJwtBearer() throws Exception {
        SelfSignedCertificate key = SelfSignedCertificate.generate(List.of("account.test"), java.time.Instant.now());
        String issuer = "graal-ga@project-c360.iam.gserviceaccount.com";
        DataConnection c = oauth("ga", DataConnection.OAUTH2_JWT_BEARER, "https://oauth2.googleapis.com/token");
        c.setBaseUrl("https://analyticsdata.googleapis.com");
        c.setScope("https://www.googleapis.com/auth/analytics.readonly");
        grantSecret("s-ga");
        storeOAuthSecret("s-ga", graal.systems.app.testing.FakeOAuthServer.serviceAccountJson(key.privateKeyPem(), issuer, "kid-9"),
                "oauth2.googleapis.com:443", "analyticsdata.googleapis.com:443");

        java.time.Instant now = java.time.Instant.parse("2026-11-05T09:00:00Z");
        ConnectionBindings resolver = resolver();
        resolver.setClock(java.time.Clock.fixed(now, java.time.ZoneOffset.UTC));
        ConnectionBindings.Resolved r = resolver.resolve(this.tenant, job(new ConnectionBinding("ga", "source", "GA")), new JobRun())
                .block(Duration.ofSeconds(5));
        assertThat(byName(r).get("GA_CLIENT_ID").value()).isEqualTo(issuer);
        ConnectionBindings.TokenRequest t = r.tokens().getFirst();
        assertThat(t.grant()).isEqualTo("urn:ietf:params:oauth:grant-type:jwt-bearer");
        assertThat(t.credential()).doesNotContain("PRIVATE").doesNotContain(key.privateKeyPem().substring(40, 80));
        String[] parts = t.credential().split("\\.");
        java.security.Signature signature = java.security.Signature.getInstance("SHA256withRSA");
        signature.initVerify(java.security.cert.CertificateFactory.getInstance("X.509")
                .generateCertificate(new java.io.ByteArrayInputStream(key.certificatePem().getBytes(StandardCharsets.US_ASCII))).getPublicKey());
        signature.update((parts[0] + "." + parts[1]).getBytes(StandardCharsets.US_ASCII));
        assertThat(signature.verify(Base64.getUrlDecoder().decode(parts[2]))).isTrue();
        String claims = new String(Base64.getUrlDecoder().decode(parts[1]), StandardCharsets.UTF_8);
        assertThat(claims).contains("\"iss\":\"" + issuer + "\"", "\"aud\":\"https://oauth2.googleapis.com/token\"",
                "\"iat\":" + now.getEpochSecond(), "\"exp\":" + (now.getEpochSecond() + 3600));
        assertThat(r.secretData()).containsOnlyKeys("token.GA");

        // An unreadable key: explicit refusal, without the value.
        storeOAuthSecret("s-ga", "not-a-valid-key-at-all", "oauth2.googleapis.com:443", "analyticsdata.googleapis.com:443");
        assertThatThrownBy(() -> resolve(job(new ConnectionBinding("ga", "source", "GA"))))
                .hasMessageContaining("RUN_CONNECTION_INVALID").hasMessageContaining("PKCS#8")
                .satisfies(e -> assertThat(e.getMessage()).doesNotContain("not-a-valid-key"));
    }

    @Test
    @DisplayName("oauth: the binding names are reserved against options.env (GRAPH_TOKEN_URL, GRAPH_TOKEN_EXPIRES_AT…)")
    void oauthNamesCollideWithUserEnv() {
        assertThat(ConnectionBindingRules.names("http", "GRAPH")).contains("GRAPH_TOKEN_URL", "GRAPH_CLIENT_ID", "GRAPH_SCOPE",
                "GRAPH_TOKEN_FILE", "GRAPH_AUTH_HEADER_FILE", "GRAPH_TOKEN_EXPIRES_AT");
        DataConnection c = oauth("graph", DataConnection.OAUTH2_CLIENT_CREDENTIALS, null);
        assertThatThrownBy(() -> ConnectionBindingRules.check(0, new ConnectionBinding("graph", "source", "GRAPH"), c, Map.of()))
                .hasMessageContaining("no token_url");
    }

    // ── Bucket (S3) ────────────────────────────────────────────────────────────────────────────

    private void bucket() {
        DataConnection c = new DataConnection();
        c.setId("lac");
        c.setType("s3");
        c.setProjectId("project");
        c.setBucketId("b-1");
        c.setPath("/raw/2026");
        this.projectConnections.add(c);
        Bucket bucket = new Bucket();
        bucket.setId("b-1");
        bucket.setLabels(new HashMap<>(Map.of(LowCodeCredentials.PROJECT_LABEL, "project")));
        ManagedS3Uri uri = new ManagedS3Uri();
        uri.setPath("s3://lac-project/");
        uri.setEndpoint("https://s3.example");
        uri.setRegion("eu-west-3");
        uri.setAccessKey("k-id");
        uri.setSecretKey("k-secret");
        bucket.setUri(uri);
        when(this.buckets.findBucketByBucketId(any(), eq("b-1"))).thenReturn(Mono.just(bucket));
        for (String[] key : new String[][]{{"k-id", "AKIA-TEST"}, {"k-secret", "key-secrete-s3"}}) {
            Secret s = new Secret();
            s.setId(key[0]);
            s.setData(Base64.getEncoder().encodeToString(key[1].getBytes(StandardCharsets.UTF_8)));
            s.setLabels(Map.of(LowCodeCredentials.SECRET_BUCKET_LABEL, "b-1"));
            when(this.secrets.findSecretById(any(), eq(key[0]))).thenReturn(Mono.just(s));
        }
        grant(Scope.of(CommonActions.BUCKET, "b-1", CommonActions.BUCKET_READ));
    }

    @Test
    @DisplayName("s3: endpoint, bucket, region, prefix, URL in clear; the two BUCKET keys in the run Secret; destination = /bucket/edit")
    void s3() {
        bucket();
        Map<String, ConnectionBindings.Variable> v = byName(resolve(job(new ConnectionBinding("lac", "source", "LAKE"))));
        assertThat(v.get("LAKE_ENDPOINT_URL").value()).isEqualTo("https://s3.example");
        assertThat(v.get("LAKE_BUCKET").value()).isEqualTo("lac-project");
        assertThat(v.get("LAKE_REGION").value()).isEqualTo("eu-west-3");
        assertThat(v.get("LAKE_PATH").value()).isEqualTo("raw/2026");
        assertThat(v.get("LAKE_URL").value()).isEqualTo("s3://lac-project/raw/2026");
        assertThat(v.get("LAKE_ACCESS_KEY_ID")).satisfies(k -> {
            assertThat(k.kind()).isEqualTo(Kind.SECRET);
            assertThat(k.value()).isEqualTo("AKIA-TEST");
        });
        assertThat(v.get("LAKE_SECRET_ACCESS_KEY").value()).isEqualTo("key-secrete-s3");

        assertThatThrownBy(() -> resolve(job(new ConnectionBinding("lac", "destination", "LAKE"))))
                .hasMessageContaining("RUN_CONNECTION_INVALID").hasMessageContaining("/bucket/edit");
        grant(Scope.of(CommonActions.BUCKET, "b-1", CommonActions.BUCKET_EDIT));
        assertThat(byName(resolve(job(new ConnectionBinding("lac", "destination", "LAKE"))))).containsKey("LAKE_SECRET_ACCESS_KEY");
    }

    @Test
    @DisplayName("ADR 0140: a connection whose kind no module declares, or not offered to jobs, is refused before its secret is read")
    void declaredKindRefused() {
        DataConnection c = database("sales", DataConnection.MODULE, "db.example.com", 3306);
        c.setKind(com.example.addon.SampleDatabaseKind.ID);
        grantSecret("s-sales");
        storeSecret("s-sales", PASSWORD, "db.example.com:3306");
        Job job = job(new ConnectionBinding("sales", "source", "SRC"));
        assertThatThrownBy(() -> resolve(job)).hasMessageContaining("RUN_CONNECTION_INVALID")
                .hasMessageContaining("not declared by any installed module");

        ConnectionBindings jobsOff = resolver();
        jobsOff.setDatabaseKinds(new graal.systems.system.DatabaseKinds(List.of(com.example.addon.SampleDatabaseKind.mariadb()
                .withUses(java.util.EnumSet.of(graal.systems.core.extension.DatabaseKind.Use.TEST)))));
        assertThatThrownBy(() -> jobsOff.resolve(this.tenant, job, new JobRun()).block(Duration.ofSeconds(5)))
                .hasMessageContaining("RUN_CONNECTION_INVALID").hasMessageContaining("not offered to jobs");
        verify(this.secrets, never()).findSecretById(any(), anyString());
    }
}
