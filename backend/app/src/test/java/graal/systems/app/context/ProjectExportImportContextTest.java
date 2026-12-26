// SPDX-License-Identifier: Apache-2.0
package graal.systems.app.context;

import graal.systems.system.domain.ProjectBundleManager;
import graal.systems.system.port.ApplyManagerInputPort;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.util.AopTestUtils;
import org.springframework.test.util.ReflectionTestUtils;
import reactor.core.publisher.Mono;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.web.reactive.server.EntityExchangeResult;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.lang.reflect.Proxy;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * ADR 0137 in the REAL context: the definitions of a project leave it as an archive and come back. The property
 * that proves the format: after an apply, a plan of the same archive says UNCHANGED for every item, and the export
 * of the target project gives the same files.
 */
class ProjectExportImportContextTest extends FullContextTest {

    private static final String MANIFEST = "graal-project.json";
    /** Written in every place a secret value can be given: none of them may be found in an archive. */
    private static final String MARKER = "xxxxLEAKMARKERxxxx";

    private final ObjectMapper json = new ObjectMapper();
    @Autowired
    private ProjectBundleManager bundles;
    private final String suffix = UUID.randomUUID().toString().substring(0, 8);
    private final String tenant = "px-" + this.suffix;
    private final String realm = "px-realm-" + this.suffix;
    private final String identity = "px-identity-" + this.suffix;
    private final String source = "px-source-" + this.suffix;
    private final String target = "px-target-" + this.suffix;
    private final String infrastructure = "px-infra-" + this.suffix;
    private final String bucket = UUID.randomUUID().toString();
    private final String bucketName = "raw-" + this.suffix;
    /** The secrets of the source project: name, and the labels that say where each may be sent. */
    private final Map<String, String> secrets = new LinkedHashMap<>();
    private final String instanceType = "px-s-" + this.suffix;

    @BeforeEach
    void seed() {
        FullContext.seedTwoTenants();
        String t = "'" + this.tenant + "'";
        List<String> statements = new ArrayList<>(List.of(
                "insert into s_tenant.tenant(id, type, name, realm, sku, email, description, metadata, created, updated) values "
                        + "(" + t + ", 'standard', 'Tenant 0137 " + this.suffix + "', '" + this.realm + "', 'free', 'px@graal.test', 'adr 0137', '{}', now(), now())",
                user("admin"), user("reader"), user("nobody"),
                "insert into s_iam.role_assignment(id, tenant_id, role_id, principal_id, principal_type, resource_id, resource_type, created, updated) values "
                        + "('" + this.tenant + "-ra', " + t + ", '0000-0000-0000-0001', '" + this.tenant + "-admin', 'user', " + t + ", 'tenant', now(), now())",
                "insert into s_iam.identity(id, tenant_id, type, name, description, secret, created, updated, labels, metadata, locked) values "
                        + "('" + this.identity + "', " + t + ", 'internal', 'runner-" + this.suffix + "', 'test identity', 'test-secret', now(), now(), '{}', '{}', false)",
                "insert into s_system.instance_type(id, cpus, family, generation, gpus, memory, storage) values "
                        + "('" + this.instanceType + "', 1, 'px', 1, 0, '2048MB', '10240MB')",
                "insert into s_system.infrastructure(id, tenant_id, type, location, country, name, description, target, labels, "
                        + "created, updated, allowed_instance_types, metadata, locked) values "
                        + "('" + this.infrastructure + "', " + t + ", 'private', 'eu-west-3', 'FR', 'cluster-" + this.suffix + "', "
                        + "'adr 0137', '{\"type\":\"admin\"}', '{}', now(), now(), '[]', '{}', false)",
                "insert into s_system.bucket(id, tenant_id, name, scope, locked, created, updated, uri, labels, metadata) values "
                        + "('" + this.bucket + "', " + t + ", '" + this.bucketName + "', 'user', false, now(), now(), "
                        + "'{\"type\":\"managed\",\"path\":\"s3://" + this.bucketName + "\"}', '{}', '{}')"));
        for (String project : List.of(this.source, this.target)) {
            statements.add("insert into s_system.project(id, tenant_id, name, description, scope, created, updated, locked, favorite, badge, owner) values "
                    + "('" + project + "', " + t + ", '" + project + "', 'adr 0137', 'user', now(), now(), false, false, '#0a0a0a', '" + this.tenant + "-admin')");
        }
        // A project reader reads both projects and edits neither.
        for (String project : List.of(this.source, this.target)) {
            statements.add("insert into s_iam.role_assignment(id, tenant_id, role_id, principal_id, principal_type, resource_id, resource_type, created, updated) values "
                    + "('" + project + "-ra', " + t + ", '0000-0000-0000-0007', '" + this.tenant + "-reader', 'user', '" + project + "', 'project', now(), now())");
        }
        FullContext.sql(statements.toArray(String[]::new));
    }

    private String user(String name) {
        return "insert into s_iam.\"user\"(id, tenant_id, remote_user_id, username, password, email, locked, created, updated) values "
                + "('" + this.tenant + "-" + name + "', '" + this.tenant + "', 'sub-" + name + "-" + this.tenant + "', '" + name + "-" + this.suffix
                + "', '***', '" + name + "-" + this.suffix + "@graal.test', false, now(), now())";
    }

