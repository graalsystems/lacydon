package graal.systems.system.domain;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.InternalException;
import graal.systems.core.net.DestinationPolicy;
import graal.systems.system.DataConnection;
import graal.systems.system.DatabaseKinds;
import graal.systems.system.StandardErrorCodes;

import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * The validation of a data connection (lot L07): a CLOSED form per type. Nothing from a
 * connection is interpolated as is into a driver URL, a command or a path: host, port,
 * database, schema, path and header go through an allowlist here, and the fields that make no
 * sense for the type are erased (an SFTP connection carries no {@code base_url}).
 *
 * <p>The destination (resolved host, forbidden ranges) is checked later, when graal-api
 * connects ({@link DestinationPolicy}): a connection to a private host can be declared (a run of the
 * project will be able to reach it from {@code graal-run}), only the TEST from graal-api is refused there
 * without the operator's exception.</p>
 */
final class DataConnections {

    static final Pattern NAME = Pattern.compile("^[A-Za-z0-9_.-]{1,128}$");
    static final Pattern IPV6 = Pattern.compile("^[0-9A-Fa-f:.]{2,45}$");
    /**
     * An IPv4 address as four decimal bytes, without leading zero ({@code 010.1.1.1} would be read as octal
     * elsewhere).
     */
    static final Pattern IPV4 = Pattern.compile("^(25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)(\\.(25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)){3}$");
    static final Pattern USER = Pattern.compile("^[^\\x00-\\x1f\\x7f]{1,255}$");
    static final Pattern HOST_KEY = Pattern.compile("^SHA256:[A-Za-z0-9+/]{43}$");
    static final Pattern HEADER = Pattern.compile("^[A-Za-z0-9-]{1,64}$");
    static final Pattern BASE_URL = Pattern.compile("^(https?)://([A-Za-z0-9](?:[A-Za-z0-9.-]{0,251}[A-Za-z0-9])?)(?::([1-9][0-9]{0,4}))?/?$");
    static final Pattern PATH = Pattern.compile("^[A-Za-z0-9_./ =@,+-]{0,1024}$");
    static final Pattern SECRET_ID = Pattern.compile("^[a-z0-9][a-z0-9-]{0,63}$");
    /**
     * {@code token_url} (ADR 0112): https only (the client secret goes there), a host name, an optional port, a
     * path with safe characters; no query, no fragment, no credential in the URL.
     */
    static final Pattern TOKEN_URL = Pattern.compile("^https://([A-Za-z0-9](?:[A-Za-z0-9.-]{0,251}[A-Za-z0-9])?)(?::([1-9][0-9]{0,4}))?(/[A-Za-z0-9._~!$&'()*+,;=:@%/-]{0,1024})?$");
    /**
     * {@code client_id}, {@code token_subject}: printable ASCII without spaces (an Entra GUID, a service account
     * address).
     */
    static final Pattern OAUTH_ID = Pattern.compile("^[\\x21-\\x7E]{1,255}$");
    /** A scope (RFC 6749 §3.3, {@code scope-token}). */
    static final Pattern SCOPE_TOKEN = Pattern.compile("^[\\x21\\x23-\\x5B\\x5D-\\x7E]+$");
    static final int MAX_SCOPE = 1024;
    static final List<String> SSL_MODES = List.of("disable", "require", "verify");
    /** {@code name[/instance]@REALM}: no space, no quote, no control character (it goes into krb5.conf and kinit). */
    static final Pattern PRINCIPAL = Pattern.compile("^[A-Za-z0-9._-]{1,64}(/[A-Za-z0-9._-]{1,253})?@[A-Za-z0-9.-]{1,253}$");
    static final int MAX_KDCS = 5;
    /** The id of a Kerberos identity (a UUID, which the server sets). */
    static final Pattern KERBEROS_IDENTITY_ID = Pattern.compile("^[A-Za-z0-9][A-Za-z0-9-]{0,63}$");
    static final int MAX_DATANODES = 64;

    private DataConnections() {
    }

    /** Validates and normalizes (in place); explicit {@code CONNECTION_INVALID} otherwise. */
    static DataConnection validate(DataConnection c) {
        return validate(c, DatabaseKinds.NONE);
    }

