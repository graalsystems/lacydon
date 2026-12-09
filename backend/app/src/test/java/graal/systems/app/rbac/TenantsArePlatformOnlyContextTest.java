package graal.systems.app.rbac;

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
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.web.reactive.server.EntityExchangeResult;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@code /api/v1/tenants} est l'API de la PLATEFORME (2026-10-03, signalé par graal-20) : avant, aucun
 * contrôle au-delà de « authentifié » — un utilisateur ordinaire du locataire A listait tous les
 * locataires, supprimait B (realm compris) ou PATCHait ses métadonnées (l'endpoint S3 vers un stockage à
 * lui : exfiltration). Désormais {@code RbacService.isPlatformAdministrator()}, comme les devices, les
 * infrastructures et le catalogue des runtimes ; restent ouverts le lookup public {@code ?attribute=realm}
 * et la lecture de SON propre locataire (secrets caviardés).
 *
 * <p>Non destructif : le PATCH porte {@code []} (aucune opération), et les refus ont lieu avant toute
 * écriture.</p>
 */
class TenantsArePlatformOnlyContextTest extends FullContextTest {

    static final MediaType TENANT = MediaType.parseMediaType("application/vnd.graal.systems.v1.tenant+json");
    static final MediaType PATCH = MediaType.parseMediaType("application/json-patch+json");

    @BeforeEach
    void seed() {
        FullContext.seedTwoTenants();
    }

    private int status(HttpMethod method, String uri, String token, MediaType type, String body) {
        var spec = this.client.method(method).uri(uri).accept(TENANT)
                .header("Authorization", "Bearer " + token).header("X-Tenant", FullContext.TENANT_A);
        EntityExchangeResult<String> result = (body == null ? spec : spec.contentType(type).bodyValue(body))
                .exchange().expectBody(String.class).returnResult();
        return result.getStatus().value();
    }

    @Test
    @DisplayName("un membre sans affectation et un Tenant Administrator de A : 403 sur GET/POST /tenants, PATCH/DELETE de B et de A")
    void onlyThePlatformManagesTenants() {
        String a = FullContext.TENANT_A;
        String b = FullContext.TENANT_B;
        List<String> violations = new ArrayList<>();
        for (String subject : new String[]{"sub-c", "sub-a"}) {
            String token = FullContext.userToken(FullContext.REALM_A, subject);
            check(violations, subject, "GET /tenants", status(HttpMethod.GET, "/api/v1/tenants", token, null, null));
            check(violations, subject, "POST /tenants", status(HttpMethod.POST, "/api/v1/tenants", token, TENANT,
                    "{\"id\":\"intrus\",\"name\":\"intrus\",\"email\":\"i@graal.test\"}"));
            check(violations, subject, "PATCH /tenants/B", status(HttpMethod.PATCH, "/api/v1/tenants/" + b, token, PATCH, "[]"));
            check(violations, subject, "DELETE /tenants/B", status(HttpMethod.DELETE, "/api/v1/tenants/" + b, token, null, null));
            check(violations, subject, "PATCH /tenants/A", status(HttpMethod.PATCH, "/api/v1/tenants/" + a, token, PATCH, "[]"));
            check(violations, subject, "DELETE /tenants/A", status(HttpMethod.DELETE, "/api/v1/tenants/" + a, token, null, null));
        }
        assertThat(violations).as("opérations sur /tenants qui ne rendent pas 403").isEmpty();
        assertThat(FullContext.queryString("select count(*)::text from s_tenant.tenant where id in ('" + a + "', '" + b + "')"))
                .as("les deux locataires existent toujours").isEqualTo("2");
    }

    private static void check(List<String> violations, String who, String what, int status) {
        if (status != 403) {
            violations.add(who + " " + what + " → " + status);
        }
    }

    @Test
    @DisplayName("restent ouverts : le lookup public ?attribute=realm, et SON propre locataire (sans secret) ; celui d'un autre : 404")
    void whatStaysOpen() {
        String carole = FullContext.userToken(FullContext.REALM_A, "sub-c");
        assertThat(this.client.get().uri("/api/v1/tenants/" + FullContext.TENANT_B + "?attribute=realm").accept(TENANT)
                .exchange().expectBody(String.class).returnResult().getStatus().value()).as("lookup public").isEqualTo(200);
        EntityExchangeResult<String> own = this.client.get().uri("/api/v1/tenants/" + FullContext.TENANT_A).accept(TENANT)
                .header("Authorization", "Bearer " + carole).header("X-Tenant", FullContext.TENANT_A)
                .exchange().expectBody(String.class).returnResult();
        assertThat(own.getStatus().value()).as("son locataire").isEqualTo(200);
        assertThat(status(HttpMethod.GET, "/api/v1/tenants/" + FullContext.TENANT_B, carole, null, null)).as("celui d'un autre").isEqualTo(404);
    }

    @Test
    @DisplayName("l'administrateur de la plateforme liste tous les locataires")
    void thePlatformSeesAll() {
        String body = this.client.get().uri("/api/v1/tenants").accept(TENANT)
                .header("Authorization", "Bearer " + FullContext.platformAdminToken()).header("X-Tenant", FullContext.ADMIN_TENANT)
                .exchange().expectStatus().isOk().expectBody(String.class).returnResult().getResponseBody();
        assertThat(body).contains(FullContext.TENANT_A, FullContext.TENANT_B);
    }

    @Test
    @DisplayName("PATCH par la plateforme : une clé de métadonnées secrète NOUVELLE est scellée en base et jamais rendue ; son locataire ne la lit pas non plus")
    void aNewSecretKeyIsSealed() {
        String admin = FullContext.platformAdminToken();
        String body = this.client.patch().uri("/api/v1/tenants/" + FullContext.TENANT_A).accept(TENANT).contentType(PATCH)
                .header("Authorization", "Bearer " + admin).header("X-Tenant", FullContext.ADMIN_TENANT)
                .bodyValue("[{\"op\":\"add\",\"path\":\"/metadata/registry-password\",\"value\":\"sonde-en-clair\"}]")
                .exchange().expectStatus().isOk().expectBody(String.class).returnResult().getResponseBody();
        assertThat(body).doesNotContain("sonde-en-clair");
        assertThat(FullContext.queryString("select metadata::jsonb ->> 'registry-password' from s_tenant.tenant where id = '" + FullContext.TENANT_A + "'"))
                .as("en base").startsWith("enc:v2:");
        String own = this.client.get().uri("/api/v1/tenants/" + FullContext.TENANT_A).accept(TENANT)
                .header("Authorization", "Bearer " + FullContext.userToken(FullContext.REALM_A, "sub-c")).header("X-Tenant", FullContext.TENANT_A)
                .exchange().expectStatus().isOk().expectBody(String.class).returnResult().getResponseBody();
        assertThat(own).doesNotContain("sonde-en-clair").doesNotContain("enc:v2:");
    }
}
