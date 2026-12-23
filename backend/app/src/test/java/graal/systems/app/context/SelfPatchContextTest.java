package graal.systems.app.context;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.User;
import graal.systems.iam.adapter.RemoteUserRegistryAdapter;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.reactive.server.EntityExchangeResult;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;

/**
 * {@code PATCH /users/{id}} on ONE'S OWN record (security review of 2026-12-06). The "self" branch of
 * {@code UserManager.updateUser} wrote the patch WITHOUT any permission, and only {@code id}/{@code
 * remote_user_id} were protected ({@code JsonUtils.DESIGNATION}): a user locked by an administrator
 * unlocked themselves ({@code replace /locked false}), changed their login name, their email, their origin or
 * the SCIM marks of their metadata. Oneself, only the first name, last name and description can be changed;
 * any other field requires {@code /user/edit} on the record, otherwise 403 {@code
 * USER_FIELD_NOT_SELF_EDITABLE}, before any write (neither database nor Keycloak). The administrator keeps
 * their path.
 *
 * <p>Keycloak is simulated as in {@code ScimContextTest} (same {@code @MockitoBean}: same context).</p>
 */
class SelfPatchContextTest extends FullContextTest {

    static final MediaType USER = MediaType.parseMediaType("application/vnd.graal.systems.v1.user+json");
    static final MediaType PATCH = MediaType.parseMediaType("application/json-patch+json");

    @MockitoBean
    RemoteUserRegistryAdapter keycloak;

    private final String suffix = UUID.randomUUID().toString().substring(0, 8);
    private final String mallory = "self-mallory-" + this.suffix;
    private final String malloryRemote = "sub-mallory-" + this.suffix;
    private final String admin = "self-admin-" + this.suffix;
    private final String adminRemote = "sub-self-admin-" + this.suffix;

    @BeforeEach
    void seed() {
        FullContext.seedTwoTenants();
        Mockito.when(this.keycloak.updateUser(any(), any())).thenAnswer(inv -> Mono.just(inv.getArgument(1)));
        FullContext.sql(
                // Mallory: locked by an administrator, provisioned by the directory (SCIM marks).
                "insert into s_iam.\"user\"(id, tenant_id, remote_user_id, username, password, email, firstname, lastname, origin, metadata, locked, created, updated) values "
                        + "('" + this.mallory + "', '" + FullContext.TENANT_A + "', '" + this.malloryRemote + "', 'mallory-" + this.suffix
                        + "', '***************', 'mallory-" + this.suffix + "@graal.test', 'Mallory', 'Before', 'scim', "
                        + "'{\"external_id\":\"ext-" + this.suffix + "\",\"scim_active\":false}', true, now(), now()), "
                        // A Tenant Administrator of tenant A, for this test alone (the shared seed stays intact).
                        + "('" + this.admin + "', '" + FullContext.TENANT_A + "', '" + this.adminRemote + "', 'admin-" + this.suffix
                        + "', '***************', 'admin-" + this.suffix + "@graal.test', 'Ada', 'Admin', null, '{}', false, now(), now())",
                "insert into s_iam.role_assignment(id, tenant_id, role_id, principal_id, principal_type, resource_id, resource_type, created, updated) values "
                        + "('self-ra-" + this.suffix + "', '" + FullContext.TENANT_A + "', '0000-0000-0000-0001', '" + this.admin + "', 'user', '"
                        + FullContext.TENANT_A + "', 'tenant', now(), now())");
    }

    @AfterEach
    void clean() {
        FullContext.sql(
                "delete from s_iam.role_assignment where id = 'self-ra-" + this.suffix + "'",
                "delete from s_iam.\"user\" where id in ('" + this.mallory + "', '" + this.admin + "')");
    }

    private EntityExchangeResult<String> patch(String userId, String subject, String body) {
        return this.client.patch().uri("/api/v1/users/" + userId).accept(USER).contentType(PATCH)
                .header("X-Tenant", FullContext.TENANT_A).header("Authorization", "Bearer " + FullContext.userToken(FullContext.REALM_A, subject))
                .bodyValue(body).exchange().expectBody(String.class).returnResult();
    }

    private String column(String userId, String column) {
        return FullContext.queryString("select " + column + "::text from s_iam.\"user\" where id = '" + userId + "'");
    }

