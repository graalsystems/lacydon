package graal.systems.app.context;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.web.reactive.server.EntityExchangeResult;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The data connections of a project end to end, in the real context (lot L07, F1.1, F1.8):
 * creation bound to a secret, test and inspection of a REAL PostgreSQL database (the harness one, reached
 * as an external source), update, deletion — and the refusals: without permission, project reader,
 * another tenant, secret not bound to the destination, invalid body.
 *
 * <p>Characters of tenant A: alice (Tenant Administrator), felix (Project Reader of the test
 * project), carole (no assignment); bob administers tenant B.</p>
 */
class DataConnectionContextTest extends FullContextTest {

    static final String TENANT_A = FullContext.TENANT_A;
    static final String TENANT_B = FullContext.TENANT_B;
    static final String FELIX = "c7l7-user-f";
    static final MediaType PATCH = MediaType.parseMediaType("application/json-patch+json");

    private final ObjectMapper json = new ObjectMapper();
    private String project;
    private String host;
    private int port;

    @BeforeEach
    void seed() {
        FullContext.seedTwoTenants();
        this.project = "c7l7-project-" + UUID.randomUUID();
        URI db = URI.create(FullContext.jdbcUrl().substring("jdbc:".length()));
        this.host = FullContext.hostAddress().orElse(db.getHost());
        this.port = db.getPort();
        FullContext.sql(
                "insert into s_iam.\"user\"(id, tenant_id, remote_user_id, username, password, email, locked, created, updated) values "
                        + "('" + FELIX + "', '" + TENANT_A + "', 'sub-f-l7', 'felix-l7', '***************', 'felix-l7@graal.test', false, now(), now()) "
                        + "on conflict do nothing",
                "insert into s_system.project(id, tenant_id, name, description, scope, created, updated, locked, favorite, badge, owner) values "
                        + "('" + this.project + "', '" + TENANT_A + "', 'Data project', 'l07', 'user', now(), now(), false, false, '#0a0a0a', 'c7-user-a')",
                "insert into s_iam.role_assignment(id, tenant_id, role_id, principal_id, principal_type, resource_id, resource_type, created, updated) values "
                        + "('" + UUID.randomUUID() + "', '" + TENANT_A + "', '0000-0000-0000-0007', '" + FELIX + "', 'user', '" + this.project + "', 'project', now(), now())");
    }

    private static String alice() {
        return FullContext.userToken(FullContext.REALM_A, "sub-a");
    }

    private static String carole() {
        return FullContext.userToken(FullContext.REALM_A, "sub-c");
    }

    private static String felix() {
        return FullContext.userToken(FullContext.REALM_A, "sub-f-l7");
    }

    private static String bob() {
        return FullContext.userToken(FullContext.REALM_B, "sub-b");
    }

    private EntityExchangeResult<String> call(HttpMethod method, String uri, String token, String tenant, MediaType type, String body) {
        var spec = this.client.method(method).uri("/api/v1" + uri)
                .header("Authorization", "Bearer " + token).header("X-Tenant", tenant)
                .accept(MediaType.ALL);
        return (body == null ? spec : spec.contentType(type).bodyValue(body)).exchange().expectBody(String.class).returnResult();
    }

    private EntityExchangeResult<String> call(HttpMethod method, String uri, String token, String body) {
        return call(method, uri, token, TENANT_A, MediaType.APPLICATION_JSON, body);
    }

    private JsonNode body(EntityExchangeResult<String> r) {
        return this.json.readTree(r.getResponseBody() == null ? "null" : r.getResponseBody());
    }

    private String code(EntityExchangeResult<String> r) {
        JsonNode node = body(r);
        return node != null && node.has("code") ? node.get("code").asString() : "";
    }

    /** A secret created THROUGH THE API (sealed by the vault), bound to the project and to {@code destination}. */
    private String secret(String destination) {
        return secret(destination, "");
    }

