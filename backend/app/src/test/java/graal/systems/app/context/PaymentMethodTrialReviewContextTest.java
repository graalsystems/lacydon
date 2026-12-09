package graal.systems.app.context;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.web.reactive.server.EntityExchangeResult;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Revue de sécurité de l'essai sans fin (PR #657, 2026-11-07), de bout en bout : vrai contexte, vraie base, vrai RBAC.
 * <ul>
 *   <li>un administrateur HUMAIN de la plateforme (utilisateur du locataire {@code graal-admin}, realm {@code admin})
 *       pose un essai sans fin sur le locataire A et en change l'échéance ;</li>
 *   <li>le jeton MACHINE de la plateforme ({@code platform-admin}) ne pose pas d'essai sans fin : 403 ;</li>
 *   <li>l'administrateur du locataire A : {@code /details/expire} seul, puis {@code /details/amount} seul → 403 ;
 *       {@code /status} ou {@code /id} → 400, rien d'écrit.</li>
 * </ul>
 */
class PaymentMethodTrialReviewContextTest extends FullContextTest {

    static final MediaType PAYMENT_METHOD = MediaType.parseMediaType("application/vnd.graal.systems.v1.paymentmethod+json");
    static final MediaType PATCH = MediaType.parseMediaType("application/json-patch+json;charset=UTF-8");
    static final String A = FullContext.TENANT_A;
    static final String PLATFORM_USER = "c7-user-plateforme";
    static final String PLATFORM_SUBJECT = "sub-plateforme-humaine";
    static final ObjectMapper JSON = JsonMapper.builder().build();

    private final List<String> paymentMethods = new ArrayList<>();

    @BeforeEach
    void seed() {
        FullContext.seedTwoTenants();
        cleanUp();
        FullContext.sql("insert into s_iam.\"user\"(id, tenant_id, remote_user_id, username, password, email, locked, created, updated) values "
                + "('" + PLATFORM_USER + "', '" + FullContext.ADMIN_TENANT + "', '" + PLATFORM_SUBJECT + "', 'plateforme', "
                + "'***************', 'plateforme@graal.test', false, now(), now()) on conflict do nothing");
    }

    @AfterEach
    void cleanUp() {
        List<String> statements = new ArrayList<>();
        for (String id : this.paymentMethods) {
            statements.add("delete from s_billing.payment_method where id = '" + id + "'");
        }
        FullContext.sql(statements.toArray(String[]::new));
        this.paymentMethods.clear();
    }

    private EntityExchangeResult<byte[]> call(HttpMethod method, String uri, String token, String tenant, MediaType contentType, String body) {
        var spec = this.client.method(method).uri(uri).accept(PAYMENT_METHOD)
                .header("X-Tenant", tenant)
                .header("X-Real-IP", "203.0.113.7")
                .header("Authorization", "Bearer " + token);
        return (body == null ? spec : spec.contentType(contentType).bodyValue(body))
                .exchange().expectBody(byte[].class).returnResult();
    }

    private static JsonNode json(EntityExchangeResult<byte[]> result) {
        return JSON.readTree(result.getResponseBody() == null ? new byte[]{'{', '}'} : result.getResponseBody());
    }

    private static String body(EntityExchangeResult<byte[]> result) {
        return result.getResponseBody() == null ? "" : new String(result.getResponseBody(), StandardCharsets.UTF_8);
    }

    private static String alice() {
        return FullContext.userToken(FullContext.REALM_A, "sub-a");
    }

    private static String humanPlatformAdministrator() {
        return FullContext.userToken("admin", PLATFORM_SUBJECT);
    }

    private EntityExchangeResult<byte[]> patch(String token, String id, String operations) {
        return call(HttpMethod.PATCH, "/api/v1/paymentmethods/" + id, token, A, PATCH, operations);
    }

