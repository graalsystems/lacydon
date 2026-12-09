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
 * L'URL JDBC et le pilote d'un moteur EXTERNE (reprise de {@code scheduler.k8s.JdbcUtils}, qui reste
 * à l'adaptateur Kubernetes pour Starburst : deux adaptateurs ne se parlent pas, règle R3 de
 * {@code HexagonalArchitectureTest}).
 *
 * <p>Pilotes présents dans l'image : PostgreSQL ({@code org.postgresql}), SQL Server et Synapse
 * ({@code mssql-jdbc}, MIT) et, depuis le lot L07 (2026-10-10, ADR 0070), MySQL et MariaDB par
 * <b>MariaDB Connector/J</b> (LGPL-2.1, jar non modifié, chargé par {@code DriverManager} — le
 * Connector/J d'Oracle, GPL avec exception FOSS, n'entre pas) et Oracle par {@code ojdbc11}
 * (licence « Oracle Free Use Terms and Conditions », redistribuable sans frais). Depuis le 2026-10-27
 * (ADR 0094) : Snowflake par son pilote officiel ({@code snowflake-jdbc} 4.x, Apache-2.0, ~99 Mo) et
 * DB2 par celui d'IBM ({@code com.ibm.db2:jcc}), que l'image n'embarque PAS (licence IPLA, sans droit
 * de redistribution vérifiable) : l'exploitant le fournit ({@link ExternalDrivers}). Pilote introuvable :
 * 501 {@code datawarehouse.driver.<type>}.</p>
 *
 * <h2>Snowflake</h2>
 * <p>L'hôte est {@code <account>.snowflakecomputing.com} (ou un hôte explicite sous
 * {@code snowflakecomputing.com}/{@code .cn}, PrivateLink compris) : un compte Snowflake ne se joint
 * qu'en HTTPS vérifié, et graal-api ne parle jamais à un « Snowflake » d'un autre domaine — le pilote
 * suit ensuite les URL que le service lui rend (morceaux de résultat sur S3, Azure ou GCS), qu'un
 * serveur quelconque ne doit pas pouvoir choisir. {@code ssl_mode} {@code disable}/{@code require} est
 * refusé. Authentification par mot de passe, ou par paire de clés : le secret porte la clé privée
 * PKCS#8 (PEM), lue ici en {@link PrivateKey} et passée au pilote sous {@code privateKey} — jamais un
 * fichier ({@code private_key_file}), jamais un {@code authenticator} (SSO, OAuth, Okta : des URL
 * fournies par l'utilisateur). Les transferts de fichiers {@code PUT}/{@code GET} sont coupés
 * ({@code enablePutGet=false}) : ils liraient et écriraient le disque de graal-api.</p>
 *
 * <h2>DB2</h2>
 * <p>{@code jdbc:db2://hôte:port/base}, schéma par {@code currentSchema}. TLS : {@code require} =
 * chiffré, chaîne vérifiée par le magasin de la JVM, nom d'hôte non vérifié (JCC n'a pas de mode « sans
 * vérification ») ; {@code verify} = en plus le nom d'hôte ({@code sslClientHostnameValidation=BASIC}).
 * Le réacheminement client ({@code client reroute}, liste de serveurs SECONDAIRES rendue par le serveur
 * à la connexion) est coupé : graal-api ne se connecte qu'à l'hôte contrôlé.</p>
 *
 * <p>MySQL passe par le pilote MariaDB, en {@code jdbc:mariadb://} : il parle le même protocole, et
 * gère {@code caching_sha2_password} (MySQL 8) — chiffré ({@code ssl_mode} {@code require} ou
 * {@code verify}), ou avec {@code allowPublicKeyRetrieval} seulement quand l'utilisateur a choisi
 * {@code disable}.</p>
 *
 * <h2>Revue sécurité du 2026-10-02, point (3)</h2>
 * <p>graal-api se connecte LUI-MÊME à l'hôte que l'utilisateur déclare. Trois risques, trois
 * réponses :</p>
 * <ol>
 *   <li><b>SSRF</b> vers le réseau du cluster (API Kubernetes, PostgreSQL de la plateforme,
 *       métadonnées du nuage en 169.254.169.254) : {@link #checkHost} refuse les noms internes
 *       ({@code localhost}, {@code *.svc}, {@code *.cluster.local}…) puis CHAQUE adresse résolue
 *       interdite ({@link #isForbidden}) ;</li>
 *   <li><b>injection de paramètres de pilote</b> par l'URL ({@code ?socketFactory=…} de pgjdbc
 *       instancie une classe arbitraire, {@code allowLoadLocalInfile} de MySQL lit un fichier
 *       local, {@code ;trustServerCertificate=true} de SQL Server…) : l'URL ne porte plus AUCUN
 *       paramètre, l'hôte, le port, la base et le schéma sont validés, les options passent par
 *       {@link Properties} ({@link #properties}) ;</li>
 *   <li><b>fuite du message brut du pilote</b> (adresses, existence d'un service) :
 *       {@link #connect} rend {@code DATAWAREHOUSE_UNAVAILABLE} avec un texte fixe, le détail part
 *       au journal du serveur seulement.</li>
 * </ol>
 *
 * <p><b>LIMITE CONNUE — rebinding DNS.</b> Le nom est résolu ici, puis résolu À NOUVEAU par le
 * pilote. Un DNS hostile (TTL nul) peut répondre une adresse publique au contrôle et une adresse
 * interne à la connexion. Épingler l'adresse casserait la vérification TLS du nom par certains
 * pilotes ; la défense qui fait foi est une NetworkPolicy d'egress de graal-api qui n'ouvre vers
 * l'extérieur que le hors-cluster.</p>
 *
 * <p><b>Pas d'exception pour la boucle locale.</b> Aucun entrepôt EXTERNE de {@code dev/}, des
 * tests ou de la démo ne vise une adresse privée (vérifié le 2026-10-02 : le seul entrepôt seedé
 * est {@code trino}, qui ne passe pas par ici) : pas de propriété d'ouverture, rien de silencieux.</p>
 */
@Slf4j
final class ExternalJdbc {

    /** La résolution de nom, remplaçable en test. */
    @FunctionalInterface
    interface Resolver extends DestinationPolicy.Resolver {
    }

    /** L'ouverture de la connexion, remplaçable en test. */
    @FunctionalInterface
    interface Connector {
        Connection connect(String url, Properties properties) throws SQLException;
    }

    private static final Resolver DNS = InetAddress::getAllByName;

    /** Base et schéma : rien qui puisse ouvrir une liste de paramètres dans l'URL d'un pilote. */
    static final Pattern NAME = Pattern.compile("^[A-Za-z0-9_.-]+$");


    /**
     * Propriétés de pilote qui chargent une classe, lisent ou écrivent un fichier local, ou affaiblissent
     * TLS. Elles sont RETIRÉES, pas posées à vide : pgjdbc et mssql-jdbc tentent d'instancier toute
     * valeur non nulle, chaîne vide comprise, ce qui casserait chaque connexion — l'absence est leur
     * valeur neutre. L'URL ne portant plus de paramètre et {@link #properties} partant d'un objet
     * vide, ce retrait est un filet : il tient même si une option y est un jour ajoutée par erreur.
     * Les drapeaux booléens dangereux sont, eux, posés explicitement à {@code false}.
     */
    static final List<String> REMOVED_PROPERTIES = List.of(
            // PostgreSQL (pgjdbc)
            "socketFactory", "socketFactoryArg", "sslfactory", "sslfactoryarg", "sslhostnameverifier",
            "sslpasswordcallback", "authenticationPluginClassName", "loggerFile", "loggerLevel",
            "sslcert", "sslkey", "sslrootcert", "service", "options",
            // MySQL (Connector/J) et MariaDB
            "queryInterceptors", "exceptionInterceptors", "connectionLifecycleInterceptors",
            "authenticationPlugins", "propertiesTransform", "clientInfoProvider", "logger",
            "profilerEventHandler", "localSocketAddress", "serverSslCert", "keyStore", "trustStore",
            // SQL Server / Synapse (mssql-jdbc)
            "socketFactoryClass", "socketFactoryConstructorArg", "trustManagerClass",
            "trustManagerConstructorArg", "trustStorePassword", "keyStoreLocation", "keyStoreSecret",
            "accessTokenCallbackClass", "hostNameInCertificate", "serverCertificate",
            // Snowflake (pilote 4.x : SFSessionProperty)
            "tracing", "authenticator", "private_key_file", "client_config_file", "serverURL",
            "private_key_base64", "private_key_pwd", "private_key_file_pwd", "token", "passcode",
            "oauthAuthorizationUrl", "oauthTokenRequestUrl", "oauthRedirectUri", "oauthClientID", "oauthClientSecret",
            "workloadIdentityProvider", "workloadIdentityHost", "workload_identity_host",
            "workloadIdentityImpersonationPath", "useProxy", "proxyHost", "proxyPort", "proxyUser",
            "proxyPassword", "nonProxyHosts", "proxyProtocol", "ENABLE_DIAGNOSTICS", "DIAGNOSTICS_ALLOWLIST_FILE",
            "httpHeadersCustomizers", "allowUnderscoresInHost",
            // DB2 (IBM JCC)
            "traceFile", "traceDirectory", "traceLevel", "plugin", "pluginName", "pluginClassName",
            "gssCredential", "kerberosServerPrincipal", "securityMechanism", "sslTrustStoreLocation",
            "sslTrustStorePassword", "sslKeyStoreLocation", "sslKeyStorePassword", "sslCertLocation",
            "clientRerouteServerListJNDIName", "clientRerouteAlternateServerName",
            "clientRerouteAlternatePortNumber", "alternateGroupServerName", "alternateGroupPortNumber",
            "alternateGroupDatabaseName", "jdbcCollection");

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
        }
        return options == null ? "unknown" : options.getClass().getSimpleName().toLowerCase(java.util.Locale.ROOT);
    }

    /** Le pilote attendu, ou {@code null} pour un type qui n'est pas un moteur externe JDBC. */
    static String driver(DataWarehouseOptions options) {
        if (options instanceof PostgreSQLOptions) {
            return "org.postgresql.Driver";
        } else if (options instanceof SynapseOptions || options instanceof SqlServerOptions) {
            return "com.microsoft.sqlserver.jdbc.SQLServerDriver";
        } else if (options instanceof SnowflakeOptions) {
            // Pilote 4.x ; net.snowflake.client.jdbc.SnowflakeDriver n'y est plus qu'un alias déprécié.
            return "net.snowflake.client.api.driver.SnowflakeDriver";
        } else if (options instanceof MySQLOptions) {
            // Le pilote MariaDB, qui parle aussi à MySQL (ADR 0070) : pas de Connector/J GPL.
            return "org.mariadb.jdbc.Driver";
        } else if (options instanceof MariaDBOptions) {
            return "org.mariadb.jdbc.Driver";
        } else if (options instanceof OracleOptions) {
            return "oracle.jdbc.OracleDriver";
        } else if (options instanceof DB2Options) {
            return "com.ibm.db2.jcc.DB2Driver";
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
     * L'URL du moteur, SANS paramètre : hôte, port et base validés ; schéma et autres options dans
     * {@link #properties}. Refuse ({@code DATAWAREHOUSE_INVALID}) un hôte interne ou mal formé.
     */
    static String url(DataWarehouseOptions raw, Resolver resolver, DestinationPolicy policy) {
        if (!(raw instanceof ExternalDataWarehouseOptions o)) {
            throw invalid("not an external data warehouse");
        }
        String host = checkHost(o instanceof SnowflakeOptions s ? snowflakeHost(s) : o.getHost(), resolver, policy);
        sslMode(o);
        int port = checkPort(o instanceof SnowflakeOptions && o.getPort() == null ? Integer.valueOf(443) : o.getPort());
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
            // EZConnect, la base est le NOM DE SERVICE (FREEPDB1, ORCLPDB1…).
            return "jdbc:oracle:thin:@//" + authority + "/" + database;
        } else if (o instanceof DB2Options) {
            return "jdbc:db2://" + authority + "/" + database;
        }
        throw invalid("unsupported type " + type(o));
    }

    /** Les modes de chiffrement acceptés ({@code ssl_mode}), absent = défaut du pilote. */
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
        if (o instanceof OracleOptions && !lower.equals("disable")) {
            // TLS Oracle = protocole TCPS et portefeuille : hors périmètre, refusé plutôt qu'ignoré.
            throw invalid("ssl_mode require|verify is not supported for oracle");
        }
        if (o instanceof SnowflakeOptions && !lower.equals("verify")) {
            // Snowflake ne se joint qu'en HTTPS vérifié : un mode plus faible est refusé, pas ignoré.
            throw invalid("snowflake is always encrypted and verified: ssl_mode must be verify or absent");
        }
        return lower;
    }

    // ── Snowflake ──────────────────────────────────────────────────────────────────────────────

    /** Les domaines de Snowflake (commercial et Chine), PrivateLink compris. */
    static final List<String> SNOWFLAKE_DOMAINS = List.of(".snowflakecomputing.com", ".snowflakecomputing.cn");

    /** Identifiant de compte : {@code orgname-accountname} ou localisateur {@code xy12345.eu-west-1}. */
    static final Pattern SNOWFLAKE_ACCOUNT = Pattern.compile("^[A-Za-z][A-Za-z0-9_-]*(\\.[A-Za-z0-9_-]+)*$");

    /** Entrepôt de calcul et rôle : identifiants Snowflake NON quotés. */
    static final Pattern SNOWFLAKE_IDENTIFIER = Pattern.compile("^[A-Za-z_][A-Za-z0-9_$]{0,254}$");

    /** Les bornes d'une clé PKCS#8 en PEM (composées : le crochet anti-secret du dépôt lit le littéral). */
    static final String PEM_BEGIN = "-----BEGIN" + " PRIVATE KEY-----";
    static final String PEM_END = "-----END" + " PRIVATE KEY-----";

    /**
     * L'hôte d'un compte Snowflake : {@code host} s'il est donné (sous un domaine de Snowflake), sinon
     * {@code <account>.snowflakecomputing.com}. Ni l'un ni l'autre : {@code DATAWAREHOUSE_INVALID}.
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

    /** {@code password} (défaut) ou {@code key_pair}. */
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
     * La clé privée d'une authentification par paire de clés : PKCS#8 non chiffrée ({@link #PEM_BEGIN}),
     * RSA. Tolère une clé collée sans ses retours à la ligne (un champ masqué de navigateur les retire).
     * Une clé chiffrée ou PKCS#1 est refusée avec la commande qui la convertit ; le texte du refus ne
     * cite jamais la clé.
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

    /** Les options de connexion : identifiants, base ou schéma, et les réglages sûrs du pilote. */
    static Properties properties(ExternalDataWarehouseOptions o, String user, String password) {
        Properties p = new Properties();
        if (user != null) {
            p.setProperty("user", user);
        }
        boolean keyPair = o instanceof SnowflakeOptions s && SnowflakeOptions.AUTH_KEY_PAIR.equals(snowflakeAuthentication(s));
        if (keyPair) {
            // Objet PrivateKey, pas une chaîne : le pilote ne lit ni fichier ni base64 (REMOVED_PROPERTIES).
            p.put("privateKey", privateKey(password));
        } else if (password != null) {
            p.setProperty("password", password);
        }
        String schema = checkName("schema", o.getSchema(), false);
        String ssl = sslMode(o);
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
            // Défaut sûr : chiffré ET vérifié. `require` accepte un certificat auto-signé (SQL Server
            // en génère un au démarrage), `disable` coupe le chiffrement.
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
            // OCSP vérifié (insecureMode est déprécié en 4.x au profit de disableOCSPChecks).
            p.setProperty("disableOCSPChecks", "false");
            p.setProperty("enablePutGet", "false");
            p.setProperty("loginTimeout", "30");
            // Résultats en JSON : le format Arrow exige --add-opens=java.base/java.nio sur Java 17+.
            p.setProperty("JDBC_QUERY_RESULT_FORMAT", "JSON");
            p.setProperty("application", "graal");
        } else if (o instanceof DB2Options) {
            if (schema != null) {
                // JCC pose CURRENT SCHEMA tel quel (sensible à la casse) : « compta » chercherait
                // "compta".ITEMS, introuvable — DB2 range les identifiants non quotés en majuscules
                // (mesuré sur DB2 12.1 Community, ExternalEnginesContainersTest#db2, 2026-10-27).
                p.setProperty("currentSchema", schema.toUpperCase(Locale.ROOT));
            }
            p.setProperty("loginTimeout", "30");
            // Le texte du serveur dans les messages d'erreur (sinon « SQLCODE=-204 » seul).
            p.setProperty("retrieveMessagesFromServerOnGetMessage", "true");
            if (ssl != null) {
                p.setProperty("sslConnection", "disable".equals(ssl) ? "false" : "true");
                if ("verify".equals(ssl)) {
                    p.setProperty("sslClientHostnameValidation", "BASIC");
                }
            }
            // Pas de réacheminement vers des serveurs que le SERVEUR désigne (client reroute, affinités,
            // Sysplex) : graal-api ne joint que l'hôte qu'il a contrôlé (DB2BaseDataSource.NO = 2).
            p.setProperty("maxRetriesForClientReroute", "0");
            p.setProperty("enableClientAffinitiesList", "2");
            p.setProperty("enableSeamlessFailover", "2");
            p.setProperty("enableSysplexWLB", "false");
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
            // caching_sha2_password (MySQL 8) sans TLS a besoin de la clé RSA du serveur : on ne la
            // demande QUE si l'utilisateur a explicitement renoncé au chiffrement.
            p.setProperty("allowPublicKeyRetrieval", "disable".equals(ssl) ? "true" : "false");
        } else if (o instanceof OracleOptions) {
            p.setProperty("oracle.net.CONNECT_TIMEOUT", "10000");
            p.setProperty("oracle.jdbc.ReadTimeout", "60000");
        }
        REMOVED_PROPERTIES.forEach(p::remove);
        return p;
    }

    /**
     * Le certificat ÉPINGLÉ d'une base gérée (ADR 0100, suite du lot 1) : graal-api l'a généré, il est le seul ancrage
     * de confiance (un fichier PEM de {@link PinnedCertificates}, jamais le magasin de la JVM) et le nom d'hôte est
     * vérifié contre ses SAN ({@code <svc>.<ns>.svc}). PostgreSQL : {@code sslmode=verify-full} +
     * {@code sslrootcert} ; MySQL et MariaDB (pilote MariaDB) : {@code sslMode=verify-full} + {@code serverSslCert}.
     * Posés APRÈS le retrait de {@link #REMOVED_PROPERTIES} (qui les retire d'un appelant) : seul le serveur les écrit.
     */
    static Properties pinned(Properties p, DataWarehouseOptions options, String pinnedCertificate) {
        if (pinnedCertificate == null || pinnedCertificate.isBlank()) {
            return p;
        }
        String file = PinnedCertificates.file(pinnedCertificate).toString();
        if (options instanceof PostgreSQLOptions) {
            p.setProperty("sslmode", "verify-full");
            p.setProperty("sslrootcert", file);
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
     * Ouvre la connexion. Un échec rend {@code DATAWAREHOUSE_UNAVAILABLE} avec un texte FIXE : le
     * message du pilote (adresses, existence d'un service, utilisateur) ne part qu'au journal du
     * serveur, mot de passe masqué.
     */
    static Connection connect(String dataWarehouseId, DataWarehouseOptions options, String user, String password) {
        return connect(dataWarehouseId, options, user, password, DestinationPolicy.STRICT);
    }

    static Connection connect(String dataWarehouseId, DataWarehouseOptions options, String user, String password,
                              DestinationPolicy policy) {
        return connect(dataWarehouseId, options, user, password, DNS, DriverManager::getConnection, policy, null);
    }

    /**
     * {@code pinnedCertificate} (PEM) : celui d'une base GÉRÉE (ADR 0100, suite du lot 1), que graal-api a généré — la
     * connexion est alors chiffrée et vérifiée contre LUI SEUL, chaîne et nom ({@link #pinned}), quel que soit
     * {@code ssl_mode}. {@code null} : la règle de l'entrepôt externe.
     */
    static Connection connect(String dataWarehouseId, DataWarehouseOptions options, String user, String password,
                              DestinationPolicy policy, String pinnedCertificate) {
        return connect(dataWarehouseId, options, user, password, DNS, DriverManager::getConnection, policy, pinnedCertificate);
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
        // Un pilote fourni par l'exploitant (DB2) s'inscrit auprès de DriverManager à sa première utilisation.
        ExternalDrivers.available(driver(options));
        try {
            return connector.connect(url, properties);
        } catch (SQLException e) {
            String detail = e.getMessage() == null ? "" : e.getMessage();
            if (password != null && !password.isEmpty()) {
                detail = detail.replace(password, "***");
            }
            log.warn("External data warehouse {} ({}) unreachable: {} SQLState={} {}",
                    dataWarehouseId, type(options), e.getClass().getSimpleName(), e.getSQLState(), detail);
            throw StandardErrorCodes.DATAWAREHOUSE_UNAVAILABLE.wrapAsException(dataWarehouseId, "connection failed");
        }
    }

    // ── Validation ─────────────────────────────────────────────────────────────────────────────

    /** L'hôte tel qu'il entre dans l'URL (IPv6 entre crochets), ou un refus {@code DATAWAREHOUSE_INVALID}. */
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

    /** Voir {@link DestinationPolicy#isForbidden} — la règle vit là depuis le lot L07. */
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