    /** With the database kinds that the installed modules declare (ADR 0140). */
    static DataConnection validate(DataConnection c, DatabaseKinds kinds) {
        kerberosIdentity(c);
        if (c.getName() == null || c.getName().isBlank() || c.getName().length() > 255) {
            throw invalid("name is required (255 characters at most)");
        }
        c.setName(c.getName().strip());
        String type = c.getType() == null ? null : c.getType().strip().toLowerCase(Locale.ROOT);
        if (type == null || !DataConnection.TYPES.contains(type)) {
            throw invalid("type must be one of " + DataConnection.TYPES);
        }
        c.setType(type);
        if (!DataConnection.MODULE.equals(type) && c.getKind() != null && !c.getKind().isBlank()) {
            throw invalid("kind is only for a connection of type module");
        }
        if (!DataConnection.MODULE.equals(type)) {
            c.setKind(null);
        }
        if (DataConnection.MANAGED_ONLY_TYPES.contains(type) && !(DataConnection.KAFKA.equals(type) && kerberized(c))) {
            throw invalid("trino, kafka, pulsar, neo4j, milvus, qdrant, opensearch and ecphoria connections are created by graal for its"
                    + " managed data warehouses, streams and data stores"
                    + " (a kafka connection is declared only with Kerberos, SASL GSSAPI: kerberos_managed or kerberos_principal;"
                    + " PLAIN and SCRAM brokers are external streams, POST /streams)");
        }
        // ADR 0108: `managed` and `stream_id` are set by the server, never by a body.
        c.setManaged(null);
        c.setStreamId(null);
        c.setDataStoreId(null);
        warehouse(c);
        if (DataConnection.MODULE.equals(type)) {
            declaredDatabase(c, kinds);
        } else if (c.relational()) {
            database(c);
        } else {
            switch (type) {
                case DataConnection.SFTP -> sftp(c);
                case DataConnection.HTTP -> http(c);
                case DataConnection.HDFS -> hdfs(c);
                case DataConnection.HIVE_METASTORE -> hiveMetastore(c);
                case DataConnection.KAFKA -> kafka(c);
                default -> s3(c);
            }
        }
        return c;
    }

    /**
     * {@code kerberos_identity_id} (ADR 0114, lot K2): a Kerberos identity of the project. Empty, it is removed;
     * set, only its form here (the identity, of the SAME project, is checked by
     * {@code DataConnectionManager#checkReferences}): a Kerberos type ({@link DataConnection#KERBEROS_TYPES}),
     * and neither {@code kerberos_principal}, nor {@code kerberos_kdcs}, nor {@code kerberos_managed}, nor
     * {@code secret_id} — the identity carries them. {@code kerberos_service_principal} stays.
     */
    static void kerberosIdentity(DataConnection c) {
        if (c.getKerberosIdentityId() == null || c.getKerberosIdentityId().isBlank()) {
            c.setKerberosIdentityId(null);
            return;
        }
        String id = c.getKerberosIdentityId().strip();
        if (!KERBEROS_IDENTITY_ID.matcher(id).matches()) {
            throw invalid("kerberos_identity_id is malformed");
        }
        c.setKerberosIdentityId(id);
        String type = c.getType() == null ? null : c.getType().strip().toLowerCase(Locale.ROOT);
        if (type == null || !DataConnection.KERBEROS_TYPES.contains(type)) {
            throw invalid("kerberos_identity_id is for an hdfs, hive-metastore or kafka connection only");
        }
        if (c.getKerberosPrincipal() != null && !c.getKerberosPrincipal().isBlank()
                || c.getKerberosKdcs() != null && !c.getKerberosKdcs().isEmpty()
                || Boolean.TRUE.equals(c.getKerberosManaged()) || c.getSecretId() != null && !c.getSecretId().isBlank()) {
            throw invalid("kerberos_identity_id excludes kerberos_principal, kerberos_kdcs, kerberos_managed and secret_id: "
                    + "the Kerberos identity of the project provides the principal, its realm and its key");
        }
        c.setKerberosPrincipal(null);
        c.setKerberosKdcs(null);
        c.setKerberosManaged(null);
        c.setSecretId(null);
    }

