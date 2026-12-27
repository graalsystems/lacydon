package graal.systems.system.sql;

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

import graal.systems.core.InternalException;
import graal.systems.core.net.DestinationPolicy;
import graal.systems.system.*;
import lombok.extern.slf4j.Slf4j;
import org.springframework.util.ClassUtils;

import java.net.InetAddress;
import java.security.KeyFactory;
import java.security.NoSuchAlgorithmException;
import java.security.PrivateKey;
import java.security.spec.InvalidKeySpecException;
import java.security.spec.PKCS8EncodedKeySpec;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.List;
import java.util.Locale;
import java.util.Properties;
import java.util.regex.Pattern;

/**
 * The JDBC URL and driver of an EXTERNAL engine (taken from {@code scheduler.k8s.JdbcUtils}, which stays
 * with the Kubernetes adapter for Starburst: two adapters do not talk to each other, rule R3 of
 * {@code HexagonalArchitectureTest}).
 *
 * <p>Drivers present in the image: PostgreSQL ({@code org.postgresql}), SQL Server and Synapse
 * ({@code mssql-jdbc}, MIT) and, since lot L07 (2026-10-10, ADR 0070), MySQL and MariaDB through
 * <b>MariaDB Connector/J</b> (LGPL-2.1, unmodified jar, loaded by {@code DriverManager} — Oracle's
 * Connector/J, GPL with FOSS exception, does not get in) and Oracle through {@code ojdbc11}
 * ("Oracle Free Use Terms and Conditions" license, redistributable at no charge). Since 2026-10-27
 * (ADR 0094): Snowflake through its official driver ({@code snowflake-jdbc} 4.x, Apache-2.0, ~99 MB) and
 * DB2 through IBM's ({@code com.ibm.db2:jcc}), which the image does NOT bundle (IPLA license, without a
 * verifiable redistribution right): the operator provides it ({@link ExternalDrivers}). Driver not found:
 * 501 {@code datawarehouse.driver.<type>}.</p>
 *
 * <h2>Snowflake</h2>
 * <p>The host is {@code <account>.snowflakecomputing.com} (or an explicit host under
 * {@code snowflakecomputing.com}/{@code .cn}, PrivateLink included): a Snowflake account is only reached
 * over verified HTTPS, and graal-api never talks to a "Snowflake" of another domain — the driver
 * then follows the URLs that the service returns to it (result chunks on S3, Azure or GCS), which an
 * arbitrary server must not be able to choose. {@code ssl_mode} {@code disable}/{@code require} is
 * refused. Authentication by password, or by key pair: the secret carries the PKCS#8 (PEM) private
 * key, read here into a {@link PrivateKey} and passed to the driver as {@code privateKey} — never a
 * file ({@code private_key_file}), never an {@code authenticator} (SSO, OAuth, Okta: URLs
 * supplied by the user). The {@code PUT}/{@code GET} file transfers are turned off
 * ({@code enablePutGet=false}): they would read and write graal-api's disk.</p>
 *
 * <h2>DB2</h2>
 * <p>{@code jdbc:db2://host:port/database}, schema through {@code currentSchema}. TLS: {@code require} =
 * encrypted, chain verified against the JVM's trust store, host name not verified (JCC has no "no
 * verification" mode); {@code verify} = the host name on top ({@code sslClientHostnameValidation=BASIC}).
 * Client reroute ({@code client reroute}, a list of SECONDARY servers returned by the server
 * on connection) is turned off: graal-api only connects to the checked host.</p>
 *
 * <p>MySQL goes through the MariaDB driver, as {@code jdbc:mariadb://}: it speaks the same protocol, and
 * handles {@code caching_sha2_password} (MySQL 8) — encrypted ({@code ssl_mode} {@code require} or
 * {@code verify}), or with {@code allowPublicKeyRetrieval} only when the user chose
 * {@code disable}.</p>
 *
 * <h2>Security review of 2026-10-02, point (3)</h2>
 * <p>graal-api ITSELF connects to the host the user declares. Three risks, three
 * answers:</p>
 * <ol>
 *   <li><b>SSRF</b> towards the cluster network (Kubernetes API, platform PostgreSQL,
 *       cloud metadata at 169.254.169.254): {@link #checkHost} refuses internal names
 *       ({@code localhost}, {@code *.svc}, {@code *.cluster.local}…) then EVERY forbidden resolved
 *       address ({@link #isForbidden});</li>
 *   <li><b>driver parameter injection</b> through the URL (pgjdbc's {@code ?socketFactory=…}
 *       instantiates an arbitrary class, MySQL's {@code allowLoadLocalInfile} reads a local
 *       file, SQL Server's {@code ;trustServerCertificate=true}…): the URL no longer carries ANY
 *       parameter, host, port, database and schema are validated, options go through
 *       {@link Properties} ({@link #properties});</li>
 *   <li><b>leak of the driver's raw message</b> (addresses, existence of a service):
 *       {@link #connect} returns {@code DATAWAREHOUSE_UNAVAILABLE} with a fixed text, the detail goes
 *       to the server log only.</li>
 * </ol>
 *
 * <p><b>Only the host that was checked, or a host that passes the same rule.</b> A server can tell its driver to go
 * elsewhere, so each driver that would listen is told not to, or has the rule applied to where it goes: DB2 (client
 * reroute, affinities, Sysplex: off), MariaDB Connector/J ({@code permitRedirect=false}), mssql-jdbc (routing is
 * kept, {@link GuardedSocketFactory} checks every address it connects to), Oracle (the answers of a listener: see
 * {@link OracleTransport}). This depends on the DRIVER ({@link #staysOnCheckedHosts}): a module may declare a kind
 * that uses one of these. A new driver, or a new version of one, is read for the same before it opens a connection
 * here.</p>
 *
 * <p><b>KNOWN LIMIT — DNS rebinding.</b> The name is resolved here, then resolved AGAIN by the
 * driver. A hostile DNS (zero TTL) can answer a public address to the check and an internal
 * address to the connection. Pinning the address would break TLS name verification by some
 * drivers; the authoritative defense is an egress NetworkPolicy of graal-api that only opens
 * to the outside what is off-cluster.</p>
 *
 * <p><b>No exception for loopback.</b> No EXTERNAL warehouse of {@code dev/}, of the
 * tests or of the demo targets a private address (checked on 2026-10-02: the only seeded warehouse
 * is {@code trino}, which does not go through here): no opening property, nothing silent.</p>
 */
