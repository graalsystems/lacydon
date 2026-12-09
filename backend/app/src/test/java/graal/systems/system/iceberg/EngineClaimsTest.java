package graal.systems.system.iceberg;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import com.nimbusds.jwt.JWTClaimsSet;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * ADR 0104, lot 2, D2 : un jeton de moteur dédié ne vaut que pour SON locataire et SON principal ; un autre locataire
 * (donc un autre espace) est refusé par le relais.
 */
class EngineClaimsTest {

    private static JWTClaimsSet claims(String subject, String tenant, String dwh) {
        return new JWTClaimsSet.Builder().subject(subject).claim("graal_tenant", tenant).claim("graal_engine", dwh).build();
    }

    @Test
    @DisplayName("jeton de moteur : accepté pour son locataire, refusé pour un autre, pour un autre entrepôt et sans lien sujet/entrepôt")
    void engineClaimsAreBoundToTheTenantAndThePrincipal() {
        JWTClaimsSet ok = claims("acme~engine-d1", "acme", "d1");
        assertThat(IcebergOidcEndpoints.engineClaims(ok, "acme")).isTrue();
        assertThat(IcebergOidcEndpoints.engineClaims(ok, "autre")).isFalse();
        // sujet d'un autre entrepôt, ou d'un utilisateur : refusé
        assertThat(IcebergOidcEndpoints.engineClaims(claims("acme~engine-d2", "acme", "d1"), "acme")).isFalse();
        assertThat(IcebergOidcEndpoints.engineClaims(claims("acme~u1", "acme", "d1"), "acme")).isFalse();
        assertThat(IcebergOidcEndpoints.engineClaims(claims("acme~engine-", "acme", ""), "acme")).isFalse();
        assertThat(IcebergOidcEndpoints.engineClaims(new JWTClaimsSet.Builder().subject("acme~engine-d1").build(), "acme")).isFalse();
    }

    @Test
    @DisplayName("ADR 0113, suite 1 : les privilèges d'un moteur — lire, créer et écrire des tables, TABLE_DROP ; ni gestion, ni namespace créé, ni propriétés écrites")
    void enginePrivilegesAreExactlyTheLakeTableOnes() {
        assertThat(PolarisCatalog.ENGINE_PRIVILEGES).containsExactlyInAnyOrder("NAMESPACE_LIST", "NAMESPACE_READ_PROPERTIES",
                "TABLE_READ_DATA", "TABLE_CREATE", "TABLE_WRITE_DATA", "TABLE_DROP");
        assertThat(PolarisCatalog.ENGINE_PRIVILEGES).noneMatch(p -> p.startsWith("CATALOG_") || p.endsWith("_MANAGE_GRANTS")
                || p.equals("NAMESPACE_CREATE") || p.equals("NAMESPACE_DROP") || p.contains("WRITE_PROPERTIES") || p.startsWith("VIEW_"));
        // Chaque droit est posé sur le namespace du locataire, aucun sur le catalogue.
        assertThat(PolarisCatalog.engineGrants("t_acme")).allSatisfy(g -> {
            assertThat(g.type()).isEqualTo("namespace");
            assertThat(g.namespace()).containsExactly("t_acme");
        }).hasSize(PolarisCatalog.ENGINE_PRIVILEGES.size());
        assertThat(PolarisCatalog.engineRole("t_acme", "d1")).isEqualTo("t_acme__engine-d1");
    }
}
