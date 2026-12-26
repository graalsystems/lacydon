// SPDX-License-Identifier: Apache-2.0
package graal.systems.app.context;

import graal.systems.app.testing.CountingMinio;
import graal.systems.system.TriggerEvent;
import graal.systems.system.port.TriggerManagerInputPort;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.reactive.server.EntityExchangeResult;

import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The "file arrived" trigger on a MANAGED bucket, in the whole application: real {@code BucketManager}, real
 * permissions, a real S3 (MinIO). A managed bucket stores neither endpoint nor region; a sensor that read its row
 * from the repository failed every round with a {@code NullPointerException} and started nothing.
 */
@org.testcontainers.junit.jupiter.Testcontainers(disabledWithoutDocker = true)
class FileTriggerOnManagedBucketContextTest extends FullContextTest {

    private static final MediaType BUCKET = MediaType.parseMediaType("application/vnd.graal.systems.v1.bucket+json");
    private static final MediaType WORKFLOW = MediaType.parseMediaType("application/vnd.graal.systems.v1.workflow+json");
    private static final Pattern ID = Pattern.compile("\"id\"\\s*:\\s*\"([^\"]+)\"");

    private static CountingMinio s3;

    private final String suffix = UUID.randomUUID().toString();
    private final String infrastructure = "ft-infra-" + this.suffix;
    private String workflowId;
    private final String name = "ft-" + this.suffix;
    private String bucketId;
    private String triggerId;

    @BeforeEach
    void seed() {
        if (s3 == null) {
            s3 = CountingMinio.start();
        }
        FullContext.seedTwoTenants();
        String a = FullContext.TENANT_A;
        FullContext.sql(
                // A managed bucket is only accepted on a baremetal cluster: made "admin" once the bucket exists.
                "insert into s_system.infrastructure(id, tenant_id, type, location, country, name, description, target, labels, "
                        + "created, updated, allowed_instance_types, metadata, locked) values "
                        + "('" + this.infrastructure + "', '" + a + "', 'private', 'eu-west-3', 'FR', 'ft', 'ft', "
                        + "'{\"type\":\"kubernetes\",\"subtype\":\"baremetal\"}', '{}', now(), now(), '[]', "
                        + "'{\"custom-blob-storage-endpoint-internal\":\"" + s3.endpoint() + "\","
                        + "\"custom-blob-storage-region\":\"" + CountingMinio.REGION + "\","
                        + "\"custom-blob-storage-path-style-access\":\"true\","
                        + "\"custom-blob-storage-access-id\":\"" + CountingMinio.ACCESS_KEY + "\","
                        + "\"custom-blob-storage-access-secret\":\"" + CountingMinio.SECRET_KEY + "\"}', false)",
                "insert into s_system.quota(id, tenant_id, key, level, scope, name, description, sku, \"limit\") values "
                        + "('rd-buckets', '" + a + "', 'buckets.max', 'tenant', 'tenant', 'Buckets', 'rd', null, 100000) on conflict do nothing");
        this.bucketId = create("/api/v1/buckets", BUCKET, "{\"name\":\"" + this.name + "\",\"uri\":{\"type\":\"managed\",\"path\":\"s3://"
                + this.name + "\",\"infrastructure_id\":\"" + this.infrastructure + "\"}}");
        // An "admin" target: nothing watches it, no cluster is ever contacted.
        FullContext.sql("update s_system.infrastructure set target = '{\"type\":\"admin\"}' where id = '" + this.infrastructure + "'");
        // A workflow without a job step: its run is rows in the database, whatever the infrastructure.
        this.workflowId = create("/api/v1/projects/c7-project-a/workflows", WORKFLOW, "{\"name\":\"" + this.name + "\",\"identity_id\":\"" + FullContext.IDENTITY_A + "\",\"tasks\":["
                + "{\"type\":\"start\",\"name\":\"start\"},{\"type\":\"end\",\"name\":\"end\",\"depends\":[\"start\"]}]}");
    }

    @AfterEach
    void clean() {
        FullContext.sql("delete from s_system.run_trigger where id = '" + this.triggerId + "'",
                "delete from s_system.workflow_run where workflow_id = '" + this.workflowId + "'",
                "delete from s_system.workflow where id = '" + this.workflowId + "'",
                "delete from s_system.secret where name like '%managed S3 bucket " + this.name + "'",
                "delete from s_system.bucket where name = '" + this.name + "'",
                "delete from s_system.infrastructure where id = '" + this.infrastructure + "'");
    }

    @AfterAll
    static void stop() {
        if (s3 != null) {
            s3.close();
            s3 = null;
        }
    }

    private String create(String path, MediaType type, String body) {
        EntityExchangeResult<String> created = this.client.post().uri(path).accept(type).contentType(type)
                .header("X-Tenant", FullContext.TENANT_A)
                .header("Authorization", "Bearer " + FullContext.userToken(FullContext.REALM_A, "sub-a"))
                .bodyValue(body)
                .exchange().expectBody(String.class).returnResult();
        assertThat(created.getStatus().value()).as(created.getResponseBody()).isBetween(200, 299);
        Matcher id = ID.matcher(created.getResponseBody());
        assertThat(id.find()).as(created.getResponseBody()).isTrue();
        return id.group(1);
    }