    @AfterEach
    void clean() {
        String t = "'" + this.tenant + "'";
        List<String> statements = new ArrayList<>();
        for (String table : List.of("run_trigger", "workflow", "job", "data_connection", "secret", "bucket", "infrastructure", "project")) {
            statements.add("delete from s_system." + table + " where tenant_id = " + t);
        }
        statements.add("delete from s_system.instance_type where id = '" + this.instanceType + "'");
        for (String table : List.of("role_assignment", "identity", "\"user\"")) {
            statements.add("delete from s_iam." + table + " where tenant_id = " + t);
        }
        statements.add("delete from s_tenant.tenant where id = " + t);
        FullContext.sql(statements.toArray(String[]::new));
    }

    private String token(String name) {
        return FullContext.userToken(this.realm, "sub-" + name + "-" + this.tenant);
    }

    private EntityExchangeResult<byte[]> call(HttpMethod method, String uri, String user, MediaType type, Object body) {
        var spec = this.client.mutate().responseTimeout(Duration.ofMinutes(3))
                .codecs(c -> c.defaultCodecs().maxInMemorySize(20 * 1024 * 1024)).build()
                .method(method).uri("/api/v1" + uri)
                .header("Authorization", "Bearer " + token(user)).header("X-Tenant", this.tenant)
                .accept(MediaType.ALL);
        return (body == null ? spec : spec.contentType(type).bodyValue(body)).exchange().expectBody().returnResult();
    }

    private static String text(EntityExchangeResult<byte[]> r) {
        return r.getResponseBody() == null ? "" : new String(r.getResponseBody(), StandardCharsets.UTF_8);
    }

    private JsonNode body(EntityExchangeResult<byte[]> r) {
        return this.json.readTree(text(r).isEmpty() ? "null" : text(r));
    }

    /** Apply by name, as the administrator, in the source project. */
    private String put(String kind, String name, String body) {
        EntityExchangeResult<byte[]> r = call(HttpMethod.PUT, "/projects/" + this.source + "/apply/" + kind + "/" + name, "admin",
                MediaType.APPLICATION_JSON, body);
        assertThat(r.getStatus().value()).as(kind + " " + name + ": " + text(r)).isIn(200, 201);
        return body(r).get("id").asString();
    }

    private String secret(String destination) {
        return boundSecret("\"lowcode-host\":\"" + destination + "\"");
    }

    private String boundSecret(String destinations) {
        String name = "px-" + UUID.randomUUID();
        this.secrets.put(name, destinations);
        return secret(this.source, name, destinations);
    }

    private String secret(String project, String name, String destinations) {
        EntityExchangeResult<byte[]> r = call(HttpMethod.POST, "/secrets", "admin",
                MediaType.parseMediaType("application/vnd.graal.systems.v1.secret+json"),
                "{\"name\":\"" + name + "\",\"data\":\""
                        + Base64.getEncoder().encodeToString(MARKER.getBytes(StandardCharsets.UTF_8)) + "\",\"labels\":{\"graal.systems/project\":\""
                        + project + "\"," + destinations + "}}");
        assertThat(r.getStatus().value()).as(text(r)).isEqualTo(201);
        return body(r).get("id").asString();
    }

    /** What a person does before importing: the secrets the archive names, given again in the target project. */
    private void giveTheSecretsAgain() {
        this.secrets.forEach((name, destinations) -> secret(this.target, name, destinations));
    }

