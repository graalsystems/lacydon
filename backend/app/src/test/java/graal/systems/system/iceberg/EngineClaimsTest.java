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
 * ADR 0104, lot 2, D2: a dedicated engine token is only valid for ITS tenant and ITS principal; another tenant
 * (hence another space) is refused by the relay.
 */
class EngineClaimsTest {

    private static JWTClaimsSet claims(String subject, String tenant, String dwh) {
        return new JWTClaimsSet.Builder().subject(subject).claim("graal_tenant", tenant).claim("graal_engine", dwh).build();
    }

    @Test
    @DisplayName("engine token: accepted for its tenant, refused for another one, for another warehouse and without a subject/warehouse link")
    void engineClaimsAreBoundToTheTenantAndThePrincipal() {
        JWTClaimsSet ok = claims("acme~engine-d1", "acme", "d1");
        assertThat(IcebergOidcEndpoints.engineClaims(ok, "acme")).isTrue();
        assertThat(IcebergOidcEndpoints.engineClaims(ok, "other")).isFalse();
        // subject of another warehouse, or of a user: refused
        assertThat(IcebergOidcEndpoints.engineClaims(claims("acme~engine-d2", "acme", "d1"), "acme")).isFalse();
        assertThat(IcebergOidcEndpoints.engineClaims(claims("acme~u1", "acme", "d1"), "acme")).isFalse();
        assertThat(IcebergOidcEndpoints.engineClaims(claims("acme~engine-", "acme", ""), "acme")).isFalse();
        assertThat(IcebergOidcEndpoints.engineClaims(new JWTClaimsSet.Builder().subject("acme~engine-d1").build(), "acme")).isFalse();
    }

    @Test
    @DisplayName("ADR 0113, follow-up 1: the privileges of an engine — read, create and write tables, TABLE_DROP; no management, no namespace created, no properties written")
    void enginePrivilegesAreExactlyTheLakeTableOnes() {
        assertThat(PolarisCatalog.ENGINE_PRIVILEGES).containsExactlyInAnyOrder("NAMESPACE_LIST", "NAMESPACE_READ_PROPERTIES",
                "TABLE_READ_DATA", "TABLE_CREATE", "TABLE_WRITE_DATA", "TABLE_DROP");
        assertThat(PolarisCatalog.ENGINE_PRIVILEGES).noneMatch(p -> p.startsWith("CATALOG_") || p.endsWith("_MANAGE_GRANTS")
                || p.equals("NAMESPACE_CREATE") || p.equals("NAMESPACE_DROP") || p.contains("WRITE_PROPERTIES") || p.startsWith("VIEW_"));
        // Each permission is set on the tenant's namespace, none on the catalog.
        assertThat(PolarisCatalog.engineGrants("t_acme")).allSatisfy(g -> {
            assertThat(g.type()).isEqualTo("namespace");
            assertThat(g.namespace()).containsExactly("t_acme");
        }).hasSize(PolarisCatalog.ENGINE_PRIVILEGES.size());
        assertThat(PolarisCatalog.engineRole("t_acme", "d1")).isEqualTo("t_acme__engine-d1");
    }
}