    private void trigger() {
        this.triggerId = create("/api/v1/projects/c7-project-a/triggers", MediaType.APPLICATION_JSON,
                "{\"name\":\"arrivals\",\"type\":\"object_created\",\"source_id\":\"" + this.bucketId + "\",\"prefix\":\"in/\","
                        + "\"target_kind\":\"workflow\",\"target_id\":\"" + this.workflowId + "\",\"infrastructure_id\":\"" + this.infrastructure + "\"}");
    }

    private void round() {
        this.context.getBean(TriggerManagerInputPort.class).scanObjects(Instant.now()).collectList().block(Duration.ofSeconds(60));
    }

    private void put(String key) {
        // The platform renames the storage bucket of a managed bucket after its id.
        s3.put(this.bucketId, key, new byte[]{1}, "text/plain", null);
    }

    private String events() {
        return FullContext.queryString("select coalesce(string_agg(status || ' ' || event_key || ' ' || coalesce(detail, ''), '; ' order by created), '') "
                + "from s_system.run_trigger_event where trigger_id = '" + this.triggerId + "' and status <> 'baseline'");
    }

    private String runs() {
        return FullContext.queryString("select count(*) from s_system.workflow_run where workflow_id = '" + this.workflowId + "'");
    }

    @Test
    @DisplayName("baseline past one page of 1,000 keys, then a new file that sorts last: one run, and no second one")
    void aNewFileStartsOneRun() {
        for (int i = 0; i < 1002; i++) {
            put("in/a-%04d.csv".formatted(i));
        }
        trigger();

        round();
        assertThat(events()).isEmpty();
        assertThat(FullContext.queryString("select count(*) from s_system.run_trigger_event where trigger_id = '" + this.triggerId + "'"))
                .isEqualTo("1002");

        put("in/z-new.csv");
        round();
        round();

        assertThat(events()).startsWith("fired object:in/z-new.csv@").doesNotContain(";");
        assertThat(runs()).isEqualTo("1");
    }

    @Test
    @DisplayName("a bucket whose secret is gone says so, instead of looking empty")
    void aMissingSecretIsNotAnEmptyBucket() {
        put("in/a.csv");
        FullContext.sql("delete from s_system.secret where name like 'Secret key for managed S3 bucket " + this.name + "'");

        EntityExchangeResult<String> browsed = this.client.get().uri("/api/v1/buckets/" + this.bucketId + "/data?path=/")
                .header("X-Tenant", FullContext.TENANT_A)
                .header("Authorization", "Bearer " + FullContext.userToken(FullContext.REALM_A, "sub-a"))
                .exchange().expectBody(String.class).returnResult();

        assertThat(browsed.getStatus().value()).as(browsed.getResponseBody()).isEqualTo(400);
        assertThat(browsed.getResponseBody()).contains("BUCKET_INVALID").contains("a credential secret of this bucket is missing");
    }

    @Test
    @DisplayName("a storage that refuses, then is unreachable: one sentence in the events of the trigger, gone when it works again")
    void aFailingSensorIsSeenByTheOwner() {
        trigger();
        round();

        FullContext.sql("update s_system.bucket set uri = replace(uri, 's3://" + this.bucketId + "', 's3://not-ours') where id = '" + this.bucketId + "'");
        round();
        round();
        assertThat(events()).startsWith("failed sensor:BUCKET_STORAGE_REFUSED ").contains("AccessDenied (HTTP 403)").doesNotContain(";")
                .doesNotContain("127.0.0.1");
        EntityExchangeResult<String> seen = this.client.get().uri("/api/v1/triggers/" + this.triggerId + "/events")
                .header("X-Tenant", FullContext.TENANT_A)
                .header("Authorization", "Bearer " + FullContext.userToken(FullContext.REALM_A, "sub-a"))
                .exchange().expectStatus().isOk().expectBody(String.class).returnResult();
        assertThat(seen.getResponseBody()).contains("sensor:BUCKET_STORAGE_REFUSED").contains("AccessDenied");

        FullContext.sql("update s_system.bucket set uri = replace(uri, 's3://not-ours', 's3://" + this.bucketId + "') where id = '" + this.bucketId + "'",
                "update s_system.infrastructure set metadata = replace(metadata, '" + s3.endpoint() + "', 'http://127.0.0.1:1') where id = '"
                        + this.infrastructure + "'");
        round();
        assertThat(events()).contains("the storage can not be reached").doesNotContain("AccessDenied").doesNotContain(";")
                .doesNotContain("127.0.0.1");

        FullContext.sql("update s_system.infrastructure set metadata = replace(metadata, 'http://127.0.0.1:1', '" + s3.endpoint() + "') where id = '"
                + this.infrastructure + "'");
        put("in/after.csv");
        round();
        assertThat(events()).startsWith("fired object:in/after.csv@").doesNotContain(TriggerEvent.SENSOR_PREFIX);
        assertThat(runs()).isEqualTo("1");
    }
}