    /** Everything the definitions of a project are made of, in the source project. Returns the ids created. */
    private List<String> define() {
        List<String> ids = new ArrayList<>();
        for (String type : List.of("postgresql", "mysql", "mariadb", "sqlserver", "oracle")) {
            int port = switch (type) {
                case "postgresql" -> 5432;
                case "sqlserver" -> 1433;
                case "oracle" -> 1521;
                default -> 3306;
            };
            String secretId = secret("db.example.com:" + port);
            ids.add(secretId);
            ids.add(put("connections", "c-" + type, "{\"name\":\"c-" + type + "\",\"type\":\"" + type + "\",\"host\":\"db.example.com\","
                    + "\"database\":\"analytics\",\"username\":\"reader\",\"secret_id\":\"" + secretId + "\"}"));
        }
        String sftpSecret = secret("files.example.com:22");
        ids.add(sftpSecret);
        ids.add(put("connections", "c-sftp", "{\"name\":\"c-sftp\",\"type\":\"sftp\",\"host\":\"files.example.com\",\"username\":\"drop\","
                + "\"secret_id\":\"" + sftpSecret + "\"}"));
        String api = put("connections", "c-http",
                "{\"name\":\"c-http\",\"type\":\"http\",\"base_url\":\"https://api.example.com\",\"auth_type\":\"none\"}");
        ids.add(api);
        String oauth = boundSecret("\"lowcode-host\":\"id.example.com:443\",\"lowcode-api-host\":\"api.example.com:443\"");
        ids.add(oauth);
        ids.add(put("connections", "c-oauth", "{\"name\":\"c-oauth\",\"type\":\"http\",\"base_url\":\"https://api.example.com\","
                + "\"auth_type\":\"oauth2-client-credentials\",\"token_url\":\"https://id.example.com/token\",\"client_id\":\"loader\","
                + "\"scope\":\"orders.read orders.write\",\"secret_id\":\"" + oauth + "\"}"));
        String hive = put("connections", "c-hive", "{\"name\":\"c-hive\",\"type\":\"hive-metastore\",\"host\":\"meta.example.com\"}");
        ids.add(hive);
        String hdfs = put("connections", "c-hdfs", "{\"name\":\"c-hdfs\",\"type\":\"hdfs\",\"host\":\"namenode.example.com\"}");
        ids.add(hdfs);
        ids.add(put("connections", "c-s3", "{\"name\":\"c-s3\",\"type\":\"s3\",\"bucket_id\":\"" + this.bucket + "\"}"));

        Map<String, String> jobs = new LinkedHashMap<>();
        jobs.put("bash", "\"type\":\"bash\",\"lines\":[\"echo " + api + "\",\"echo @{job:not-a-reference}\"]");
        jobs.put("python", "\"type\":\"python\",\"module\":\"main\",\"env\":{\"API\":\"" + api + "\",\"EMPTY\":\"\"}");
        jobs.put("spark", "\"type\":\"spark\",\"main_class_name\":\"a.Main\",\"main_library\":" + git("main", "ci", MARKER)
                + ",\"py_files\":[" + git("lib", "ci", MARKER) + "]");
        jobs.put("docker", "\"type\":\"docker\",\"docker_image\":\"registry.example.com/alpine:3\"");
        jobs.put("sas", "\"type\":\"sas\",\"lines\":[\"data a; run;\"]");
        jobs.put("apachesqoop", "\"type\":\"apachesqoop\",\"command\":\"list-databases --connect jdbc:postgresql://db.example.com/a\"");
        jobs.put("lowcode", "\"type\":\"lowcode\",\"mode\":\"pyspark\"");
        jobs.put("notebook", "\"type\":\"notebook\",\"source\":\"{\\\"cells\\\":[],\\\"metadata\\\":{},\\\"nbformat\\\":4,\\\"nbformat_minor\\\":5}\"");
        for (String type : List.of("akka-data-pipeline", "spring-batch", "spring-cloud-data-flow", "apachehadoop", "apachemapreduce", "beam", "pulsar")) {
            jobs.put(type, "\"type\":\"" + type + "\",\"main_library\":{\"type\":\"file\",\"key\":\"app.jar\"},\"main_class_name\":\"a.Main\"");
        }
        jobs.put("hive", "\"type\":\"hive\",\"lines\":[\"select 1\"]");
        for (String type : List.of("dlt", "dbmate")) {
            jobs.put(type, "\"type\":\"" + type + "\",\"repository\":{\"type\":\"git\",\"url\":\"https://git.example.com/a/b.git\",\"password\":\"" + MARKER + "\"}"
                    + (type.equals("dlt") ? ",\"module\":\"pipeline\"" : ",\"env\":{\"DATABASE_URL\":\"postgres://db.example.com/a\"}"));
        }
        jobs.put("hdfs-copy", "\"type\":\"hdfs-copy\",\"hdfs_connection_id\":\"" + hdfs + "\",\"sources\":[\"/data/a\"],\"target\":\"s3a://" + this.bucketName + "/copied\"");
        jobs.put("hadoop-assess", "\"type\":\"hadoop-assess\",\"hdfs_connection_id\":\"" + hdfs + "\"");
        jobs.put("iceberg-migration", "\"type\":\"iceberg-migration\",\"metastore_connection_id\":\"" + hive + "\",\"tables\":[\"a.b\"]");
        jobs.put("compare", "\"type\":\"compare\",\"left\":\"graal:a.b\",\"right\":\"graal:a.c\"");
        for (String type : List.of("flink", "dbt", "ray", "dask", "pytorch", "tensorflow", "xgboost", "mxnet", "airflow", "database-migration", "knime",
                "kafka-mirror")) {
            jobs.put(type, "\"type\":\"" + type + "\"");
        }
        Map<String, String> written = new LinkedHashMap<>();
        List<String> refused = new ArrayList<>();
        for (Map.Entry<String, String> entry : jobs.entrySet()) {
            String name = "j-" + entry.getKey();
            EntityExchangeResult<byte[]> r = call(HttpMethod.PUT, "/projects/" + this.source + "/apply/jobs/" + name, "admin",
                    MediaType.APPLICATION_JSON, "{\"name\":\"" + name + "\",\"identity_id\":\"" + this.identity
                            + "\",\"options\":{\"instance_type\":\"" + this.instanceType + "\"," + entry.getValue() + "}}");
            if (r.getStatus().value() < 300) {
                written.put(entry.getKey(), body(r).get("id").asString());
            } else {
                refused.add(entry.getKey() + ": " + text(r));
            }
        }
        System.out.println("ProjectExportImportContextTest: job types written " + written.keySet() + "; refused " + refused);
        // Not "sql" (a managed warehouse) nor "kafka-mirror" (two streams): neither can be made without a cluster.
        assertThat(written).containsKeys("bash", "python", "spark", "docker", "sas", "lowcode", "notebook", "hive", "hdfs-copy",
                "iceberg-migration", "flink", "dbt", "airflow");
        ids.addAll(written.values());
        String bash = written.get("bash");

        String workflow = put("workflows", "w-main", "{\"name\":\"w-main\",\"identity_id\":\"" + this.identity + "\","
                + "\"schedule\":{\"type\":\"cron\",\"expression\":\"0 0 4 * * *\",\"infrastructure_id\":\"" + this.infrastructure + "\"},\"parameters\":{\"first\":\"" + bash + "\"},\"tasks\":["
                + "{\"type\":\"job\",\"name\":\"a\",\"ref\":\"" + bash + "\"},"
                + "{\"type\":\"job\",\"name\":\"b\",\"ref\":\"" + written.get("python") + "\",\"depends\":[\"a\"],\"for_each\":\"[1,2]\",\"max_parallel\":2},"
                + "{\"type\":\"http\",\"name\":\"c\",\"connection_id\":\"" + api + "\",\"path\":\"/done\",\"method\":\"POST\",\"depends\":[\"b\"]}]}");
        ids.add(workflow);
        ids.add(put("workflows", "w-parent", "{\"name\":\"w-parent\",\"identity_id\":\"" + this.identity + "\",\"tasks\":["
                + "{\"type\":\"workflow\",\"name\":\"child\",\"ref\":\"" + workflow + "\"}]}"));

        ids.add(put("triggers", "t-after", "{\"name\":\"t-after\",\"type\":\"run_completed\",\"target_kind\":\"workflow\",\"target_id\":\"" + workflow
                + "\",\"source_kind\":\"job\",\"source_id\":\"" + bash + "\",\"infrastructure_id\":\"" + this.infrastructure + "\"}"));
        ids.add(put("triggers", "t-object", "{\"name\":\"t-object\",\"type\":\"object_created\",\"target_kind\":\"job\",\"target_id\":\"" + bash
                + "\",\"source_kind\":\"bucket\",\"source_id\":\"" + this.bucket + "\",\"prefix\":\"in/\",\"infrastructure_id\":\"" + this.infrastructure + "\"}"));
        ids.add(put("triggers", "t-hook", "{\"name\":\"t-hook\",\"type\":\"webhook\",\"target_kind\":\"workflow\",\"target_id\":\"" + workflow
                + "\",\"infrastructure_id\":\"" + this.infrastructure + "\"}"));
        return ids;
    }