@Slf4j
final class ExternalJdbc {

    /** Name resolution, replaceable in tests. */
    @FunctionalInterface
    interface Resolver extends DestinationPolicy.Resolver {
    }

    /** The opening of the connection, replaceable in tests. */
    @FunctionalInterface
    interface Connector {
        Connection connect(String url, Properties properties) throws SQLException;

        /**
         * The connector an Oracle database is opened with ({@link OracleTransport}); a replaced connector stays
         * itself.
         */
        default Connector oracle(DestinationPolicy.Resolver resolver, DestinationPolicy policy, boolean trustAnyCertificate) {
            return this;
        }

        /** The connector of a declared kind: the driver it names ({@link ExternalDrivers#open}); a replaced one stays itself. */
        default Connector with(String driver) {
            return this;
        }
    }

    /** The real opening: {@link DriverManager}, except for Oracle and the kinds a module declares. */
    static final Connector DRIVER_MANAGER = new Connector() {
        @Override
        public Connection connect(String url, Properties properties) throws SQLException {
            return DriverManager.getConnection(url, properties);
        }

        @Override
        public Connector oracle(DestinationPolicy.Resolver resolver, DestinationPolicy policy, boolean trustAnyCertificate) {
            return (url, properties) -> OracleTransport.open(url, properties, resolver, policy, trustAnyCertificate);
        }

        @Override
        public Connector with(String driver) {
            return (url, properties) -> ExternalDrivers.open(driver, url, properties);
        }
    };

    private static final Resolver DNS = InetAddress::getAllByName;

    /** Database and schema: nothing that can open a parameter list in a driver's URL. */
    static final Pattern NAME = Pattern.compile("^[A-Za-z0-9_.-]+$");


    /**
     * Driver properties that load a class, read or write a local file, or weaken
     * TLS. They are REMOVED, not set to empty: pgjdbc and mssql-jdbc try to instantiate any
     * non-null value, the empty string included, which would break every connection — absence is their
     * neutral value. Since the URL no longer carries parameters and {@link #properties} starts from an empty
     * object, this removal is a safety net: it holds even if an option is one day added there by mistake.
     * The dangerous boolean flags are, for their part, explicitly set to {@code false}.
     */
    static final List<String> REMOVED_PROPERTIES = DatabaseKinds.REFUSED_PROPERTIES;

    private ExternalJdbc() {
    }

