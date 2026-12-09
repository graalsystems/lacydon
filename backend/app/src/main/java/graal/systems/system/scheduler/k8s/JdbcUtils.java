package graal.systems.system.scheduler.k8s;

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

import graal.systems.system.*;
import graal.systems.common.SharedPublicUrlsUtils;
import graal.systems.core.Tenant;

/**
 * S0 : les {@code switch} à patrons ({@code case XxxOptions o -> ...}) étaient une fonctionnalité
 * en avant-première du JDK 17 et imposaient {@code --enable-preview}. Réécrits ici en chaînes
 * {@code if / else if} avec {@code instanceof} à patron (standard depuis Java 16), à comportement
 * identique : même ordre de test, mêmes valeurs, même {@link IllegalStateException} par défaut.
 */
public abstract class JdbcUtils {
    public static String getUrl(DataWarehouse dataWarehouse, Tenant tenant, SharedPublicUrlsUtils sharedPublicUrlsUtils) {
        Object rawOptions = dataWarehouse.getOptions();
        if (rawOptions instanceof OracleOptions options) {
            return "jdbc:oracle:thin:@%s:%s/%s".formatted(options.getHost(), options.getPort(), options.getDatabase());
        } else if (rawOptions instanceof SynapseOptions options) {
            return "jdbc:sqlserver://%s:%s;database=%s;encrypt=true;trustServerCertificate=true;loginTimeout=30;".formatted(options.getHost(), options.getPort(), options.getDatabase());
        } else if (rawOptions instanceof PostgreSQLOptions options) {
            return "jdbc:postgresql://%s:%s/%s?currentSchema=%s".formatted(options.getHost(), options.getPort(), options.getDatabase(), options.getSchema());
        } else if (rawOptions instanceof MySQLOptions || rawOptions instanceof MariaDBOptions) {
            ExternalDataWarehouseOptions options = (ExternalDataWarehouseOptions) rawOptions;
            return "jdbc:mariadb://%s:%s/%s".formatted(options.getHost(), options.getPort(), options.getDatabase())
                    + mariadbTlsParameters(options);
        } else if (rawOptions instanceof SnowflakeOptions options) {
            return "jdbc:snowflake://%s:%s/?db=%s&schema=%s".formatted(options.getHost(), options.getPort(), options.getDatabase(), options.getSchema());
        } else if (rawOptions instanceof DB2Options options) {
            return "jdbc:db2://%s:%s/%s".formatted(options.getHost(), options.getPort(), options.getDatabase());
        } else if (rawOptions instanceof StarburstOptions) {
            return "jdbc:trino://%s:%s/%s?SSL=true&SSLVerification=NONE".formatted(
                    sharedPublicUrlsUtils.getHostFromInfrastructureWithPrefix(tenant.getId(), dataWarehouse.getInfrastructureId(), dataWarehouse.getId()),
                    443,
                    "default");
        } else if (rawOptions instanceof TrinoOptions) {
            return "jdbc:trino://%s:%s/%s?SSL=true&SSLVerification=NONE".formatted(
                    sharedPublicUrlsUtils.getHostFromInfrastructureWithPrefix(tenant.getId(), dataWarehouse.getInfrastructureId(), dataWarehouse.getId()),
                    443,
                    "default");
        }
        throw new IllegalStateException("Unexpected value: " + dataWarehouse.getOptions().getClass());
    }

