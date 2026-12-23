package graal.systems.app.context;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.common.config.PlatformDefaultConfig;
import graal.systems.tenant.adapter.kubernetes.CephTenantPlatformAdapter;
import graal.systems.tenant.adapter.kubernetes.FakeTenantRgw;
import graal.systems.tenant.domain.TenantManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.http.client.MultipartBodyBuilder;
import org.springframework.test.util.AopTestUtils;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.reactive.server.EntityExchangeResult;
import org.springframework.web.reactive.function.BodyInserters;
import reactor.core.publisher.Mono;

import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The data lake of an EXISTING tenant (prod, 2026-10-30: {@code /data} and the file output of a SQL job
 * returned {@code TENANT_CONFIGURATION_ERROR} on every tenant, no adapter created the lake). End to end
 * in the whole application, real Ceph adapter, simulated RGW ({@link FakeTenantRgw}: administration in memory,
 * S3 on a real HTTP port that graal-api's AWS SDK calls): before, {@code POST /data} is refused; after
 * {@code POST /tenants/{id}/storage}, the file goes into {@code <id>-datalake} with the keys sealed then reread
 * by the registry; a second reprovisioning touches neither user, nor key, nor bucket.
 * Not verified against a real RGW.
 */
class DataLakeReprovisionContextTest extends FullContextTest {

    private static final MediaType TENANT = MediaType.parseMediaType("application/vnd.graal.systems.v1.tenant+json");

    private final FakeTenantRgw rgw = new FakeTenantRgw();
    private Function<String, org.twonote.rgwadmin4j.RgwAdmin> previousAdmins;
    private Map<String, String> previousDefaults;
    private Object previousAdminType;
    private String previousMetadata;

    private TenantManager tenantManager() {
        return AopTestUtils.getUltimateTargetObject(this.context.getBean(TenantManager.class));
    }

    @BeforeEach
    void seed() {
        FullContext.seedTwoTenants();
        this.previousMetadata = FullContext.queryString("select metadata::text from s_tenant.tenant where id = '" + FullContext.TENANT_A + "'");
        // An earlier test of the same context may have written EMPTY defaults on A (endpoint ""): they
        // would take precedence over those set here, and the SDK would go to AWS (measured in the full suite).
        FullContext.sql("update s_tenant.tenant set metadata = '{}' where id = '" + FullContext.TENANT_A + "'");
        invalidate();
        this.previousAdmins = this.context.getBean(CephTenantPlatformAdapter.class).setRgwAdmins(endpoint -> this.rgw.admin());
        PlatformDefaultConfig defaults = this.context.getBean(PlatformDefaultConfig.class);
        this.previousDefaults = defaults.getMetadatas();
        Map<String, String> onFake = new HashMap<>(this.previousDefaults);
        for (String prefix : List.of("libraries", "projects", "datalake")) {
            onFake.put(prefix + "-blob-storage-type", "s3");
            onFake.put(prefix + "-blob-storage-region", "us-east-1");
            onFake.put(prefix + "-blob-storage-path-style-access", "true");
            onFake.put(prefix + "-blob-storage-ssl", "false");
            onFake.put(prefix + "-blob-storage-endpoint-internal", this.rgw.endpoint());
            onFake.put(prefix + "-blob-storage-endpoint", this.rgw.endpoint());
        }
        defaults.setMetadatas(onFake);
        this.previousAdminType = ReflectionTestUtils.getField(tenantManager(), "s3AdminType");
        ReflectionTestUtils.setField(tenantManager(), "s3AdminType", "ceph");
    }

    @AfterEach
    void restore() {
        ReflectionTestUtils.setField(tenantManager(), "s3AdminType", this.previousAdminType);
        this.context.getBean(PlatformDefaultConfig.class).setMetadatas(this.previousDefaults);
        this.context.getBean(CephTenantPlatformAdapter.class).setRgwAdmins(this.previousAdmins);
        // Tenant A is shared by the other tests of the context: it is left WITHOUT storage.
        FullContext.sql("update s_tenant.tenant set metadata = '" + this.previousMetadata.replace("'", "''")
                + "' where id = '" + FullContext.TENANT_A + "'");
        invalidate();
        this.rgw.close();
    }

    private void invalidate() {
        Mono<?> invalidated = ReflectionTestUtils.invokeMethod(tenantManager(), "invalidate", FullContext.TENANT_A);
        if (invalidated != null) {
            invalidated.block();
        }
    }

    private EntityExchangeResult<String> reprovision() {
        return this.client.post().uri("/api/v1/tenants/" + FullContext.TENANT_A + "/storage").accept(TENANT)
                .header("Authorization", "Bearer " + FullContext.platformAdminToken()).header("X-Tenant", FullContext.ADMIN_TENANT)
                .exchange().expectBody(String.class).returnResult();
    }

    private EntityExchangeResult<String> upload(String content) {
        MultipartBodyBuilder body = new MultipartBodyBuilder();
        body.part("file", content.getBytes(StandardCharsets.UTF_8)).filename("measurements.csv").contentType(MediaType.TEXT_PLAIN);
        return this.client.post().uri("/api/v1/data?path=curated/")
                .header("X-Tenant", FullContext.TENANT_A)
                .header("Authorization", "Bearer " + FullContext.userToken(FullContext.REALM_A, "sub-a"))
                .contentType(MediaType.MULTIPART_FORM_DATA).accept(MediaType.MULTIPART_FORM_DATA)
                .body(BodyInserters.fromMultipartData(body.build()))
                .exchange().expectBody(String.class).returnResult();
    }

    @Test
    @DisplayName("POST /data refused, then reprovisioning: the lake exists and the upload reaches it; a second call touches nothing")
    void uploadWorksAfterReprovision() {
        EntityExchangeResult<String> before = upload("region,days\nidf,3\n");
        assertThat(before.getStatus().value()).as(before.getResponseBody()).isEqualTo(400);
        assertThat(before.getResponseBody()).contains("TENANT_CONFIGURATION_ERROR");

        EntityExchangeResult<String> first = reprovision();
        assertThat(first.getStatus().value()).as(first.getResponseBody()).isEqualTo(200);
        String bucket = FullContext.TENANT_A + "-datalake";
        assertThat(this.rgw.buckets).containsEntry(bucket, FullContext.TENANT_A);
        assertThat(first.getResponseBody()).as("the returned tenant shows no secret")
                .doesNotContain(this.rgw.users.get(FullContext.TENANT_A).secret());
        // The lake keys are SEALED in the database (ADR 0015), the bucket name in plain text.
        String stored = FullContext.queryString("select metadata::text from s_tenant.tenant where id = '" + FullContext.TENANT_A + "'");
        assertThat(stored).contains("datalake-blob-storage-bucket").contains(bucket).contains("datalake-blob-storage-access-secret")
                .doesNotContain(this.rgw.users.get(FullContext.TENANT_A).secret());

        EntityExchangeResult<String> uploaded = upload("region,days\nidf,3\n");
        assertThat(uploaded.getStatus().value()).as(uploaded.getResponseBody()).isEqualTo(201);
        assertThat(this.rgw.objects).containsKey(bucket + "/curated/measurements.csv");
        assertThat(new String(this.rgw.objects.get(bucket + "/curated/measurements.csv"), StandardCharsets.UTF_8))
                .isEqualTo("region,days\nidf,3\n");

        List<String> adminCalls = List.copyOf(this.rgw.adminCalls);
        Map<String, FakeTenantRgw.Key> users = Map.copyOf(this.rgw.users);
        EntityExchangeResult<String> second = reprovision();
        assertThat(second.getStatus().value()).as(second.getResponseBody()).isEqualTo(200);
        assertThat(this.rgw.adminCalls).as("no RGW administration on the second call").isEqualTo(adminCalls);
        assertThat(this.rgw.users).as("no key changed").isEqualTo(users);
        assertThat(this.rgw.generatedKeys).as("a single key generated in all").hasValue(1);
        assertThat(this.rgw.objects).as("the data remains").containsKey(bucket + "/curated/measurements.csv");
    }
}
