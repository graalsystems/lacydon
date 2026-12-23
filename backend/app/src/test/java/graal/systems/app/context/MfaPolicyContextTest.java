package graal.systems.app.context;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.iam.MfaPolicy;
import graal.systems.iam.adapter.RemoteMfaPolicyAdapter;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.reactive.server.EntityExchangeResult;
import reactor.core.publisher.Mono;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;

/**
 * F8.8 (2026-10-11) on the real context: {@code GET}/{@code PUT /mfa-policy} — {@code /tenant/admin}
 * only (403 before any validation), policy and method validated (400 {@code MFA_POLICY_INVALID}), and for
 * {@code ADMINS} the Keycloak accounts of the Tenant Administrators read from the database are those passed to the
 * identity server. The real realm: {@code KeycloakMfaPolicyLiveTest}.
 */
class MfaPolicyContextTest extends FullContextTest {

    static final MediaType MFA = MediaType.parseMediaType("application/vnd.graal.systems.v1.mfa-policy+json");

    @MockitoBean
    RemoteMfaPolicyAdapter keycloak;

    @BeforeEach
    void seed() {
        FullContext.seedTwoTenants();
        Mockito.when(this.keycloak.applyPolicy(any(), any(), any())).thenReturn(Mono.empty());
        Mockito.when(this.keycloak.findPolicy(any())).thenReturn(Mono.just(new MfaPolicy(MfaPolicy.ADMINS, MfaPolicy.OTP, 1)));
    }

    private EntityExchangeResult<String> put(String subject, String body) {
        return this.client.put().uri("/api/v1/mfa-policy").accept(MFA).contentType(MFA)
                .header("Authorization", "Bearer " + FullContext.userToken(FullContext.REALM_A, subject))
                .header("X-Tenant", FullContext.TENANT_A)
                .bodyValue(body)
                .exchange().expectBody(String.class).returnResult();
    }

    @Test
    @SuppressWarnings("unchecked")
    @DisplayName("ADMINS: the Keycloak accounts of the tenant's Tenant Administrators are sent to the identity server; the policy read back is returned")
    void administratorsArePassed() {
        EntityExchangeResult<String> result = put("sub-a", "{\"policy\":\"admins\",\"method\":\"otp\"}");
        assertThat(result.getStatus().value()).as("reponse: %s", result.getResponseBody()).isEqualTo(200);
        assertThat(result.getResponseBody()).contains("\"policy\":\"ADMINS\"").contains("\"administrators\":1");
        ArgumentCaptor<List<String>> accounts = ArgumentCaptor.forClass(List.class);
        Mockito.verify(this.keycloak).applyPolicy(any(), eq(new MfaPolicy(MfaPolicy.ADMINS, MfaPolicy.OTP, null)), accounts.capture());
        String aliceAccount = FullContext.queryString("select remote_user_id from s_iam.\"user\" where id = 'c7-user-a'");
        assertThat(accounts.getValue()).contains(aliceAccount);
        String caroleAccount = FullContext.queryString("select remote_user_id from s_iam.\"user\" where id = 'c7-user-c'");
        assertThat(accounts.getValue()).doesNotContain(caroleAccount);
    }

    @Test
    @DisplayName("invalid shape: 400 MFA_POLICY_INVALID, no call to the identity server")
    void invalidPoliciesAreRefused() {
        for (String body : new String[]{"{}", "{\"policy\":\"parfois\"}", "{\"policy\":\"ALL\",\"method\":\"sms\"}"}) {
            EntityExchangeResult<String> result = put("sub-a", body);
            assertThat(result.getStatus().value()).as("%s → %s", body, result.getResponseBody()).isEqualTo(400);
            assertThat(result.getResponseBody()).contains("MFA_POLICY_INVALID");
        }
        Mockito.verify(this.keycloak, Mockito.never()).applyPolicy(any(), any(), any());
    }

    @Test
    @DisplayName("without /tenant/admin: 403 on read as on write, even for an invalid body")
    void onlyTheTenantAdministrator() {
        assertThat(put("sub-c", "{\"policy\":\"parfois\"}").getStatus().value()).isEqualTo(403);
        this.client.get().uri("/api/v1/mfa-policy").accept(MFA)
                .header("Authorization", "Bearer " + FullContext.userToken(FullContext.REALM_A, "sub-c"))
                .header("X-Tenant", FullContext.TENANT_A)
                .exchange().expectStatus().isForbidden();
        this.client.get().uri("/api/v1/mfa-policy").accept(MFA)
                .header("Authorization", "Bearer " + FullContext.userToken(FullContext.REALM_A, "sub-a"))
                .header("X-Tenant", FullContext.TENANT_A)
                .exchange().expectStatus().isOk()
                .expectBody().jsonPath("$.policy").isEqualTo("ADMINS");
    }
}
