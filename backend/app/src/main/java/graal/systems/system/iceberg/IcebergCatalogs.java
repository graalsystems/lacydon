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
 * Le catalogue Iceberg JDBC de la plateforme, vu de graal-api (ADR 0029) : le MÊME que lit Trino
 * (base {@code iceberg}, nom de catalogue {@code graal}, schéma V1), ouvert paresseusement au premier
 * appel. Sans URL JDBC, la façade répond 501 {@code feature_disabled: iceberg}.
 *
 * <p>Les fichiers de métadonnées (JSON, manifestes) sont lus et écrits par {@code S3FileIO}, avec les
 * clés de l'entrepôt — celles qui ne quittent jamais graal-api : les runs n'obtiennent que des
 * signatures ({@link S3RequestSigner}).</p>
 */
@Slf4j
public class IcebergCatalogs {

    public static final String FEATURE = "iceberg";

    final IcebergSettings settings;

    /** L'URL de graal-api vue d'un run (préfixe de la façade et du relais). */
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

    /** Le catalogue, ouvert au premier appel. Appel BLOQUANT (JDBC) : sur un fil élastique. */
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
                    log.info("Catalogue Iceberg JDBC « {} » ouvert, entrepôt {}", this.settings.catalogName(), this.settings.warehouse());
                }
            }
        }
        return c;
    }

    /** Le FileIO de l'entrepôt (lecture des manifestes d'un commit, avant de l'accepter). */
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
        // Les tables du catalogue existent déjà : Trino les a créées (init-container `iceberg-catalog`).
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

    /** Le bucket de l'entrepôt ({@code s3://<bucket>/…}). */
    String warehouseBucket() {
        return URI.create(this.settings.warehouse()).getHost();
    }

    /** Le préfixe (sans {@code /} initial ni final) de l'entrepôt dans son bucket ; vide si à la racine. */
    String warehousePrefix() {
        String path = URI.create(this.settings.warehouse()).getPath();
        return StringUtils.strip(path == null ? "" : path, "/");
    }

    /** Pour les tests : un catalogue fourni. */
    void use(JdbcCatalog jdbcCatalog) {
        this.catalog = jdbcCatalog;
    }
}