    /**
     * The PATCH of a PLATFORM connection (ADR 0108): only the name, the description, the schema of a database
     * and the path of a bucket change; everything else (type, host, port, user, secret, resource, owner) is
     * taken from the row. A modified server field is not a silent error: explicit 400.
     */
    static DataConnection managedEdit(DataConnection old, DataConnection patched, java.time.Instant now) {
        if (patched.designatesKerberosIdentity()) {
            throw invalid("kerberos_identity_id of a connection managed by graal can not be set");
        }
        DataConnection kept = new DataConnection();
        org.springframework.beans.BeanUtils.copyProperties(old, kept);
        for (String[] field : new String[][]{
                {"type", old.getType(), patched.getType()}, {"host", old.getHost(), patched.getHost()},
                {"username", old.getUsername(), patched.getUsername()}, {"secret_id", old.getSecretId(), patched.getSecretId()},
                {"bucket_id", old.getBucketId(), patched.getBucketId()}, {"data_warehouse_id", old.getDataWarehouseId(), patched.getDataWarehouseId()},
                {"stream_id", old.getStreamId(), patched.getStreamId()}, {"data_store_id", old.getDataStoreId(), patched.getDataStoreId()},
                {"database", old.getDatabase(), patched.getDatabase()},
                {"ssl_mode", old.getSslMode(), patched.getSslMode()}}) {
            if (!java.util.Objects.equals(field[1], field[2])) {
                throw invalid(field[0] + " of a connection managed by graal can not be changed");
            }
        }
        if (!java.util.Objects.equals(old.getPort(), patched.getPort())) {
            throw invalid("port of a connection managed by graal can not be changed");
        }
        if (patched.getName() == null || patched.getName().isBlank() || patched.getName().length() > 255) {
            throw invalid("name is required (255 characters at most)");
        }
        kept.setName(patched.getName().strip());
        kept.setDescription(patched.getDescription());
        if (old.relational() || DataConnection.TRINO.equals(old.getType())) {
            kept.setSchema(name("schema", patched.getSchema(), false));
        }
        if (DataConnection.S3.equals(old.getType())) {
            kept.setPath(patched.getPath());
            path(kept);
        }
        kept.setUpdated(now);
        return kept;
    }

    /**
     * {@code data_warehouse_id} (ADR 0108): a {@code postgresql}, {@code mysql} or {@code mariadb} database that
     * designates a MANAGED warehouse. Only its form here; existence in the SAME tenant, the permission to read
     * it and the engine are checked by {@code DataConnectionManager}, which then sets the host and port of the
     * warehouse.
     */
    private static void warehouse(DataConnection c) {
        String id = c.getDataWarehouseId() == null ? null : c.getDataWarehouseId().strip();
        if (id == null || id.isEmpty()) {
            c.setDataWarehouseId(null);
            return;
        }
        if (!DataConnection.MANAGED_DATABASES.contains(c.getType())) {
            throw invalid("data_warehouse_id is only for a postgresql, mysql or mariadb connection to a managed data warehouse");
        }
        if (!SECRET_ID.matcher(id).matches()) {
            throw invalid("data_warehouse_id is malformed");
        }
        c.setDataWarehouseId(id);
    }

    private static void database(DataConnection c) {
        boolean linked = c.getDataWarehouseId() != null;
        if (linked) {
            // The host and port will be those of the warehouse: a received host is only checked for its form.
            if (c.getHost() != null && !c.getHost().isBlank()) {
                host(c);
            }
        } else {
            host(c);
        }
        port(c);
        c.setDatabase(name("database", c.getDatabase(), !linked));
        c.setSchema(name("schema", c.getSchema(), false));
        user(c, true);
        secret(c, true);
        if (c.getSslMode() != null) {
            String mode = c.getSslMode().strip().toLowerCase(Locale.ROOT);
            if (!SSL_MODES.contains(mode)) {
                throw invalid("ssl_mode must be one of " + SSL_MODES);
            }
            c.setSslMode(mode);
        }
        clear(c, true, false, false, false, false, false);
    }

