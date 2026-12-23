package graal.systems.system;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.app.context.FullContext;
import graal.systems.app.context.FullContextTest;
import graal.systems.system.adapter.ManagedKdcSchedulerAdapter;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.reactive.server.EntityExchangeResult;
import reactor.core.publisher.Mono;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;

/**
 * Lot KG3 in the REAL graal-api (security chain, RBAC, database, contract): {@code /kerberos/kdc/trusts}. Only
 * the Kubernetes scheduler is mocked; it records the list of trusts that each patch of the Deployment carries
 * ({@code GRAAL_KDC_TRUSTS}). The password returned by the route is the one the image derives
 * ({@code KdcKeysTest} proves the equality of the keys against the real image).
 */
class ManagedKdcTrustContextTest extends FullContextTest {

    static final String KDC_ID = "kdc-trust-" + UUID.randomUUID().toString().substring(0, 8);
    static final String SECRET_ID = "kdc-root-t-" + UUID.randomUUID().toString().substring(0, 8);
    static final String REALM = "C7-TRUST.GRAAL";
    static final String AD = "AD.C7.TEST";
    private static final String ROOT = KdcKeysTest.randomRoot();
    private static final JsonMapper JSON = JsonMapper.builder().build();

    @MockitoBean
    ManagedKdcSchedulerAdapter scheduler;

    /** The GRAAL_KDC_TRUSTS of every patch of the Deployment, in order. */
    private final List<String> patched = new CopyOnWriteArrayList<>();

    @BeforeEach
    void seed() {
        FullContext.seedTwoTenants();
        String a = FullContext.TENANT_A;
        FullContext.sql(
                "delete from s_system.kerberos_kdc where tenant_id = '" + a + "'",
                "insert into s_system.secret(id, tenant_id, name, data, created, updated, labels) values ('" + SECRET_ID + "', '" + a
                        + "', 'Root key of the managed Kerberos KDC', '" + Base64.getEncoder().encodeToString(ROOT.getBytes(StandardCharsets.US_ASCII))
                        + "', now(), now(), '{\"kerberos_kdc\":\"" + KDC_ID + "\"}') on conflict (id) do update set data = excluded.data",
                "insert into s_system.kerberos_kdc(id, tenant_id, infrastructure_id, realm, root_secret_id, sso_users, proxy_id, created, updated) values ('"
                        + KDC_ID + "', '" + a + "', 'infra-trust', '" + REALM + "', '" + SECRET_ID + "', false, '1b2c3d4e5f60718293a4b5c6d7e8f90a', now(), now())");
        this.patched.clear();
        Mockito.when(this.scheduler.unavailable()).thenReturn(null);
        Mockito.when(this.scheduler.locate(any(), any())).thenAnswer(inv -> {
            ManagedKdc kdc = inv.getArgument(1);
            kdc.setHost("kdc-trust.tenant-a.svc.cluster.local");
            return Mono.just(kdc);
        });
        Mockito.when(this.scheduler.updatePrincipals(any(), any(), anyList())).thenAnswer(inv -> {
            ManagedKdc kdc = inv.getArgument(1);
            this.patched.add(kdc.getTrustEntries());
            return Mono.empty();
        });
    }

    @AfterEach
    void clean() {
        FullContext.sql("delete from s_system.kerberos_kdc where tenant_id = '" + FullContext.TENANT_A + "'",
                "delete from s_system.secret where id = '" + SECRET_ID + "'");
    }

    private static String alice() {
        return "Bearer " + FullContext.token(FullContext.REALM_A, "sub-a", FullContext.UI_CLIENT, Map.of("preferred_username", "alice"));
    }

    private static String carole() {
        return "Bearer " + FullContext.token(FullContext.REALM_A, "sub-c", FullContext.UI_CLIENT, Map.of("preferred_username", "carole"));
    }

    private EntityExchangeResult<String> call(String method, String path, String authorization, String body) {
        var spec = this.client.method(org.springframework.http.HttpMethod.valueOf(method)).uri("/api/v1/kerberos/kdc" + path)
                .accept(MediaType.APPLICATION_JSON).header("X-Tenant", FullContext.TENANT_A).header("Authorization", authorization);
        if (body != null) {
            spec.contentType(MediaType.APPLICATION_JSON).bodyValue(body);
        }
        return spec.exchange().expectBody(String.class).returnResult();
    }

    private static void status(EntityExchangeResult<String> r, int expected, String code) {
        assertThat(r.getStatus().value()).as(r.getResponseBody()).isEqualTo(expected);
        if (code != null) {
            assertThat(r.getResponseBody()).contains(code);
        }
    }

