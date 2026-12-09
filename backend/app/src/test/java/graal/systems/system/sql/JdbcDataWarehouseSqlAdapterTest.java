package graal.systems.system.sql;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.InternalException;
import graal.systems.core.Tenant;
import graal.systems.core.net.DestinationPolicy;
import graal.systems.system.*;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class JdbcDataWarehouseSqlAdapterTest {

    private static final String KEY = java.util.Base64.getEncoder().encodeToString(new byte[48]);

    private JdbcDataWarehouseSqlAdapter adapter(String url) {
        return new JdbcDataWarehouseSqlAdapter(url, "", "483", "iceberg", KEY, "graal-api", "trino", 30);
    }

    @Test
    @DisplayName("dette 43 : une erreur de Trino qui nomme un schéma ou un catalogue d'ailleurs devient le refus uniforme")
    void engineErrorsNamingOutsideObjectsAreUniform() {
        String own = "t_energie_demo";
        // Messages RÉELS de Trino 483 (e2e live du 2026-10-02 et sorties du CLI).
        for (String m : List.of("Query failed (#2026): line 1:46: Schema 't_graal_admin' does not exist",
                "line 1:15: Table 'iceberg.t_autre.temperature_quotidienne' does not exist",
                "line 1:15: Catalog 'system' not found",
                "Schema 'iceberg.t_autre' does not exist",
                "Access Denied: Cannot select from table iceberg.t_autre.x")) {
            assertThat(JdbcDataWarehouseSqlAdapter.namesOutside(m, "iceberg", own)).as(m).isTrue();
        }
        for (String m : List.of("line 1:15: Table 'iceberg.t_energie_demo.absente' does not exist",
                "line 1:15: Table 't_energie_demo.absente' does not exist",
                "line 1:8: Column 'x' cannot be resolved",
                "line 1:1: mismatched input 'SELEC'")) {
            assertThat(JdbcDataWarehouseSqlAdapter.namesOutside(m, "iceberg", own)).as(m).isFalse();
        }
        assertThat(JdbcDataWarehouseSqlAdapter.namesOutside("Schema 'x' does not exist", "iceberg", null)).isFalse();
    }

    /** Une connexion simulée qui rend {@code rows} lignes d'une colonne, chacune valant {@code cell}. */
    private static java.sql.Connection oneColumn(String cell, int rows) throws Exception {
        java.sql.Connection c = org.mockito.Mockito.mock(java.sql.Connection.class);
        java.sql.Statement st = org.mockito.Mockito.mock(java.sql.Statement.class);
        java.sql.ResultSet rs = org.mockito.Mockito.mock(java.sql.ResultSet.class);
        java.sql.ResultSetMetaData md = org.mockito.Mockito.mock(java.sql.ResultSetMetaData.class);
        org.mockito.Mockito.when(c.createStatement()).thenReturn(st);
        org.mockito.Mockito.when(st.executeQuery(org.mockito.ArgumentMatchers.anyString())).thenReturn(rs);
        org.mockito.Mockito.when(rs.getMetaData()).thenReturn(md);
        org.mockito.Mockito.when(md.getColumnCount()).thenReturn(1);
        org.mockito.Mockito.when(md.getColumnLabel(1)).thenReturn("c");
        org.mockito.Mockito.when(md.getColumnTypeName(1)).thenReturn("varchar");
        int[] left = {rows};
        org.mockito.Mockito.when(rs.next()).thenAnswer(i -> left[0]-- > 0);
        org.mockito.Mockito.when(rs.getObject(1)).thenReturn(cell);
        return c;
    }

    @Test
    @DisplayName("ADR 0100 : une requete sur un entrepot gere suit la politique MANAGED (liee a son service), un externe reste STRICT")
    void aManagedWarehouseQueryUsesTheManagedPolicy() throws Exception {
        DataWarehouse managed = new DataWarehouse();
        managed.setId("11111111-2222-4333-8444-555555555555");
        managed.setType("managed");
        managed.setOptions(new PostgreSQLOptions());
        DestinationPolicy.Resolver privateIp = host -> new java.net.InetAddress[]{java.net.InetAddress.getByAddress(new byte[]{10, 0, 0, 7})};
        DestinationPolicy policy = adapter("jdbc:trino://x:8443").policyFor(managed);
        String own = JdbcDataWarehouseSqlAdapter.managedServiceName(managed.getId()) + ".client-ns.svc";
        assertThat(policy.check(own, privateIp)).isEqualTo(own);
        assertThatThrownBy(() -> policy.check("autre.client-ns.svc", privateIp)).isInstanceOf(DestinationPolicy.RefusedDestinationException.class);
        assertThatThrownBy(() -> policy.check(JdbcDataWarehouseSqlAdapter.managedServiceName(managed.getId()) + ".kube-system.svc", privateIp))
                .isInstanceOf(DestinationPolicy.RefusedDestinationException.class);
        DataWarehouse external = new DataWarehouse();
        external.setId(managed.getId());
        external.setType("external");
        external.setOptions(new PostgreSQLOptions());
        assertThat(adapter("jdbc:trino://x:8443").policyFor(external)).isSameAs(DestinationPolicy.STRICT);
        assertThatThrownBy(() -> adapter("jdbc:trino://x:8443").policyFor(external).check(own, privateIp))
                .isInstanceOf(DestinationPolicy.RefusedDestinationException.class);
    }

    @Test
    @DisplayName("dette 44 : une cellule trop grande est coupée, une page trop lourde s'arrête — truncated dans les deux cas")
    void cellAndPageAreBounded() throws Exception {
        DataWarehouseQueryResult big = adapter("jdbc:trino://x:8443").page(oneColumn("x".repeat(100), 1), "SELECT c", 0, 10, System.nanoTime(), 10, 1_000_000);
        assertThat(big.getRows()).hasSize(1);
        assertThat((String) big.getRows().get(0).get(0)).isEqualTo("x".repeat(10) + "…");
        assertThat(big.isTruncated()).isTrue();
        DataWarehouseQueryResult heavy = adapter("jdbc:trino://x:8443").page(oneColumn("y".repeat(50), 10), "SELECT c", 0, 10, System.nanoTime(), 1000, 120);
        assertThat(heavy.getRows()).hasSize(2);
        assertThat(heavy.isTruncated()).isTrue();
        DataWarehouseQueryResult small = adapter("jdbc:trino://x:8443").page(oneColumn("z", 3), "SELECT c", 0, 10, System.nanoTime(), 1000, 1_000_000);
        assertThat(small.getRows()).hasSize(3);
        assertThat(small.isTruncated()).isFalse();
        assertThat(JdbcDataWarehouseSqlAdapter.MAX_CELL_CHARS).isEqualTo(64 * 1024);
    }

    /** Plan réel de Trino 483 (k3d, 2026-09-30) pour une jointure avec information_schema. */
    private static String plan(String... schemaTables) {
        StringBuilder b = new StringBuilder("{\"inputTableColumnInfos\":[");
        for (int i = 0; i < schemaTables.length; i++) {
            String[] st = schemaTables[i].split("\\.");
            b.append(i > 0 ? "," : "").append("{\"table\":{\"catalog\":\"").append(st[0])
                    .append("\",\"schemaTable\":{\"schema\":\"").append(st[1]).append("\",\"table\":\"").append(st[2]).append("\"}}}");
        }
        return b.append("],\"estimate\":{}}").toString();
    }

    @Test
    @DisplayName("ISOLATION : une table d'un autre schéma, d'un autre catalogue ou information_schema est refusée")
    void planOutsideTheTenantSchemaIsRefused() {
        assertThatCode(() -> JdbcDataWarehouseSqlAdapter.checkPlan(plan("iceberg.t_a.conso", "iceberg.t_a.meteo"), "iceberg", "t_a"))
                .doesNotThrowAnyException();
        assertThatCode(() -> JdbcDataWarehouseSqlAdapter.checkPlan("{\"inputTableColumnInfos\":[]}", "iceberg", "t_a"))
                .doesNotThrowAnyException();
        for (String outside : List.of("iceberg.t_b.conso", "iceberg.information_schema.tables", "system.runtime.nodes", "iceberg.t_a_b.x")) {
            assertThatThrownBy(() -> JdbcDataWarehouseSqlAdapter.checkPlan(plan("iceberg.t_a.conso", outside), "iceberg", "t_a"))
                    .as(outside)
                    .isInstanceOf(InternalException.class)
                    .satisfies(e -> assertThat(((InternalException) e).getError().getCode()).isEqualTo("DATAWAREHOUSE_QUERY_FORBIDDEN"));
        }
        assertThatThrownBy(() -> JdbcDataWarehouseSqlAdapter.checkPlan(
                "{\"inputTableColumnInfos\":[],\"outputTable\":{\"catalog\":\"iceberg\"}}", "iceberg", "t_a"))
                .isInstanceOf(InternalException.class);
    }

    @Test
    @DisplayName("SHOW COLUMNS : seulement une table du schéma de l'entrepôt")
    void showColumnsStaysInTheSchema() {
        JdbcDataWarehouseSqlAdapter a = adapter("https://trino:8443");
        assertThat(a.resolveTable(List.of("conso"), "t_a")).isEqualTo("conso");
        assertThat(a.resolveTable(List.of("t_a", "conso"), "t_a")).isEqualTo("conso");
        assertThat(a.resolveTable(List.of("iceberg", "t_a", "conso"), "t_a")).isEqualTo("conso");
        assertThatThrownBy(() -> a.resolveTable(List.of("t_b", "conso"), "t_a")).isInstanceOf(InternalException.class);
        assertThatThrownBy(() -> a.resolveTable(List.of("autre", "t_a", "conso"), "t_a")).isInstanceOf(InternalException.class);
    }

    @Test
    @DisplayName("le schéma d'un locataire est dérivé de son identifiant, réduit à [a-z0-9_]")
    void tenantSchema() {
        Tenant t = new Tenant();
        t.setId("energie-demo");
        assertThat(JdbcDataWarehouseSqlAdapter.tenantSchema(t)).isEqualTo("t_energie_demo");
    }

    @Test
    @DisplayName("Trino non configuré : 501 nommé ; pilotes présents (dont Snowflake et DB2, ADR 0094) : rien")
    void missingFeatures() {
        DataWarehouse trino = new DataWarehouse();
        trino.setOptions(new TrinoOptions());
        assertThat(adapter("").missingFeature(trino)).isEqualTo("datawarehouse.trino");
        assertThat(adapter("https://trino:8443").missingFeature(trino)).isNull();

        DataWarehouse pg = new DataWarehouse();
        pg.setOptions(new PostgreSQLOptions());
        assertThat(adapter("").missingFeature(pg)).isNull();
        // Lot L07 (ADR 0070) : MySQL, MariaDB, SQL Server et Oracle ont leur pilote.
        for (DataWarehouseOptions present : List.of(new MySQLOptions(), new MariaDBOptions(), new SqlServerOptions(), new OracleOptions())) {
            DataWarehouse dw = new DataWarehouse();
            dw.setOptions(present);
            assertThat(adapter("").missingFeature(dw)).as(present.getClass().getSimpleName()).isNull();
        }
        // ADR 0094 (2026-10-27) : Snowflake revient dans l'image ; DB2 est fourni par l'exploitant (non
        // redistribuable, absent du dépôt public) : sans lui, 501 nommé ; avec lui (classpath de l'exploitant), rien.
        DataWarehouse snowflake = new DataWarehouse();
        snowflake.setOptions(new SnowflakeOptions());
        assertThat(adapter("").missingFeature(snowflake)).isNull();
        DataWarehouse db2 = new DataWarehouse();
        db2.setOptions(new DB2Options());
        assertThat(adapter("").missingFeature(db2))
                .isEqualTo(ExternalDriversTest.present("com.ibm.db2.jcc.DB2Driver") ? null : "datawarehouse.driver.db2");
        // Un pilote introuvable (ni image ni répertoire) : 501 nommé d'après le type, jamais un 500.
        assertThat(new ExternalDrivers(java.nio.file.Path.of("/nonexistent-graal-drivers")).ensure("com.example.AbsentDriver")).isFalse();
    }

    @Test
    @DisplayName("les valeurs sortent en JSON sûr : NaN en texte, dates en ISO, octets en base64")
    void values() {
        assertThat(JdbcDataWarehouseSqlAdapter.value(Double.NaN)).isEqualTo("NaN");
        assertThat(JdbcDataWarehouseSqlAdapter.value(1.5d)).isEqualTo(1.5d);
        assertThat(JdbcDataWarehouseSqlAdapter.value(java.sql.Date.valueOf("2026-09-30"))).isEqualTo("2026-09-30");
        assertThat(JdbcDataWarehouseSqlAdapter.value(new byte[]{1, 2})).isEqualTo("AQI=");
        assertThat(JdbcDataWarehouseSqlAdapter.value(List.of(1, Double.POSITIVE_INFINITY))).isEqualTo(List.of(1, "Infinity"));
    }

    @Test
    @DisplayName("le jeton Trino exige une clé d'au moins 32 octets")
    void tokenKey() {
        assertThatThrownBy(() -> new TrinoTokens("", "graal-api", "trino")).isInstanceOf(IllegalStateException.class);
        assertThat(new TrinoTokens(KEY, "graal-api", "trino").mint(java.time.Instant.now()).split("\\.")).hasSize(3);
    }

    @Test
    @DisplayName("ADR 0087 : le contrôle EXPLAIN est TOUJOURS actif — en mode rest aussi, Trino lit Polaris sous un principal de plateforme")
    void planCheckIsAlwaysActive() {
        JdbcDataWarehouseSqlAdapter adapter = adapter("https://trino:8443");
        assertThat(adapter.planCheckActive()).isTrue();
        adapter.setRestCatalog(new org.springframework.beans.factory.support.StaticListableBeanFactory()
                .getBeanProvider(graal.systems.system.adapter.IcebergCatalogAccessAdapter.class));
        assertThat(adapter.planCheckActive()).isTrue();
        // Polaris armé mais Trino encore en JDBC (étape 1), puis Polaris maître (étape 4) : toujours actif.
        adapter.setRestCatalog(provider(catalog(false)));
        assertThat(adapter.planCheckActive()).isTrue();
        adapter.setRestCatalog(provider(catalog(true)));
        assertThat(adapter.planCheckActive()).isTrue();
    }

    private static org.springframework.beans.factory.ObjectProvider<graal.systems.system.adapter.IcebergCatalogAccessAdapter> provider(
            graal.systems.system.adapter.IcebergCatalogAccessAdapter catalog) {
        org.springframework.beans.factory.support.StaticListableBeanFactory f = new org.springframework.beans.factory.support.StaticListableBeanFactory();
        f.addBean("polarisCatalog", catalog);
        return f.getBeanProvider(graal.systems.system.adapter.IcebergCatalogAccessAdapter.class);
    }

    private static graal.systems.system.adapter.IcebergCatalogAccessAdapter catalog(boolean rest) {
        return new graal.systems.system.adapter.IcebergCatalogAccessAdapter() {
            @Override public boolean enabled() { return true; }
            @Override public boolean rest() { return rest; }
            @Override public reactor.core.publisher.Mono<String> ensureTenantNamespace(graal.systems.core.Tenant t) { return reactor.core.publisher.Mono.just("ns"); }
        };
    }
}
