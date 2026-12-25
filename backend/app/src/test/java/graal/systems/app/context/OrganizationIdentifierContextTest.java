package graal.systems.app.context;


/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Tenant;
import graal.systems.tenant.adapter.TenantIdentityAdapter;
import graal.systems.tenant.adapter.TenantPlatformAdapter;
import graal.systems.tenant.domain.TenantManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.util.AopTestUtils;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.reactive.server.EntityExchangeResult;
import reactor.core.publisher.Mono;
import tools.jackson.databind.ObjectMapper;

import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * An organization's identifier is given once: what a deletion keeps, and what the versions up to 0.2.2 left behind (here a
 * model key), would serve another one created under it. Keycloak and the storage are stand-ins; the API, the registry
 * and the database are the real ones.
 */
class OrganizationIdentifierContextTest extends FullContextTest {

    private static final MediaType TENANT = MediaType.parseMediaType("application/vnd.graal.systems.v1.tenant+json");

    private final TenantIdentityAdapter identity = mock(TenantIdentityAdapter.class);
    private final TenantPlatformAdapter platform = mock(TenantPlatformAdapter.class);
    private final String id = "c8-" + UUID.randomUUID();
    private Object previousIdentity;
    private Object previousPlatforms;

    private TenantManager manager() {
        return AopTestUtils.getUltimateTargetObject(this.context.getBean(TenantManager.class));
    }

    @BeforeEach
    void standIns() {
        FullContext.seedTwoTenants();
        when(this.identity.createTenant(any())).thenAnswer(i -> Mono.just(i.getArgument(0)));
        when(this.identity.deleteTenant(any())).thenReturn(Mono.empty());
        when(this.platform.isSupported(anyString())).thenReturn(true);
        when(this.platform.createTenantResources(any())).thenAnswer(i -> Mono.just(i.getArgument(0)));
        when(this.platform.enrichMetadata(any())).thenAnswer(i -> Mono.just(i.getArgument(0)));
        when(this.platform.deleteTenantResources(any())).thenReturn(Mono.empty());
        this.previousIdentity = ReflectionTestUtils.getField(manager(), "tenantIdentityAdapter");
        this.previousPlatforms = ReflectionTestUtils.getField(manager(), "tenantPlatformAdapters");
        ReflectionTestUtils.setField(manager(), "tenantIdentityAdapter", this.identity);
        ReflectionTestUtils.setField(manager(), "tenantPlatformAdapters", List.of(this.platform));
    }

    @AfterEach
    void restore() {
        ReflectionTestUtils.setField(manager(), "tenantIdentityAdapter", this.previousIdentity);
        ReflectionTestUtils.setField(manager(), "tenantPlatformAdapters", this.previousPlatforms);
        ReflectionTestUtils.setField(manager(), "reuseDeletedIds", false);
        // The identifiers of this test (c8-…, c8_…, C8-…): the database is shared with the other contexts.
        String mine = " like '%" + this.id.substring(3) + "'";
        FullContext.sql(
                "delete from s_ai.llm_key where tenant_id" + mine,
                "delete from s_iam.role_assignment where tenant_id" + mine,
                "delete from s_iam.\"user\" where tenant_id" + mine,
                "delete from s_system.project where tenant_id" + mine,
                "delete from s_tenant.tenant where id" + mine,
                "delete from s_tenant.former_tenant where id" + mine);
    }

    private EntityExchangeResult<String> create(String tenantId) {
        return this.client.post().uri("/api/v1/tenants").accept(TENANT)
                .header("Authorization", "Bearer " + FullContext.platformAdminToken()).header("X-Tenant", FullContext.ADMIN_TENANT)
                .contentType(TENANT).bodyValue(Map.of("id", tenantId, "name", "Org " + tenantId, "email", "org@graal.test"))
                .exchange().expectBody(String.class).returnResult();
    }

    private EntityExchangeResult<String> delete(String tenantId) {
        return this.client.delete().uri("/api/v1/tenants/" + tenantId)
                .header("Authorization", "Bearer " + FullContext.platformAdminToken()).header("X-Tenant", FullContext.ADMIN_TENANT)
                .exchange().expectBody(String.class).returnResult();
    }

