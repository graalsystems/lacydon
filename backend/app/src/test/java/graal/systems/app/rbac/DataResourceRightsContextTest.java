package graal.systems.app.rbac;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.app.context.FullContext;
import graal.systems.app.context.FullContextTest;
import graal.systems.core.FirewallRule;
import graal.systems.core.Secret;
import graal.systems.core.Tenant;
import graal.systems.system.PagedLogs;
import graal.systems.system.Stream;
import graal.systems.system.adapter.StreamSchedulerAdapter;
import graal.systems.system.domain.StreamManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.util.AopTestUtils;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.reactive.server.EntityExchangeResult;
import reactor.core.publisher.Mono;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The permission model of instantiable data resources (ADR 0096), in the REAL context, with the
 * catalog seeded by Liquibase ({@code iam-updates-1.9-ressources-donnees}) and in an ORDINARY tenant
 * ({@code c7-tenant-a}, realm {@code c7-realm-a}): none of these tokens is a platform
 * administrator, a refusal proven here is one.
 *
 * <p>Proven: the Data Engineer instantiates and declares streams, warehouses, buckets and layers (201),
 * becomes their owner, without reading those of others; the Tenant Privileged (claire on dev) creates a
 * stream; the Tenant Member creates nothing (403, nothing written); a Project Owner declares an EXTERNAL
 * resource attached to THEIR project but neither a managed resource, nor a resource outside a project, nor in
 * another's project; attaching requires {@code /project/edit}; creating a bucket no longer asks for {@code
 * /bucket/edit}, and the migration set {@code /bucket/create} on the roles that carried {@code
 * /bucket/edit}.</p>
 */
class DataResourceRightsContextTest extends FullContextTest {

    static final String TENANT_A = FullContext.TENANT_A;
    static final String PROJECT = "rd-project";
    static final String OTHER_PROJECT = "rd-project-other";
    static final String STREAM_ALICE = "rd-stream-alice";
    static final String IDENTITY = FullContext.IDENTITY_A;
    static final String PROJECT_LABEL = "graal.systems/project";
    static final JsonMapper JSON = JsonMapper.builder().build();

    StreamManager streams;
    Object realScheduler;