    private String unlimitedTrialOnA() {
        EntityExchangeResult<byte[]> created = call(HttpMethod.POST, "/api/v1/paymentmethods", humanPlatformAdministrator(), A,
                PAYMENT_METHOD, "{\"details\":{\"type\":\"trial\",\"unlimited\":true}}");
        assertThat(created.getStatus().value()).as(body(created)).isEqualTo(201);
        String id = json(created).get("id").asString();
        this.paymentMethods.add(id);
        assertThat(json(created).get("details").get("unlimited").asBoolean()).isTrue();
        return id;
    }

    private String storedDetails(String id) {
        return FullContext.queryString("select details from s_billing.payment_method where id = '" + id + "'");
    }

    @Test
    @DisplayName("administrateur HUMAIN de la plateforme : essai sans fin posé sur A, échéance changée, même identifiant")
    void aHumanPlatformAdministratorSetsAndChangesTheTrial() {
        String id = unlimitedTrialOnA();
        EntityExchangeResult<byte[]> bounded = patch(humanPlatformAdministrator(), id,
                "[{\"op\":\"replace\",\"path\":\"/details\",\"value\":{\"type\":\"trial\",\"expire\":\"2099-01-01T23:59:59Z\","
                        + "\"amount\":{\"amount\":\"500.00\",\"currency\":\"EUR\"}}}]");
        assertThat(bounded.getStatus().value()).as(body(bounded)).isEqualTo(200);
        assertThat(json(bounded).get("id").asString()).isEqualTo(id);
        assertThat(storedDetails(id)).contains("2099-01-01");
    }

    @Test
    @DisplayName("jeton MACHINE de la plateforme (platform-admin) : pas d'essai sans fin, 403")
    void thePlatformMachineTokenCannotCreateAnUnlimitedTrial() {
        EntityExchangeResult<byte[]> created = call(HttpMethod.POST, "/api/v1/paymentmethods", FullContext.platformAdminToken(),
                FullContext.ADMIN_TENANT, PAYMENT_METHOD, "{\"details\":{\"type\":\"trial\",\"unlimited\":true}}");
        if (created.getStatus().value() == 201) {
            this.paymentMethods.add(json(created).get("id").asString());
        }
        assertThat(created.getStatus().value()).as(body(created)).isEqualTo(403);
    }

    @Test
    @DisplayName("administrateur du locataire : /details/expire seul → 403, /details/amount seul → 403, rien d'écrit")
    void aTenantAdministratorCannotPatchOneBoundOfTheTrial() {
        String id = unlimitedTrialOnA();
        String before = storedDetails(id);

        EntityExchangeResult<byte[]> expire = patch(alice(), id,
                "[{\"op\":\"add\",\"path\":\"/details/expire\",\"value\":\"2099-01-01T23:59:59Z\"}]");
        assertThat(expire.getStatus().value()).as(body(expire)).isEqualTo(403);

        EntityExchangeResult<byte[]> amount = patch(alice(), id,
                "[{\"op\":\"add\",\"path\":\"/details/amount\",\"value\":{\"amount\":\"1.00\",\"currency\":\"EUR\"}}]");
        assertThat(amount.getStatus().value()).as(body(amount)).isEqualTo(403);

        assertThat(storedDetails(id)).isEqualTo(before);
    }

    @Test
    @DisplayName("/status et /id ne se patchent pas : 400, rien d'écrit")
    void statusAndIdAreNotPatchable() {
        String id = unlimitedTrialOnA();
        String before = storedDetails(id);

        EntityExchangeResult<byte[]> status = patch(alice(), id, "[{\"op\":\"replace\",\"path\":\"/status\",\"value\":\"failed\"}]");
        assertThat(status.getStatus().value()).as(body(status)).isEqualTo(400);

        EntityExchangeResult<byte[]> other = patch(humanPlatformAdministrator(), id,
                "[{\"op\":\"replace\",\"path\":\"/id\",\"value\":\"c7-un-autre-moyen\"}]");
        assertThat(other.getStatus().value()).as(body(other)).isEqualTo(400);

        assertThat(storedDetails(id)).isEqualTo(before);
        assertThat(FullContext.queryString("select status from s_billing.payment_method where id = '" + id + "'")).isNotEqualTo("failed");
    }
}
