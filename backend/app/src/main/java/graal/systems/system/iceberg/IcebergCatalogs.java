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

    /** The warehouse bucket ({@code s3://<bucket>/…}). */
    String warehouseBucket() {
        return URI.create(this.settings.warehouse()).getHost();
    }

    /** The prefix (without leading or trailing {@code /}) of the warehouse in its bucket; empty if at the root. */
    String warehousePrefix() {
        String path = URI.create(this.settings.warehouse()).getPath();
        return StringUtils.strip(path == null ? "" : path, "/");
    }

    /** For tests: a provided catalog. */
    void use(JdbcCatalog jdbcCatalog) {
        this.catalog = jdbcCatalog;
    }
}
