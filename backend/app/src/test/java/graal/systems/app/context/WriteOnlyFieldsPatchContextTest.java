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
 * Les champs en ÉCRITURE SEULE du contrat, atteints PAR UN PATCH À TRAVERS LE HANDLER (2026-10-05). Un champ
 * WRITE_ONLY est absent du document que patche {@code JsonUtils.applyPatch} : {@code replace /<champ>} y échouait
 * en « no such path ». Pour le secret client d'un fournisseur d'identité (trouvé par graal-20 sur k3d), le report
 * du nouveau secret vers Keycloak n'était donc atteignable par AUCUN PATCH — les tests du gestionnaire, qui
 * passent à côté du handler, ne pouvaient pas le voir. Ici un faux registre Keycloak dit ce qu'il a reçu.
 * Les trois champs WRITE_ONLY (mixins) : {@code client_secret} (remplaçable), {@code data} d'un secret
 * (remplaçable, SecretValueRotationContextTest), {@code password} d'un utilisateur (refus nommé).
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
                + "('" + this.idp + "', '" + FullContext.TENANT_A + "', 'oidc', 'nom', 'client', 'ancien-secret', now(), now())");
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
    @DisplayName("replace /client_secret : Keycloak reçoit le NOUVEAU secret, la base le garde scellé")
    void aNewClientSecretReachesKeycloak() {
        EntityExchangeResult<String> r = patch("/api/v1/identity-providers/" + this.idp, IDP, "sub-a",
                "[{\"op\":\"replace\",\"path\":\"/client_secret\",\"value\":\"nouveau-secret\"}]");
        assertThat(r.getStatus().value()).as(r.getResponseBody()).isEqualTo(200);
        assertThat(r.getResponseBody()).doesNotContain("nouveau-secret");
        ArgumentCaptor<IdentityProvider> sent = ArgumentCaptor.forClass(IdentityProvider.class);
        Mockito.verify(this.keycloak).updateIdentityProvider(any(), sent.capture());
        assertThat(sent.getValue().getClientSecret()).isEqualTo("nouveau-secret");
        assertThat(FullContext.queryString("select client_secret from s_iam.identity_provider where id = '" + this.idp + "'")).startsWith("enc:v2:");
        assertThat(opened()).isEqualTo("nouveau-secret");
    }

    @Test
    @DisplayName("remove /client_secret : 400 IDENTITY_PROVIDER_INVALID, ni Keycloak ni base")
    void theClientSecretIsNotRemovable() {
        EntityExchangeResult<String> r = patch("/api/v1/identity-providers/" + this.idp, IDP, "sub-a", "[{\"op\":\"remove\",\"path\":\"/client_secret\"}]");
        assertThat(r.getStatus().value()).as(r.getResponseBody()).isEqualTo(400);
        assertThat(r.getResponseBody()).contains("IDENTITY_PROVIDER_INVALID");
        Mockito.verify(this.keycloak, Mockito.never()).updateIdentityProvider(any(), any());
        assertThat(opened()).isEqualTo("ancien-secret");
    }

    @Test
    @DisplayName("un PATCH de la seule description ne sollicite pas Keycloak")
    void aDescriptionPatchDoesNotCallKeycloak() {
        EntityExchangeResult<String> r = patch("/api/v1/identity-providers/" + this.idp, IDP, "sub-a",
                "[{\"op\":\"replace\",\"path\":\"/description\",\"value\":\"décrit\"}]");
        assertThat(r.getStatus().value()).as(r.getResponseBody()).isEqualTo(200);
        Mockito.verify(this.keycloak, Mockito.never()).updateIdentityProvider(any(), any());
    }

    @Test
    @DisplayName("replace /password d'un utilisateur, même sur lui-même : 400 USER_PASSWORD_NOT_PATCHABLE")
    void aPasswordIsNotPatched() {
        EntityExchangeResult<String> r = patch("/api/v1/users/c7-user-c", USER, "sub-c", "[{\"op\":\"replace\",\"path\":\"/password\",\"value\":\"x\"}]");
        assertThat(r.getStatus().value()).as(r.getResponseBody()).isEqualTo(400);
        assertThat(r.getResponseBody()).contains("USER_PASSWORD_NOT_PATCHABLE");
    }
}
