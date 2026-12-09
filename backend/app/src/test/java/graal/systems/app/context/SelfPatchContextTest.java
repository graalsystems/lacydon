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
 * {@code PATCH /users/{id}} sur SA PROPRE fiche (revue sécurité du 2026-12-06). La branche « soi-même » de
 * {@code UserManager.updateUser} écrivait le patch SANS aucun droit, et seuls {@code id}/{@code remote_user_id}
 * étaient protégés ({@code JsonUtils.DESIGNATION}) : un utilisateur verrouillé par un administrateur se
 * déverrouillait ({@code replace /locked false}), changeait son nom de connexion, son courriel, son origine ou les
 * marques SCIM de ses métadonnées. Soi-même, seuls le prénom, le nom et la description se changent ; tout autre
 * champ exige {@code /user/edit} sur la fiche, sinon 403 {@code USER_FIELD_NOT_SELF_EDITABLE}, avant toute
 * écriture (ni base, ni Keycloak). L'administrateur garde son chemin.
 *
 * <p>Keycloak est simulé comme dans {@code ScimContextTest} (même {@code @MockitoBean} : même contexte).</p>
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
                // Mallory : verrouillée par un administrateur, provisionnée par l'annuaire (marques SCIM).
                "insert into s_iam.\"user\"(id, tenant_id, remote_user_id, username, password, email, firstname, lastname, origin, metadata, locked, created, updated) values "
                        + "('" + this.mallory + "', '" + FullContext.TENANT_A + "', '" + this.malloryRemote + "', 'mallory-" + this.suffix
                        + "', '***************', 'mallory-" + this.suffix + "@graal.test', 'Mallory', 'Avant', 'scim', "
                        + "'{\"external_id\":\"ext-" + this.suffix + "\",\"scim_active\":false}', true, now(), now()), "
                        // Un Tenant Administrator du locataire A, à lui seul (le seed partagé reste intact).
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
        assertThat(column(this.mallory, "lastname")).isEqualTo("Avant");
        Mockito.verify(this.keycloak, Mockito.never()).updateUser(any(), any());
    }

    @Test
    @DisplayName("soi-même, replace /locked false : 403 USER_FIELD_NOT_SELF_EDITABLE, fiche toujours verrouillée, Keycloak pas appelé")
    void aLockedUserCanNotUnlockHerself() {
        assertRefusedUnchanged(patch(this.mallory, this.malloryRemote, "[{\"op\":\"replace\",\"path\":\"/locked\",\"value\":false}]"), "locked");
    }

    @Test
    @DisplayName("soi-même, replace /username : 403, rien d'écrit")
    void aUserCanNotRenameHerself() {
        assertRefusedUnchanged(patch(this.mallory, this.malloryRemote, "[{\"op\":\"replace\",\"path\":\"/username\",\"value\":\"alice\"}]"), "username");
    }

    @Test
    @DisplayName("soi-même, /email, /origin, marques SCIM de /metadata : 403, rien d'écrit — même mêlés à un champ permis")
    void identityFieldsAreNotSelfEditable() {
        assertRefusedUnchanged(patch(this.mallory, this.malloryRemote,
                "[{\"op\":\"replace\",\"path\":\"/lastname\",\"value\":\"Après\"},{\"op\":\"replace\",\"path\":\"/email\",\"value\":\"nouvelle@graal.test\"}]"), "email");
        assertRefusedUnchanged(patch(this.mallory, this.malloryRemote, "[{\"op\":\"replace\",\"path\":\"/origin\",\"value\":\"local\"}]"), "origin");
        assertRefusedUnchanged(patch(this.mallory, this.malloryRemote, "[{\"op\":\"remove\",\"path\":\"/metadata/external_id\"}]"), "metadata");
        assertRefusedUnchanged(patch(this.mallory, this.malloryRemote, "[{\"op\":\"replace\",\"path\":\"/metadata/scim_active\",\"value\":true}]"), "metadata");
    }

    @Test
    @DisplayName("soi-même, prénom, nom et description : 200, écrits, le reste de la fiche intact")
    void aUserEditsHerOwnProfile() {
        EntityExchangeResult<String> r = patch(this.mallory, this.malloryRemote,
                "[{\"op\":\"replace\",\"path\":\"/firstname\",\"value\":\"Mal\"},{\"op\":\"replace\",\"path\":\"/lastname\",\"value\":\"Après\"},"
                        + "{\"op\":\"add\",\"path\":\"/description\",\"value\":\"ma description\"}]");
        assertThat(r.getStatus().value()).as(r.getResponseBody()).isEqualTo(200);
        assertThat(column(this.mallory, "firstname")).isEqualTo("Mal");
        assertThat(column(this.mallory, "lastname")).isEqualTo("Après");
        assertThat(column(this.mallory, "description")).isEqualTo("ma description");
        assertThat(column(this.mallory, "locked")).isEqualTo("true");
        assertThat(column(this.mallory, "metadata")).contains("ext-" + this.suffix);
        Mockito.verify(this.keycloak).updateUser(any(), any(User.class));
    }

    @Test
    @DisplayName("l'administrateur (/user/edit) déverrouille Mallory et change le courriel de sa PROPRE fiche : 200")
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
    @DisplayName("soi-même, un administrateur verrouille la fiche PENDANT le patch du nom : le verrou reste, le nom est écrit")
    void aLockPutDuringTheSelfPatchIsKept() {
        FullContext.sql("update s_iam.\"user\" set locked = false where id = '" + this.mallory + "'");
        // Le verrouillage concurrent tombe entre la lecture de la fiche (début de la requête) et l'écriture en base :
        // Keycloak est appelé avant la base, sa doublure verrouille la ligne comme le ferait un administrateur.
        // doAnswer : `when(mock.updateUser(any(), any()))` rejouerait la réponse du @BeforeEach avec des arguments nuls.
        Mockito.doAnswer(inv -> Mono.fromRunnable(() -> FullContext.sql(
                        "update s_iam.\"user\" set locked = true, email = 'verrouillee-" + this.suffix + "@graal.test' where id = '" + this.mallory + "'"))
                .subscribeOn(Schedulers.boundedElastic())
                .thenReturn(inv.getArgument(1))).when(this.keycloak).updateUser(any(), any());

        EntityExchangeResult<String> r = patch(this.mallory, this.malloryRemote, "[{\"op\":\"replace\",\"path\":\"/lastname\",\"value\":\"Après\"}]");

        assertThat(r.getStatus().value()).as(r.getResponseBody()).isEqualTo(200);
        assertThat(column(this.mallory, "lastname")).isEqualTo("Après");
        assertThat(column(this.mallory, "locked")).isEqualTo("true");
        assertThat(column(this.mallory, "email")).isEqualTo("verrouillee-" + this.suffix + "@graal.test");
        // La réponse dit la fiche telle qu'elle est, pas celle lue au début de la requête.
        assertThat(r.getResponseBody()).containsPattern("\"locked\"\\s*:\\s*true");
    }

    @Test
    @DisplayName("prénom de 256 caractères ou nom avec un saut de ligne : 400 USER_FIELD_INVALID nommé, ni base ni Keycloak")
    void namesAreValidatedBeforeAnyWrite() {
        EntityExchangeResult<String> tooLong = patch(this.mallory, this.malloryRemote,
                "[{\"op\":\"replace\",\"path\":\"/firstname\",\"value\":\"" + "a".repeat(256) + "\"}]");
        assertThat(tooLong.getStatus().value()).as(tooLong.getResponseBody()).isEqualTo(400);
        assertThat(tooLong.getResponseBody()).contains("USER_FIELD_INVALID").contains("firstname");

        EntityExchangeResult<String> control = patch(this.mallory, this.malloryRemote,
                "[{\"op\":\"replace\",\"path\":\"/lastname\",\"value\":\"Ligne1\\nLigne2\"}]");
        assertThat(control.getStatus().value()).as(control.getResponseBody()).isEqualTo(400);
        assertThat(control.getResponseBody()).contains("USER_FIELD_INVALID").contains("lastname");

        // L'administrateur passe par la même règle.
        EntityExchangeResult<String> admin = patch(this.mallory, this.adminRemote,
                "[{\"op\":\"replace\",\"path\":\"/lastname\",\"value\":\"" + "b".repeat(256) + "\"}]");
        assertThat(admin.getStatus().value()).as(admin.getResponseBody()).isEqualTo(400);

        assertThat(column(this.mallory, "firstname")).isEqualTo("Mallory");
        assertThat(column(this.mallory, "lastname")).isEqualTo("Avant");
        Mockito.verify(this.keycloak, Mockito.never()).updateUser(any(), any());

        // 255 caractères passent.
        EntityExchangeResult<String> limit = patch(this.mallory, this.malloryRemote,
                "[{\"op\":\"replace\",\"path\":\"/firstname\",\"value\":\"" + "é".repeat(255) + "\"}]");
        assertThat(limit.getStatus().value()).as(limit.getResponseBody()).isEqualTo(200);
        Mockito.verify(this.keycloak).updateUser(any(), argThat(u -> u.getFirstname().length() == 255));
    }
}