    /**
     * A database of a declared kind (ADR 0140): the same checks of host, port, names, user and secret as the
     * platform's own databases, and what the kind says about the database name, the modes and the default port.
     */
    private static void declaredDatabase(DataConnection c, DatabaseKinds kinds) {
        String id = c.getKind() == null ? "" : c.getKind().strip();
        DatabaseKinds.Declared kind = kinds.find(id);
        if (kind == null) {
            throw invalid(id.isEmpty() ? "kind is required for a connection of type module" : DatabaseKinds.unknown(id));
        }
        c.setKind(id);
        host(c);
        port(c);
        c.setDatabase(name("database", c.getDatabase(), false));
        c.setSchema(name("schema", c.getSchema(), false));
        try {
            kind.checkDatabase(c.getDatabase(), c.getSchema());
            String mode = c.getSslMode() == null || c.getSslMode().isBlank() ? null : c.getSslMode().strip().toLowerCase(Locale.ROOT);
            // The port is written on the connection: its destination does not depend on the module being there.
            int port = c.getPort() == null ? kind.defaultPort(mode) : c.getPort();
            kind.encryption(mode);
            // The address is written once here, so that what the connection would refuse at use is refused now.
            kind.address(mode, c.getHost(), port, c.getDatabase(), c.getSchema());
            c.setSslMode(mode);
            c.setPort(port);
        } catch (IllegalArgumentException e) {
            throw invalid(e.getMessage());
        }
        user(c, true);
        secret(c, true);
        clear(c, true, false, false, false, false, false);
    }

    private static void sftp(DataConnection c) {
        host(c);
        port(c);
        user(c, true);
        secret(c, true);
        if (c.getHostKey() != null && !c.getHostKey().isBlank()) {
            if (!HOST_KEY.matcher(c.getHostKey().strip()).matches()) {
                throw invalid("host_key must be an OpenSSH SHA256 fingerprint (SHA256:<43 base64 characters>)");
            }
            c.setHostKey(c.getHostKey().strip());
        } else {
            c.setHostKey(null);
        }
        path(c);
        clear(c, false, true, false, true, false, false);
    }

    private static void http(DataConnection c) {
        if (c.getBaseUrl() == null) {
            throw invalid("base_url is required");
        }
        java.util.regex.Matcher m = BASE_URL.matcher(c.getBaseUrl().strip());
        if (!m.matches() || (m.group(3) != null && Integer.parseInt(m.group(3)) > 65535)) {
            throw invalid("base_url must be http(s)://<host>[:<port>], without path, query or credentials");
        }
        c.setBaseUrl(m.group(1).toLowerCase(Locale.ROOT) + "://" + m.group(2).toLowerCase(Locale.ROOT) + (m.group(3) == null ? "" : ":" + m.group(3)));
        address(c, m.group(2).toLowerCase(Locale.ROOT));
        String auth = c.getAuthType() == null ? "none" : c.getAuthType().strip().toLowerCase(Locale.ROOT);
        if (!DataConnection.AUTH_TYPES.contains(auth)) {
            throw invalid("auth_type must be one of " + DataConnection.AUTH_TYPES);
        }
        c.setAuthType(auth);
        oauth(c, auth);
        secret(c, !"none".equals(auth));
        if ("none".equals(auth) && c.getSecretId() != null) {
            throw invalid("auth_type none takes no secret_id");
        }
        if (DataConnection.OAUTH_AUTH_TYPES.contains(auth)) {
            // The client identifies itself by client_id (or the assertion): a user makes no sense.
            c.setUsername(null);
        } else {
            user(c, "basic".equals(auth));
        }
        if ("header".equals(auth)) {
            if (c.getAuthHeader() == null || !HEADER.matcher(c.getAuthHeader().strip()).matches()) {
                throw invalid("auth_header must match " + HEADER.pattern());
            }
            c.setAuthHeader(c.getAuthHeader().strip());
        } else {
            c.setAuthHeader(null);
        }
        if (c.getPath() != null && !c.getPath().isBlank() && !c.getPath().startsWith("/")) {
            throw invalid("path must start with /");
        }
        path(c);
        c.setHost(null);
        c.setPort(null);
        clear(c, false, false, true, false, false, true);
    }