    private String secret(String destination, String extraLabels) {
        String data = Base64.getEncoder().encodeToString(FullContext.databasePassword().getBytes(StandardCharsets.UTF_8));
        EntityExchangeResult<String> r = call(HttpMethod.POST, "/secrets", alice(), TENANT_A,
                MediaType.parseMediaType("application/vnd.graal.systems.v1.secret+json"),
                "{\"name\":\"l7-" + UUID.randomUUID() + "\",\"data\":\"" + data + "\",\"labels\":{\"graal.systems/project\":\""
                        + this.project + "\",\"lowcode-host\":\"" + destination + "\"" + extraLabels + "}}");
        assertThat(r.getStatus().value()).as(r.getResponseBody()).isEqualTo(201);
        return body(r).get("id").asString();
    }

    private String connectionBody(String secretId) {
        return "{\"name\":\"harness database\",\"type\":\"postgresql\",\"host\":\"" + this.host + "\",\"port\":" + this.port
                + ",\"database\":\"" + URI.create(FullContext.jdbcUrl().substring(5)).getPath().substring(1).replaceAll("\\?.*", "")
                + "\",\"schema\":\"s_system\",\"username\":\"" + FullContext.databaseUser() + "\",\"secret_id\":\"" + secretId + "\"}";
    }

    private String create(String secretId) {
        EntityExchangeResult<String> r = call(HttpMethod.POST, "/projects/" + this.project + "/connections", alice(), connectionBody(secretId));
        assertThat(r.getStatus().value()).as(r.getResponseBody()).isEqualTo(201);
        assertThat(body(r).has("password")).as("no secret value returned").isFalse();
        assertThat(body(r).has("data")).isFalse();
        return body(r).get("id").asString();
    }

