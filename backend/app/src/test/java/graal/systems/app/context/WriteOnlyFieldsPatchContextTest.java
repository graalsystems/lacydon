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
import graal.systems.iam.IdentityProvider;
import graal.systems.iam.adapter.LocalIdentityProviderRepositoryAdapter;
import graal.systems.iam.adapter.RemoteIdentityProviderRegistryAdapter;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.reactive.server.EntityExchangeResult;
import reactor.core.publisher.Mono;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;

/**
 * The WRITE-ONLY fields of the contract, reached BY A PATCH THROUGH THE HANDLER (2026-10-05). A
 * WRITE_ONLY field is absent from the document that {@code JsonUtils.applyPatch} patches: {@code replace
 * /<field>} failed there with "no such path". For the client secret of an identity provider (found by graal-20
 * on k3d), the carry-over of the new secret to Keycloak was therefore reachable by NO PATCH — the manager
 * tests, which go around the handler, could not see it. Here a fake Keycloak registry says what it received.
 * The three WRITE_ONLY fields (mixins): {@code client_secret} (replaceable), {@code data} of a secret
 * (replaceable, SecretValueRotationContextTest), {@code password} of a user (explicit refusal).
 */
class WriteOnlyFieldsPatchContextTest extends FullContextTest {

    static final MediaType IDP = MediaType.parseMediaType("application/vnd.graal.systems.v1.identity-provider+json");
    static final MediaType USER = MediaType.parseMediaType("application/vnd.graal.systems.v1.user+json");
    static final MediaType PATCH = MediaType.parseMediaType("application/json-patch+json");

    @MockitoBean
    RemoteIdentityProviderRegistryAdapter keycloak;

    private final String idp = "idp-wo-" + UUID.randomUUID();

    @BeforeEach
    void seed() {
        FullContext.seedTwoTenants();
        Mockito.when(this.keycloak.updateIdentityProvider(any(), any())).thenReturn(Mono.empty());
        FullContext.sql("insert into s_iam.identity_provider(id, tenant_id, type, name, client_id, client_secret, created, updated) values "
                + "('" + this.idp + "', '" + FullContext.TENANT_A + "', 'oidc', 'name', 'client', 'old-secret', now(), now())");
    }

    @AfterEach
    void clean() {
        FullContext.sql("delete from s_iam.identity_provider where id = '" + this.idp + "'");
    }

    private EntityExchangeResult<String> patch(String uri, MediaType accept, String subject, String body) {
        return this.client.patch().uri(uri).accept(accept).contentType(PATCH)
                .header("X-Tenant", FullContext.TENANT_A).header("Authorization", "Bearer " + FullContext.userToken(FullContext.REALM_A, subject))
                .bodyValue(body).exchange().expectBody(String.class).returnResult();
    }

    private String opened() {
        Tenant tenant = new Tenant();
        tenant.setId(FullContext.TENANT_A);
        return this.context.getBean(LocalIdentityProviderRepositoryAdapter.class).findIdentityProviderById(tenant, this.idp).block().getClientSecret();
    }

    @Test
    @DisplayName("replace /client_secret: Keycloak receives the NEW secret, the database keeps it sealed")
    void aNewClientSecretReachesKeycloak() {
        EntityExchangeResult<String> r = patch("/api/v1/identity-providers/" + this.idp, IDP, "sub-a",
                "[{\"op\":\"replace\",\"path\":\"/client_secret\",\"value\":\"new-secret\"}]");
        assertThat(r.getStatus().value()).as(r.getResponseBody()).isEqualTo(200);
        assertThat(r.getResponseBody()).doesNotContain("new-secret");
        ArgumentCaptor<IdentityProvider> sent = ArgumentCaptor.forClass(IdentityProvider.class);
        Mockito.verify(this.keycloak).updateIdentityProvider(any(), sent.capture());
        assertThat(sent.getValue().getClientSecret()).isEqualTo("new-secret");
        assertThat(FullContext.queryString("select client_secret from s_iam.identity_provider where id = '" + this.idp + "'")).startsWith("enc:v2:");
        assertThat(opened()).isEqualTo("new-secret");
    }

    @Test
    @DisplayName("remove /client_secret: 400 IDENTITY_PROVIDER_INVALID, neither Keycloak nor database")
    void theClientSecretIsNotRemovable() {
        EntityExchangeResult<String> r = patch("/api/v1/identity-providers/" + this.idp, IDP, "sub-a", "[{\"op\":\"remove\",\"path\":\"/client_secret\"}]");
        assertThat(r.getStatus().value()).as(r.getResponseBody()).isEqualTo(400);
        assertThat(r.getResponseBody()).contains("IDENTITY_PROVIDER_INVALID");
        Mockito.verify(this.keycloak, Mockito.never()).updateIdentityProvider(any(), any());
        assertThat(opened()).isEqualTo("old-secret");
    }

    @Test
    @DisplayName("a PATCH of the description alone does not call Keycloak")
    void aDescriptionPatchDoesNotCallKeycloak() {
        EntityExchangeResult<String> r = patch("/api/v1/identity-providers/" + this.idp, IDP, "sub-a",
                "[{\"op\":\"replace\",\"path\":\"/description\",\"value\":\"described\"}]");
        assertThat(r.getStatus().value()).as(r.getResponseBody()).isEqualTo(200);
        Mockito.verify(this.keycloak, Mockito.never()).updateIdentityProvider(any(), any());
    }

    @Test
    @DisplayName("replace /password of a user, even of oneself: 400 USER_PASSWORD_NOT_PATCHABLE")
    void aPasswordIsNotPatched() {
        EntityExchangeResult<String> r = patch("/api/v1/users/c7-user-c", USER, "sub-c", "[{\"op\":\"replace\",\"path\":\"/password\",\"value\":\"x\"}]");
        assertThat(r.getStatus().value()).as(r.getResponseBody()).isEqualTo(400);
        assertThat(r.getResponseBody()).contains("USER_PASSWORD_NOT_PATCHABLE");
    }
}