    @BeforeEach
    void seed() {
        FullContext.seedTwoTenants();
        FullContext.sql(
                "insert into s_iam.\"user\"(id, tenant_id, remote_user_id, username, password, email, locked, created, updated) values "
                        + "('rd-eng', '" + TENANT_A + "', 'sub-rd-eng', 'rd-eng', '***************', 'rd-eng@graal.test', false, now(), now()), "
                        + "('rd-priv', '" + TENANT_A + "', 'sub-rd-priv', 'rd-priv', '***************', 'rd-priv@graal.test', false, now(), now()), "
                        + "('rd-mem', '" + TENANT_A + "', 'sub-rd-mem', 'rd-mem', '***************', 'rd-mem@graal.test', false, now(), now()), "
                        + "('rd-pown', '" + TENANT_A + "', 'sub-rd-pown', 'rd-pown', '***************', 'rd-pown@graal.test', false, now(), now()) "
                        + "on conflict do nothing",
                "insert into s_system.project(id, tenant_id, name, description, scope, created, updated, locked, favorite, badge, owner) values "
                        + "('" + PROJECT + "', '" + TENANT_A + "', 'rd-project', 'rd', 'user', now(), now(), false, false, '#0a0a0a', 'rd-pown'), "
                        + "('" + OTHER_PROJECT + "', '" + TENANT_A + "', 'rd-project-other', 'rd', 'user', now(), now(), false, false, '#0a0a0a', 'c7-user-a') "
                        + "on conflict do nothing",
                // Data Engineer, Tenant Privileged, Tenant Member on the tenant; rd-pown is Tenant Member AND
                // Project Owner of rd-project (nothing on rd-project-other).
                "insert into s_iam.role_assignment(id, tenant_id, role_id, principal_id, principal_type, resource_id, resource_type, created, updated) values "
                        + "('rd-ra-eng', '" + TENANT_A + "', '0000-0000-0000-0052', 'rd-eng', 'user', '" + TENANT_A + "', 'tenant', now(), now()), "
                        + "('rd-ra-priv', '" + TENANT_A + "', '0000-0000-0000-0002', 'rd-priv', 'user', '" + TENANT_A + "', 'tenant', now(), now()), "
                        + "('rd-ra-mem', '" + TENANT_A + "', '0000-0000-0000-0003', 'rd-mem', 'user', '" + TENANT_A + "', 'tenant', now(), now()), "
                        + "('rd-ra-pown-t', '" + TENANT_A + "', '0000-0000-0000-0003', 'rd-pown', 'user', '" + TENANT_A + "', 'tenant', now(), now()), "
                        + "('rd-ra-pown-p', '" + TENANT_A + "', '0000-0000-0000-0004', 'rd-pown', 'user', '" + PROJECT + "', 'project', now(), now()), "
                        // A stream carries an identity (NOT NULL column) that one must be able to USE (IdentityUse):
                        // Identity User on the tenant identity, so that the refusals below are those of
                        // /stream/create and not those of /identity/use. The Tenant Privileged has /identity/*.
                        + "('rd-ra-eng-id', '" + TENANT_A + "', '0000-0000-0000-0051', 'rd-eng', 'user', '" + IDENTITY + "', 'identity', now(), now()), "
                        + "('rd-ra-mem-id', '" + TENANT_A + "', '0000-0000-0000-0051', 'rd-mem', 'user', '" + IDENTITY + "', 'identity', now(), now()), "
                        + "('rd-ra-pown-id', '" + TENANT_A + "', '0000-0000-0000-0051', 'rd-pown', 'user', '" + IDENTITY + "', 'identity', now(), now()) "
                        + "on conflict do nothing",
                // A colleague's stream (alice, Tenant Administrator): nobody else reads it.
                "insert into s_system.stream(id, tenant_id, created, name, description, owner, type, version, updated, metadata, labels, identity_id) values "
                        + "('" + STREAM_ALICE + "', '" + TENANT_A + "', now(), 'rd-alice', 'rd', 'c7-user-a', 'external', 'unknown', now(), '{}', '{}', '" + IDENTITY + "') "
                        + "on conflict do nothing",
                // High caps: the context is shared.
                "insert into s_system.quota(id, tenant_id, key, level, scope, name, description, sku, \"limit\") values "
                        + "('rd-streams', '" + TENANT_A + "', 'streams.max', 'tenant', 'tenant', 'Streams', 'rd', null, 100000), "
                        + "('rd-dw', '" + TENANT_A + "', 'datawarehouses.max', 'tenant', 'tenant', 'Datawarehouses', 'rd', null, 100000), "
                        + "('rd-buckets', '" + TENANT_A + "', 'buckets.max', 'tenant', 'tenant', 'Buckets', 'rd', null, 100000), "
                        + "('rd-secrets', '" + TENANT_A + "', 'secrets.max', 'tenant', 'tenant', 'Secrets', 'rd', null, 100000) "
                        + "on conflict do nothing");

        // A MANAGED stream without a cluster: the scheduler is replaced for the duration of the test.
        this.streams = AopTestUtils.getUltimateTargetObject(this.context.getBean(StreamManager.class));
        this.realScheduler = ReflectionTestUtils.getField(this.streams, "streamSchedulerAdapter");
        ReflectionTestUtils.setField(this.streams, "streamSchedulerAdapter", new StreamSchedulerAdapter() {
            /** The real one sets the engine version of the image; the repository requires it. */
            @Override
            public Mono<Void> prepare(Tenant tenant, Stream stream) {
                stream.setVersion("4.3.1");
                return Mono.empty();
            }

            @Override
            public Mono<Stream> create(Tenant tenant, Stream stream, Secret adminPassword, List<FirewallRule> rules) {
                return Mono.just(stream);
            }

            @Override
            public Mono<Void> start(Tenant tenant, Stream stream) {
                return Mono.empty();
            }

            @Override
            public Mono<Void> stop(Tenant tenant, Stream stream) {
                return Mono.empty();
            }

            @Override
            public Mono<Void> delete(Tenant tenant, Stream stream) {
                return Mono.empty();
            }

            @Override
            public Mono<PagedLogs> getLogs(Tenant tenant, Stream stream, String cursor) {
                return Mono.empty();
            }

            @Override
            public Mono<String> findStatus(Tenant tenant, Stream stream) {
                return Mono.just("running");
            }

            @Override
            public Mono<Void> update(Tenant tenant, Stream stream) {
                return Mono.empty();
            }
        });
    }

    @AfterEach
    void restore() {
        ReflectionTestUtils.setField(this.streams, "streamSchedulerAdapter", this.realScheduler);
        FullContext.sql(
                "delete from s_iam.role_assignment where resource_type in ('stream', 'datawarehouse', 'bucket', 'catalog') and principal_id like 'rd-%'",
                // The companion secrets carry the name of their resource ("… stream rd-eng-flux").
                "delete from s_system.secret where tenant_id = '" + TENANT_A + "' and name like '% rd-%'",
                "delete from s_system.stream where name like 'rd-%' and id <> '" + STREAM_ALICE + "'",
                "delete from s_system.datawarehouse where name like 'rd-%'",
                "delete from s_system.bucket where name like 'rd-%'",
                "delete from s_meta.layer where technical_name like 'rd_%'");
    }