    private void assertRefusedUnchanged(EntityExchangeResult<String> r, String field) {
        assertThat(r.getStatus().value()).as(r.getResponseBody()).isEqualTo(403);
        assertThat(r.getResponseBody()).contains("USER_FIELD_NOT_SELF_EDITABLE").contains(field);
        assertThat(column(this.mallory, "locked")).isEqualTo("true");
        assertThat(column(this.mallory, "username")).isEqualTo("mallory-" + this.suffix);
        assertThat(column(this.mallory, "email")).isEqualTo("mallory-" + this.suffix + "@graal.test");
        assertThat(column(this.mallory, "origin")).isEqualTo("scim");
        assertThat(column(this.mallory, "metadata")).contains("ext-" + this.suffix).containsPattern("\"scim_active\":\\s?false");
        assertThat(column(this.mallory, "lastname")).isEqualTo("Before");
        Mockito.verify(this.keycloak, Mockito.never()).updateUser(any(), any());
    }

    @Test
    @DisplayName("oneself, replace /locked false: 403 USER_FIELD_NOT_SELF_EDITABLE, record still locked, Keycloak not called")
    void aLockedUserCanNotUnlockHerself() {
        assertRefusedUnchanged(patch(this.mallory, this.malloryRemote, "[{\"op\":\"replace\",\"path\":\"/locked\",\"value\":false}]"), "locked");
    }

    @Test
    @DisplayName("oneself, replace /username: 403, nothing written")
    void aUserCanNotRenameHerself() {
        assertRefusedUnchanged(patch(this.mallory, this.malloryRemote, "[{\"op\":\"replace\",\"path\":\"/username\",\"value\":\"alice\"}]"), "username");
    }

    @Test
    @DisplayName("oneself, /email, /origin, SCIM marks of /metadata: 403, nothing written — even mixed with an allowed field")
    void identityFieldsAreNotSelfEditable() {
        assertRefusedUnchanged(patch(this.mallory, this.malloryRemote,
                "[{\"op\":\"replace\",\"path\":\"/lastname\",\"value\":\"After\"},{\"op\":\"replace\",\"path\":\"/email\",\"value\":\"new@graal.test\"}]"), "email");
        assertRefusedUnchanged(patch(this.mallory, this.malloryRemote, "[{\"op\":\"replace\",\"path\":\"/origin\",\"value\":\"local\"}]"), "origin");
        assertRefusedUnchanged(patch(this.mallory, this.malloryRemote, "[{\"op\":\"remove\",\"path\":\"/metadata/external_id\"}]"), "metadata");
        assertRefusedUnchanged(patch(this.mallory, this.malloryRemote, "[{\"op\":\"replace\",\"path\":\"/metadata/scim_active\",\"value\":true}]"), "metadata");
    }

    @Test
    @DisplayName("oneself, first name, last name and description: 200, written, the rest of the record intact")
    void aUserEditsHerOwnProfile() {
        EntityExchangeResult<String> r = patch(this.mallory, this.malloryRemote,
                "[{\"op\":\"replace\",\"path\":\"/firstname\",\"value\":\"Mal\"},{\"op\":\"replace\",\"path\":\"/lastname\",\"value\":\"After\"},"
                        + "{\"op\":\"add\",\"path\":\"/description\",\"value\":\"my description\"}]");
        assertThat(r.getStatus().value()).as(r.getResponseBody()).isEqualTo(200);
        assertThat(column(this.mallory, "firstname")).isEqualTo("Mal");
        assertThat(column(this.mallory, "lastname")).isEqualTo("After");
        assertThat(column(this.mallory, "description")).isEqualTo("my description");
        assertThat(column(this.mallory, "locked")).isEqualTo("true");
        assertThat(column(this.mallory, "metadata")).contains("ext-" + this.suffix);
        Mockito.verify(this.keycloak).updateUser(any(), any(User.class));
    }