    /**
     * The OAuth modes of a REST API (ADR 0112): {@code token_url} required; {@code client_id} required for
     * {@code client_credentials}, optional for the assertion (a Google JSON key carries {@code client_email});
     * {@code scope} required for the assertion; {@code token_subject} for the assertion only. Outside these
     * modes, the four fields are erased.
     */
    private static void oauth(DataConnection c, String auth) {
        if (!DataConnection.OAUTH_AUTH_TYPES.contains(auth)) {
            clearOAuth(c);
            return;
        }
        boolean jwt = DataConnection.OAUTH2_JWT_BEARER.equals(auth);
        // Review of 2026-11-05: the bearer token never goes in clear text.
        if (c.getBaseUrl() == null || !c.getBaseUrl().startsWith("https://")) {
            throw invalid("base_url must be https with " + auth + " (the bearer token is sent there)");
        }
        String url = c.getTokenUrl() == null ? "" : c.getTokenUrl().strip();
        java.util.regex.Matcher m = TOKEN_URL.matcher(url);
        if (url.isEmpty() || !m.matches() || (m.group(2) != null && Integer.parseInt(m.group(2)) > 65535)
                || (m.group(3) != null && (m.group(3).contains("..") || m.group(3).contains("//")))) {
            throw invalid("token_url must be https://<host>[:<port>]/<path>, without query, fragment or credentials (" + auth + ")");
        }
        c.setTokenUrl("https://" + m.group(1).toLowerCase(Locale.ROOT) + (m.group(2) == null ? "" : ":" + m.group(2))
                + (m.group(3) == null ? "" : m.group(3)));
        String clientId = c.getClientId() == null ? null : c.getClientId().strip();
        if (clientId == null || clientId.isEmpty()) {
            if (!jwt) {
                throw invalid("client_id is required with " + auth);
            }
            c.setClientId(null);
        } else if (!OAUTH_ID.matcher(clientId).matches()) {
            throw invalid("client_id must be printable ASCII without space, 255 characters at most");
        } else {
            c.setClientId(clientId);
        }
        String scope = c.getScope() == null ? "" : String.join(" ", c.getScope().strip().split("\\s+"));
        if (scope.isEmpty()) {
            if (jwt) {
                throw invalid("scope is required with " + auth + " (space-separated scopes)");
            }
            c.setScope(null);
        } else {
            if (scope.length() > MAX_SCOPE) {
                throw invalid("scope takes " + MAX_SCOPE + " characters at most");
            }
            for (String token : scope.split(" ")) {
                if (!SCOPE_TOKEN.matcher(token).matches()) {
                    throw invalid("scope must be space-separated scope tokens (RFC 6749, section 3.3)");
                }
            }
            c.setScope(scope);
        }
        String subject = c.getTokenSubject() == null ? null : c.getTokenSubject().strip();
        if (subject == null || subject.isEmpty()) {
            c.setTokenSubject(null);
        } else if (!jwt) {
            throw invalid("token_subject is only for " + DataConnection.OAUTH2_JWT_BEARER);
        } else if (!OAUTH_ID.matcher(subject).matches()) {
            throw invalid("token_subject must be printable ASCII without space, 255 characters at most");
        } else {
            c.setTokenSubject(subject);
        }
    }

    private static void clearOAuth(DataConnection c) {
        c.setTokenUrl(null);
        c.setClientId(null);
        c.setScope(null);
        c.setTokenSubject(null);
    }

    private static void hdfs(DataConnection c) {
        host(c);
        port(c);
        if (c.getRpcPort() != null && (c.getRpcPort() < 1 || c.getRpcPort() > 65535)) {
            throw invalid("rpc_port must be between 1 and 65535");
        }
        c.setDatanodes(hosts("datanodes", c.getDatanodes(), MAX_DATANODES, false));
        if (!kerberos(c)) {
            user(c, false);
        }
        path(c);
        clear(c, false, false, false, false, true, false);
    }

    /**
     * The Hive metastore (ADR 0106, lot H2a): host, port (9083), and either no authentication, or Kerberos
     * (SASL GSSAPI). No user, no path, no RPC port, no datanodes.
     */
    private static void hiveMetastore(DataConnection c) {
        host(c);
        port(c);
        if (c.getRpcPort() != null || c.getDatanodes() != null && !c.getDatanodes().isEmpty()) {
            throw invalid("hive-metastore takes neither rpc_port nor datanodes");
        }
        kerberos(c);
        c.setUsername(null);
        c.setPath(null);
        clear(c, false, false, false, false, true, false);
    }