    private boolean reachable() {
        try (Socket s = new Socket()) {
            s.connect(new InetSocketAddress(this.host, this.port), 2000);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    @Test
    @DisplayName("create, list, read, modify, delete: the secret is never returned; project and owner imposed")
    void lifecycle() {
        String id = create(secret(this.host + ":" + this.port));
        JsonNode created = body(call(HttpMethod.GET, "/projects/" + this.project + "/connections/" + id, alice(), null));
        assertThat(created.get("project_id").asString()).isEqualTo(this.project);
        assertThat(created.get("type").asString()).isEqualTo("postgresql");
        assertThat(created.has("password")).isFalse();

        JsonNode list = body(call(HttpMethod.GET, "/projects/" + this.project + "/connections", alice(), null));
        assertThat(list.isArray()).isTrue();
        assertThat(list.findValuesAsString("id")).contains(id);

        EntityExchangeResult<String> patched = call(HttpMethod.PATCH, "/projects/" + this.project + "/connections/" + id, alice(), TENANT_A, PATCH,
                "[{\"op\":\"add\",\"path\":\"/description\",\"value\":\"ventes\"},{\"op\":\"replace\",\"path\":\"/project_id\",\"value\":\"elsewhere\"}]");
        assertThat(patched.getStatus().value()).as(patched.getResponseBody()).isEqualTo(200);
        assertThat(body(patched).get("description").asString()).isEqualTo("ventes");
        assertThat(body(patched).get("project_id").asString()).as("the attachment cannot be patched").isEqualTo(this.project);

        EntityExchangeResult<String> invalid = call(HttpMethod.PATCH, "/projects/" + this.project + "/connections/" + id, alice(), TENANT_A, PATCH,
                "[{\"op\":\"replace\",\"path\":\"/type\",\"value\":\"ftp\"}]");
        assertThat(invalid.getStatus().value()).isEqualTo(400);
        assertThat(code(invalid)).isEqualTo("CONNECTION_INVALID");

        assertThat(call(HttpMethod.DELETE, "/projects/" + this.project + "/connections/" + id, alice(), null).getStatus().value()).isEqualTo(202);
        assertThat(call(HttpMethod.GET, "/projects/" + this.project + "/connections/" + id, alice(), null).getStatus().value()).isEqualTo(404);
    }

    @Test
    @DisplayName("test and inspection of a REAL database: server version, tables of the schema, columns and first rows")
    void testAndInspectARealDatabase() {
        Assumptions.assumeTrue(FullContext.hostAddress().isPresent() && reachable(),
                "harness database unreachable through the private address of the workstation (CI with a sidecar on the local loop)");
        String id = create(secret(this.host + ":" + this.port));
        EntityExchangeResult<String> test = call(HttpMethod.POST, "/projects/" + this.project + "/connections/" + id + "/test", alice(), null);
        assertThat(test.getStatus().value()).as(test.getResponseBody()).isEqualTo(200);
        assertThat(body(test).get("ok").asBoolean()).as(test.getResponseBody()).isTrue();
        assertThat(body(test).get("server").asString()).startsWith("PostgreSQL");

        EntityExchangeResult<String> tables = call(HttpMethod.POST, "/projects/" + this.project + "/connections/" + id + "/inspect", alice(), "{}");
        assertThat(tables.getStatus().value()).as(tables.getResponseBody()).isEqualTo(200);
        assertThat(body(tables).get("objects").findValuesAsString("name")).contains("project", "data_connection");

        EntityExchangeResult<String> preview = call(HttpMethod.POST, "/projects/" + this.project + "/connections/" + id + "/inspect", alice(),
                "{\"object\":\"project\",\"limit\":2}");
        assertThat(preview.getStatus().value()).as(preview.getResponseBody()).isEqualTo(200);
        JsonNode inspection = body(preview);
        assertThat(inspection.get("columns").findValuesAsString("name")).contains("id", "tenant_id", "name");
        assertThat(inspection.get("rows").size()).isBetween(1, 2);

        EntityExchangeResult<String> tooMany = call(HttpMethod.POST, "/projects/" + this.project + "/connections/" + id + "/inspect", alice(),
                "{\"object\":\"project\",\"limit\":1000}");
        assertThat(tooMany.getStatus().value()).isEqualTo(400);
        EntityExchangeResult<String> injected = call(HttpMethod.POST, "/projects/" + this.project + "/connections/" + id + "/inspect", alice(),
                "{\"object\":\"project; drop table x\"}");
        assertThat(injected.getStatus().value()).as("no free text in the SQL").isEqualTo(400);
    }

    @Test
    @DisplayName("a secret bound to ANOTHER destination is refused: the password does not go elsewhere")
    void aSecretBoundElsewhereIsRefused() {
        String other = secret("db.elsewhere.example:5432");
        EntityExchangeResult<String> r = call(HttpMethod.POST, "/projects/" + this.project + "/connections", alice(), connectionBody(other));
        assertThat(r.getStatus().value()).isEqualTo(400);
        assertThat(code(r)).isEqualTo("CONNECTION_SECRET");
        EntityExchangeResult<String> missing = call(HttpMethod.POST, "/projects/" + this.project + "/connections", alice(), connectionBody("secret-missing"));
        assertThat(missing.getStatus().value()).isEqualTo(400);
    }

    @Test
    @DisplayName("permissions: without an assignment 403 (body not read), a project reader reads without writing or testing, other tenant refused")
    void rights() {
        String id = create(secret(this.host + ":" + this.port));
        String base = "/projects/" + this.project + "/connections";
        assertThat(call(HttpMethod.GET, base, carole(), null).getStatus().value()).isEqualTo(403);
        EntityExchangeResult<String> noRight = call(HttpMethod.POST, base, carole(), "{\"type\":\"not a type\"}");
        assertThat(noRight.getStatus().value()).as("the permission before the body").isEqualTo(403);

        assertThat(call(HttpMethod.GET, base, felix(), null).getStatus().value()).isEqualTo(200);
        assertThat(call(HttpMethod.GET, base + "/" + id, felix(), null).getStatus().value()).isEqualTo(200);
        assertThat(call(HttpMethod.POST, base, felix(), connectionBody("x")).getStatus().value()).isEqualTo(403);
        assertThat(call(HttpMethod.POST, base + "/" + id + "/test", felix(), null).getStatus().value()).isEqualTo(403);
        assertThat(call(HttpMethod.POST, base + "/" + id + "/inspect", felix(), "{}").getStatus().value()).isEqualTo(403);
        assertThat(call(HttpMethod.DELETE, base + "/" + id, felix(), null).getStatus().value()).isEqualTo(403);

        int crossTenant = call(HttpMethod.GET, base, bob(), TENANT_A, MediaType.APPLICATION_JSON, null).getStatus().value();
        assertThat(crossTenant).isIn(401, 403);
        assertThat(call(HttpMethod.GET, base, bob(), TENANT_B, MediaType.APPLICATION_JSON, null).getStatus().value())
                .as("A's project does not exist in B").isIn(403, 404);
    }

    @Test
    @DisplayName("Hive metastore published to the catalog (ADR 0106, H2b): /catalog/create on the tenant required at publication, not afterwards")
    void hiveMetastorePublication() {
        String base = "/projects/" + this.project + "/connections";
        // carole becomes owner of the PROJECT: she writes its connections, without permission on the tenant catalog
        FullContext.sql("insert into s_iam.role_assignment(id, tenant_id, role_id, principal_id, principal_type, resource_id, resource_type, created, updated) values "
                + "('" + UUID.randomUUID() + "', '" + TENANT_A + "', '0000-0000-0000-0004', 'c7-user-c', 'user', '" + this.project + "', 'project', now(), now())");
        String published = "{\"name\":\"hms\",\"type\":\"hive-metastore\",\"host\":\"hms.example.com\",\"catalog_sync\":true}";
        EntityExchangeResult<String> refused = call(HttpMethod.POST, base, carole(), published);
        assertThat(refused.getStatus().value()).as(refused.getResponseBody()).isEqualTo(403);
        assertThat(code(refused)).as("permission refusal, reason not detailed, as everywhere").isEqualTo("UNAUTHORIZED");

        EntityExchangeResult<String> simple = call(HttpMethod.POST, base, carole(),
                "{\"name\":\"hms-prive\",\"type\":\"hive-metastore\",\"host\":\"hms.example.com\"}");
        assertThat(simple.getStatus().value()).as(simple.getResponseBody()).isEqualTo(201);
        assertThat(body(simple).has("catalog_sync")).as("absent rather than false").isFalse();
        assertThat(body(simple).get("port")).isNull();

        EntityExchangeResult<String> created = call(HttpMethod.POST, base, alice(), published);
        assertThat(created.getStatus().value()).as(created.getResponseBody()).isEqualTo(201);
        String id = body(created).get("id").asString();
        assertThat(body(call(HttpMethod.GET, base + "/" + id, carole(), null)).get("catalog_sync").asBoolean()).isTrue();
        // modifying an already published connection requires nothing more than the permission to write the project
        EntityExchangeResult<String> patched = call(HttpMethod.PATCH, base + "/" + id, carole(), TENANT_A, PATCH,
                "[{\"op\":\"add\",\"path\":\"/description\",\"value\":\"metastore of the lake\"}]");
        assertThat(patched.getStatus().value()).as(patched.getResponseBody()).isEqualTo(200);

        EntityExchangeResult<String> wrongType = call(HttpMethod.POST, base, alice(),
                "{\"name\":\"lac\",\"type\":\"hdfs\",\"host\":\"nn.example.com\",\"catalog_sync\":true}");
        assertThat(wrongType.getStatus().value()).isEqualTo(400);
        assertThat(code(wrongType)).isEqualTo("CONNECTION_INVALID");
    }

    /** carole does not take her owner assignment into the following tests of the JVM (read sweep). */
    @AfterEach
    void forgetCarole() {
        FullContext.sql("delete from s_iam.role_assignment where principal_id = 'c7-user-c' and resource_id = '" + this.project + "'");
    }

    @Test
    @DisplayName("closed forms: unknown type, API URL with a path, SFTP with a malformed fingerprint, path with '..' — explicit 400s")
    void closedForms() {
        String base = "/projects/" + this.project + "/connections";
        for (String body : new String[]{
                "{\"name\":\"x\",\"type\":\"ftp\"}",
                "{\"name\":\"x\",\"type\":\"http\",\"base_url\":\"https://api.example.com/v1?x=1\"}",
                "{\"name\":\"x\",\"type\":\"sftp\",\"host\":\"sftp.example.com\",\"username\":\"u\",\"secret_id\":\"s\",\"host_key\":\"MD5:aa\"}",
                "{\"name\":\"x\",\"type\":\"hdfs\",\"host\":\"nn.example.com\",\"path\":\"/data/../etc\"}",
                "{\"name\":\"x\",\"type\":\"postgresql\",\"host\":\"db.example.com\",\"database\":\"a;b\",\"username\":\"u\",\"secret_id\":\"s\"}",
                "{\"name\":\"x\",\"type\":\"http\",\"base_url\":\"https://catalog.example.com\",\"address\":\"catalog.local\"}"}) {
            EntityExchangeResult<String> r = call(HttpMethod.POST, base, alice(), body);
            assertThat(r.getStatus().value()).as(body).isEqualTo(400);
            assertThat(code(r)).as(body).isEqualTo("CONNECTION_INVALID");
        }
        EntityExchangeResult<String> hdfs = call(HttpMethod.POST, base, alice(),
                "{\"name\":\"lac\",\"type\":\"hdfs\",\"host\":\"NameNode.example.com\",\"path\":\"/data\"}");
        assertThat(hdfs.getStatus().value()).as(hdfs.getResponseBody()).isEqualTo(201);
        assertThat(body(hdfs).get("host").asString()).isEqualTo("namenode.example.com");
        assertThat(body(hdfs).has("secret_id")).isFalse();
        EntityExchangeResult<String> pinned = call(HttpMethod.POST, base, alice(),
                "{\"name\":\"catalogue\",\"type\":\"http\",\"base_url\":\"https://catalog.example.com\",\"address\":\"10.0.240.3\"}");
        assertThat(pinned.getStatus().value()).as(pinned.getResponseBody()).isEqualTo(201);
        JsonNode stored = body(call(HttpMethod.GET, base + "/" + body(pinned).get("id").asString(), alice(), null));
        assertThat(stored.get("address").asString()).as("the pinned address is written and read back").isEqualTo("10.0.240.3");
    }

    @Test
    @DisplayName("kerberized hdfs (ADR 0105, H1): principal, KDC, datanodes and keytab bound to the project written and read back; without a keytab, 400")
    void kerberizedHdfsIsWrittenAndRead() {
        String base = "/projects/" + this.project + "/connections";
        EntityExchangeResult<String> noKeytab = call(HttpMethod.POST, base, alice(),
                "{\"name\":\"lac\",\"type\":\"hdfs\",\"host\":\"nn.example.com\",\"kerberos_principal\":\"graal-svc@EXAMPLE.COM\","
                        + "\"kerberos_kdcs\":[\"kdc.example.com\"]}");
        assertThat(noKeytab.getStatus().value()).as(noKeytab.getResponseBody()).isEqualTo(400);
        assertThat(code(noKeytab)).isEqualTo("CONNECTION_INVALID");

        // H1 review (#4): a secret without the keytab label is refused for a Kerberos connection…
        String plain = secret("nn.example.com:9870");
        EntityExchangeResult<String> unlabelled = call(HttpMethod.POST, base, alice(),
                "{\"name\":\"lac\",\"type\":\"hdfs\",\"host\":\"nn.example.com\",\"kerberos_principal\":\"graal-svc@EXAMPLE.COM\","
                        + "\"kerberos_kdcs\":[\"kdc.example.com\"],\"secret_id\":\"" + plain + "\"}");
        assertThat(unlabelled.getStatus().value()).as(unlabelled.getResponseBody()).isEqualTo(400);
        assertThat(code(unlabelled)).isEqualTo("CONNECTION_SECRET");

        String keytab = secret("nn.example.com:9870", ",\"graal.systems/kerberos-keytab\":\"true\"");
        // … and a keytab is never used as a password for a non-kerberized connection.
        EntityExchangeResult<String> misused = call(HttpMethod.POST, base, alice(),
                "{\"name\":\"lac simple\",\"type\":\"hdfs\",\"host\":\"nn.example.com\",\"secret_id\":\"" + keytab + "\"}");
        assertThat(misused.getStatus().value()).as(misused.getResponseBody()).isEqualTo(400);
        EntityExchangeResult<String> created = call(HttpMethod.POST, base, alice(),
                "{\"name\":\"kerberos lake\",\"type\":\"hdfs\",\"host\":\"nn.example.com\",\"username\":\"ignored\","
                        + "\"kerberos_principal\":\"graal-svc/etl@EXAMPLE.COM\",\"kerberos_kdcs\":[\"KDC1.example.com\",\"kdc2.example.com:750\"],"
                        + "\"datanodes\":[\"dn1.example.com\",\"dn2.example.com\"],\"secret_id\":\"" + keytab + "\"}");
        assertThat(created.getStatus().value()).as(created.getResponseBody()).isEqualTo(201);
        JsonNode stored = body(call(HttpMethod.GET, base + "/" + body(created).get("id").asString(), alice(), null));
        assertThat(stored.get("kerberos_principal").asString()).isEqualTo("graal-svc/etl@EXAMPLE.COM");
        assertThat(stored.get("kerberos_kdcs").toString()).isEqualTo("[\"kdc1.example.com\",\"kdc2.example.com:750\"]");
        assertThat(stored.get("datanodes").toString()).isEqualTo("[\"dn1.example.com\",\"dn2.example.com\"]");
        assertThat(stored.get("secret_id").asString()).isEqualTo(keytab);
        assertThat(stored.has("username")).as("the plain user makes no sense with Kerberos").isFalse();
    }

    @Test
    @DisplayName("hadoop-assess job (ADR 0105, H6): the sources become options.connections, checked like those of any job; explicit refusals")
    void hadoopAssessJob() {
        FullContext.sql("insert into s_system.instance_type(id, cpus, family, generation, gpus, memory, storage) values "
                + "('ha-s', 1, 'ha', 1, 0, '2048MB', '10240MB') on conflict do nothing");
        try {
            hadoopAssessJobIn();
        } finally {
            FullContext.sql("delete from s_system.job where project_id = '" + this.project + "'",
                    "delete from s_system.instance_type where id = 'ha-s'");
        }
    }

    private void hadoopAssessJobIn() {
        String base = "/projects/" + this.project + "/connections";
        EntityExchangeResult<String> nn = call(HttpMethod.POST, base, alice(),
                "{\"name\":\"lac\",\"type\":\"hdfs\",\"host\":\"nn.example.com\",\"username\":\"hdfs\"}");
        assertThat(nn.getStatus().value()).as(nn.getResponseBody()).isEqualTo(201);
        EntityExchangeResult<String> rm = call(HttpMethod.POST, base, alice(),
                "{\"name\":\"yarn\",\"type\":\"http\",\"base_url\":\"http://rm.hadoop.svc:8088\",\"auth_type\":\"none\"}");
        assertThat(rm.getStatus().value()).as(rm.getResponseBody()).isEqualTo(201);
        String nnId = body(nn).get("id").asString();
        String rmId = body(rm).get("id").asString();
        MediaType job = MediaType.parseMediaType("application/vnd.graal.systems.v1.job+json");
        String jobs = "/projects/" + this.project + "/jobs";

        EntityExchangeResult<String> created = call(HttpMethod.POST, jobs, alice(), TENANT_A, job,
                "{\"name\":\"evaluation\",\"options\":{\"type\":\"hadoop-assess\",\"instance_type\":\"ha-s\","
                        + "\"resource_manager_connection_id\":\"" + rmId + "\",\"hdfs_connection_id\":\"" + nnId + "\","
                        + "\"hdfs_paths\":[\"/data\"],\"connections\":[\"ignored\"]}}");
        assertThat(created.getStatus().value()).as(created.getResponseBody()).isIn(200, 201);
        JsonNode stored = body(call(HttpMethod.GET, "/jobs/" + body(created).get("id").asString(), alice(), TENANT_A, job, null));
        assertThat(stored.get("options").get("type").asString()).isEqualTo("hadoop-assess");
        assertThat(stored.get("options").get("connections").toString()).isEqualTo("[\"" + rmId + "\",\"" + nnId + "\"]");

        EntityExchangeResult<String> none = call(HttpMethod.POST, jobs, alice(), TENANT_A, job,
                "{\"name\":\"empty\",\"options\":{\"type\":\"hadoop-assess\",\"instance_type\":\"ha-s\"}}");
        assertThat(none.getStatus().value()).as(none.getResponseBody()).isEqualTo(400);
        assertThat(none.getResponseBody()).contains("at least one source");
        // A connection unknown to the project: the check of the job's connections (lot L1) sees it, after the H6
        //     validation.
        EntityExchangeResult<String> unknown = call(HttpMethod.POST, jobs, alice(), TENANT_A, job,
                "{\"name\":\"unknown\",\"options\":{\"type\":\"hadoop-assess\",\"instance_type\":\"ha-s\","
                        + "\"oozie_connection_id\":\"connection-absent\"}}");
        assertThat(unknown.getStatus().value()).as(unknown.getResponseBody()).isEqualTo(400);
        assertThat(code(unknown)).isEqualTo("RUN_CONNECTION_INVALID");
        EntityExchangeResult<String> traversal = call(HttpMethod.POST, jobs, alice(), TENANT_A, job,
                "{\"name\":\"path\",\"options\":{\"type\":\"hadoop-assess\",\"instance_type\":\"ha-s\","
                        + "\"hdfs_connection_id\":\"" + nnId + "\",\"hdfs_paths\":[\"/data/../etc\"]}}");
        assertThat(traversal.getStatus().value()).as(traversal.getResponseBody()).isEqualTo(400);
    }

    @Test
    @DisplayName("hdfs-copy job (ADR 0105, H3): the hdfs connection becomes options.connections; paths and target refused with explicit 400s")
    void hdfsCopyJob() {
        FullContext.sql("insert into s_system.instance_type(id, cpus, family, generation, gpus, memory, storage) values "
                + "('hc-s', 1, 'hc', 1, 0, '2048MB', '10240MB') on conflict do nothing");
        try {
            EntityExchangeResult<String> nn = call(HttpMethod.POST, "/projects/" + this.project + "/connections", alice(),
                    "{\"name\":\"lac source\",\"type\":\"hdfs\",\"host\":\"nn.example.com\",\"username\":\"hdfs\"}");
            assertThat(nn.getStatus().value()).as(nn.getResponseBody()).isEqualTo(201);
            String nnId = body(nn).get("id").asString();
            MediaType job = MediaType.parseMediaType("application/vnd.graal.systems.v1.job+json");
            String jobs = "/projects/" + this.project + "/jobs";
            EntityExchangeResult<String> created = call(HttpMethod.POST, jobs, alice(), TENANT_A, job,
                    "{\"name\":\"copy\",\"options\":{\"type\":\"hdfs-copy\",\"instance_type\":\"hc-s\","
                            + "\"hdfs_connection_id\":\"" + nnId + "\",\"sources\":[\"/data/raw\"],\"target\":\"s3a://lac-project/hdfs\"}}");
            assertThat(created.getStatus().value()).as(created.getResponseBody()).isIn(200, 201);
            JsonNode stored = body(call(HttpMethod.GET, "/jobs/" + body(created).get("id").asString(), alice(), TENANT_A, job, null));
            assertThat(stored.get("options").get("connections").toString()).isEqualTo("[\"" + nnId + "\"]");
            assertThat(stored.get("options").get("target").asString()).isEqualTo("s3a://lac-project/hdfs");
            for (String bad : new String[]{"\"sources\":[\"/\"],\"target\":\"s3a://lac-project/x\"",
                    "\"sources\":[\"/data\"],\"target\":\"s3://lac-project/x\""}) {
                EntityExchangeResult<String> refused = call(HttpMethod.POST, jobs, alice(), TENANT_A, job,
                        "{\"name\":\"refusal\",\"options\":{\"type\":\"hdfs-copy\",\"instance_type\":\"hc-s\","
                                + "\"hdfs_connection_id\":\"" + nnId + "\"," + bad + "}}");
                assertThat(refused.getStatus().value()).as(refused.getResponseBody()).isEqualTo(400);
                assertThat(code(refused)).isEqualTo("INVALID_DEFINITION");
            }
        } finally {
            FullContext.sql("delete from s_system.job where project_id = '" + this.project + "'",
                    "delete from s_system.instance_type where id = 'hc-s'");
        }
    }

    @Test
    @DisplayName("iceberg-migration job (ADR 0105, H4): metastore (and HDFS) in options.connections; migrate requires allow_migrate")
    void icebergMigrationJob() {
        FullContext.sql("insert into s_system.instance_type(id, cpus, family, generation, gpus, memory, storage) values "
                + "('im-s', 1, 'im', 1, 0, '2048MB', '10240MB') on conflict do nothing");
        try {
            EntityExchangeResult<String> hms = call(HttpMethod.POST, "/projects/" + this.project + "/connections", alice(),
                    "{\"name\":\"metastore\",\"type\":\"hive-metastore\",\"host\":\"hms.example.com\"}");
            assertThat(hms.getStatus().value()).as(hms.getResponseBody()).isEqualTo(201);
            String hmsId = body(hms).get("id").asString();
            MediaType job = MediaType.parseMediaType("application/vnd.graal.systems.v1.job+json");
            String jobs = "/projects/" + this.project + "/jobs";
            EntityExchangeResult<String> created = call(HttpMethod.POST, jobs, alice(), TENANT_A, job,
                    "{\"name\":\"conversion\",\"options\":{\"type\":\"iceberg-migration\",\"instance_type\":\"im-s\","
                            + "\"metastore_connection_id\":\"" + hmsId + "\",\"tables\":[\"ventes.orders\"]}}");
            assertThat(created.getStatus().value()).as(created.getResponseBody()).isIn(200, 201);
            JsonNode stored = body(call(HttpMethod.GET, "/jobs/" + body(created).get("id").asString(), alice(), TENANT_A, job, null));
            assertThat(stored.get("options").get("connections").toString()).isEqualTo("[\"" + hmsId + "\"]");
            EntityExchangeResult<String> migrate = call(HttpMethod.POST, jobs, alice(), TENANT_A, job,
                    "{\"name\":\"migration\",\"options\":{\"type\":\"iceberg-migration\",\"instance_type\":\"im-s\","
                            + "\"metastore_connection_id\":\"" + hmsId + "\",\"tables\":[\"ventes.orders\"],\"action\":\"migrate\"}}");
            assertThat(migrate.getStatus().value()).as(migrate.getResponseBody()).isEqualTo(400);
            assertThat(migrate.getResponseBody()).contains("allow_migrate");
        } finally {
            FullContext.sql("delete from s_system.job where project_id = '" + this.project + "'",
                    "delete from s_system.instance_type where id = 'im-s'");
        }
    }

    @Test
    @DisplayName("compare (ADR 0105, H8): hive against graal with the cited metastore connection; two buckets or a malformed side refused with 400")
    void compareJob() {
        FullContext.sql("insert into s_system.instance_type(id, cpus, family, generation, gpus, memory, storage) values "
                + "('cmp-s', 1, 'cmp', 1, 0, '2048MB', '10240MB') on conflict do nothing");
        try {
            EntityExchangeResult<String> hms = call(HttpMethod.POST, "/projects/" + this.project + "/connections", alice(),
                    "{\"name\":\"metastore-cmp\",\"type\":\"hive-metastore\",\"host\":\"hms.example.com\"}");
            assertThat(hms.getStatus().value()).as(hms.getResponseBody()).isEqualTo(201);
            String hmsId = body(hms).get("id").asString();
            MediaType job = MediaType.parseMediaType("application/vnd.graal.systems.v1.job+json");
            String jobs = "/projects/" + this.project + "/jobs";
            EntityExchangeResult<String> created = call(HttpMethod.POST, jobs, alice(), TENANT_A, job,
                    "{\"name\":\"double-run\",\"options\":{\"type\":\"compare\",\"instance_type\":\"cmp-s\","
                            + "\"left\":\"hive:ventes.orders\",\"right\":\"graal:lac.orders\",\"keys\":[\"id\"],"
                            + "\"metastore_connection_id\":\"" + hmsId + "\"}}");
            assertThat(created.getStatus().value()).as(created.getResponseBody()).isIn(200, 201);
            JsonNode stored = body(call(HttpMethod.GET, "/jobs/" + body(created).get("id").asString(), alice(), TENANT_A, job, null));
            assertThat(stored.get("options").get("connections").toString()).isEqualTo("[\"" + hmsId + "\"]");
            assertThat(stored.get("options").get("left").asString()).isEqualTo("hive:ventes.orders");
            for (String sides : new String[]{"\"left\":\"parquet:s3a://lac-a/x\",\"right\":\"orc:s3a://lac-b/y\"",
                    "\"left\":\"jdbc:postgresql://h/d\",\"right\":\"graal:lac.t\""}) {
                EntityExchangeResult<String> refused = call(HttpMethod.POST, jobs, alice(), TENANT_A, job,
                        "{\"name\":\"refusal\",\"options\":{\"type\":\"compare\",\"instance_type\":\"cmp-s\"," + sides + "}}");
                assertThat(refused.getStatus().value()).as(refused.getResponseBody()).isEqualTo(400);
            }
        } finally {
            FullContext.sql("delete from s_system.job where project_id = '" + this.project + "'",
                    "delete from s_system.instance_type where id = 'cmp-s'");
        }
    }
}