    @Test
    @DisplayName("the administrator (/user/edit) unlocks Mallory and changes the email address of their OWN record: 200")
    void theAdministratorKeepsHisPath() {
        EntityExchangeResult<String> unlock = patch(this.mallory, this.adminRemote, "[{\"op\":\"replace\",\"path\":\"/locked\",\"value\":false}]");
        assertThat(unlock.getStatus().value()).as(unlock.getResponseBody()).isEqualTo(200);
        assertThat(column(this.mallory, "locked")).isEqualTo("false");

        EntityExchangeResult<String> own = patch(this.admin, this.adminRemote,
                "[{\"op\":\"replace\",\"path\":\"/email\",\"value\":\"ada-" + this.suffix + "@graal.test\"}]");
        assertThat(own.getStatus().value()).as(own.getResponseBody()).isEqualTo(200);
        assertThat(column(this.admin, "email")).isEqualTo("ada-" + this.suffix + "@graal.test");
    }

    @Test
    @DisplayName("oneself, an administrator locks the record DURING the name patch: the lock stays, the name is written")
    void aLockPutDuringTheSelfPatchIsKept() {
        FullContext.sql("update s_iam.\"user\" set locked = false where id = '" + this.mallory + "'");
        // The concurrent lock falls between the read of the record (start of the request) and the write to the database:
        // Keycloak is called before the database, its double locks the row as an administrator would.
        // doAnswer: `when(mock.updateUser(any(), any()))` would replay the @BeforeEach answer with null arguments.
        Mockito.doAnswer(inv -> Mono.fromRunnable(() -> FullContext.sql(
                        "update s_iam.\"user\" set locked = true, email = 'verrouillee-" + this.suffix + "@graal.test' where id = '" + this.mallory + "'"))
                .subscribeOn(Schedulers.boundedElastic())
                .thenReturn(inv.getArgument(1))).when(this.keycloak).updateUser(any(), any());

        EntityExchangeResult<String> r = patch(this.mallory, this.malloryRemote, "[{\"op\":\"replace\",\"path\":\"/lastname\",\"value\":\"After\"}]");

        assertThat(r.getStatus().value()).as(r.getResponseBody()).isEqualTo(200);
        assertThat(column(this.mallory, "lastname")).isEqualTo("After");
        assertThat(column(this.mallory, "locked")).isEqualTo("true");
        assertThat(column(this.mallory, "email")).isEqualTo("verrouillee-" + this.suffix + "@graal.test");
        // The response states the record as it is, not as read at the start of the request.
        assertThat(r.getResponseBody()).containsPattern("\"locked\"\\s*:\\s*true");
    }

    @Test
    @DisplayName("first name of 256 characters or last name with a line break: explicit 400 USER_FIELD_INVALID, neither database nor Keycloak")
    void namesAreValidatedBeforeAnyWrite() {
        EntityExchangeResult<String> tooLong = patch(this.mallory, this.malloryRemote,
                "[{\"op\":\"replace\",\"path\":\"/firstname\",\"value\":\"" + "a".repeat(256) + "\"}]");
        assertThat(tooLong.getStatus().value()).as(tooLong.getResponseBody()).isEqualTo(400);
        assertThat(tooLong.getResponseBody()).contains("USER_FIELD_INVALID").contains("firstname");

        EntityExchangeResult<String> control = patch(this.mallory, this.malloryRemote,
                "[{\"op\":\"replace\",\"path\":\"/lastname\",\"value\":\"Line1\\nLine2\"}]");
        assertThat(control.getStatus().value()).as(control.getResponseBody()).isEqualTo(400);
        assertThat(control.getResponseBody()).contains("USER_FIELD_INVALID").contains("lastname");

        // The administrator goes through the same rule.
        EntityExchangeResult<String> admin = patch(this.mallory, this.adminRemote,
                "[{\"op\":\"replace\",\"path\":\"/lastname\",\"value\":\"" + "b".repeat(256) + "\"}]");
        assertThat(admin.getStatus().value()).as(admin.getResponseBody()).isEqualTo(400);

        assertThat(column(this.mallory, "firstname")).isEqualTo("Mallory");
        assertThat(column(this.mallory, "lastname")).isEqualTo("Before");
        Mockito.verify(this.keycloak, Mockito.never()).updateUser(any(), any());

        // 255 characters pass.
        EntityExchangeResult<String> limit = patch(this.mallory, this.malloryRemote,
                "[{\"op\":\"replace\",\"path\":\"/firstname\",\"value\":\"" + "é".repeat(255) + "\"}]");
        assertThat(limit.getStatus().value()).as(limit.getResponseBody()).isEqualTo(200);
        Mockito.verify(this.keycloak).updateUser(any(), argThat(u -> u.getFirstname().length() == 255));
    }
}