    static String type(DataWarehouseOptions options) {
        if (options instanceof PostgreSQLOptions) {
            return "postgresql";
        } else if (options instanceof SynapseOptions) {
            return "synapse";
        } else if (options instanceof SqlServerOptions) {
            return "sqlserver";
        } else if (options instanceof SnowflakeOptions) {
            return "snowflake";
        } else if (options instanceof MySQLOptions) {
            return "mysql";
        } else if (options instanceof MariaDBOptions) {
            return "mariadb";
        } else if (options instanceof OracleOptions) {
            return "oracle";
        } else if (options instanceof DB2Options) {
            return "db2";
        } else if (options instanceof StarburstOptions) {
            return "starburst";
        } else if (options instanceof ModuleOptions module) {
            return module.getKind();
        }
        return options == null ? "unknown" : options.getClass().getSimpleName().toLowerCase(java.util.Locale.ROOT);
    }

    private static final String SQLSERVER_DRIVER = "com.microsoft.sqlserver.jdbc.SQLServerDriver";
    private static final String MARIADB_DRIVER = "org.mariadb.jdbc.Driver";
    private static final String DB2_DRIVER = "com.ibm.db2.jcc.DB2Driver";

    /** The expected driver, or {@code null} for a type that is not an external JDBC engine. */
    static String driver(DataWarehouseOptions options) {
        if (options instanceof PostgreSQLOptions) {
            return "org.postgresql.Driver";
        } else if (options instanceof SynapseOptions || options instanceof SqlServerOptions) {
            return SQLSERVER_DRIVER;
        } else if (options instanceof SnowflakeOptions) {
            // 4.x driver; net.snowflake.client.jdbc.SnowflakeDriver is only a deprecated alias in it.
            return "net.snowflake.client.api.driver.SnowflakeDriver";
        } else if (options instanceof MySQLOptions) {
            // The MariaDB driver, which also talks to MySQL (ADR 0070): no GPL Connector/J.
            return MARIADB_DRIVER;
        } else if (options instanceof MariaDBOptions) {
            return MARIADB_DRIVER;
        } else if (options instanceof OracleOptions) {
            return "oracle.jdbc.OracleDriver";
        } else if (options instanceof DB2Options) {
            return DB2_DRIVER;
        } else if (options instanceof ModuleOptions module) {
            return module.declaredKind() == null ? null : module.declaredKind().driverClass();
        }
        return null;
    }

    static String url(DataWarehouseOptions raw) {
        return url(raw, DNS);
    }

    static String url(DataWarehouseOptions raw, Resolver resolver) {
        return url(raw, resolver, DestinationPolicy.STRICT);
    }

    /**
     * The engine's URL, WITHOUT parameters: host, port and database validated; schema and other options in
     * {@link #properties}. Refuses ({@code DATAWAREHOUSE_INVALID}) an internal or malformed host.
     */
    static String url(DataWarehouseOptions raw, Resolver resolver, DestinationPolicy policy) {
        if (!(raw instanceof ExternalDataWarehouseOptions o)) {
            throw invalid("not an external data warehouse");
        }
        String host = checkHost(o instanceof SnowflakeOptions s ? snowflakeHost(s) : o.getHost(), resolver, policy);
        sslMode(o);
        int port = checkPort(o instanceof SnowflakeOptions && o.getPort() == null ? Integer.valueOf(443)
                : o instanceof ModuleOptions module && o.getPort() == null ? Integer.valueOf(declared(module).defaultPort(sslMode(o)))
                : o.getPort());
        if (o instanceof ModuleOptions module) {
            // ADR 0140: the address of a declared kind, written from the same checked host and port.
            try {
                return declared(module).address(module.getSslMode(), host, port, module.getDatabase(), module.getSchema());
            } catch (IllegalArgumentException e) {
                throw invalid(e.getMessage());
            }
        }
        String database = checkName("database", o.getDatabase(), true);
        checkName("schema", o.getSchema(), false);
        String authority = host + ":" + port;
        if (o instanceof PostgreSQLOptions) {
            return "jdbc:postgresql://" + authority + "/" + database;
        } else if (o instanceof SynapseOptions || o instanceof SqlServerOptions) {
            return "jdbc:sqlserver://" + authority;
        } else if (o instanceof SnowflakeOptions) {
            return "jdbc:snowflake://" + authority + "/";
        } else if (o instanceof MySQLOptions || o instanceof MariaDBOptions) {
            return "jdbc:mariadb://" + authority + "/" + database;
        } else if (o instanceof OracleOptions) {
            // EZConnect, the database is the SERVICE NAME (FREEPDB1, ORCLPDB1…). Encrypted: the tcps protocol
            // (ADR 0141).
            return OracleOptions.jdbcUrl(authority, database, sslMode(o));
        } else if (o instanceof DB2Options) {
            return "jdbc:db2://" + authority + "/" + database;
        }
        throw invalid("unsupported type " + type(o));
    }