    // --- requests ------------------------------------------------------------------------------

    private static String token(String subject) {
        return FullContext.userToken(FullContext.REALM_A, subject);
    }

    private EntityExchangeResult<String> post(String subject, String path, String resource, String body) {
        MediaType media = MediaType.parseMediaType("application/vnd.graal.systems.v1." + resource + "+json");
        return this.client.post().uri("/api/v1" + path).accept(media).contentType(media)
                .header("Authorization", "Bearer " + token(subject)).header("X-Tenant", TENANT_A)
                .bodyValue(body)
                .exchange().expectBody(String.class).returnResult();
    }

    private EntityExchangeResult<String> get(String subject, String path) {
        return this.client.get().uri("/api/v1" + path).accept(MediaType.ALL)
                .header("Authorization", "Bearer " + token(subject)).header("X-Tenant", TENANT_A)
                .exchange().expectBody(String.class).returnResult();
    }

    private static String labels(String project) {
        return project == null ? "" : ",\"labels\":{\"" + PROJECT_LABEL + "\":\"" + project + "\"}";
    }

    private EntityExchangeResult<String> externalStream(String subject, String name, String project) {
        return post(subject, "/streams", "stream", "{\"name\":\"" + name + "\",\"identity_id\":\"" + IDENTITY + "\",\"type\":\"external\",\"username\":\"rd\",\"password\":\"rd-password\""
                + labels(project) + "}");
    }

    @Test
    @DisplayName("ADR 0105, H10: an external Kafka connected with its options (external-kafka) is created and read back normalized; malformed: 400")
    void anExternalKafkaWithOptions() {
        EntityExchangeResult<String> ok = post("sub-rd-eng", "/streams", "stream", "{\"name\":\"rd-eng-kafka-ext\",\"identity_id\":\"" + IDENTITY
                + "\",\"type\":\"external\",\"options\":{\"type\":\"external-kafka\",\"bootstrap_servers\":[\"K1.corp.example:9093\"],"
                + "\"security_protocol\":\"sasl_ssl\",\"sasl_mechanism\":\"SCRAM-SHA-512\"}}");
        assertStatus(ok, 201);
        String read = get("sub-rd-eng", "/streams/" + idOf(ok)).getResponseBody();
        assertThat(read).contains("\"type\":\"external-kafka\"").contains("k1.corp.example:9093").contains("\"security_protocol\":\"SASL_SSL\"");
        assertStatus(post("sub-rd-eng", "/streams", "stream", "{\"name\":\"rd-eng-kafka-bad\",\"identity_id\":\"" + IDENTITY
                + "\",\"type\":\"external\",\"options\":{\"type\":\"external-kafka\",\"bootstrap_servers\":[\"k1\"]}}"), 400);
        assertStatus(post("sub-rd-eng", "/streams", "stream", "{\"name\":\"rd-eng-kafka-mix\",\"identity_id\":\"" + IDENTITY
                + "\",\"type\":\"external\",\"options\":{\"type\":\"kafka\",\"number_brokers\":1}}"), 400);
    }

    private EntityExchangeResult<String> managedStream(String subject, String name, String project) {
        return post(subject, "/streams", "stream", "{\"name\":\"" + name + "\",\"identity_id\":\"" + IDENTITY + "\",\"type\":\"managed\",\"infrastructure_id\":\"rd-infra\","
                + "\"options\":{\"type\":\"kafka\",\"broker_instance_type\":\"Standard_General_G1_v1\",\"number_brokers\":1}"
                + labels(project) + "}");
    }

    private EntityExchangeResult<String> externalWarehouse(String subject, String name, String project) {
        return post(subject, "/datawarehouses", "datawarehouse", "{\"name\":\"" + name + "\",\"identity_id\":\"" + IDENTITY + "\",\"type\":\"external\",\"username\":\"rd\","
                + "\"password\":\"rd-password\",\"options\":{\"type\":\"postgresql\",\"host\":\"pg.rd.test\",\"port\":5432,\"database\":\"rd\"}"
                + labels(project) + "}");
    }

