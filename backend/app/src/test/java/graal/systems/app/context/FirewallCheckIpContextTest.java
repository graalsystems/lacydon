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
import org.springframework.http.MediaType;
import org.springframework.test.web.reactive.server.EntityExchangeResult;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@code GET /firewall/rules/check/{ip}} (2026-10-06) : le sens était comparé à {@code "Ingress"} (majuscule),
 * le contrat, la console et la validation écrivent {@code ingress} — aucune règle n'accordait rien. Désormais une
 * règle ENTRANTE du locataire dont la source contient l'adresse l'autorise, quelle que soit la casse stockée ;
 * une sortante n'accorde jamais rien ici ; la règle d'un autre locataire non plus.
 */
class FirewallCheckIpContextTest extends FullContextTest {

    static final MediaType RULE = MediaType.parseMediaType("application/vnd.graal.systems.v1.firewall.rule+json");

    private final String suffix = UUID.randomUUID().toString();

    @BeforeEach
    void seed() {
        FullContext.seedTwoTenants();
        FullContext.sql("insert into s_firewall.firewall_rule(id, tenant_id, type, source, target, ports, protocol, description, created, updated) values "
                + rule("in-a", FullContext.TENANT_A, "ingress", "203.0.113.0/24", "console") + ", "
                + rule("legacy-a", FullContext.TENANT_A, "Ingress", "100.64.0.0/16", "internal") + ", "
                + rule("out-a", FullContext.TENANT_A, "egress", "198.51.100.0/24", "198.18.0.0/15") + ", "
                + rule("in-b", FullContext.TENANT_B, "ingress", "192.0.2.0/24", "console"));
    }

    private String rule(String name, String tenant, String type, String source, String target) {
        return "('ip-" + name + "-" + this.suffix + "', '" + tenant + "', '" + type + "', '" + source + "', '" + target
                + "', '443', 'tcp', 'checkIp', now(), now())";
    }

    @AfterEach
    void clean() {
        FullContext.sql("delete from s_firewall.firewall_rule where id like 'ip-%-" + this.suffix + "'");
    }

    private EntityExchangeResult<String> check(String subject, String ip) {
        return this.client.get().uri("/api/v1/firewall/rules/check/" + ip).accept(RULE)
                .header("X-Tenant", FullContext.TENANT_A).header("Authorization", "Bearer " + FullContext.userToken(FullContext.REALM_A, subject))
                .exchange().expectBody(String.class).returnResult();
    }

    private boolean granted(String ip) {
        EntityExchangeResult<String> r = check("sub-a", ip);
        assertThat(r.getStatus().value()).as(r.getResponseBody()).isEqualTo(200);
        return r.getResponseBody().replace(" ", "").contains("\"granted\":true");
    }

    @Test
    @DisplayName("une entrante qui contient l'adresse l'autorise (aussi une ligne legacy « Ingress ») ; une adresse hors de toute source est refusée")
    void aMatchingIngressRuleGrants() {
        assertThat(granted("203.0.113.7")).isTrue();
        assertThat(granted("100.64.3.4")).as("sens stocké « Ingress » : normalisé").isTrue();
        assertThat(granted("203.0.114.7")).isFalse();
    }

    @Test
    @DisplayName("une sortante n'accorde jamais rien, ni par sa source ni par sa cible")
    void anEgressRuleNeverGrants() {
        assertThat(granted("198.51.100.9")).isFalse();
        assertThat(granted("198.18.0.1")).isFalse();
    }

    @Test
    @DisplayName("la règle d'un autre locataire n'accorde rien")
    void anotherTenantsRuleNeverGrants() {
        assertThat(granted("192.0.2.5")).isFalse();
    }

    @Test
    @DisplayName("un nom (résolution DNS) est refusé en 400 ; sans /tenant/admin, 403")
    void hostnameAndRight() {
        assertThat(check("sub-a", "example.org").getStatus().value()).isEqualTo(400);
        assertThat(check("sub-c", "203.0.113.7").getStatus().value()).isEqualTo(403);
    }
}