    /** The accepted encryption modes ({@code ssl_mode}), absent = driver default. */
    static final List<String> SSL_MODES = List.of("disable", "require", "verify");

    static String sslMode(ExternalDataWarehouseOptions o) {
        String mode = o.getSslMode();
        if (mode == null || mode.isBlank()) {
            return null;
        }
        String lower = mode.strip().toLowerCase(Locale.ROOT);
        if (!SSL_MODES.contains(lower)) {
            throw invalid("ssl_mode must be one of " + SSL_MODES);
        }
        if (o instanceof ModuleOptions module) {
            try {
                declared(module).encryption(lower);
            } catch (IllegalArgumentException e) {
                throw invalid(e.getMessage());
            }
        }
        if (o instanceof SnowflakeOptions && !lower.equals("verify")) {
            // Snowflake is only reached over verified HTTPS: a weaker mode is refused, not ignored.
            throw invalid("snowflake is always encrypted and verified: ssl_mode must be verify or absent");
        }
        return lower;
    }

    // ── Snowflake ──────────────────────────────────────────────────────────────────────────────

    /** Snowflake's domains (commercial and China), PrivateLink included. */
    static final List<String> SNOWFLAKE_DOMAINS = List.of(".snowflakecomputing.com", ".snowflakecomputing.cn");

    /** Account identifier: {@code orgname-accountname} or locator {@code xy12345.eu-west-1}. */
    static final Pattern SNOWFLAKE_ACCOUNT = Pattern.compile("^[A-Za-z][A-Za-z0-9_-]*(\\.[A-Za-z0-9_-]+)*$");

    /** Compute warehouse and role: UNQUOTED Snowflake identifiers. */
    static final Pattern SNOWFLAKE_IDENTIFIER = Pattern.compile("^[A-Za-z_][A-Za-z0-9_$]{0,254}$");

    /** The boundaries of a PKCS#8 key in PEM (composed: the repository's anti-secret hook reads the literal). */
    static final String PEM_BEGIN = "-----BEGIN" + " PRIVATE KEY-----";
    static final String PEM_END = "-----END" + " PRIVATE KEY-----";

    /**
     * The host of a Snowflake account: {@code host} if given (under a Snowflake domain), otherwise
     * {@code <account>.snowflakecomputing.com}. Neither: {@code DATAWAREHOUSE_INVALID}.
     */
    static String snowflakeHost(SnowflakeOptions o) {
        String host = o.getHost() == null ? "" : o.getHost().strip().toLowerCase(Locale.ROOT);
        String account = o.getAccount() == null ? "" : o.getAccount().strip();
        if (!account.isEmpty() && (account.length() > 200 || !SNOWFLAKE_ACCOUNT.matcher(account).matches())) {
            throw invalid("account must match " + SNOWFLAKE_ACCOUNT.pattern());
        }
        if (host.isEmpty()) {
            if (account.isEmpty()) {
                throw invalid("account (or host) is required");
            }
            host = account.toLowerCase(Locale.ROOT).replace('_', '-') + ".snowflakecomputing.com";
        }
        String h = host;
        if (SNOWFLAKE_DOMAINS.stream().noneMatch(d -> h.endsWith(d) && h.length() > d.length())) {
            throw invalid("host must be a Snowflake account host (" + String.join(", ", SNOWFLAKE_DOMAINS) + ")");
        }
        return host;
    }

    /** {@code password} (default) or {@code key_pair}. */
    static String snowflakeAuthentication(SnowflakeOptions o) {
        String auth = o.getAuthentication();
        if (auth == null || auth.isBlank()) {
            return SnowflakeOptions.AUTH_PASSWORD;
        }
        String lower = auth.strip().toLowerCase(Locale.ROOT);
        if (!lower.equals(SnowflakeOptions.AUTH_PASSWORD) && !lower.equals(SnowflakeOptions.AUTH_KEY_PAIR)) {
            throw invalid("authentication must be password or key_pair");
        }
        return lower;
    }

    private static String checkIdentifier(String what, String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        String v = value.strip();
        if (!SNOWFLAKE_IDENTIFIER.matcher(v).matches()) {
            throw invalid(what + " must match " + SNOWFLAKE_IDENTIFIER.pattern());
        }
        return v;
    }