    private static JsonNode json(EntityExchangeResult<String> r) {
        return JSON.readTree(r.getResponseBody());
    }

    private static String password(int kvno) {
        return KdcKeys.trustPassword(ROOT, REALM, AD, kvno);
    }

    @Test
    @DisplayName("create, read, rotate (with then without the previous one), delete, recreate: password returned once, never read back, never in the database; kvno never reused; each patch carries the list")
    void lifecycle() {
        EntityExchangeResult<String> created = call("POST", "/trusts", alice(), "{\"partner_realm\":\"" + AD + "\"}");
        status(created, 201, null);
        assertThat(created.getResponseHeaders().getCacheControl()).isEqualTo("no-store");
        JsonNode body = json(created);
        String id = body.get("trust").get("id").asText();
        assertThat(body.get("trust").get("partner_realm").asText()).isEqualTo(AD);
        assertThat(body.get("trust").get("direction").asText()).isEqualTo("in");
        assertThat(body.get("trust").get("principal").asText()).isEqualTo("krbtgt/" + REALM + "@" + AD);
        assertThat(body.get("trust").get("kvno").asInt()).isEqualTo(1);
        assertThat(body.get("trust").has("previous_kvno")).isFalse();
        assertThat(body.get("trust").get("enctypes").toString()).isEqualTo("[\"aes256-cts-hmac-sha1-96\",\"aes128-cts-hmac-sha1-96\"]");
        assertThat(body.get("trust_password").asText()).isEqualTo(password(1));
        assertThat(body.get("partner_krb5_conf").asText()).contains("kdc = kdc-trust.tenant-a.svc.cluster.local:88")
                .contains("    " + AD + " = {\n        " + REALM + " = .\n    }");
        assertThat(this.patched).containsExactly(AD + ":in:1");

        EntityExchangeResult<String> list = call("GET", "/trusts", alice(), null);
        status(list, 200, AD);
        assertThat(list.getResponseBody()).doesNotContain(password(1)).doesNotContain("trust_password");
        String row = FullContext.queryString("select row_to_json(t)::text from s_system.kerberos_trust t where id = '" + id + "'");
        assertThat(row).contains(AD).doesNotContain(password(1));

        // Rotation without interruption: kvno 2, kvno 1 kept.
        EntityExchangeResult<String> rotated = call("POST", "/trusts/" + id + "/rotate", alice(), null);
        status(rotated, 200, null);
        assertThat(rotated.getResponseHeaders().getCacheControl()).isEqualTo("no-store");
        assertThat(json(rotated).get("trust").get("kvno").asInt()).isEqualTo(2);
        assertThat(json(rotated).get("trust").get("previous_kvno").asInt()).isEqualTo(1);
        assertThat(json(rotated).get("trust_password").asText()).isEqualTo(password(2)).isNotEqualTo(password(1));
        // After a leak: the previous one is no longer served.
        EntityExchangeResult<String> leaked = call("POST", "/trusts/" + id + "/rotate", alice(), "{\"keep_previous\":false}");
        status(leaked, 200, null);
        assertThat(json(leaked).get("trust").get("kvno").asInt()).isEqualTo(3);
        assertThat(json(leaked).get("trust").has("previous_kvno")).isFalse();
        status(call("POST", "/trusts/" + id + "/rotate", alice(), "{\"keep_previous\":\"yes\"}"), 400, "KERBEROS_TRUST_INVALID");
        status(call("POST", "/trusts/" + id + "/rotate", alice(), "{\"kvno\":1}"), 400, "KERBEROS_TRUST_INVALID");
        assertThat(this.patched).containsExactly(AD + ":in:1", AD + ":in:2:1", AD + ":in:3");

        status(call("DELETE", "/trusts/" + id, alice(), null), 204, null);
        assertThat(this.patched.getLast()).isEmpty();
        status(call("GET", "/trusts", alice(), null), 200, "[]");
        status(call("DELETE", "/trusts/" + id, alice(), null), 404, "KERBEROS_TRUST_NOT_FOUND");
        status(call("POST", "/trusts/" + id + "/rotate", alice(), null), 404, "KERBEROS_TRUST_NOT_FOUND");

        // Recreated: a kvno never served for this partner, hence a password different from all those returned.
        EntityExchangeResult<String> again = call("POST", "/trusts", alice(), "{\"partner_realm\":\"" + AD + "\",\"direction\":\"in\"}");
        status(again, 201, null);
        assertThat(json(again).get("trust").get("kvno").asInt()).isEqualTo(4);
        assertThat(json(again).get("trust_password").asText()).isEqualTo(password(4));
        assertThat(this.patched.getLast()).isEqualTo(AD + ":in:4");
    }

