package graal.systems.system.iceberg;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.jdbc.cluster.ReplicaTestDatabase;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The rows a deleted tenant leaves in the JDBC catalog, on a real PostgreSQL: its namespace and the nested ones, and
 * nothing of a namespace that only looks alike ({@code _} is a wildcard of {@code LIKE}).
 */
class IcebergCatalogsForgetOnPostgresTest {

    static ReplicaTestDatabase db;

    /** Of the tenant {@code a-b} (namespace {@code t_a_b}), then of everybody else. */
    private static final List<String> OWN = List.of("t_a_b", "t_a_b.raw", "t_a_b.raw.deep");
    private static final List<String> OTHERS = List.of("t_axb", "t_axb.raw", "t_a_bx", "t_a_bx.raw", "t_a", "t_a.b");

    @BeforeAll
    static void base() throws Exception {
        db = ReplicaTestDatabase.create("iceberg_forget");
        db.execute("create table if not exists iceberg_tables (catalog_name varchar(255) not null, table_namespace varchar(255) not null, "
                + "table_name varchar(255) not null, metadata_location varchar(1000), previous_metadata_location varchar(1000), "
                + "iceberg_type varchar(5), primary key (catalog_name, table_namespace, table_name))");
        db.execute("create table if not exists iceberg_namespace_properties (catalog_name varchar(255) not null, "
                + "namespace varchar(255) not null, property_key varchar(255), property_value varchar(1000), "
                + "primary key (catalog_name, namespace, property_key))");
        for (String catalog : List.of("graal", "another-catalog")) {
            for (List<String> group : List.of(OWN, OTHERS)) {
                for (String ns : group) {
                    db.execute("insert into iceberg_tables values ('" + catalog + "', '" + ns + "', 't', 's3://x/m.json', null, 'TABLE')");
                    db.execute("insert into iceberg_tables values ('" + catalog + "', '" + ns + "', 'v', null, null, 'VIEW')");
                    db.execute("insert into iceberg_namespace_properties values ('" + catalog + "', '" + ns + "', 'exists', 'true')");
                }
            }
        }
    }

    private static List<String> namespaces(String table, String column, String catalog) throws Exception {
        List<String> out = new ArrayList<>();
        try (Connection c = ReplicaTestDatabase.DRIVER.connect(db.jdbcUrl, credentials()); Statement s = c.createStatement();
             ResultSet rs = s.executeQuery("select distinct " + column + " from " + table + " where catalog_name = '" + catalog + "'")) {
            while (rs.next()) {
                out.add(rs.getString(1));
            }
        }
        return out;
    }

    private static java.util.Properties credentials() {
        java.util.Properties p = new java.util.Properties();
        p.setProperty("user", db.user);
        p.setProperty("password", db.password);
        return p;
    }

    private static IcebergCatalogs catalogs() {
        return new IcebergCatalogs(new IcebergSettings(db.jdbcUrl, db.user, db.password, "graal", "s3://graal-iceberg/",
                "", "", "us-east-1", "", "", ""));
    }

    @Test
    @DisplayName("the tenant's rows go, in this catalog only, and no look-alike namespace loses one")
    void onlyTheExactNamespaceAndItsChildren() throws Exception {
        assertThat(catalogs().holdsNamespace("t_a_b")).isTrue();
        assertThat(catalogs().holdsNamespace("t_a_bxx")).isFalse();

        assertThat(catalogs().forgetNamespace("t_a_b")).isEqualTo(OWN.size() * 3);

        assertThat(catalogs().holdsNamespace("t_a_b")).isFalse();
        for (String[] t : new String[][]{{"iceberg_tables", "table_namespace"}, {"iceberg_namespace_properties", "namespace"}}) {
            assertThat(namespaces(t[0], t[1], "graal")).containsExactlyInAnyOrderElementsOf(OTHERS);
            assertThat(namespaces(t[0], t[1], "another-catalog")).hasSize(OWN.size() + OTHERS.size());
        }
        assertThat(catalogs().forgetNamespace("t_a_b")).isZero();
    }
}