    /**
     * An EXTERNAL Kafka broker with SASL GSSAPI (K0 test bench of ADR 0114, 2026-11-09): host and port (9092) of
     * the broker, which the run's egress opens, and Kerberos REQUIRED — the tenant's managed KDC
     * ({@code kerberos_managed}) or a vault keytab ({@code kerberos_principal}, {@code kerberos_kdcs},
     * {@code secret_id}); service principal {@code kafka/_HOST} by default. No user, no path, no RPC port, no
     * datanodes. A single broker: a cluster of several brokers would only be reached at its bootstrap host (the
     * other addresses of its metadata stay closed).
     */
    private static void kafka(DataConnection c) {
        host(c);
        port(c);
        if (c.getRpcPort() != null || c.getDatanodes() != null && !c.getDatanodes().isEmpty()) {
            throw invalid("kafka takes neither rpc_port nor datanodes");
        }
        if (!kerberos(c)) {
            throw invalid("a kafka connection needs Kerberos: kerberos_identity_id, kerberos_managed, or kerberos_principal with kerberos_kdcs and secret_id");
        }
        c.setUsername(null);
        c.setPath(null);
        clear(c, false, false, false, false, true, false);
    }

    /** Kerberos requested by the body (managed KDC or principal), before any normalization. */
    private static boolean kerberized(DataConnection c) {
        return Boolean.TRUE.equals(c.getKerberosManaged()) || c.getKerberosPrincipal() != null && !c.getKerberosPrincipal().isBlank()
                || c.designatesKerberosIdentity();
    }

    /**
     * Kerberos of a type of {@link DataConnection#KERBEROS_TYPES} (ADR 0105, lot H1): with a principal, the KDCs
     * and the keytab (the secret) are required; without one, neither secret nor KDC. Returns true if Kerberos is
     * set.
     */
    private static boolean kerberos(DataConnection c) {
        if (c.designatesKerberosIdentity()) {
            // ADR 0114, lot K2: the project identity carries principal, realm and key (exclusivities: kerberosIdentity).
            if (c.getKerberosServicePrincipal() != null && !c.getKerberosServicePrincipal().isBlank()) {
                c.setKerberosServicePrincipal(principal("kerberos_service_principal", c.getKerberosServicePrincipal()));
            } else {
                c.setKerberosServicePrincipal(null);
            }
            c.setUsername(null);
            return true;
        }
        if (Boolean.FALSE.equals(c.getKerberosManaged())) {
            // true or absent, never false (NON_EMPTY: an older connection reads back identically)
            c.setKerberosManaged(null);
        }
        if (Boolean.TRUE.equals(c.getKerberosManaged())) {
            // Lot KG1: the identity comes from the tenant's managed KDC — no principal, KDC or keytab supplied.
            if (c.getKerberosPrincipal() != null && !c.getKerberosPrincipal().isBlank()
                    || c.getKerberosKdcs() != null && !c.getKerberosKdcs().isEmpty() || c.getSecretId() != null) {
                throw invalid("kerberos_managed excludes kerberos_principal, kerberos_kdcs and secret_id: the managed KDC of the tenant provides the identity");
            }
            c.setKerberosPrincipal(null);
            c.setKerberosKdcs(null);
            if (c.getKerberosServicePrincipal() != null && !c.getKerberosServicePrincipal().isBlank()) {
                c.setKerberosServicePrincipal(principal("kerberos_service_principal", c.getKerberosServicePrincipal()));
            } else {
                c.setKerberosServicePrincipal(null);
            }
            c.setUsername(null);
            return true;
        }
        if (c.getKerberosPrincipal() == null || c.getKerberosPrincipal().isBlank()) {
            if (c.getSecretId() != null) {
                throw invalid(c.getType() + " takes no secret_id without Kerberos: set kerberos_principal to authenticate with a keytab");
            }
            if (c.getKerberosKdcs() != null && !c.getKerberosKdcs().isEmpty() || c.getKerberosServicePrincipal() != null) {
                throw invalid("kerberos_kdcs and kerberos_service_principal need kerberos_principal");
            }
            c.setKerberosPrincipal(null);
            c.setKerberosKdcs(null);
            c.setKerberosServicePrincipal(null);
            return false;
        }
        // Keytab = the secret, KDCs reached over TCP. The simple user no longer makes sense.
        c.setKerberosPrincipal(principal("kerberos_principal", c.getKerberosPrincipal()));
        if (c.getKerberosKdcs() == null || c.getKerberosKdcs().isEmpty()) {
            throw invalid("kerberos_kdcs is required with kerberos_principal (host[:port] of the KDC of the realm)");
        }
        c.setKerberosKdcs(hosts("kerberos_kdcs", c.getKerberosKdcs(), MAX_KDCS, true));
        if (c.getKerberosServicePrincipal() != null && !c.getKerberosServicePrincipal().isBlank()) {
            c.setKerberosServicePrincipal(principal("kerberos_service_principal", c.getKerberosServicePrincipal()));
        } else {
            c.setKerberosServicePrincipal(null);
        }
        c.setUsername(null);
        secret(c, true);
        return true;
    }