    @Test
    @DisplayName("refusals: member 403 before the body; out/both 501; invalid partner, the realm of the KDC, unknown field 400; duplicate and sixth 409; image absent 501; no KDC 404")
    void refusals() {
        status(call("GET", "/trusts", carole(), null), 403, "UNAUTHORIZED");
        status(call("POST", "/trusts", carole(), "{\"nonsense\":"), 403, "UNAUTHORIZED");
        status(call("POST", "/trusts/x/rotate", carole(), null), 403, "UNAUTHORIZED");
        status(call("DELETE", "/trusts/x", carole(), null), 403, "UNAUTHORIZED");
        for (String direction : List.of("out", "both")) {
            status(call("POST", "/trusts", alice(), "{\"partner_realm\":\"" + AD + "\",\"direction\":\"" + direction + "\"}"), 501, "kerberos.trust.outbound");
        }
        status(call("POST", "/trusts", alice(), "{\"partner_realm\":\"" + AD + "\",\"direction\":\"sideways\"}"), 400, "KERBEROS_TRUST_INVALID");
        status(call("POST", "/trusts", alice(), "{\"partner_realm\":\"ad.c7.test\"}"), 400, "KERBEROS_TRUST_INVALID");
        status(call("POST", "/trusts", alice(), "{\"partner_realm\":\"" + REALM + "\"}"), 400, "KERBEROS_TRUST_INVALID");
        status(call("POST", "/trusts", alice(), "{\"partner_realm\":\"" + AD + "\",\"trust_password\":\"mine\"}"), 400, "KERBEROS_TRUST_INVALID");
        status(call("POST", "/trusts", alice(), "{}"), 400, "MISSING_PARAMETER");
        assertThat(this.patched).isEmpty();

        status(call("POST", "/trusts", alice(), "{\"partner_realm\":\"" + AD + "\"}"), 201, null);
        status(call("POST", "/trusts", alice(), "{\"partner_realm\":\"" + AD + "\"}"), 409, "KERBEROS_TRUST_ALREADY_EXISTS");
        for (int i = 2; i <= 5; i++) {
            status(call("POST", "/trusts", alice(), "{\"partner_realm\":\"P" + i + ".C7.TEST\"}"), 201, null);
        }
        status(call("POST", "/trusts", alice(), "{\"partner_realm\":\"P6.C7.TEST\"}"), 409, "KERBEROS_TRUST_LIMIT");
        assertThat(this.patched.getLast().split(" ")).hasSize(5);

        Mockito.when(this.scheduler.unavailable()).thenReturn("graal.kerberos.kdc.image is empty");
        status(call("POST", "/trusts", alice(), "{\"partner_realm\":\"P7.C7.TEST\"}"), 501, "kerberos.kdc");
        Mockito.when(this.scheduler.unavailable()).thenReturn(null);

        FullContext.sql("delete from s_system.kerberos_kdc where id = '" + KDC_ID + "'");
        status(call("GET", "/trusts", alice(), null), 404, "KERBEROS_KDC_NOT_FOUND");
        status(call("POST", "/trusts", alice(), "{\"partner_realm\":\"" + AD + "\"}"), 404, "KERBEROS_KDC_NOT_FOUND");
        assertThat(FullContext.queryString("select count(*) from s_system.kerberos_trust where kdc_id = '" + KDC_ID + "'")).isEqualTo("0");
    }

    @Test
    @DisplayName("patch refused: the trust is removed (its kvno burned, its password never shown); the next one takes the following kvno")
    void aRefusedPatchRetiresTheTrust() {
        Mockito.doReturn(Mono.error(StandardErrorCodes.KERBEROS_KDC_NOT_FOUND.wrapAsException()))
                .when(this.scheduler).updatePrincipals(any(), any(), anyList());
        EntityExchangeResult<String> refused = call("POST", "/trusts", alice(), "{\"partner_realm\":\"" + AD + "\"}");
        assertThat(refused.getStatus().is2xxSuccessful()).isFalse();
        assertThat(refused.getResponseBody()).doesNotContain(password(1));
        assertThat(FullContext.queryString("select count(*) from s_system.kerberos_trust where kdc_id = '" + KDC_ID + "' and retired is null")).isEqualTo("0");
        Mockito.doReturn(Mono.empty()).when(this.scheduler).updatePrincipals(any(), any(), anyList());
        EntityExchangeResult<String> created = call("POST", "/trusts", alice(), "{\"partner_realm\":\"" + AD + "\"}");
        status(created, 201, null);
        assertThat(json(created).get("trust").get("kvno").asInt()).isEqualTo(2);
    }
}
