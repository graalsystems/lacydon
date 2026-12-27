package graal.systems.system;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.extension.DatabaseKind;
import graal.systems.core.net.DestinationPolicy;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * The kinds of database that add-on modules declare ({@link DatabaseKind}, ADR 0140), read ONCE at startup and
 * checked here. What the platform uses afterwards is the copy made then, never the bean: a kind that would answer
 * differently later changes nothing.
 *
 * <p>This class also writes the JDBC address: it replaces the placeholders of the template with values it checks
 * itself, so that a kind never sees what a user typed.</p>
 */
@Component
public class DatabaseKinds {

    /** No module: the platform's own databases only. */
    public static final DatabaseKinds NONE = new DatabaseKinds(List.of());

    /**
     * Driver properties that load a class, read or write a local file, or weaken TLS. The platform removes them
     * from what it gives its own drivers, and refuses them in the address of a declared kind.
     */
    public static final List<String> REFUSED_PROPERTIES = List.of(
            // PostgreSQL (pgjdbc)
            "socketFactory", "socketFactoryArg", "sslfactory", "sslfactoryarg", "sslhostnameverifier",
            "sslpasswordcallback", "authenticationPluginClassName", "loggerFile", "loggerLevel",
            "sslcert", "sslkey", "sslrootcert", "service", "options",
            // MySQL (Connector/J) and MariaDB
            "queryInterceptors", "exceptionInterceptors", "connectionLifecycleInterceptors",
            "authenticationPlugins", "propertiesTransform", "clientInfoProvider", "logger",
            "profilerEventHandler", "localSocketAddress", "serverSslCert", "keyStore", "trustStore",
            // SQL Server / Synapse (mssql-jdbc)
            "socketFactoryClass", "socketFactoryConstructorArg", "trustManagerClass",
            "trustManagerConstructorArg", "trustStorePassword", "keyStoreLocation", "keyStoreSecret",
            "accessTokenCallbackClass", "hostNameInCertificate", "serverCertificate",
            // Snowflake (driver 4.x : SFSessionProperty)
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

    /** In the address of a declared kind only: credentials and a second destination. */
    private static final Set<String> NOT_IN_AN_ADDRESS = lower(List.of("user", "username", "uid", "password", "pwd",
            "url", "host", "hostname", "server", "servername", "port", "failoverPartner"));
    private static final Set<String> REFUSED = lower(REFUSED_PROPERTIES);
    /** Flags that may only be written as {@code false}. */
    private static final Set<String> ONLY_FALSE = lower(List.of("allowLocalInfile", "allowLoadLocalInfile",
            "allowUrlInLocalInfile", "allowMultiQueries", "autoDeserialize", "enablePutGet", "permitRedirect"));
    /** The bundled drivers whose default lets a server read a local file: the address must turn it off. */
    private static final Set<String> LOCAL_INFILE_DRIVERS = Set.of("org.mariadb.jdbc.Driver", "com.mysql.cj.jdbc.Driver");

    /**
     * The drivers that read results wherever the server says, and have no setting against it: no host would be a limit.
     * Trino, the two Presto drivers it comes from, and Snowflake.
     */
    private static final List<String> GO_WHERE_THE_SERVER_SAYS = List.of("io.trino.jdbc.", "io.prestosql.jdbc.",
            "com.facebook.presto.jdbc.", "net.snowflake.client.");

    /** The names a declared kind cannot take: the platform's own connection and warehouse types. */
    private static final Set<String> TAKEN = taken();

    private static final Pattern ID = Pattern.compile("^[a-z][a-z0-9-]{0,31}$");
    private static final Pattern CLASS_NAME = Pattern.compile("^[a-zA-Z_$][\\w$]*(\\.[a-zA-Z_$][\\w$]*)+$");
    private static final Pattern TEXT = Pattern.compile("^[^\\x00-\\x1f\\x7f]*$");
    private static final Pattern HEAD = Pattern.compile("^jdbc:[a-z][a-z0-9]*(?::[a-z0-9]+)*://\\{host}");
    /** After the host: no dot, colon or {@code @}, so that no second address can be written there. */
    private static final Pattern TAIL = Pattern.compile("^[A-Za-z0-9_=,;&?/\\[\\]{}\\-]*$");
    private static final Pattern BARE_AFTER_SEPARATOR = Pattern.compile("[,;&][^=/?&;,]+(?=[/?&;,]|$)");
    private static final Pattern PLACEHOLDER = Pattern.compile("\\{([a-z]*)}");
    private static final Pattern OPTIONAL = Pattern.compile("\\[([^\\[\\]]*)]");
    private static final Pattern SETTING_NAME = Pattern.compile("^[A-Za-z_][A-Za-z0-9_-]*$");
    private static final Pattern SETTING_VALUE = Pattern.compile("^([A-Za-z0-9_-]+|\\{(port|database|schema)})$");
    private static final Pattern IPV6 = Pattern.compile("^[0-9A-Fa-f:.]{2,45}$");
    /** A database or schema name: nothing that can open a parameter list in an address. */
    private static final Pattern NAME = Pattern.compile("^[A-Za-z0-9_.-]{1,128}$");

    /** The copy of one declared kind. */
    public static final class Declared {
        private final String id;
        private final String label;
        private final String driverClass;
        private final String driverInstructions;
        private final boolean verified;
        private final DatabaseKind.DatabaseName databaseName;
        private final Set<DatabaseKind.Use> uses;
        private final Map<DatabaseKind.Encryption, String> addresses;
        private final Map<DatabaseKind.Encryption, Integer> ports;
        private final boolean databaseIsSchema;

        private Declared(DatabaseKind kind) {
            this.id = kind.id();
            require(this.id != null && ID.matcher(this.id).matches(), this.id, "id must match " + ID.pattern());
            require(!TAKEN.contains(this.id), this.id, "id is a type of the platform");
            this.label = kind.label();
            require(text(this.label, 64), this.id, "label is 1 to 64 printable characters");
            this.driverClass = kind.driverClass();
            require(this.driverClass != null && CLASS_NAME.matcher(this.driverClass).matches(), this.id, "driverClass is a class name");
            require(GO_WHERE_THE_SERVER_SAYS.stream().noneMatch(this.driverClass::startsWith), this.id,
                    "this driver connects to any address the server gives");
            this.driverInstructions = kind.driverInstructions();
            require(text(this.driverInstructions, 1000), this.id, "driverInstructions is 1 to 1000 printable characters");
            this.verified = kind.verified();
            this.databaseName = kind.databaseName();
            require(this.databaseName != null, this.id, "databaseName is required");
            require(kind.uses() != null && !kind.uses().isEmpty(), this.id, "a kind has at least one use");
            this.uses = Collections.unmodifiableSet(EnumSet.copyOf(kind.uses()));
            require(kind.encryptions() != null && !kind.encryptions().isEmpty(), this.id, "a kind knows at least one encryption mode");
            this.addresses = new EnumMap<>(DatabaseKind.Encryption.class);
            this.ports = new EnumMap<>(DatabaseKind.Encryption.class);
            for (DatabaseKind.Encryption mode : EnumSet.copyOf(kind.encryptions())) {
                int port = kind.defaultPort(mode);
                require(port > 0 && port <= 65535, this.id, "default port between 1 and 65535");
                this.ports.put(mode, port);
                this.addresses.put(mode, checkedTemplate(kind.address(mode)));
            }
            this.databaseIsSchema = kind.databaseIsSchema();
        }

        private String checkedTemplate(String template) {
            require(template != null && template.length() <= 1000, this.id, "address is required, 1000 characters at most");
            Matcher head = HEAD.matcher(template);
            require(head.find(), this.id, "address starts with jdbc:<name>://{host}");
            String tail = template.substring(head.end());
            if (tail.startsWith(":{port}")) {
                tail = tail.substring(":{port}".length());
                // What can follow the port, the optional parts present or not, opens with a separator: nothing adds a digit.
                String rest = tail;
                while (rest.startsWith("[")) {
                    require(rest.length() > 1 && separator(rest.charAt(1)) && rest.indexOf(']') > 0, this.id, "{port} ends the authority");
                    rest = rest.substring(rest.indexOf(']') + 1);
                }
                require(rest.isEmpty() || separator(rest.charAt(0)), this.id, "{port} ends the authority");
            } else {
                require(tail.startsWith("/"), this.id, "{host} is followed by :{port} or /");
            }
            require(TAIL.matcher(tail).matches(), this.id, "no dot, colon, space or @ after the host");
            require(!tail.contains("//"), this.id, "a second authority (//) is refused");
            // Some drivers read "host,other" or "host;other" as a list of hosts: a bare word cannot follow these.
            require(!BARE_AFTER_SEPARATOR.matcher(tail.replace("[", "").replace("]", "")).find(), this.id,
                    "after , ; or & comes name=value");
            Map<String, Integer> seen = new LinkedHashMap<>();
            Matcher placeholder = PLACEHOLDER.matcher(template);
            while (placeholder.find()) {
                seen.merge(placeholder.group(1), 1, Integer::sum);
            }
            require(Set.of("host", "port", "database", "schema").containsAll(seen.keySet()), this.id, "unknown placeholder in the address");
            require(!PLACEHOLDER.matcher(template).replaceAll("").matches("(?s).*[{}].*"), this.id, "unbalanced braces in the address");
            require(seen.getOrDefault("host", 0) == 1 && seen.getOrDefault("port", 0) == 1, this.id, "{host} and {port} appear exactly once");
            require(seen.getOrDefault("database", 0) <= 1 && seen.getOrDefault("schema", 0) <= 1, this.id, "{database} and {schema} appear once at most");
            Matcher optional = OPTIONAL.matcher(tail);
            Set<String> optionals = new HashSet<>();
            while (optional.find()) {
                Matcher inside = PLACEHOLDER.matcher(optional.group(1));
                require(inside.find(), this.id, "an optional part names {database} or {schema}");
                String name = inside.group(1);
                require(("database".equals(name) || "schema".equals(name)) && !inside.find(), this.id,
                        "an optional part names {database} or {schema}, alone");
                optionals.add(name);
            }
            require(!OPTIONAL.matcher(tail).replaceAll("").matches("(?s).*[\\[\\]].*"), this.id, "unbalanced square brackets in the address");
            require(!seen.containsKey("schema") || optionals.contains("schema"), this.id, "{schema} is in an optional part");
            boolean database = seen.containsKey("database");
            require(this.databaseName != DatabaseKind.DatabaseName.NONE || !database, this.id, "no {database} for a kind without a database name");
            require(this.databaseName != DatabaseKind.DatabaseName.REQUIRED || database && !optionals.contains("database"), this.id,
                    "a required database is written outside the optional parts");
            require(this.databaseName != DatabaseKind.DatabaseName.OPTIONAL || optionals.contains("database"), this.id,
                    "an optional database is written in an optional part");
            checkSettings(tail);
            return template;
        }

        private static boolean separator(char c) {
            return "/?;,".indexOf(c) >= 0;
        }

        /** Every {@code name=value} (or bare name) of the address, whatever the separator of the driver. */
        private void checkSettings(String tail) {
            Set<String> names = new HashSet<>();
            boolean localInfileOff = false;
            for (String part : tail.replace("[", "").replace("]", "").split("[/?&;,]")) {
                int equals = part.indexOf('=');
                String name = equals < 0 ? part : part.substring(0, equals);
                String value = equals < 0 ? null : part.substring(equals + 1);
                String key = name.toLowerCase(Locale.ROOT);
                require(!REFUSED.contains(key), this.id, "the setting " + name + " is refused");
                require(!NOT_IN_AN_ADDRESS.contains(key) || "{port}".equals(value), this.id, "the setting " + name + " is refused");
                require(!ONLY_FALSE.contains(key) || "false".equalsIgnoreCase(value), this.id, "the setting " + name + " is only accepted as false");
                if (equals < 0) {
                    continue;
                }
                require(SETTING_NAME.matcher(name).matches() && SETTING_VALUE.matcher(value).matches(), this.id,
                        "a setting is name=value, the value a word or a placeholder: " + name);
                require(names.add(key), this.id, "the setting " + name + " is written twice");
                localInfileOff |= "allowlocalinfile".equals(key);
            }
            require(!LOCAL_INFILE_DRIVERS.contains(this.driverClass) || localInfileOff, this.id,
                    "with this driver, the address carries allowLocalInfile=false");
        }

        public String id() {
            return this.id;
        }

        public String label() {
            return this.label;
        }

        public String driverClass() {
            return this.driverClass;
        }

        public String driverInstructions() {
            return this.driverInstructions;
        }

        public boolean verified() {
            return this.verified;
        }

        public DatabaseKind.DatabaseName databaseName() {
            return this.databaseName;
        }

        public Set<DatabaseKind.Use> uses() {
            return this.uses;
        }

        public boolean databaseIsSchema() {
            return this.databaseIsSchema;
        }

        /** The modes, in the order disable, require, verify. */
        public Set<DatabaseKind.Encryption> encryptions() {
            return Collections.unmodifiableSet(this.addresses.keySet());
        }

        /** The strongest mode the kind knows: that of a connection without {@code ssl_mode}. */
        public DatabaseKind.Encryption defaultEncryption() {
            return this.addresses.keySet().stream().reduce((a, b) -> b).orElseThrow();
        }

        /** The mode of an {@code ssl_mode}; {@code IllegalArgumentException} if the kind does not know it. */
        public DatabaseKind.Encryption encryption(String sslMode) {
            if (sslMode == null || sslMode.isBlank()) {
                return defaultEncryption();
            }
            for (DatabaseKind.Encryption mode : this.addresses.keySet()) {
                if (mode.name().equalsIgnoreCase(sslMode.strip())) {
                    return mode;
                }
            }
            throw new IllegalArgumentException("ssl_mode of a " + this.label + " database is one of "
                    + this.addresses.keySet().stream().map(m -> m.name().toLowerCase(Locale.ROOT)).collect(Collectors.joining(", ")));
        }

        public int defaultPort(String sslMode) {
            return this.ports.get(encryption(sslMode));
        }

        public int defaultPort(DatabaseKind.Encryption mode) {
            return this.ports.get(mode);
        }

        /**
         * Refuses ({@code IllegalArgumentException}) what the address could not carry: a database where the kind has
         * none, or none where it requires one, and any character outside letters, digits, {@code _ . -}.
         */
        public void checkDatabase(String database, String schema) {
            boolean given = database != null && !database.isBlank();
            if (given && this.databaseName == DatabaseKind.DatabaseName.NONE) {
                throw new IllegalArgumentException("a " + this.label + " database takes no database name");
            }
            if (!given && this.databaseName == DatabaseKind.DatabaseName.REQUIRED) {
                throw new IllegalArgumentException("database is required");
            }
            if (given && !NAME.matcher(database).matches()) {
                throw new IllegalArgumentException("database must match " + NAME.pattern());
            }
            if (schema != null && !schema.isBlank() && !NAME.matcher(schema).matches()) {
                throw new IllegalArgumentException("schema must match " + NAME.pattern());
            }
        }

        /** The JDBC address. Every value is checked here, whoever calls. */
        public String address(String sslMode, String host, int port, String database, String schema) {
            String template = this.addresses.get(encryption(sslMode));
            String authority = host == null ? "" : host.strip();
            if (authority.startsWith("[") && authority.endsWith("]")) {
                authority = authority.substring(1, authority.length() - 1);
            }
            // An IPv6 literal has two colons or more: "db:3306" is a host and a port, and is refused.
            boolean ipv6 = authority.indexOf(':') != authority.lastIndexOf(':') && IPV6.matcher(authority).matches();
            if (!ipv6 && !DestinationPolicy.HOSTNAME.matcher(authority).matches()) {
                throw new IllegalArgumentException("host is malformed");
            }
            if (port < 1 || port > 65535) {
                throw new IllegalArgumentException("port must be between 1 and 65535");
            }
            checkDatabase(database, schema);
            Map<String, String> values = new LinkedHashMap<>();
            values.put("{database}", database == null || database.isBlank() ? null : database);
            values.put("{schema}", schema == null || schema.isBlank() ? null : schema);
            String out = OPTIONAL.matcher(template).replaceAll(part -> {
                String inside = part.group(1);
                boolean absent = values.entrySet().stream().anyMatch(v -> v.getValue() == null && inside.contains(v.getKey()));
                return absent ? "" : Matcher.quoteReplacement(inside);
            });
            out = out.replace("{port}", String.valueOf(port));
            for (Map.Entry<String, String> value : values.entrySet()) {
                out = value.getValue() == null ? out : out.replace(value.getKey(), value.getValue());
            }
            // The host last: the brackets of an IPv6 address are not an optional part.
            return out.replace("{host}", ipv6 ? "[" + authority + "]" : authority);
        }
    }

    private final Map<String, Declared> kinds;

    @Autowired
    public DatabaseKinds(ObjectProvider<DatabaseKind> kinds) {
        this(kinds.orderedStream().toList());
    }

    public DatabaseKinds(List<DatabaseKind> kinds) {
        Map<String, Declared> byId = new LinkedHashMap<>();
        for (DatabaseKind kind : kinds) {
            Declared declared = new Declared(kind);
            require(byId.put(declared.id(), declared) == null, declared.id(), "declared twice");
        }
        this.kinds = Collections.unmodifiableMap(byId);
    }

    /** The declared kinds, sorted by label. */
    public List<Declared> all() {
        List<Declared> all = new ArrayList<>(this.kinds.values());
        all.sort(java.util.Comparator.comparing(Declared::label, String.CASE_INSENSITIVE_ORDER).thenComparing(Declared::id));
        return all;
    }

    /** The kind, or {@code null}: no installed module declares it. */
    public Declared find(String id) {
        return id == null ? null : this.kinds.get(id);
    }

    /**
     * The JDBC address of a connection of a declared kind, for a job. {@code IllegalArgumentException} with the
     * reason when no module declares the kind, when the kind is not offered to jobs, or on a refused value.
     */
    public String jobAddress(DataConnection c) {
        Declared kind = find(c.getKind());
        if (kind == null) {
            throw new IllegalArgumentException(unknown(c.getKind()));
        }
        if (!kind.uses().contains(DatabaseKind.Use.JOBS)) {
            throw new IllegalArgumentException("a " + kind.label() + " connection is not offered to jobs");
        }
        return kind.address(c.getSslMode(), c.getHost(), c.effectivePort(),
                c.getDatabase() == null ? null : c.getDatabase().strip(), c.getSchema() == null ? null : c.getSchema().strip());
    }

    /** Why a kind cannot be used: the same words everywhere. */
    public static String unknown(String id) {
        return "the database kind " + id + " is not declared by any installed module";
    }

    private static boolean text(String value, int max) {
        return value != null && !value.isBlank() && value.length() <= max && TEXT.matcher(value).matches();
    }

    private static void require(boolean condition, String kind, String reason) {
        if (!condition) {
            throw new IllegalStateException("database kind " + kind + ": " + reason);
        }
    }

    private static Set<String> lower(Collection<String> values) {
        return values.stream().map(v -> v.toLowerCase(Locale.ROOT)).collect(Collectors.toUnmodifiableSet());
    }

    private static Set<String> taken() {
        Set<String> taken = new HashSet<>(DataConnection.TYPES);
        taken.addAll(List.of("module", "snowflake", "synapse", "starburst", "db2"));
        return Set.copyOf(taken);
    }
}
