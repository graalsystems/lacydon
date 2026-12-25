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
 * S0: pattern {@code switch} statements ({@code case XxxOptions o -> ...}) were a preview
 * feature of JDK 17 and required {@code --enable-preview}. Rewritten here as
 * {@code if / else if} chains with pattern {@code instanceof} (standard since Java 16), with identical
 * behavior: same test order, same values, same {@link IllegalStateException} by default.
 */
public abstract class JdbcUtils {
    public static String getUrl(DataWarehouse dataWarehouse, Tenant tenant, SharedPublicUrlsUtils sharedPublicUrlsUtils) {
        Object rawOptions = dataWarehouse.getOptions();
        if (rawOptions instanceof OracleOptions options) {
            // Same ssl_mode as everywhere else (ADR 0141): until then a migration connected in clear whatever it said.
            return OracleOptions.jobJdbcUrl(options.getHost(), options.getPort() == null ? 1521 : options.getPort(),
                    options.getDatabase(), options.getSslMode());
        } else if (rawOptions instanceof SynapseOptions options) {
            // As in ExternalJdbc, a Synapse whose ssl_mode says anything is encrypted AND checked.
            return "jdbc:sqlserver://%s:%s;database=%s;encrypt=true;trustServerCertificate=%s;loginTimeout=30;".formatted(
                    options.getHost(), options.getPort(), options.getDatabase(), sslMode(options) == null);
        } else if (rawOptions instanceof PostgreSQLOptions options) {
            return "jdbc:postgresql://%s:%s/%s?currentSchema=%s".formatted(options.getHost(), options.getPort(), options.getDatabase(), options.getSchema())
                    + postgresqlTlsParameters(dataWarehouse.getType(), options);
        } else if (rawOptions instanceof MySQLOptions || rawOptions instanceof MariaDBOptions) {
            ExternalDataWarehouseOptions options = (ExternalDataWarehouseOptions) rawOptions;
            return "jdbc:mariadb://%s:%s/%s".formatted(options.getHost(), options.getPort(), options.getDatabase())
                    + mariadbTlsParameters(options);
        } else if (rawOptions instanceof SnowflakeOptions options) {
            return "jdbc:snowflake://%s:%s/?db=%s&schema=%s".formatted(options.getHost(), options.getPort(), options.getDatabase(), options.getSchema());
        } else if (rawOptions instanceof DB2Options options) {
            return "jdbc:db2://%s:%s/%s".formatted(options.getHost(), options.getPort(), options.getDatabase())
                    + db2TlsParameters(options);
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

    /** The {@code ssl_mode} of a warehouse, as {@code ExternalJdbc} reads it: null when nobody chose one. */
    private static String sslMode(ExternalDataWarehouseOptions options) {
        String mode = options.getSslMode();
        if (mode == null || mode.isBlank()) {
            return null;
        }
        String lower = mode.strip().toLowerCase(java.util.Locale.ROOT);
        return switch (lower) {
            case "disable", "require", "verify" -> lower;
            default -> throw new IllegalStateException("Unexpected ssl_mode: " + lower);
        };
    }

    /**
     * PostgreSQL. A MANAGED database whose certificate the server set (ADR 0100): {@code verify-full} pinned on that
     * certificate, passed inline, whatever {@code ssl_mode} says, as graal-api connects to it. Otherwise the
     * {@code ssl_mode}; {@code verify} names the factory on the JVM's trust store, without which pgjdbc looks for
     * {@code ~/.postgresql/root.crt}, a file the run does not have. Appended last: what a schema name could add
     * before it does not override it.
     */
    static String postgresqlTlsParameters(String warehouseType, ExternalDataWarehouseOptions options) {
        String pem = options.getTlsCertificate();
        if ("managed".equals(warehouseType) && pem != null && !pem.isBlank()) {
            return "&sslmode=verify-full&sslfactory=org.postgresql.ssl.SingleCertValidatingFactory&sslfactoryarg="
                    + java.net.URLEncoder.encode(pem.strip(), java.nio.charset.StandardCharsets.UTF_8);
        }
        String mode = sslMode(options);
        if (mode == null) {
            return "";
        }
        return switch (mode) {
            case "disable" -> "&sslmode=disable";
            case "require" -> "&sslmode=require";
            default -> "&sslmode=verify-full&sslfactory=org.postgresql.ssl.DefaultJavaSSLFactory";
        };
    }

    /** DB2 (JCC): {@code sslConnection}, and the host name checked on top for {@code verify}, as in ExternalJdbc. */
    static String db2TlsParameters(ExternalDataWarehouseOptions options) {
        String mode = sslMode(options);
        if (mode == null) {
            return "";
        }
        return switch (mode) {
            case "disable" -> ":sslConnection=false;";
            case "require" -> ":sslConnection=true;";
            default -> ":sslConnection=true;sslClientHostnameValidation=BASIC;";
        };
    }

    /**
     * MySQL and MariaDB go through MariaDB Connector/J (LGPL-2.1), the only driver of the {@code
     * graal-runtime/liquibase} image and of graal-api (ADR 0070) — Oracle's Connector/J (GPLv2) is in neither.
     * Until 2026-11-12, MySQL rendered {@code com.mysql.jdbc.Driver} and {@code jdbc:mysql://}: "Cannot find
     * database driver", every MySQL migration failed (the MariaDB driver only accepts {@code jdbc:mysql:} with
     * {@code permitMysqlScheme}).
     *
     * <p>Encryption, same rule as {@code ExternalJdbc}: MANAGED database (certificate set by the server, ADR 0100) →
     * {@code verify-full} pinned on THAT certificate, passed inline ({@code serverSslCert=-----BEGIN…}: the
     * driver reads the PEM as is, the run has no file to mount); without TLS, the full authentication of
     * {@code caching_sha2_password} (MySQL 8.4) fails for lack of an RSA key. External database: its {@code
     * ssl_mode} ({@code disable} → RSA key requested from the server, {@code require} → {@code trust}, {@code
     * verify} → {@code verify-full}), absent → driver default. The PEM carries line endings: the {@code
     * liquibase.properties} template escapes them.</p>
     */
    static String mariadbTlsParameters(ExternalDataWarehouseOptions options) {
        String pem = options.getTlsCertificate();
        if (pem != null && !pem.isBlank()) {
            String normalized = pem.strip().replace("\r\n", "\n");
            // A PEM has neither `&` nor `?`: otherwise it would add parameters to the driver.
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
        // MySQLOptions / MariaDBOptions / DB2Options: not covered in legacy either.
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
            // The MariaDB driver, which also talks to MySQL ({@link #mariadbTlsParameters}).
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