    /**
     * MySQL et MariaDB passent par MariaDB Connector/J (LGPL-2.1), le seul pilote de l'image {@code graal-runtime/liquibase}
     * et de graal-api (ADR 0070) — le Connector/J d'Oracle (GPLv2) n'est dans aucune des deux. Jusqu'au 2026-11-12, MySQL
     * rendait {@code com.mysql.jdbc.Driver} et {@code jdbc:mysql://} : « Cannot find database driver », toute migration
     * MySQL échouait (le pilote MariaDB n'accepte {@code jdbc:mysql:} qu'avec {@code permitMysqlScheme}).
     *
     * <p>Chiffrement, même règle que {@code ExternalJdbc} : base GÉRÉE (certificat posé par le serveur, ADR 0100) →
     * {@code verify-full} épinglé sur CE certificat, passé en ligne ({@code serverSslCert=-----BEGIN…} : le pilote lit le
     * PEM tel quel, le run n'a aucun fichier à monter) ; sans TLS, l'authentification complète de
     * {@code caching_sha2_password} (MySQL 8.4) échoue faute de clé RSA. Base externe : son {@code ssl_mode}
     * ({@code disable} → clé RSA demandée au serveur, {@code require} → {@code trust}, {@code verify} → {@code verify-full}),
     * absent → défaut du pilote. Le PEM porte des fins de ligne : le gabarit {@code liquibase.properties} les échappe.</p>
     */
    static String mariadbTlsParameters(ExternalDataWarehouseOptions options) {
        String pem = options.getTlsCertificate();
        if (pem != null && !pem.isBlank()) {
            String normalized = pem.strip().replace("\r\n", "\n");
            // Un PEM n'a ni `&` ni `?` : sinon il ajouterait des paramètres au pilote.
            if (!normalized.startsWith("-----BEGIN CERTIFICATE-----") || normalized.indexOf('&') >= 0 || normalized.indexOf('?') >= 0) {
                throw new IllegalStateException("tls_certificate of data warehouse is not a PEM certificate");
            }
            return "?sslMode=verify-full&serverSslCert=" + normalized + "\n";
        }
        String mode = options.getSslMode() == null ? null : options.getSslMode().toLowerCase(java.util.Locale.ROOT);
        if (mode == null || mode.isBlank()) {
            return "";
        }
        return switch (mode) {
            case "disable" -> "?sslMode=disable&allowPublicKeyRetrieval=true";
            case "require" -> "?sslMode=trust";
            case "verify" -> "?sslMode=verify-full";
            default -> throw new IllegalStateException("Unexpected ssl_mode: " + mode);
        };
    }

    public static String getListTablesQuery(DataWarehouse dataWarehouse) {
        Object rawOptions = dataWarehouse.getOptions();
        if (rawOptions instanceof TrinoOptions) {
            return """
                    SHOW TABLES;
                    """;
        } else if (rawOptions instanceof StarburstOptions) {
            return """
                    SHOW TABLES;
                    """;
        } else if (rawOptions instanceof OracleOptions) {
            return """
                    SELECT table_name as tablename
                    FROM all_tables
                    ORDER BY table_name ASC;
                    """;
        } else if (rawOptions instanceof SynapseOptions) {
            return """
                    SELECT table_name as tablename
                    FROM information_schema.tables
                    WHERE table_type = 'BASE TABLE'
                    ORDER BY table_name ASC;
                    """;
        } else if (rawOptions instanceof PostgreSQLOptions) {
            return """
                    SELECT tablename
                    FROM pg_catalog.pg_tables
                    WHERE schemaname != 'pg_catalog'
                    AND schemaname != 'information_schema'
                    ORDER BY tablename ASC;
                    """;
        } else if (rawOptions instanceof SnowflakeOptions) {
            return """
                    select table_name as tablename
                    from information_schema.tables
                    where table_type = 'BASE TABLE'
                    order by table_schema,
                            table_name;
                    """;
        }
        // MySQLOptions / MariaDBOptions / DB2Options : non couverts dans le legacy non plus.
        throw new IllegalStateException("Unexpected value: " + dataWarehouse.getOptions().getClass());
    }

    public static String getColumnTableName(DataWarehouse dataWarehouse) {
        if (dataWarehouse.getOptions() instanceof SnowflakeOptions) {
            return "TABLENAME";
        }
        return "tablename";
    }

    public static String getDriver(DataWarehouse dataWarehouse) {
        Object rawOptions = dataWarehouse.getOptions();
        if (rawOptions instanceof OracleOptions) {
            return "oracle.jdbc.OracleDriver";
        } else if (rawOptions instanceof SynapseOptions) {
            return "com.microsoft.sqlserver.jdbc.SQLServerDriver";
        } else if (rawOptions instanceof PostgreSQLOptions) {
            return "org.postgresql.Driver";
        } else if (rawOptions instanceof MySQLOptions) {
            // Le pilote MariaDB, qui parle aussi à MySQL ({@link #mariadbTlsParameters}).
            return "org.mariadb.jdbc.Driver";
        } else if (rawOptions instanceof MariaDBOptions) {
            return "org.mariadb.jdbc.Driver";
        } else if (rawOptions instanceof SnowflakeOptions) {
            return "net.snowflake.client.jdbc.SnowflakeDriver";
        } else if (rawOptions instanceof DB2Options) {
            return "com.ibm.db2.jdbc.app.DB2Driver";
        } else if (rawOptions instanceof StarburstOptions) {
            return "io.trino.jdbc.TrinoDriver";
        } else if (rawOptions instanceof TrinoOptions) {
            return "io.trino.jdbc.TrinoDriver";
        }
        throw new IllegalStateException("Unexpected value: " + dataWarehouse.getOptions().getClass());
    }
}