    /** A model key of the organization, made by its administrator through the API. */
    private String modelKey() throws Exception {
        String realm = FullContext.queryString("select realm from s_tenant.tenant where id = '" + this.id + "'");
        FullContext.sql(
                "insert into s_iam.\"user\"(id, tenant_id, remote_user_id, username, password, email, locked, created, updated) values "
                        + "('u" + this.id.substring(3) + "', '" + this.id + "', 'sub-" + this.id + "', 'dora', '***', 'dora@graal.test', false, now(), now())",
                "insert into s_iam.role_assignment(id, tenant_id, role_id, principal_id, principal_type, resource_id, resource_type, created, updated) values "
                        + "('r" + this.id.substring(3) + "', '" + this.id + "', '0000-0000-0000-0001', 'u" + this.id.substring(3) + "', 'user', '" + this.id + "', 'tenant', now(), now())",
                "insert into s_system.project(id, tenant_id, name, description, scope, created, updated, locked, favorite, badge, owner) values "
                        + "('p" + this.id.substring(3) + "', '" + this.id + "', 'P', 'p', 'user', now(), now(), false, false, '#0a0a0a', 'u" + this.id.substring(3) + "')");
        EntityExchangeResult<String> key = this.client.method(HttpMethod.POST).uri("/api/v1/llm/keys")
                .header("Authorization", "Bearer " + FullContext.userToken(realm, "sub-" + this.id)).header("X-Tenant", this.id)
                .contentType(MediaType.APPLICATION_JSON).bodyValue(Map.of("project_id", "p" + this.id.substring(3), "name", "kept"))
                .exchange().expectBody(String.class).returnResult();
        assertThat(key.getStatus().value()).as(key.getResponseBody()).isEqualTo(201);
        return new ObjectMapper().readTree(key.getResponseBody()).path("key").asText();
    }

    /** 200 when the gateway serves the key; 401 when it does not know it; 404 while its organization does not exist. */
    private int use(String key) {
        return this.client.get().uri("/api/v1/llm/v1/models").header("Authorization", "Bearer " + key)
                .exchange().expectBody(String.class).returnResult().getStatus().value();
    }

    private String remembered(String tenantId) {
        return FullContext.queryString("select count(*) from s_tenant.former_tenant where id = '" + tenantId + "'");
    }

    @Test
    @DisplayName("a deleted organization's identifier is refused (409, named, dated) before anything is touched, and its key stays dead")
    void theIdentifierIsNotGivenAgain() throws Exception {
        assertThat(create(this.id).getStatus().value()).isEqualTo(201);
        String key = modelKey();
        assertThat(use(key)).isEqualTo(200);
        assertThat(delete(this.id).getStatus().value()).isEqualTo(202);
        assertThat(use(key)).as("erased with its organization").isEqualTo(401);
        assertThat(remembered(this.id)).isEqualTo("1");
        clearInvocations(this.identity, this.platform);

        EntityExchangeResult<String> again = create(this.id);

        assertThat(again.getStatus().value()).as(again.getResponseBody()).isEqualTo(409);
        assertThat(again.getResponseBody()).contains("TENANT_ID_ALREADY_USED").contains(this.id)
                .contains(LocalDate.now(ZoneOffset.UTC).toString());
        verifyNoInteractions(this.identity, this.platform);
        assertThat(FullContext.queryString("select count(*) from s_tenant.tenant where id = '" + this.id + "'")).isEqualTo("0");
        assertThat(use(key)).isEqualTo(401);
    }

    /** The row of this organization in a table, and the statement that puts it back. */
    private String putBack(String table) {
        String row = FullContext.queryString("select row_to_json(r)::text from " + table + " r where tenant_id = '" + this.id + "'");
        return "insert into " + table + " select * from json_populate_record(null::" + table + ", '" + row.replace("'", "''") + "')";
    }