    private static String principal(String field, String value) {
        String principal = value.strip();
        if (!PRINCIPAL.matcher(principal).matches()) {
            throw invalid(field + " must be name[/instance]@REALM");
        }
        return principal;
    }

    /** A list of hosts ({@code host} or, if {@code withPort}, {@code host[:port]}), lowercase, without duplicates. */
    private static List<String> hosts(String field, List<String> values, int max, boolean withPort) {
        if (values == null || values.isEmpty()) {
            return null;
        }
        if (values.size() > max) {
            throw invalid(field + " takes " + max + " entries at most");
        }
        java.util.LinkedHashSet<String> out = new java.util.LinkedHashSet<>();
        for (String value : values) {
            String entry = value == null ? "" : value.strip().toLowerCase(Locale.ROOT);
            String host = entry;
            if (withPort) {
                int colon = entry.lastIndexOf(':');
                if (colon > 0) {
                    host = entry.substring(0, colon);
                    String port = entry.substring(colon + 1);
                    if (!port.matches("[1-9][0-9]{0,4}") || Integer.parseInt(port) > 65535) {
                        throw invalid(field + " entries must be host[:port]");
                    }
                }
            }
            if (host.isEmpty() || !DestinationPolicy.HOSTNAME.matcher(host).matches()) {
                throw invalid(field + " entries must be " + (withPort ? "host[:port]" : "host names"));
            }
            if ("kerberos_kdcs".equals(field) && graal.systems.system.KerberosKdcs.disguisedAddress(host)) {
                // Security review of #941, no. 2: 0x7f.1, 0x7f000001… pass the grammar of a name and glibc reads them as
                // addresses (loopback, node metadata).
                throw invalid(field + " entries must be a DNS name or an IPv4 address in dotted decimal (a numeric or hexadecimal last label is an address in disguise)");
            }
            out.add(entry);
        }
        return List.copyOf(out);
    }

    private static void s3(DataConnection c) {
        if (c.getBucketId() == null || c.getBucketId().isBlank()) {
            throw invalid("bucket_id is required");
        }
        if (c.getSecretId() != null) {
            throw invalid("s3 takes no secret_id: the bucket carries its credentials");
        }
        path(c);
        c.setHost(null);
        c.setPort(null);
        c.setUsername(null);
        clear(c, false, false, false, false, false, false);
        c.setBaseUrl(null);
    }

    /** Erases the fields a type does not use. */
    private static void clear(DataConnection c, boolean db, boolean sftp, boolean http, boolean hostKey, boolean hdfs, boolean auth) {
        if (!db) {
            c.setDatabase(null);
            c.setSchema(null);
            c.setSslMode(null);
        }
        if (!hostKey) {
            c.setHostKey(null);
        }
        if (!http) {
            c.setBaseUrl(null);
            c.setAddress(null);
        }
        if (!auth) {
            c.setAuthType(null);
            c.setAuthHeader(null);
            clearOAuth(c);
        }
        if (!hdfs) {
            c.setRpcPort(null);
            c.setKerberosPrincipal(null);
            c.setKerberosKdcs(null);
            c.setKerberosServicePrincipal(null);
            c.setKerberosManaged(null);
            c.setDatanodes(null);
        }
        if (!DataConnection.S3.equals(c.getType())) {
            c.setBucketId(null);
        }
        if (!Boolean.TRUE.equals(c.getCatalogSync())) {
            c.setCatalogSync(null);
        } else if (!DataConnection.HIVE_METASTORE.equals(c.getType())) {
            throw invalid("catalog_sync publishes the tables of a hive-metastore connection only");
        }
        String version = c.getHiveVersion() == null ? null : c.getHiveVersion().strip();
        if (version == null || version.isEmpty()) {
            c.setHiveVersion(null);
        } else if (!DataConnection.HIVE_METASTORE.equals(c.getType())) {
            throw invalid("hive_version is the major version of a hive-metastore connection only");
        } else if (!DataConnection.HIVE_VERSIONS.contains(version)) {
            throw invalid("hive_version must be one of " + String.join(", ", DataConnection.HIVE_VERSIONS) + " (the major version of the metastore)");
        } else {
            c.setHiveVersion(version);
        }
    }