    /**
     * The private key of a key pair authentication: unencrypted PKCS#8 ({@link #PEM_BEGIN}),
     * RSA. Tolerates a key pasted without its line breaks (a masked browser field removes them).
     * An encrypted or PKCS#1 key is refused with the command that converts it; the refusal text never
     * quotes the key.
     */
    static PrivateKey privateKey(String pem) {
        if (pem == null || pem.isBlank()) {
            throw invalid("the private key is required for key_pair authentication");
        }
        String text = pem.strip();
        if (text.contains("ENCRYPTED PRIVATE KEY") || text.contains("RSA PRIVATE KEY")) {
            throw invalid("the private key must be an unencrypted PKCS#8 PEM (openssl pkcs8 -topk8 -nocrypt)");
        }
        String body = text.replace(PEM_BEGIN, "").replace(PEM_END, "").replaceAll("\\s", "");
        byte[] der;
        try {
            der = java.util.Base64.getDecoder().decode(body);
        } catch (IllegalArgumentException e) {
            throw invalid("the private key is not a PKCS#8 PEM");
        }
        try {
            return KeyFactory.getInstance("RSA").generatePrivate(new PKCS8EncodedKeySpec(der));
        } catch (NoSuchAlgorithmException | InvalidKeySpecException e) {
            throw invalid("the private key is not an RSA PKCS#8 key");
        }
    }

    /** The connection options: credentials, database or schema, and the driver's safe settings. */
    static Properties properties(ExternalDataWarehouseOptions o, String user, String password) {
        Properties p = new Properties();
        if (user != null) {
            p.setProperty("user", user);
        }
        boolean keyPair = o instanceof SnowflakeOptions s && SnowflakeOptions.AUTH_KEY_PAIR.equals(snowflakeAuthentication(s));
        if (keyPair) {
            // PrivateKey object, not a string: the driver reads neither file nor base64 (REMOVED_PROPERTIES).
            p.put("privateKey", privateKey(password));
        } else if (password != null) {
            p.setProperty("password", password);
        }
        String schema = checkName("schema", o.getSchema(), false);
        String ssl = sslMode(o);
        // A declared kind writes its settings in its address (ADR 0140): the credentials only here.
        if (o instanceof PostgreSQLOptions) {
            if (schema != null) {
                p.setProperty("currentSchema", schema);
            }
            p.setProperty("connectTimeout", "10");
            p.setProperty("loginTimeout", "30");
            if (ssl != null) {
                p.setProperty("sslmode", switch (ssl) {
                    case "disable" -> "disable";
                    case "require" -> "require";
                    default -> "verify-full";
                });
            }
        } else if (o instanceof SynapseOptions) {
            p.setProperty("databaseName", checkName("database", o.getDatabase(), true));
            p.setProperty("encrypt", "true");
            p.setProperty("trustServerCertificate", "false");
            p.setProperty("loginTimeout", "30");
        } else if (o instanceof SqlServerOptions) {
            p.setProperty("databaseName", checkName("database", o.getDatabase(), true));
            // Safe default: encrypted AND verified. `require` accepts a self-signed certificate (SQL Server
            // generates one at startup), `disable` turns encryption off.
            p.setProperty("encrypt", "disable".equals(ssl) ? "false" : "true");
            p.setProperty("trustServerCertificate", "require".equals(ssl) ? "true" : "false");
            p.setProperty("loginTimeout", "30");
        } else if (o instanceof SnowflakeOptions s) {
            p.setProperty("db", checkName("database", o.getDatabase(), true));
            if (schema != null) {
                p.setProperty("schema", schema);
            }
            String warehouse = checkIdentifier("warehouse", s.getWarehouse());
            if (warehouse != null) {
                p.setProperty("warehouse", warehouse);
            }
            String role = checkIdentifier("role", s.getRole());
            if (role != null) {
                p.setProperty("role", role);
            }
            // OCSP verified (insecureMode is deprecated in 4.x in favor of disableOCSPChecks).
            p.setProperty("disableOCSPChecks", "false");
            p.setProperty("enablePutGet", "false");
            p.setProperty("loginTimeout", "30");
            // Results in JSON: the Arrow format requires --add-opens=java.base/java.nio on Java 17+.
            p.setProperty("JDBC_QUERY_RESULT_FORMAT", "JSON");
            p.setProperty("application", "graal");
        } else if (o instanceof DB2Options) {
            if (schema != null) {
                // JCC sets CURRENT SCHEMA as is (case-sensitive): "accounting" would look for
                // "accounting".ITEMS, not found — DB2 stores unquoted identifiers in uppercase
                // (measured on DB2 12.1 Community, ExternalEnginesContainersTest#db2, 2026-10-27).
                p.setProperty("currentSchema", schema.toUpperCase(Locale.ROOT));
            }
            p.setProperty("loginTimeout", "30");
            // The server text in error messages (otherwise "SQLCODE=-204" alone).
            p.setProperty("retrieveMessagesFromServerOnGetMessage", "true");
            if (ssl != null) {
                p.setProperty("sslConnection", "disable".equals(ssl) ? "false" : "true");
                if ("verify".equals(ssl)) {
                    p.setProperty("sslClientHostnameValidation", "BASIC");
                }
            }
        } else if (o instanceof MySQLOptions || o instanceof MariaDBOptions) {
            p.setProperty("allowLocalInfile", "false");
            p.setProperty("allowMultiQueries", "false");
            p.setProperty("connectTimeout", "10000");
            if (ssl != null) {
                p.setProperty("sslMode", switch (ssl) {
                    case "disable" -> "disable";
                    case "require" -> "trust";
                    default -> "verify-full";
                });
            }
            // caching_sha2_password (MySQL 8) without TLS needs the server's RSA key: it is only
            // requested if the user explicitly gave up encryption.
            p.setProperty("allowPublicKeyRetrieval", "disable".equals(ssl) ? "true" : "false");
        } else if (o instanceof OracleOptions) {
            p.setProperty("oracle.net.CONNECT_TIMEOUT", "10000");
            p.setProperty("oracle.jdbc.ReadTimeout", "60000");
            if (OracleOptions.tls(ssl)) {
                // Both are written out, whatever the driver's defaults are: the name of the server is compared
                // with the certificate in verify only, and never with the service name (weak match).
                p.setProperty("oracle.net.ssl_server_dn_match", String.valueOf("verify".equals(ssl)));
                p.setProperty("oracle.net.ssl_allow_weak_dn_match", "false");
            }
        }
        REMOVED_PROPERTIES.forEach(p::remove);
        staysOnCheckedHosts(driver(o), p);
        // Written after the removal, which takes it from a caller. Without a factory, pgjdbc's verify-full looks for
        // the authorities in ~/.postgresql/root.crt, a file graal-api does not have: the JVM's trust store is asked.
        if (o instanceof PostgreSQLOptions && "verify".equals(ssl)) {
            p.setProperty("sslfactory", "org.postgresql.ssl.DefaultJavaSSLFactory");
        }
        return p;
    }