    private EntityExchangeResult<String> s3Bucket(String subject, String name, String project) {
        return post(subject, "/buckets", "bucket", "{\"name\":\"" + name + "\",\"uri\":{\"type\":\"s3\",\"path\":\"s3://" + name + "\","
                + "\"endpoint\":\"https://s3.rd.test\",\"access_key\":\"rd-key\",\"secret_key\":\"rd-secret\"}"
                + labels(project) + "}");
    }

    private EntityExchangeResult<String> layer(String subject, String technicalName) {
        return post(subject, "/layers", "layer", "{\"technical_name\":\"" + technicalName + "\",\"name\":\"" + technicalName + "\",\"description\":\"rd\"}");
    }

    private static String idOf(EntityExchangeResult<String> result) {
        return JSON.readTree(result.getResponseBody()).path("id").asString("");
    }

    private static void assertStatus(EntityExchangeResult<String> result, int status) {
        assertThat(result.getStatus().value()).as("reponse: %s", result.getResponseBody()).isEqualTo(status);
    }

    private static String ownerRole(String type, String id, String principal) {
        return FullContext.queryString("select role_id from s_iam.role_assignment where resource_type = '" + type + "' and resource_id = '"
                + id + "' and principal_type = 'user' and principal_id = '" + principal + "'");
    }

    /** What the console reads to guard its buttons (GET /permissions on the tenant). */
    private List<String> tenantPermissions(String userId) {
        EntityExchangeResult<String> result = get("sub-a", "/permissions?resource_type=tenant&resource_id=" + TENANT_A
                + "&principal_type=user&principal_id=" + userId);
        assertStatus(result, 200);
        List<String> permissions = new ArrayList<>();
        JSON.readTree(result.getResponseBody()).forEach(p -> permissions.add(p.asString()));
        return permissions;
    }

    // --- the cases ---------------------------------------------------------------------------------

    @Test
    @DisplayName("Data Engineer: creates stream (external and managed), warehouse, bucket and layer (201), owns them, without /secret/create; does not read alice's stream")
    void aDataEngineerInstantiatesAndOwns() {
        assertThat(tenantPermissions("rd-eng"))
                .contains("/stream/create", "/datawarehouse/create", "/bucket/create", "/catalog/create")
                .doesNotContain("/secret/create", "/stream/read", "/bucket/edit", "/*");

        EntityExchangeResult<String> stream = externalStream("sub-rd-eng", "rd-eng-flux", null);
        assertStatus(stream, 201);
        String streamId = idOf(stream);
        assertThat(ownerRole("stream", streamId, "rd-eng")).isEqualTo("0000-0000-0000-0026");
        assertStatus(get("sub-rd-eng", "/streams/" + streamId), 200);
        // The password is sealed in a secret created by the platform: no /secret/create required.
        assertThat(FullContext.queryString("select count(*) from s_system.secret where labels like '%" + streamId + "%'")).isEqualTo("1");

        EntityExchangeResult<String> managed = managedStream("sub-rd-eng", "rd-eng-kafka", null);
        assertStatus(managed, 201);
        assertThat(ownerRole("stream", idOf(managed), "rd-eng")).isEqualTo("0000-0000-0000-0026");

        EntityExchangeResult<String> warehouse = externalWarehouse("sub-rd-eng", "rd-eng-pg", null);
        assertStatus(warehouse, 201);
        assertThat(ownerRole("datawarehouse", idOf(warehouse), "rd-eng")).isEqualTo("0000-0000-0000-0038");

        EntityExchangeResult<String> bucket = s3Bucket("sub-rd-eng", "rd-eng-bucket", null);
        assertStatus(bucket, 201);
        assertThat(ownerRole("bucket", idOf(bucket), "rd-eng")).isEqualTo("0000-0000-0000-0020");

        EntityExchangeResult<String> layer = layer("sub-rd-eng", "rd_eng_raw");
        assertStatus(layer, 201);
        assertThat(ownerRole("catalog", idOf(layer), "rd-eng")).isEqualTo("0000-0000-0000-0047");

        // The scope remains per resource: a colleague's stream cannot be read.
        assertStatus(get("sub-rd-eng", "/streams/" + STREAM_ALICE), 403);
    }

    @Test
    @DisplayName("Tenant Privileged (claire on dev): /stream/* and /bucket/* like /datawarehouse/* and /catalog/*; creates a stream and a bucket")
    void aTenantPrivilegedCreatesAStream() {
        assertThat(tenantPermissions("rd-priv")).contains("/stream/*", "/bucket/*", "/datawarehouse/*", "/catalog/*");
        assertStatus(externalStream("sub-rd-priv", "rd-priv-flux", null), 201);
        assertStatus(s3Bucket("sub-rd-priv", "rd-priv-bucket", null), 201);
    }