    /**
     * {@code address} of an {@code http} connection (2026-10-27, {@link DataConnection#getAddress()}): a LITERAL
     * IP address (never a name: no resolution here), neither loopback, nor link-local (node metadata), nor the
     * null address, nor multicast — the refusals of the resolved egress of a run ({@code LowCodeEgress}). Not
     * applicable to a host that is already an IP address or a cluster service: 400.
     */
    private static void address(DataConnection c, String host) {
        String address = c.getAddress() == null ? null : c.getAddress().strip();
        if (address == null || address.isEmpty()) {
            c.setAddress(null);
            return;
        }
        if (graal.systems.system.RunConnections.isClusterHost(host) || IPV4.matcher(host).matches() || host.startsWith("[")) {
            throw invalid("address is only for a base_url that names a host (not an IP address, not a cluster service)");
        }
        if (!IPV4.matcher(address).matches() && !(address.contains(":") && IPV6.matcher(address).matches())) {
            throw invalid("address must be an IP address (IPv4 or IPv6), not a name");
        }
        java.net.InetAddress ip;
        try {
            ip = java.net.InetAddress.getByName(address);
        } catch (java.net.UnknownHostException e) {
            throw invalid("address must be an IP address (IPv4 or IPv6), not a name");
        }
        if (ip.isLoopbackAddress() || ip.isLinkLocalAddress() || ip.isAnyLocalAddress() || ip.isMulticastAddress()) {
            throw invalid("address cannot be a loopback, link-local, unspecified or multicast address");
        }
        c.setAddress(ip.getHostAddress());
    }

    private static void host(DataConnection c) {
        String host = c.getHost() == null ? null : c.getHost().strip();
        if (host == null || host.isEmpty()) {
            throw invalid("host is required");
        }
        // An IPv6 literal has two colons or more: "db:5432" is a host and its port, and would never connect.
        boolean ipv6 = host.indexOf(':') != host.lastIndexOf(':') && IPV6.matcher(host).matches();
        if (!ipv6 && !DestinationPolicy.HOSTNAME.matcher(host).matches()) {
            throw invalid("host is malformed");
        }
        c.setHost(host.toLowerCase(Locale.ROOT));
    }

    private static void port(DataConnection c) {
        if (c.getPort() != null && (c.getPort() < 1 || c.getPort() > 65535)) {
            throw invalid("port must be between 1 and 65535");
        }
    }

    private static void user(DataConnection c, boolean required) {
        if (c.getUsername() == null || c.getUsername().isBlank()) {
            if (required) {
                throw invalid("username is required");
            }
            c.setUsername(null);
            return;
        }
        if (!USER.matcher(c.getUsername()).matches()) {
            throw invalid("username is malformed");
        }
    }

    private static void secret(DataConnection c, boolean required) {
        if (c.getSecretId() == null || c.getSecretId().isBlank()) {
            if (required) {
                throw invalid("secret_id is required: create the secret first (POST /secrets), bound to the project and to " + c.secretDestination());
            }
            c.setSecretId(null);
            return;
        }
        if (!SECRET_ID.matcher(c.getSecretId()).matches()) {
            throw invalid("secret_id is malformed");
        }
    }

    private static void path(DataConnection c) {
        if (c.getPath() == null || c.getPath().isBlank()) {
            c.setPath(null);
            return;
        }
        String path = c.getPath().strip();
        if (!PATH.matcher(path).matches() || path.contains("..") || path.contains("//")) {
            throw invalid("path is malformed (no '..', no '//', safe characters only)");
        }
        c.setPath(path);
    }

    private static String name(String what, String value, boolean required) {
        if (value == null || value.isBlank()) {
            if (required) {
                throw invalid(what + " is required");
            }
            return null;
        }
        if (!NAME.matcher(value.strip()).matches()) {
            throw invalid(what + " must match " + NAME.pattern());
        }
        return value.strip();
    }

    /** An inspection object (table, file) relative to the connection: same characters as a path. */
    static String object(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String object = raw.strip();
        if (!PATH.matcher(object).matches() || object.contains("..") || object.contains("//")) {
            throw invalid("object is malformed (no '..', no '//', safe characters only)");
        }
        return object;
    }

    static InternalException invalid(String reason) {
        return StandardErrorCodes.CONNECTION_INVALID.wrapAsException(reason);
    }
}