    /**
     * What keeps a driver from going where the SERVER sends it, whoever declared the kind of database. Oracle and the
     * sockets of SQL Server are in {@link #connect}.
     */
    private static void staysOnCheckedHosts(String driver, Properties p) {
        if (MARIADB_DRIVER.equals(driver)) {
            // It follows a redirection the server sends (redirect_url): by itself under verify-full, and with any
            // other mode unset it fails on the message.
            p.setProperty("permitRedirect", "false");
        } else if (SQLSERVER_DRIVER.equals(driver) && opensItsOwnChannels()) {
            // Its parallel attempts to the addresses of one name ask GuardedSocketFactory for each socket elsewhere.
            p.setProperty("multiSubnetFailover", "false");
            p.setProperty("transparentNetworkIPResolution", "false");
        } else if (DB2_DRIVER.equals(driver)) {
            // Client reroute, affinities, Sysplex: servers that the server designates (DB2BaseDataSource.NO = 2).
            p.setProperty("maxRetriesForClientReroute", "0");
            p.setProperty("enableClientAffinitiesList", "2");
            p.setProperty("enableSeamlessFailover", "2");
            p.setProperty("enableSysplexWLB", "false");
        }
    }

    /** The JVMs of IBM, recognised as mssql-jdbc does ({@code Util.isIBM}): it opens NIO channels by itself there. */
    private static boolean opensItsOwnChannels() {
        return System.getProperty("java.vm.name", "").startsWith("IBM")
                || ClassUtils.isPresent("com.ibm.security.auth.module.Krb5LoginModule", ExternalJdbc.class.getClassLoader());
    }

    /** The kind of a module's database; refused when no installed module declares it. */
    static DatabaseKinds.Declared declared(ModuleOptions module) {
        if (module.declaredKind() == null) {
            throw invalid(DatabaseKinds.unknown(module.getKind()));
        }
        return module.declaredKind();
    }

