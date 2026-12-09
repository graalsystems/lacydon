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
 * Le lac de données d'un locataire EXISTANT (prod, 2026-10-30 : {@code /data} et la sortie fichier d'un job SQL
 * rendaient {@code TENANT_CONFIGURATION_ERROR} sur tout locataire, aucun adaptateur ne créait le lac). Bout en bout
 * dans l'application entière, adaptateur Ceph réel, RGW simulé ({@link FakeTenantRgw} : administration en mémoire,
 * S3 sur un vrai port HTTP que le SDK AWS de graal-api appelle) : avant, {@code POST /data} est refusé ; après
 * {@code POST /tenants/{id}/storage}, le fichier part dans {@code <id>-datalake} avec les clés scellées puis relues
 * par le registre ; un second reprovisionnement ne touche ni utilisateur, ni clé, ni bucket.
 * Non vérifié contre un vrai RGW.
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
        // Un test précédent du même contexte peut avoir écrit sur A des défauts VIDES (endpoint « ») : ils
        // l'emporteraient sur ceux posés ici, et le SDK partirait vers AWS (mesuré dans la suite complète).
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
        // Le locataire A est partagé par les autres tests du contexte : il repart SANS stockage.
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
        body.part("file", content.getBytes(StandardCharsets.UTF_8)).filename("mesures.csv").contentType(MediaType.TEXT_PLAIN);
        return this.client.post().uri("/api/v1/data?path=curated/")
                .header("X-Tenant", FullContext.TENANT_A)
                .header("Authorization", "Bearer " + FullContext.userToken(FullContext.REALM_A, "sub-a"))
                .contentType(MediaType.MULTIPART_FORM_DATA).accept(MediaType.MULTIPART_FORM_DATA)
                .body(BodyInserters.fromMultipartData(body.build()))
                .exchange().expectBody(String.class).returnResult();
    }

    @Test
    @DisplayName("POST /data refusé, puis reprovisionnement : le lac existe et le dépôt y arrive ; un second appel ne touche rien")
    void uploadWorksAfterReprovision() {
        EntityExchangeResult<String> before = upload("region,jours\nidf,3\n");
        assertThat(before.getStatus().value()).as(before.getResponseBody()).isEqualTo(400);
        assertThat(before.getResponseBody()).contains("TENANT_CONFIGURATION_ERROR");

        EntityExchangeResult<String> first = reprovision();
        assertThat(first.getStatus().value()).as(first.getResponseBody()).isEqualTo(200);
        String bucket = FullContext.TENANT_A + "-datalake";
        assertThat(this.rgw.buckets).containsEntry(bucket, FullContext.TENANT_A);
        assertThat(first.getResponseBody()).as("le locataire rendu ne montre aucun secret")
                .doesNotContain(this.rgw.users.get(FullContext.TENANT_A).secret());
        // Les clés du lac sont SCELLÉES en base (ADR 0015), le nom du bucket en clair.
        String stored = FullContext.queryString("select metadata::text from s_tenant.tenant where id = '" + FullContext.TENANT_A + "'");
        assertThat(stored).contains("datalake-blob-storage-bucket").contains(bucket).contains("datalake-blob-storage-access-secret")
                .doesNotContain(this.rgw.users.get(FullContext.TENANT_A).secret());

        EntityExchangeResult<String> uploaded = upload("region,jours\nidf,3\n");
        assertThat(uploaded.getStatus().value()).as(uploaded.getResponseBody()).isEqualTo(201);
        assertThat(this.rgw.objects).containsKey(bucket + "/curated/mesures.csv");
        assertThat(new String(this.rgw.objects.get(bucket + "/curated/mesures.csv"), StandardCharsets.UTF_8))
                .isEqualTo("region,jours\nidf,3\n");

        List<String> adminCalls = List.copyOf(this.rgw.adminCalls);
        Map<String, FakeTenantRgw.Key> users = Map.copyOf(this.rgw.users);
        EntityExchangeResult<String> second = reprovision();
        assertThat(second.getStatus().value()).as(second.getResponseBody()).isEqualTo(200);
        assertThat(this.rgw.adminCalls).as("aucune administration RGW au second appel").isEqualTo(adminCalls);
        assertThat(this.rgw.users).as("aucune clé changée").isEqualTo(users);
        assertThat(this.rgw.generatedKeys).as("une seule clé générée en tout").hasValue(1);
        assertThat(this.rgw.objects).as("les données restent").containsKey(bucket + "/curated/mesures.csv");
    }
}
