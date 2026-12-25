package graal.systems.system.iceberg;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.FeatureDisabledException;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.apache.iceberg.jdbc.JdbcCatalog;

import java.net.URI;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.HashMap;
import java.util.Map;

/**
 * The platform's JDBC Iceberg catalog, seen from graal-api (ADR 0029): the SAME one that Trino reads
 * (database {@code iceberg}, catalog name {@code graal}, V1 schema), opened lazily on the first
 * call. Without a JDBC URL, the facade answers 501 {@code feature_disabled: iceberg}.
 *
 * <p>Metadata files (JSON, manifests) are read and written by {@code S3FileIO}, with the warehouse
 * keys — those that never leave graal-api: runs only obtain
 * signatures ({@link S3RequestSigner}).</p>
 */
@Slf4j
public class IcebergCatalogs {

    public static final String FEATURE = "iceberg";

    final IcebergSettings settings;

    /** The graal-api URL as seen by a run (prefix of the facade and the relay). */
    public String apiUrl() {
        return this.settings.apiUrl();
    }
    private volatile JdbcCatalog catalog;
    private volatile org.apache.iceberg.io.FileIO io;

    public IcebergCatalogs(IcebergSettings settings) {
        this.settings = settings;
    }

    public boolean enabled() {
        return StringUtils.isNotBlank(this.settings.jdbcUrl());
    }

    /** Whether an account is given for the JDBC catalog ({@code GRAAL_ICEBERG_JDBC_USER}). */
    boolean hasAccount() {
        return StringUtils.isNotBlank(this.settings.jdbcUser());
    }

    /** The catalog, opened on the first call. BLOCKING call (JDBC): on an elastic thread. */
    public JdbcCatalog catalog() {
        if (!enabled()) {
            throw new FeatureDisabledException(FEATURE);
        }
        JdbcCatalog c = this.catalog;
        if (c == null) {
            synchronized (this) {
                c = this.catalog;
                if (c == null) {
                    c = new JdbcCatalog();
                    c.initialize(this.settings.catalogName(), properties());
                    this.catalog = c;
                    log.info("JDBC Iceberg catalog '{}' opened, warehouse {}", this.settings.catalogName(), this.settings.warehouse());
                }
            }
        }
        return c;
    }

    /** The warehouse FileIO (reads the manifests of a commit, before accepting it). */
    public org.apache.iceberg.io.FileIO io() {
        org.apache.iceberg.io.FileIO f = this.io;
        if (f == null) {
            synchronized (this) {
                f = this.io;
                if (f == null) {
                    f = org.apache.iceberg.CatalogUtil.loadFileIO("org.apache.iceberg.aws.s3.S3FileIO", properties(), null);
                    this.io = f;
                }
            }
        }
        return f;
    }

    Map<String, String> properties() {
        Map<String, String> p = new HashMap<>();
        p.put("uri", this.settings.jdbcUrl());
        p.put("jdbc.user", this.settings.jdbcUser());
        p.put("jdbc.password", this.settings.jdbcPassword());
        p.put("jdbc.schema-version", "V1");
        // The catalog tables already exist: Trino created them (`iceberg-catalog` init-container).
        p.put("jdbc.init-catalog-tables", "false");
        p.put("warehouse", this.settings.warehouse());
        p.put("io-impl", "org.apache.iceberg.aws.s3.S3FileIO");
        p.put("s3.endpoint", this.settings.s3Endpoint());
        p.put("s3.path-style-access", "true");
        p.put("s3.access-key-id", this.settings.s3AccessKey());
        p.put("s3.secret-access-key", this.settings.s3SecretKey());
        p.put("client.region", this.settings.s3Region());
        p.put("http-client.type", "urlconnection");
        return p;
    }

    /** The warehouse bucket ({@code s3://<bucket>/…}): the authority, URI has no host for a name with an underscore. */
    String warehouseBucket() {
        return URI.create(this.settings.warehouse()).getAuthority();
    }

    /** The prefix (without leading or trailing {@code /}) of the warehouse in its bucket; empty if at the root. */
    String warehousePrefix() {
        String path = URI.create(this.settings.warehouse()).getPath();
        return StringUtils.strip(path == null ? "" : path, "/");
    }

    /** The rows of one namespace and of its children. {@code _} is a wildcard of LIKE: compared exactly, never by pattern. */
    private static final String OF_NAMESPACE = " where catalog_name = ? and (%1$s = ? or starts_with(%1$s, ?))";

    /** Whether the catalog holds anything of the namespace or of its children. BLOCKING. */
    boolean holdsNamespace(String namespace) {
        return ofNamespace(namespace, "select count(*) from iceberg_tables", "table_namespace")
                + ofNamespace(namespace, "select count(*) from iceberg_namespace_properties", "namespace") > 0;
    }

    /** Removes the rows of the namespace and of its children; returns how many. The files are not touched. BLOCKING. */
    int forgetNamespace(String namespace) {
        return ofNamespace(namespace, "delete from iceberg_tables", "table_namespace")
                + ofNamespace(namespace, "delete from iceberg_namespace_properties", "namespace");
    }

    private int ofNamespace(String namespace, String statement, String column) {
        // The PostgreSQL driver directly, never DriverManager (see PolarisCatalog).
        try (Connection c = connection();
             PreparedStatement ps = c.prepareStatement(statement + OF_NAMESPACE.formatted(column))) {
            ps.setString(1, this.settings.catalogName());
            ps.setString(2, namespace);
            ps.setString(3, namespace + ".");
            if (statement.startsWith("delete")) {
                return ps.executeUpdate();
            }
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getInt(1) : 0;
            }
        } catch (SQLException e) {
            // 42P01: the catalog's tables were never created, it holds nothing.
            if ("42P01".equals(e.getSQLState())) {
                return 0;
            }
            throw new IllegalStateException("unreadable JDBC catalog: " + e.getMessage(), e);
        }
    }

    private Connection connection() throws SQLException {
        java.util.Properties p = new java.util.Properties();
        p.setProperty("user", StringUtils.defaultString(this.settings.jdbcUser()));
        p.setProperty("password", StringUtils.defaultString(this.settings.jdbcPassword()));
        p.setProperty("connectTimeout", "10");
        p.setProperty("socketTimeout", "60");
        Connection c = new org.postgresql.Driver().connect(this.settings.jdbcUrl(), p);
        if (c == null) {
            throw new IllegalStateException("The URL of the JDBC catalog is not PostgreSQL");
        }
        return c;
    }

    /** For tests: a provided catalog. */
    void use(JdbcCatalog jdbcCatalog) {
        this.catalog = jdbcCatalog;
    }
}