    @Test
    @DisplayName("with graal.tenants.reuse-deleted-ids the identifier is given again, and a key that an earlier version left works: the danger")
    void theSettingGivesItAgainWithWhatWasLeft() throws Exception {
        assertThat(create(this.id).getStatus().value()).isEqualTo(201);
        String key = modelKey();
        // Up to version 0.2.2, a deletion left the rows of the organization.
        String[] left = {putBack("s_system.project"), putBack("s_ai.llm_key")};
        assertThat(delete(this.id).getStatus().value()).isEqualTo(202);
        FullContext.sql(left);
        assertThat(use(key)).as("its organization does not exist").isEqualTo(404);
        ReflectionTestUtils.setField(manager(), "reuseDeletedIds", true);

        assertThat(create(this.id).getStatus().value()).isEqualTo(201);

        assertThat(use(key)).isEqualTo(200);
        assertThat(delete(this.id).getStatus().value()).as("deleted a second time").isEqualTo(202);
        assertThat(use(key)).as("this time nothing is left").isEqualTo(401);
        assertThat(remembered(this.id)).isEqualTo("1");
    }

    @Test
    @DisplayName("a creation that fails leaves the identifier free")
    void aFailedCreationRemembersNothing() {
        doReturn(Mono.error(new IllegalStateException("no storage"))).when(this.platform).createTenantResources(any());
        assertThat(create(this.id).getStatus().is2xxSuccessful()).isFalse();
        assertThat(FullContext.queryString("select count(*) from s_tenant.tenant where id = '" + this.id + "'")).isEqualTo("0");
        assertThat(remembered(this.id)).isEqualTo("0");

        doAnswer(i -> Mono.just((Tenant) i.getArgument(0))).when(this.platform).createTenantResources(any());
        assertThat(create(this.id).getStatus().value()).isEqualTo(201);
    }

    @Test
    @DisplayName("the identifier is remembered in the transaction of the deletion of the row: neither without the other")
    void aRowThatStaysIsNotRemembered() {
        assertThat(create(this.id).getStatus().value()).isEqualTo(201);
        FullContext.sql(
                "create or replace function s_tenant.c8_keep() returns trigger language plpgsql as $$ begin raise exception 'kept'; end $$",
                "create trigger c8_keep before delete on s_tenant.tenant for each row when (old.id = '" + this.id + "') execute function s_tenant.c8_keep()");
        try {
            assertThat(delete(this.id).getStatus().is2xxSuccessful()).isFalse();
            assertThat(remembered(this.id)).isEqualTo("0");
        } finally {
            FullContext.sql("drop trigger c8_keep on s_tenant.tenant", "drop function s_tenant.c8_keep()");
        }
    }

    @Test
    @DisplayName("identifiers that give the same lake schema are the same, against a living organization and a deleted one")
    void lookAlikesAreTheSame() {
        // Written by hand: the API admits neither "_" nor capitals.
        String living = "c8_" + this.id.substring(3);
        FullContext.sql("insert into s_tenant.tenant(id, type, name, realm, sku, email, description, metadata, created, updated) values "
                + "('" + living + "', 'standard', 'Legacy " + living + "', 'r" + living + "', 'free', 'l@graal.test', 'l', '{}', now(), now())");

        EntityExchangeResult<String> besideALivingOne = create(this.id);
        assertThat(besideALivingOne.getStatus().value()).as(besideALivingOne.getResponseBody()).isEqualTo(409);
        assertThat(besideALivingOne.getResponseBody()).contains("TENANT_ID_ALREADY_USED").contains(living);
        ReflectionTestUtils.setField(manager(), "reuseDeletedIds", true);
        assertThat(create(this.id).getStatus().value()).as("the setting never lets two living ones share data").isEqualTo(409);
        ReflectionTestUtils.setField(manager(), "reuseDeletedIds", false);

        FullContext.sql("delete from s_tenant.tenant where id = '" + living + "'",
                "insert into s_tenant.former_tenant(id, deleted) values ('C8-" + this.id.substring(3) + "', timestamptz '2025-03-04 10:00:00Z')");
        EntityExchangeResult<String> afterADeletedOne = create(this.id);
        assertThat(afterADeletedOne.getStatus().value()).as(afterADeletedOne.getResponseBody()).isEqualTo(409);
        assertThat(afterADeletedOne.getResponseBody()).contains("2025-03-04");
        verifyNoInteractions(this.identity, this.platform);
    }
}