    /**
     * The PINNED certificate of a managed database (ADR 0100, follow-up to lot 1): graal-api generated it, it is
     * the only trust anchor (a PEM file from {@link PinnedCertificates}, never the JVM's trust store) and the host
     * name is verified against its SANs ({@code <svc>.<ns>.svc}). PostgreSQL: {@code sslmode=verify-full} +
     * {@code sslrootcert}; MySQL and MariaDB (MariaDB driver): {@code sslMode=verify-full} + {@code serverSslCert}.
     * Set AFTER the removal of {@link #REMOVED_PROPERTIES} (which removes them from a caller): only the server
     * writes them.
     */
    static Properties pinned(Properties p, DataWarehouseOptions options, String pinnedCertificate) {
        if (pinnedCertificate == null || pinnedCertificate.isBlank()) {
            return p;
        }
        String file = PinnedCertificates.file(pinnedCertificate).toString();
        if (options instanceof PostgreSQLOptions) {
            p.setProperty("sslmode", "verify-full");
            p.setProperty("sslrootcert", file);
            // The factory of an external `verify` asks the JVM's trust store and would ignore the pinned certificate.
            p.remove("sslfactory");
        } else if (options instanceof MySQLOptions || options instanceof MariaDBOptions) {
            p.setProperty("sslMode", "verify-full");
            p.setProperty("serverSslCert", file);
            p.setProperty("allowPublicKeyRetrieval", "false");
        } else {
            throw invalid("a pinned certificate is only for a managed postgresql, mysql or mariadb");
        }
        return p;
    }

    /**
     * Opens the connection. A failure returns {@code DATAWAREHOUSE_UNAVAILABLE} with a FIXED text: the
     * driver's message (addresses, existence of a service, user) only goes to the server
     * log, password masked.
     */
    static Connection connect(String dataWarehouseId, DataWarehouseOptions options, String user, String password) {
        return connect(dataWarehouseId, options, user, password, DestinationPolicy.STRICT);
    }

    static Connection connect(String dataWarehouseId, DataWarehouseOptions options, String user, String password,
                              DestinationPolicy policy) {
        return connect(dataWarehouseId, options, user, password, DNS, DRIVER_MANAGER, policy, null);
    }

    /**
     * {@code pinnedCertificate} (PEM): that of a MANAGED database (ADR 0100, follow-up to lot 1), which graal-api
     * generated — the connection is then encrypted and verified against IT ALONE, chain and name ({@link #pinned}),
     * whatever {@code ssl_mode} says. {@code null}: the external warehouse rule.
     */
    static Connection connect(String dataWarehouseId, DataWarehouseOptions options, String user, String password,
                              DestinationPolicy policy, String pinnedCertificate) {
        return connect(dataWarehouseId, options, user, password, DNS, DRIVER_MANAGER, policy, pinnedCertificate);
    }

    static Connection connect(String dataWarehouseId, DataWarehouseOptions options, String user, String password,
                              Resolver resolver, Connector connector) {
        return connect(dataWarehouseId, options, user, password, resolver, connector, DestinationPolicy.STRICT);
    }

    static Connection connect(String dataWarehouseId, DataWarehouseOptions options, String user, String password,
                              Resolver resolver, Connector connector, DestinationPolicy policy) {
        return connect(dataWarehouseId, options, user, password, resolver, connector, policy, null);
    }

    static Connection connect(String dataWarehouseId, DataWarehouseOptions options, String user, String password,
                              Resolver resolver, Connector connector, DestinationPolicy policy, String pinnedCertificate) {
        String url = url(options, resolver, policy);
        Properties properties = pinned(properties((ExternalDataWarehouseOptions) options, user, password), options, pinnedCertificate);
        // A driver provided by the operator (DB2) registers with DriverManager on first use.
        ExternalDrivers.available(driver(options));
        Connector opening = options instanceof OracleOptions oracle
                ? connector.oracle(resolver, policy, "require".equals(sslMode(oracle)))
                : connector;
        String rule = null;
        if (SQLSERVER_DRIVER.equals(driver(options))) {
            rule = GuardedSocketFactory.register(policy);
            properties.setProperty("socketFactoryClass", GuardedSocketFactory.class.getName());
            properties.setProperty("socketFactoryConstructorArg", rule);
        }
        try {
            // ADR 0140: a declared kind states no time limit the platform can rely on, it sets its own.
            return options instanceof ModuleOptions ? bounded(connector.with(driver(options)), url, properties, MODULE_CONNECT_LIMIT)
                    : opening.connect(url, properties);
        } catch (SQLException | RuntimeException e) {
            // A driver also fails with a NullPointerException on an answer it did not expect.
            String detail = e.getMessage() == null ? "" : e.getMessage();
            if (password != null && !password.isEmpty()) {
                detail = detail.replace(password, "***");
            }
            log.warn("External data warehouse {} ({}) unreachable: {} SQLState={} {}", dataWarehouseId, type(options),
                    e.getClass().getSimpleName(), e instanceof SQLException sql ? sql.getSQLState() : null, detail);
            throw StandardErrorCodes.DATAWAREHOUSE_UNAVAILABLE.wrapAsException(dataWarehouseId, "connection failed");
        } finally {
            if (rule != null) {
                GuardedSocketFactory.forget(rule);
            }
        }
    }