    @Test
    @DisplayName("Tenant Member: creates neither stream, nor warehouse, nor bucket, nor layer (403, nothing written)")
    void aTenantMemberCreatesNothing() {
        assertThat(tenantPermissions("rd-mem"))
                .doesNotContain("/stream/create", "/datawarehouse/create", "/bucket/create", "/catalog/create", "/bucket/edit", "/*");

        EntityExchangeResult<String> stream = externalStream("sub-rd-mem", "rd-mem-flux", null);
        assertStatus(stream, 403);
        assertThat(stream.getResponseBody()).contains("UNAUTHORIZED");
        assertStatus(externalWarehouse("sub-rd-mem", "rd-mem-pg", null), 403);
        assertStatus(s3Bucket("sub-rd-mem", "rd-mem-bucket", null), 403);
        assertStatus(layer("sub-rd-mem", "rd_mem_raw"), 403);

        assertThat(FullContext.queryString("select count(*) from s_system.stream where name = 'rd-mem-flux'")).isEqualTo("0");
        assertThat(FullContext.queryString("select count(*) from s_system.datawarehouse where name = 'rd-mem-pg'")).isEqualTo("0");
        assertThat(FullContext.queryString("select count(*) from s_system.bucket where name = 'rd-mem-bucket'")).isEqualTo("0");
        assertThat(FullContext.queryString("select count(*) from s_meta.layer where technical_name = 'rd_mem_raw'")).isEqualTo("0");
    }

    @Test
    @DisplayName("Project Owner: declares an EXTERNAL resource attached to their project (201); neither outside a project, nor in another project, nor managed (403)")
    void aProjectOwnerDeclaresExternalResourcesOfItsProject() {
        assertStatus(externalStream("sub-rd-pown", "rd-pown-flux", PROJECT), 201);
        assertStatus(externalWarehouse("sub-rd-pown", "rd-pown-pg", PROJECT), 201);
        EntityExchangeResult<String> bucket = s3Bucket("sub-rd-pown", "rd-pown-bucket", PROJECT);
        assertStatus(bucket, 201);
        assertThat(ownerRole("bucket", idOf(bucket), "rd-pown")).isEqualTo("0000-0000-0000-0020");

        // Without attachment: the permission on the tenant is missing.
        assertStatus(externalStream("sub-rd-pown", "rd-pown-libre", null), 403);
        // Another's project: neither /stream/create nor /project/edit on it.
        assertStatus(externalStream("sub-rd-pown", "rd-pown-elsewhere", OTHER_PROJECT), 403);
        // A MANAGED resource consumes the platform: the permission on the tenant only.
        assertStatus(managedStream("sub-rd-pown", "rd-pown-kafka", PROJECT), 403);
        assertThat(FullContext.queryString("select count(*) from s_system.stream where name in ('rd-pown-libre', 'rd-pown-elsewhere', 'rd-pown-kafka')"))
                .isEqualTo("0");
    }

    @Test
    @DisplayName("attaching requires /project/edit: a Data Engineer does not attach a resource to a project where they have nothing (403)")
    void attachingRequiresProjectEdit() {
        assertStatus(externalStream("sub-rd-eng", "rd-eng-attached", PROJECT), 403);
        assertStatus(externalWarehouse("sub-rd-eng", "rd-eng-pg-attached", PROJECT), 403);
        assertStatus(s3Bucket("sub-rd-eng", "rd-eng-bucket-attached", PROJECT), 403);
        // The Tenant Privileged (/project/*) can.
        assertStatus(externalStream("sub-rd-priv", "rd-priv-attached", PROJECT), 201);
    }

    @Test
    @DisplayName("lossless migration: every role that carried /bucket/edit carries /bucket/create (Bucket Contributor of the seed)")
    void bucketEditRolesKeepTheCreation() {
        assertThat(FullContext.queryString("select count(*) from s_iam.permission where role_id = '0000-0000-0000-0021' and permission = '/bucket/create'"))
                .isEqualTo("1");
        // The DELIVERED roles only: the context is shared, other tests create roles after the migration.
        assertThat(FullContext.queryString("select count(*) from s_iam.permission p join s_iam.role r on r.id = p.role_id "
                + "where r.type = 'internal' and p.permission = '/bucket/edit' and not exists "
                + "(select 1 from s_iam.permission c where c.role_id = p.role_id and c.permission = '/bucket/create')"))
                .isEqualTo("0");
    }
}
