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
import org.springframework.http.MediaType;
import org.springframework.test.web.reactive.server.EntityExchangeResult;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Le lookup PUBLIC {@code GET /tenants/{id}?attribute=realm}, celui dont la page de connexion a besoin
 * avant toute session (2026-11-04).
 *
 * <p>Il rendait un {@code Map.of(...)} : un locataire sans description ({@code s_tenant.tenant.description}
 * est nullable, et {@code POST /tenants} ne l'exige pas) faisait lever {@code Map.of} — 500 sur la page de
 * connexion de ce locataire ; et l'ordre des champs changeait d'un démarrage à l'autre (l'itération de
 * {@code Map.of} est volontairement aléatoire par JVM, relevé en comparant trois démarrages de la même
 * image). Désormais : une absence n'est pas écrite (NON_EMPTY, ADR 0014), l'ordre est celui du schéma
 * {@code Tenant} du contrat.</p>
 */
class PublicTenantLookupContextTest extends FullContextTest {

    static final MediaType TENANT = MediaType.parseMediaType("application/vnd.graal.systems.v1.tenant+json");

    @BeforeEach
    void seed() {
        FullContext.seedTwoTenants();
    }

    private EntityExchangeResult<String> lookup(String tenantId) {
        return this.client.get().uri("/api/v1/tenants/" + tenantId + "?attribute=realm").accept(TENANT)
                .exchange().expectBody(String.class).returnResult();
    }

    @Test
    @DisplayName("un locataire SANS description : 200, la clé est absente (pas de 500 sur la page de connexion)")
    void aTenantWithoutDescription() {
        // Un locataire à lui : celui du harnais est peut-être déjà dans le cache de TenantManager, qu'une
        // écriture SQL directe n'invalide pas.
        String id = "lookup-sans-description";
        FullContext.sql("insert into s_tenant.tenant(id, type, name, realm, sku, email, description, metadata, created, updated) "
                + "values ('" + id + "', 'standard', 'Sans description', 'realm-sans-description', 'free', "
                + "'s@graal.test', null, '{}', now(), now()) on conflict do nothing");
        try {
            EntityExchangeResult<String> result = lookup(id);
            assertThat(result.getStatus().value()).as(result.getResponseBody()).isEqualTo(200);
            assertThat(result.getResponseBody())
                    .isEqualTo("{\"id\":\"" + id + "\",\"name\":\"Sans description\",\"realm\":\"realm-sans-description\"}");
        } finally {
            FullContext.sql("delete from s_tenant.tenant where id = '" + id + "'");
        }
    }

    @Test
    @DisplayName("l'ordre des champs est celui du contrat (id, name, realm, description), pas celui du hasard")
    void theFieldOrderIsStable() {
        String body = lookup(FullContext.TENANT_A).getResponseBody();
        assertThat(body).startsWith("{\"id\":");
        assertThat(body.indexOf("\"name\"")).isLessThan(body.indexOf("\"realm\""));
        assertThat(body.indexOf("\"realm\"")).isLessThan(body.indexOf("\"description\""));
    }
}