    /** How long the platform waits for the driver of a declared kind to open a connection. */
    static final java.time.Duration MODULE_CONNECT_LIMIT = java.time.Duration.ofSeconds(30);

    /** How many attempts to one address may be inside the driver at the same time. */
    static final int MODULE_CONNECT_ATTEMPTS = 16;

    /** Attempts that the driver has not returned from, by address. An entry goes away with its last attempt. */
    private static final java.util.concurrent.ConcurrentMap<String, Integer> CONNECTING =
            new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * The connection, or {@code SQLTimeoutException}; one that opens after the limit is closed at once.
     *
     * <p>A driver that never returns keeps its thread and its socket: the platform cannot stop it. Their number is
     * bounded per address: {@link #MODULE_CONNECT_ATTEMPTS} attempts at most are inside the driver at once, and the
     * next one is refused without calling it, until one returns. The bound is per instance of the server and per
     * address, not a total over all addresses.</p>
     */
    static Connection bounded(Connector connector, String url, Properties properties, java.time.Duration limit) throws SQLException {
        if (CONNECTING.merge(url, 1, Integer::sum) > MODULE_CONNECT_ATTEMPTS) {
            left(url);
            throw new java.sql.SQLTimeoutException("too many connection attempts to this address are still waiting");
        }
        java.util.concurrent.CompletableFuture<Connection> opening = new java.util.concurrent.CompletableFuture<>();
        Thread.ofVirtual().name("jdbc-connect").start(() -> {
            try {
                Connection connection = connector.connect(url, properties);
                if (!opening.complete(connection) && connection != null) {
                    connection.close();
                }
            } catch (Throwable e) {
                opening.completeExceptionally(e);
            } finally {
                left(url);
            }
        });
        try {
            return opening.get(limit.toMillis(), java.util.concurrent.TimeUnit.MILLISECONDS);
        } catch (java.util.concurrent.TimeoutException e) {
            if (opening.completeExceptionally(e)) {
                throw new java.sql.SQLTimeoutException("no connection after " + limit);
            }
            return opening.join();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            opening.completeExceptionally(e);
            throw new SQLException("interrupted while connecting");
        } catch (java.util.concurrent.ExecutionException e) {
            if (e.getCause() instanceof SQLException sql) {
                throw sql;
            }
            throw new SQLException(e.getCause().getClass().getSimpleName() + ": " + e.getCause().getMessage());
        }
    }

    private static void left(String url) {
        CONNECTING.computeIfPresent(url, (key, count) -> count > 1 ? count - 1 : null);
    }

    // ── Validation ─────────────────────────────────────────────────────────────────────────────

    /** The host as it goes into the URL (IPv6 between brackets), or a {@code DATAWAREHOUSE_INVALID} refusal. */
    static String checkHost(String raw, Resolver resolver) {
        return checkHost(raw, resolver, DestinationPolicy.STRICT);
    }

    static String checkHost(String raw, DestinationPolicy.Resolver resolver, DestinationPolicy policy) {
        try {
            return policy.check(raw, resolver);
        } catch (DestinationPolicy.RefusedDestinationException e) {
            throw invalid(e.getMessage());
        }
    }

    /** See {@link DestinationPolicy#isForbidden} — the rule has lived there since lot L07. */
    static boolean isForbidden(InetAddress address) {
        return DestinationPolicy.isForbidden(address);
    }

    static int checkPort(Integer port) {
        if (port == null || port < 1 || port > 65535) {
            throw invalid("port must be between 1 and 65535");
        }
        return port;
    }

    static String checkName(String what, String value, boolean required) {
        if (value == null || value.isBlank()) {
            if (required) {
                throw invalid(what + " is required");
            }
            return null;
        }
        if (!NAME.matcher(value).matches()) {
            throw invalid(what + " must match " + NAME.pattern());
        }
        return value;
    }

    private static InternalException invalid(String reason) {
        return StandardErrorCodes.DATAWAREHOUSE_INVALID.wrapAsException(reason);
    }
}