    private static String git(String repository, String user, String password) {
        return "{\"type\":\"git\",\"url\":\"https://git.example.com/" + repository + ".git\",\"username\":\"" + user
                + "\",\"password\":\"" + password + "\"}";
    }

    private byte[] export(String project, String user) {
        EntityExchangeResult<byte[]> r = call(HttpMethod.GET, "/projects/" + project + "/export", user, null, null);
        assertThat(r.getStatus().value()).as(text(r)).isEqualTo(200);
        return r.getResponseBody();
    }

    private static Map<String, String> entries(byte[] zip) throws IOException {
        Map<String, String> entries = new TreeMap<>();
        try (ZipInputStream in = new ZipInputStream(new ByteArrayInputStream(zip))) {
            for (ZipEntry entry = in.getNextEntry(); entry != null; entry = in.getNextEntry()) {
                entries.put(entry.getName(), new String(in.readAllBytes(), StandardCharsets.UTF_8));
            }
        }
        return entries;
    }

    private static Map<String, String> definitions(byte[] zip) throws IOException {
        Map<String, String> entries = entries(zip);
        entries.remove(MANIFEST);
        entries.remove("README.txt");
        return entries;
    }

    private static byte[] zip(Map<String, String> entries) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(out)) {
            for (Map.Entry<String, String> entry : entries.entrySet()) {
                zip.putNextEntry(new ZipEntry(entry.getKey()));
                zip.write(entry.getValue().getBytes(StandardCharsets.UTF_8));
                zip.closeEntry();
            }
        }
        return out.toByteArray();
    }

    private EntityExchangeResult<byte[]> importInto(String project, String user, String query, byte[] archive) {
        return call(HttpMethod.POST, "/projects/" + project + "/imports/project" + query, user,
                MediaType.parseMediaType("application/zip"), archive);
    }

    private JsonNode plan(String project, byte[] archive) {
        EntityExchangeResult<byte[]> r = importInto(project, "admin", "?start_schedules=true", archive);
        assertThat(r.getStatus().value()).as(text(r)).isEqualTo(200);
        return body(r);
    }

    private static List<String> actions(JsonNode plan) {
        List<String> actions = new ArrayList<>();
        plan.get("changes").forEach(c -> actions.add(c.get("kind").asString() + " " + c.get("name").asString() + " " + c.get("action").asString()
                + (c.has("fields") ? " " + c.get("fields") : "")));
        return actions;
    }

    private String count(String table, String project) {
        return FullContext.queryString("select count(*)::text from s_system." + table + " where project_id = '" + project + "'");
    }

    @Test
    @DisplayName("after an apply, a plan says UNCHANGED for every item and the export of the target gives the same files")
    void whatLeavesComesBack() throws IOException {
        define();
        byte[] archive = export(this.source, "admin");
        assertThat(export(this.source, "admin")).as("two exports of the same project, byte for byte").isEqualTo(archive);
        Map<String, String> definitions = definitions(archive);
        assertThat(definitions.keySet()).contains("connections/c-http.json", "jobs/j-bash.json", "workflows/w-main.json",
                "triggers/t-after.json", "triggers/t-object.json", "triggers/t-hook.json");

        JsonNode itself = plan(this.source, archive);
        assertThat(actions(itself)).as("a plan against the project itself").allMatch(a -> a.endsWith(" unchanged"));

        JsonNode early = plan(this.target, archive);
        assertThat(early.get("applicable").asBoolean()).as("the secrets of the source are bound to it").isFalse();
        assertThat(early.get("missing").toString()).contains("@{secret:");
        giveTheSecretsAgain();
        JsonNode plan = plan(this.target, archive);
        assertThat(plan.get("applicable").asBoolean()).as("missing " + plan.path("missing")).isTrue();
        assertThat(actions(plan)).hasSize(definitions.size()).allMatch(a -> a.endsWith(" create"));
        assertThat(count("job", this.target)).as("a dry run writes nothing").isEqualTo("0");

        EntityExchangeResult<byte[]> applied = importInto(this.target, "admin",
                "?dry_run=false&start_schedules=true&expected=" + plan.get("digest").asString(), archive);
        assertThat(applied.getStatus().value()).as(text(applied)).isEqualTo(200);
        assertThat(body(applied).get("complete").asBoolean()).as(text(applied)).isTrue();

        JsonNode again = plan(this.target, archive);
        assertThat(actions(again)).hasSize(definitions.size()).allMatch(a -> a.endsWith(" unchanged"));
        assertThat(definitions(export(this.target, "admin"))).isEqualTo(definitions);
        // Lost on both sides, a field would not be seen above: the scope of a job is the platform's, not that one.
        assertThat(FullContext.queryString("select scope from s_system.data_connection where name = 'c-oauth' and project_id = '"
                + this.target + "'")).isEqualTo("orders.read orders.write");
    }

    @Test
    @DisplayName("no identifier of the installation and no secret value is in the archive")
    void nothingOfTheInstallationLeaves() throws IOException {
        List<String> ids = define();
        // The other places a typed secret has: a library of a job or of a task, and a webhook of a notification.
        String libraries = "\"libraries\":[{\"type\":\"git\",\"url\":\"https://git.example.com/a/lib.git\",\"password\":\"" + MARKER + "\"}]";
        String notifications = "\"notifications\":{\"on_failure\":[{\"type\":\"webhook\",\"url\":\"https://hooks.example.com/x\","
                + "\"headers\":{\"X-Api-Key\":\"" + MARKER + "\"},\"secret\":\"" + MARKER + "\"},"
                + "{\"type\":\"eventhub\",\"connection_string\":\"" + MARKER + "\",\"data\":\"x\"}]}";
        ids.add(post("{\"name\":\"with-secrets\"," + libraries + "," + notifications + ","
                + options("\"type\":\"bash\",\"lines\":[\"true\"]")));
        ids.add(put("workflows", "w-secrets", "{\"name\":\"w-secrets\",\"identity_id\":\"" + this.identity + "\"," + notifications
                + ",\"tasks\":[{\"type\":\"job\",\"name\":\"a\",\"ref\":\"" + ids.get(ids.size() - 1) + "\"," + notifications + "}]}"));
        String text = String.join("\n", entries(export(this.source, "admin")).values());
        assertThat(text).contains("@{connection:c-http}", "@{job:j-bash}", "@{bucket:" + this.bucketName + "}");
        for (String leak : List.of(MARKER, this.tenant + "-admin", this.identity, this.infrastructure, this.source)) {
            int at = text.indexOf(leak);
            assertThat(at).as("%s in: %s", leak, at < 0 ? "" : text.substring(Math.max(0, at - 200), Math.min(text.length(), at + 80))).isNegative();
        }
        for (String id : ids) {
            assertThat(text).doesNotContain(id);
        }
    }

    @Test
    @DisplayName("no right, no export; the right to write is checked before the body; another organization finds no project")
    void rights() throws IOException {
        define();
        assertThat(call(HttpMethod.GET, "/projects/" + this.source + "/export", "nobody", null, null).getStatus().value()).isEqualTo(403);
        assertThat(call(HttpMethod.GET, "/projects/" + this.source + "/export?summary=true", "nobody", null, null).getStatus().value()).isEqualTo(403);
        byte[] garbage = "not a zip".getBytes(StandardCharsets.UTF_8);
        for (String user : List.of("reader", "nobody")) {
            for (String query : List.of("", "?dry_run=false&expected=x", "?dry_run=false")) {
                EntityExchangeResult<byte[]> r = importInto(this.target, user, query, garbage);
                assertThat(r.getStatus().value()).as(user + query + " " + text(r)).isEqualTo(403);
            }
        }
        assertThat(importInto(this.target, "admin", "", garbage).getStatus().value()).isEqualTo(400);
        assertThat(importInto(this.target, "admin", "?dry_run=false", export(this.source, "admin")).getStatus().value())
                .as("a write names the plan").isEqualTo(400);
        for (String suffix : List.of("/export", "/imports/project")) {
            var spec = this.client.method(suffix.equals("/export") ? HttpMethod.GET : HttpMethod.POST)
                    .uri("/api/v1/projects/" + this.source + suffix)
                    .header("Authorization", "Bearer " + FullContext.userToken(FullContext.REALM_B, "sub-b"))
                    .header("X-Tenant", FullContext.TENANT_B);
            assertThat(spec.exchange().expectBody().returnResult().getStatus().value()).as(suffix).isEqualTo(404);
        }
        // A reader of the project exports it; what he may not name stays unreadable, and no identifier leaves.
        byte[] read = export(this.source, "reader");
        String content = String.join("\n", entries(read).values());
        assertThat(content).doesNotContain(MARKER, this.identity, this.infrastructure, this.tenant + "-admin");
        assertThat(content).as("the bucket, which a project reader may not name").contains("@{?bucket:1}")
                .doesNotContain(this.bucketName + "}", this.bucket);

        // A role that reads the project and no workflow of it: the workflows are left out, and counted.
        String role = this.tenant + "-role";
        FullContext.sql("insert into s_iam.role(id, type, name, description, created, updated, metadata) values ('" + role
                        + "', 'custom', 'px " + this.suffix + "', 'adr 0137', now(), now(), '{}')",
                "insert into s_iam.permission(id, role_id, permission) values ('" + role + "-p', '" + role + "', '/project/read')",
                "update s_iam.role_assignment set role_id = '" + role + "' where id = '" + this.source + "-ra'");
        try {
            Map<String, String> narrow = entries(export(this.source, "reader"));
            assertThat(narrow.keySet()).anyMatch(path -> path.startsWith("jobs/")).noneMatch(path -> path.startsWith("workflows/"));
            assertThat(this.json.readTree(narrow.get(MANIFEST)).path("left_out").path("workflow_not_readable").asInt()).isEqualTo(2);
        } finally {
            FullContext.sql("delete from s_iam.role_assignment where id = '" + this.source + "-ra'",
                    "delete from s_iam.permission where role_id = '" + role + "'", "delete from s_iam.role where id = '" + role + "'");
        }
    }

    @Test
    @DisplayName("a copy does not run twice by surprise: time schedules and new file triggers are held back unless asked")
    void schedulesAreHeldBack() throws IOException {
        define();
        byte[] archive = export(this.source, "admin");
        giveTheSecretsAgain();
        EntityExchangeResult<byte[]> r = importInto(this.target, "admin", "", archive);
        assertThat(r.getStatus().value()).as(text(r)).isEqualTo(200);
        JsonNode plan = body(r);
        List<String> held = new ArrayList<>();
        plan.get("changes").forEach(c -> {
            if (c.get("schedule_held_back").asBoolean()) {
                held.add(c.get("name").asString());
            }
        });
        assertThat(held).contains("w-main", "t-object").doesNotContain("t-after", "t-hook", "j-bash");
        r = importInto(this.target, "admin", "?dry_run=false&expected=" + plan.get("digest").asString(), archive);
        assertThat(body(r).get("complete").asBoolean()).as(text(r)).isTrue();
        String mine = " and project_id = '" + this.target + "'";
        assertThat(FullContext.queryString("select schedule::text from s_system.workflow where name = 'w-main'" + mine)).contains("once");
        assertThat(FullContext.queryString("select enabled::text from s_system.run_trigger where name = 't-object'" + mine)).isEqualTo("false");
        assertThat(FullContext.queryString("select enabled::text from s_system.run_trigger where name = 't-hook'" + mine)).isEqualTo("true");
        // Importing the same archive again changes nothing, and does not switch on what was held back.
        r = importInto(this.target, "admin", "", archive);
        assertThat(actions(body(r))).allMatch(a -> a.endsWith(" unchanged"));
    }

    @Test
    @DisplayName("a plan that is no longer true is not written; something missing writes nothing; a hostile object is refused")
    void nothingUnread() throws IOException {
        define();
        Map<String, String> files = entries(export(this.source, "admin"));
        giveTheSecretsAgain();
        byte[] archive = zip(files);
        JsonNode plan = plan(this.target, archive);
        String digest = plan.get("digest").asString();

        Map<String, String> other = new TreeMap<>(files);
        other.put("jobs/j-bash.json", files.get("jobs/j-bash.json").replace("echo ", "printf "));
        EntityExchangeResult<byte[]> r = importInto(this.target, "admin", "?dry_run=false&start_schedules=true&expected=" + digest, zip(other));
        assertThat(r.getStatus().value()).as(text(r)).isEqualTo(409);
        assertThat(body(r).get("code").asString()).isEqualTo("PROJECT_IMPORT_CHANGED");

        Map<String, String> incomplete = new TreeMap<>(files);
        incomplete.remove("connections/c-http.json");
        JsonNode withHole = plan(this.target, zip(incomplete));
        assertThat(withHole.get("applicable").asBoolean()).isFalse();
        assertThat(withHole.get("missing").toString()).contains("@{connection:c-http}");
        r = importInto(this.target, "admin", "?dry_run=false&start_schedules=true&expected=" + withHole.get("digest").asString(), zip(incomplete));
        assertThat(r.getStatus().value()).as(text(r)).isEqualTo(409);
        assertThat(body(r).get("code").asString()).isEqualTo("PROJECT_IMPORT_MISSING");

        String job = files.get("jobs/j-bash.json");
        for (String claim : List.of("\"id\":\"x\"", "\"project_id\":\"" + this.source + "\"", "\"owner\":\"x\"", "\"surprise\":1")) {
            Map<String, String> hostile = new TreeMap<>(files);
            hostile.put("jobs/j-bash.json", job.replaceFirst("\\{", "{" + claim + ","));
            r = importInto(this.target, "admin", "", zip(hostile));
            assertThat(r.getStatus().value()).as(claim + " " + text(r)).isEqualTo(400);
        }
        Map<String, String> managed = new TreeMap<>(files);
        managed.put("connections/c-http.json", files.get("connections/c-http.json").replaceFirst("\\{", "{\"managed\":true,"));
        assertThat(importInto(this.target, "admin", "", zip(managed)).getStatus().value()).isEqualTo(400);

        for (String table : List.of("job", "workflow", "data_connection", "run_trigger")) {
            assertThat(count(table, this.target)).as(table).isEqualTo("0");
        }
    }

    private String post(String body) {
        EntityExchangeResult<byte[]> r = call(HttpMethod.POST, "/projects/" + this.source + "/jobs", "admin",
                MediaType.parseMediaType("application/vnd.graal.systems.v1.job+json"), body);
        assertThat(r.getStatus().value()).as(text(r)).isIn(200, 201);
        return body(r).get("id").asString();
    }

    private String options(String options) {
        return "\"identity_id\":\"" + this.identity + "\",\"options\":{\"instance_type\":\"" + this.instanceType + "\"," + options + "}}";
    }

    @Test
    @DisplayName("only the two top fields of an object are its name and type: deeper ones are content like the rest")
    void nestedNameAndType() throws IOException {
        String content = "{\"name\":\"" + this.bucket + "\",\"type\":\"x @{y} z\",\"" + this.bucket + "\":\"@{a:b}\"}";
        post("{\"name\":\"env-job\"," + options("\"type\":\"bash\",\"lines\":[\"true\"],\"env\":" + content));
        post("{\"name\":\"low-job\"," + options("\"type\":\"lowcode\",\"mode\":\"pyspark\",\"definition\":" + content));
        post("{\"name\":\"@{a:b} @{\"," + options("\"type\":\"bash\",\"lines\":[\"true\"]"));
        byte[] archive = export(this.source, "admin");
        Map<String, String> definitions = definitions(archive);
        assertThat(definitions.get("jobs/env-job.json")).contains("\"@{bucket:" + this.bucketName + "}\"", "x @@{y} z", "@@{a:b}")
                .doesNotContain(this.bucket);
        assertThat(actions(plan(this.source, archive))).allMatch(a -> a.endsWith(" unchanged"));

        JsonNode plan = plan(this.target, archive);
        assertThat(plan.get("applicable").asBoolean()).as("missing " + plan.path("missing")).isTrue();
        assertThat(plan.toString()).doesNotContain("bd1e");
        EntityExchangeResult<byte[]> applied = importInto(this.target, "admin",
                "?dry_run=false&start_schedules=true&expected=" + plan.get("digest").asString(), archive);
        assertThat(body(applied).get("complete").asBoolean()).as(text(applied)).isTrue();
        String env = FullContext.queryString("select options::text from s_system.job where name = 'env-job' and project_id = '" + this.target + "'");
        assertThat(env).contains(this.bucket, "x @{y} z", "@{a:b}").doesNotContain("bd1e", "@@");
        assertThat(actions(plan(this.target, archive))).allMatch(a -> a.endsWith(" unchanged"));
        assertThat(definitions(export(this.target, "admin"))).isEqualTo(definitions);
    }

    @Test
    @DisplayName("a docker job written long ago with a registry credential can still be updated by an import")
    void oldDockerCredential() throws IOException {
        String id = post("{\"name\":\"old-docker\"," + options("\"type\":\"docker\",\"docker_image\":\"registry.example.com/alpine:3\""));
        FullContext.sql("update s_system.job set options = (options::jsonb || '{\"credentials\":\"" + MARKER + "\"}')::text where id = '" + id + "'");
        assertThat(FullContext.queryString("select options::text from s_system.job where id = '" + id + "'")).contains(MARKER);
        Map<String, String> files = entries(export(this.source, "admin"));
        assertThat(files.get("jobs/old-docker.json")).doesNotContain(MARKER);
        files.put("jobs/old-docker.json", files.get("jobs/old-docker.json").replace("alpine:3", "alpine:4"));
        JsonNode plan = plan(this.source, zip(files));
        EntityExchangeResult<byte[]> applied = importInto(this.source, "admin",
                "?dry_run=false&start_schedules=true&expected=" + plan.get("digest").asString(), zip(files));
        assertThat(applied.getStatus().value()).as(text(applied)).isEqualTo(200);
        assertThat(body(applied).get("complete").asBoolean()).as(text(applied)).isTrue();
    }

    @Test
    @DisplayName("an update keeps the git passwords of the target, for the same address only: that of the same user, or the one there is")
    void gitPasswords() throws IOException {
        String id = post("{\"name\":\"spark\"," + options("\"type\":\"spark\",\"main_class_name\":\"a.Main\",\"main_library\":"
                + git("main", "ci", "xxxx-main") + ",\"py_files\":[" + git("lib", "ci", "xxxx-lib-ci") + "," + git("lib", "cd", "xxxx-lib-cd")
                + "," + git("gone", "ci", "xxxx-gone") + "]"));
        Map<String, String> files = entries(export(this.source, "admin"));
        String job = files.get("jobs/spark.json");
        assertThat(job).contains("main.git", "lib.git", "gone.git").doesNotContain("xxxx");
        JsonNode changed = this.json.readTree(job.replace("a.Main", "b.Main").replace("gone.git", "elsewhere.git"));
        changed.findParents("url").stream().filter(repository -> repository.get("url").asString().endsWith("/main.git"))
                .forEach(repository -> ((ObjectNode) repository).put("username", "robot"));
        files.put("jobs/spark.json", changed.toString());
        JsonNode plan = plan(this.source, zip(files));
        assertThat(actions(plan)).singleElement().asString().startsWith("job spark update");
        EntityExchangeResult<byte[]> applied = importInto(this.source, "admin",
                "?dry_run=false&start_schedules=true&expected=" + plan.get("digest").asString(), zip(files));
        assertThat(body(applied).get("complete").asBoolean()).as(text(applied)).isTrue();

        List<String> kept = new ArrayList<>();
        JsonNode options = this.json.readTree(FullContext.queryString("select options::text from s_system.job where id = '" + id + "'"));
        assertThat(options.toString()).contains("b.Main");
        options.findParents("url").forEach(repository -> kept.add(repository.get("url").asString().replace("https://git.example.com/", "")
                + " " + repository.get("username").asString() + " " + repository.path("password").asString("none")));
        assertThat(kept).containsExactlyInAnyOrder("main.git robot xxxx-main", "lib.git ci xxxx-lib-ci", "lib.git cd xxxx-lib-cd",
                "elsewhere.git ci none");
        // Written in a bundle, it is refused: nobody would know that it left with the file.
        files.put("jobs/spark.json", job.replaceFirst("\"username\"", "\"password\":\"xxxx\",\"username\""));
        EntityExchangeResult<byte[]> refused = importInto(this.source, "admin", "", zip(files));
        assertThat(refused.getStatus().value()).isEqualTo(400);
        assertThat(text(refused)).contains("carries no secret value");
    }

    @Test
    @DisplayName("a definition that cites nearly as many names as an archive may costs its length to plan, not its square")
    void manyReferences() throws IOException {
        post("{\"name\":\"cites\"," + options("\"type\":\"bash\",\"lines\":[\"here\"]"));
        Map<String, String> files = entries(export(this.source, "admin"));
        StringBuilder line = new StringBuilder();
        for (int i = 0; i < 99_000; i++) {
            line.append("@{job:").append(i).append('}');
        }
        files.put("jobs/cites.json", files.get("jobs/cites.json").replace("here", line));
        long start = System.nanoTime();
        JsonNode plan = plan(this.target, zip(files));
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(60));
        assertThat(plan.get("applicable").asBoolean()).isFalse();
        assertThat(plan.get("missing")).hasSize(99_000);
    }

    @Test
    @DisplayName("a caller who disconnects stops the import where it is, and the next plan shows what remains")
    void disconnect() throws Exception {
        for (String name : List.of("c-1", "c-2", "c-3")) {
            put("connections", name, "{\"name\":\"" + name + "\",\"type\":\"http\",\"base_url\":\"https://api.example.com\",\"auth_type\":\"none\"}");
        }
        byte[] archive = export(this.source, "admin");
        String digest = plan(this.target, archive).get("digest").asString();

        Object bean = AopTestUtils.getUltimateTargetObject(this.bundles);
        Object real = ReflectionTestUtils.getField(bean, "apply");
        AtomicInteger writes = new AtomicInteger();
        CountDownLatch cancelled = new CountDownLatch(1);
        // The second write never ends: the caller gives up while it is in flight.
        ReflectionTestUtils.setField(bean, "apply", Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[]{ApplyManagerInputPort.class}, (proxy, method, args) ->
                        "applyConnection".equals(method.getName()) && writes.incrementAndGet() == 2
                                ? Mono.never().doOnCancel(cancelled::countDown)
                                : method.invoke(real, args)));
        try {
            var impatient = this.client.mutate().responseTimeout(Duration.ofSeconds(20)).build();
            assertThatThrownBy(() -> impatient.post()
                    .uri("/api/v1/projects/" + this.target + "/imports/project?dry_run=false&start_schedules=true&expected=" + digest)
                    .header("Authorization", "Bearer " + token("admin")).header("X-Tenant", this.tenant)
                    .contentType(MediaType.parseMediaType("application/zip")).bodyValue(archive)
                    .exchange().expectBody().returnResult())
                    .hasMessageContaining("Timeout");
            assertThat(cancelled.await(30, TimeUnit.SECONDS)).as("the write in flight is cancelled").isTrue();
        } finally {
            ReflectionTestUtils.setField(bean, "apply", real);
        }
        assertThat(writes).hasValue(2);
        assertThat(count("data_connection", this.target)).isEqualTo("1");
        assertThat(actions(plan(this.target, archive))).filteredOn(a -> a.endsWith(" create")).hasSize(2);
    }
}

