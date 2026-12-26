package graal.systems.system;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import lombok.Data;

import java.io.Serializable;
import java.time.Instant;
import java.util.List;
import java.util.Set;

/**
 * A data connection of a PROJECT (lot L07, 2026-10-10, ADR 0071): the description of a source
 * or destination that low-code runs and graal-api's inspection reach — a database
 * (PostgreSQL, MySQL, MariaDB, SQL Server, Oracle), a graal bucket (S3), an SFTP server, a REST
 * API, an HDFS.
 *
 * <p><b>Never a secret here.</b> {@code secretId} designates a platform secret
 * ({@code POST /secrets}), bound to the same project ({@code graal.systems/project}) and to the same
 * destination ({@code lowcode-host} = {@link #destination()}) — the low-code secrets rule
 * (57b6b1a7), which forbids sending a password anywhere other than where it was declared.</p>
 */
@Data
public class DataConnection implements Serializable {

    public static final String POSTGRESQL = "postgresql";
    public static final String MYSQL = "mysql";
    public static final String MARIADB = "mariadb";
    public static final String SQLSERVER = "sqlserver";
    public static final String ORACLE = "oracle";
    public static final String S3 = "s3";
    public static final String SFTP = "sftp";
    public static final String HTTP = "http";
    /**
     * A database whose kind an add-on module declares (ADR 0140); {@link #getKind()} names it. Its port is always
     * written on the connection, so that it keeps its destination when the module is gone.
     */
    public static final String MODULE = "module";
    public static final String HDFS = "hdfs";
    /** A customer's Hive metastore (Thrift, ADR 0106, lot H2a): read, never written. */
    public static final String HIVE_METASTORE = "hive-metastore";
    /** The declarable major versions of a Hive metastore ({@link #getHiveVersion()}). */
    public static final List<String> HIVE_VERSIONS = List.of("1", "2", "3", "4");
    /** The Hive 3.1.3 client of the {@code spark-py} image (runtime-images/spark-py/Dockerfile), for a 4.x metastore. */
    public static final String HIVE_4_CLIENT_JARS = "file:///opt/graal/hive-3.1/*.jar";

    /** A dedicated Trino or a MANAGED Starburst (ADR 0108): connection created by graal only. */
    public static final String TRINO = "trino";
    /**
     * A MANAGED Kafka stream (ADR 0108): connection created by graal. Or, KERBERIZED ({@code kerberos_managed} or
     * {@code kerberos_principal}), an EXTERNAL Kafka broker over SASL GSSAPI declared by the user (K0 test bench of
     * ADR 0114): the run receives the ticket and the egress to {@code host:port}, its Kafka client reads the cache.
     */
    public static final String KAFKA = "kafka";
    /** A MANAGED Pulsar stream (ADR 0108): connection created by graal only. */
    public static final String PULSAR = "pulsar";
    /**
     * The types that authenticate with Kerberos when a principal (or {@code kerberos_managed}) is set: HDFS and the
     * Hive metastore (ADR 0105), and since the K0 test bench of ADR 0114 (2026-11-09) an EXTERNAL Kafka broker over
     * SASL GSSAPI.
     */
    public static final Set<String> KERBEROS_TYPES = Set.of(HDFS, HIVE_METASTORE, KAFKA);

    /** ADR 0120: non-SQL managed stores, connections created by graal only (designated by {@code data_store_id}). */
    public static final String NEO4J = "neo4j";
    public static final String MILVUS = "milvus";
    public static final String QDRANT = "qdrant";
    public static final String OPENSEARCH = "opensearch";
    public static final String ECPHORIA = "ecphoria";
    public static final Set<String> DATASTORES = Set.of(NEO4J, MILVUS, QDRANT, OPENSEARCH, ECPHORIA);

    public static final Set<String> DATABASES = Set.of(POSTGRESQL, MYSQL, MARIADB, SQLSERVER, ORACLE, MODULE);
    public static final List<String> TYPES = List.of(POSTGRESQL, MYSQL, MARIADB, SQLSERVER, ORACLE, S3, SFTP, HTTP, HDFS, HIVE_METASTORE, TRINO, KAFKA, PULSAR,
            NEO4J, MILVUS, QDRANT, OPENSEARCH, ECPHORIA, MODULE);
    /**
     * The types a user does not declare: graal creates them for its managed resources (ADR 0108). Exception: a
     * KERBERIZED {@code kafka} (external broker over SASL GSSAPI, K0 test bench of ADR 0114).
     */
    public static final Set<String> MANAGED_ONLY_TYPES = Set.of(TRINO, KAFKA, PULSAR, NEO4J, MILVUS, QDRANT, OPENSEARCH, ECPHORIA);
    /** The databases that can designate a MANAGED warehouse with {@code data_warehouse_id} (ADR 0108). */
    public static final Set<String> MANAGED_DATABASES = Set.of(POSTGRESQL, MYSQL, MARIADB);

    /** OAuth 2.0 {@code client_credentials} (RFC 6749 §4.4, Microsoft Entra): the run obtains the token (ADR 0112). */
    public static final String OAUTH2_CLIENT_CREDENTIALS = "oauth2-client-credentials";
    /** RS256 JWT assertion exchanged (RFC 7523, Google service account): the run obtains the token (ADR 0112). */
    public static final String OAUTH2_JWT_BEARER = "oauth2-jwt-bearer";
    /** The modes whose token is OBTAINED from {@code token_url} (ADR 0112). */
    public static final Set<String> OAUTH_AUTH_TYPES = Set.of(OAUTH2_CLIENT_CREDENTIALS, OAUTH2_JWT_BEARER);
    /**
     * Authentication of a REST API: none, bearer token, basic, token in a named header, or an OAuth token
     * obtained with {@code client_credentials} or with a JWT assertion (ADR 0112).
     */
    public static final List<String> AUTH_TYPES = List.of("none", "bearer", "basic", "header", OAUTH2_CLIENT_CREDENTIALS, OAUTH2_JWT_BEARER);

    private String id;
    private String name;
    private String description;
    private String type;
    /** {@code module}: the identifier of the declared kind (ADR 0140). */
    private String kind;
    private String projectId;

    /** Database, SFTP, HDFS (namenode): the host. */
    private String host;
    /** Database: the SQL port; SFTP: 22; HDFS: the WebHDFS HTTP port (9870). Absent: the type's default. */
    private Integer port;
    /** Database: the database (Oracle: the service name). */
    private String database;
    /** Database: the default schema of the inspection. */
    private String schema;
    /** Base, SFTP, API REST (basic), HDFS (user simple). */
    private String username;
    /** The platform secret that carries the password, the private key or the token. */
    private String secretId;
    /** S3: the graal bucket ({@code /buckets}). */
    private String bucketId;
    /** REST API: {@code https://host[:port]}, without a path. */
    private String baseUrl;
    /** S3, SFTP, HDFS: base prefix or folder; REST API: default preview path. */
    private String path;
    /** SFTP: the pinned fingerprint of the host key ({@code SHA256:…}), recorded by the test. */
    private String hostKey;
    /** Base : {@code disable}, {@code require}, {@code verify}. */
    private String sslMode;
    /** API REST : {@link #AUTH_TYPES}. */
    private String authType;
    /** REST API, {@code authType = header}: the header name. */
    private String authHeader;
    /**
     * REST API, OAuth modes (ADR 0112): the token endpoint, {@code https://host[:port]/path}. The secret goes
     * THERE: its
     * {@code lowcode-host} label is the destination of this URL ({@link #secretDestination()}).
     */
    private String tokenUrl;
    /** REST API, OAuth modes: the client identifier ({@code client_credentials}) or the {@code iss} issuer of the assertion. */
    private String clientId;
    /** REST API, OAuth modes: the scopes, separated by a space (RFC 6749 §3.3). */
    private String scope;
    /** REST API, {@code oauth2-jwt-bearer}: the {@code sub} of the assertion (delegation), optional. */
    private String tokenSubject;
    /** HDFS: the RPC port (8020), the one Spark uses. */
    private Integer rpcPort;
    /**
     * REST API: the IP address at which to reach the host of {@code base_url}, instead of DNS (2026-10-27). For a
     * service
     * whose name does not resolve from the cluster (split-view DNS) or whose public address takes a bad
     * path (measured on 2026-10-27: an operator's catalog answered on one address through asymmetric routing,
     * firewall on the way in and direct return, which lost request bodies larger than a few KB, and on the
     * address of
     * its internal ingress without loss). The run receives {@code hostAliases} (name → address) and a /32 egress
     * on the port
     * of {@code base_url}; the TLS certificate is still checked against the name. See {@link RunConnections}.
     */
    private String address;
    /**
     * Kerberized HDFS (ADR 0105, lot H1): the principal of the service account, {@code name[/instance]@REALM}.
     * Present, the
     * connection authenticates with Kerberos (keytab = the {@code secretId} secret, binary encoded in base64 in the
     * secret's value); absent, simple authentication ({@code username}).
     */
    private String kerberosPrincipal;
    /** Kerberized HDFS: the realm's KDCs, {@code host[:port]} (88 by default), reached over TCP only. */
    private List<String> kerberosKdcs;
    /** Kerberized HDFS: the namenode principal for RPC ({@code nn/_HOST@REALM} by default). */
    private String kerberosServicePrincipal;
    /**
     * Lot KG1 (2026-11-08): the Kerberos identity comes from the tenant's MANAGED KDC, not from a supplied
     * keytab. True or
     * absent (never false); exclusive of {@code kerberos_principal}, {@code kerberos_kdcs} and {@code secret_id}.
     * When read
     * by a run ({@code internalFindConnections}), the principal ({@code run/<project>@REALM}) and the KDC
     * ({@code <kdc>.<ns>.svc.cluster.local:88}) are set IN MEMORY: the sources (HDFS, metastore, Spark) see it
     * as a kerberized connection; the keytab is written by graal-api ({@code KdcKeys}) at launch.
     */
    private Boolean kerberosManaged;
    /**
     * ADR 0114, lot K2 (2026-11-25): the project Kerberos identity that the connection designates
     * ({@code /projects/{projectId}/kerberos-identities}), exclusive of {@code kerberos_principal}, {@code
     * kerberos_kdcs},
     * {@code kerberos_managed} and {@code secret_id} ({@code DataConnections#validate}), of the SAME project
     * ({@code DataConnectionManager#checkReferences}). Read for a RUN (PR 3 of lot K2), the identity is PROJECTED
     * in memory
     * ({@link #getKerberosProjection()}): principal and KDC set as for an earlier connection, the source of the key
     * (keytab, password, managed KDC) and the realms returned separately. Not projected (identity not found,
     * other project,
     * source of lot K3): 400 {@code RUN_CONNECTION_INVALID} ({@code RunConnections#select}), never a simple
     * authentication.
     */
    private String kerberosIdentityId;
    /**
     * ADR 0114, lot K2 (PR 3): the projection of the Kerberos identity set by a run's read
     * ({@code DataConnectionManager#internalFindConnections}). TRANSIENT: never written, never returned, never
     * compared ({@code equals}); {@code null} for a connection read through the API.
     */
    @com.fasterxml.jackson.annotation.JsonIgnore
    private transient KerberosProjection kerberosProjection;
    /** HDFS: the datanodes (hosts) that runs reach after the namenode redirect; absent: the namenode only. */
    private List<String> datanodes;
    /**
     * Hive metastore: its tables are PUBLISHED in the {@code hive} layer of the tenant catalog (ADR 0106,
     * lot H2b). True or absent (never false, so that existing connections are re-read identically).
     */
    private Boolean catalogSync;
    /**
     * Hive metastore: its MAJOR version ({@code 1} to {@code 4}), declared by the author of the connection
     * (2026-11-07).
     * Absent: Spark's built-in Hive client (2.3.9), which serves metastores 1.2 to 3.1. {@code 4}: the 4.x metastore
     * no longer serves {@code get_table}, which that client calls; the Spark runs that read it then load the
     * isolated
     * Hive 3.1.3 client of the {@code spark-py} image ({@link #HIVE_4_CLIENT_JARS}), and {@code migrate}
     * of {@code iceberg-migration} is refused (Iceberg's {@code HiveCatalog} only has the 2.3.9 client).
     */
    private String hiveVersion;

    /**
     * The MANAGED warehouse of the SAME tenant that the connection designates (ADR 0108): a {@code postgresql},
     * {@code mysql} or {@code mariadb} database deployed by graal, or a dedicated Trino / Starburst ({@code
     * trino}). The host
     * and port are then those of the warehouse (set by the server); graal-api reaches it through the managed
     * warehouse policy
     * ({@code DestinationPolicy#managed}), with TLS pinned on ITS certificate — never through {@code allowed-cidrs}.
     */
    private String dataWarehouseId;
    /** The MANAGED stream ({@code kafka}, {@code pulsar}) that the connection designates (ADR 0108). */
    private String streamId;
    /**
     * The MANAGED store ({@code neo4j}, {@code milvus}, {@code qdrant}, {@code opensearch}) that the connection designates
     * (ADR 0120).
     */
    private String dataStoreId;
    /**
     * True for the connection that graal itself created for its managed resource (ADR 0108): host, port, user,
     * secret and resource are set by the server, and it goes with the resource. Read-only.
     */
    private Boolean managed;

    private String owner;
    private Instant created;
    private Instant updated;

    /** Kerberized HDFS or Hive metastore: a principal is set. */
    /** A 4.x Hive metastore, which Spark's built-in client can no longer read ({@link #getHiveVersion()}). */
    public boolean hive4() {
        return HIVE_METASTORE.equals(this.type) && "4".equals(this.hiveVersion);
    }

    /** The connection designates a project Kerberos identity (ADR 0114, lot K2). Not a bean accessor. */
    public boolean designatesKerberosIdentity() {
        return this.kerberosIdentityId != null && !this.kerberosIdentityId.isBlank();
    }

    /** Kerberos through the tenant's managed KDC (lot KG1). Not a bean accessor. */
    public boolean managedKerberos() {
        return this.type != null && KERBEROS_TYPES.contains(this.type) && Boolean.TRUE.equals(this.kerberosManaged);
    }

    public boolean kerberos() {
        return this.type != null && KERBEROS_TYPES.contains(this.type)
                && this.kerberosPrincipal != null && !this.kerberosPrincipal.isBlank();
    }

    /** The Kerberos realm: what follows {@code @} in the principal, or {@code null}. */
    public String kerberosRealm() {
        if (!kerberos()) {
            return null;
        }
        int at = this.kerberosPrincipal.lastIndexOf('@');
        return at < 0 ? null : this.kerberosPrincipal.substring(at + 1);
    }

    /**
     * The service principal: the one set, otherwise Hadoop's default — {@code nn/_HOST@REALM} for the namenode RPC,
     * {@code hive/_HOST@REALM} for the metastore, {@code kafka/_HOST@REALM} for a Kafka broker.
     */
    public String effectiveServicePrincipal() {
        if (!kerberos()) {
            return null;
        }
        if (this.kerberosServicePrincipal != null) {
            return this.kerberosServicePrincipal;
        }
        return (HIVE_METASTORE.equals(this.type) ? "hive" : KAFKA.equals(this.type) ? "kafka" : "nn") + "/_HOST@" + kerberosRealm();
    }

    /** A REST API whose token is obtained from {@code token_url} (ADR 0112). Not a bean accessor. */
    public boolean oauth() {
        return HTTP.equals(this.type) && this.authType != null && OAUTH_AUTH_TYPES.contains(this.authType);
    }

    /** {@code host:port} of {@code token_url} (lowercase), or {@code null}. */
    public String tokenDestination() {
        if (this.tokenUrl == null || this.tokenUrl.isBlank()) {
            return null;
        }
        java.net.URI uri;
        try {
            uri = java.net.URI.create(this.tokenUrl.strip());
        } catch (IllegalArgumentException e) {
            return null;
        }
        int p = uri.getPort() > 0 ? uri.getPort() : "http".equalsIgnoreCase(uri.getScheme()) ? 80 : 443;
        return uri.getHost() == null ? null : uri.getHost().toLowerCase(java.util.Locale.ROOT) + ":" + p;
    }

    /**
     * The destination that the connection's SECRET must carry in its {@code lowcode-host} label: where it goes.
     * {@link #destination()}, except for the OAuth modes (ADR 0112): the host of {@code token_url}, where the client
     * secret or the assertion go — otherwise whoever modifies the connection would change {@code token_url} without
     * changing {@code base_url}.
     */
    public String secretDestination() {
        return oauth() ? tokenDestination() : destination();
    }

    /**
     * For an OAuth mode (ADR 0112, review of 2026-11-05): the destination of the TOKEN, {@link #destination()} of
     * {@code base_url}, which the secret must additionally carry in its {@code lowcode-api-host} label; {@code null}
     * otherwise.
     */
    public String secretApiDestination() {
        return oauth() ? destination() : null;
    }

    /** The connection that graal created for its managed resource (ADR 0108). Not a bean accessor: JSON ignores it. */
    public boolean platformManaged() {
        return Boolean.TRUE.equals(this.managed);
    }

    public boolean relational() {
        return this.type != null && DATABASES.contains(this.type);
    }

    /** The effective port: the one set, otherwise the type's default. */
    public int effectivePort() {
        if (this.port != null) {
            return this.port;
        }
        return switch (this.type == null ? "" : this.type) {
            case POSTGRESQL -> 5432;
            case MYSQL, MARIADB -> 3306;
            case SQLSERVER -> 1433;
            case ORACLE -> 1521;
            case SFTP -> 22;
            case HDFS -> 9870;
            case HIVE_METASTORE -> 9083;
            case TRINO -> 8443;
            case KAFKA -> 9092;
            case PULSAR -> 6650;
            case QDRANT -> 6333;
            case OPENSEARCH -> 9200;
            case NEO4J -> 7687;
            case MILVUS -> 19530;
            case ECPHORIA -> 8432;
            default -> 0;
        };
    }

    /**
     * The canonical {@code host:port} destination (lowercase): the one the secret must carry in
     * its {@code lowcode-host} label, and that a run's NetworkPolicy opens. {@code null} for S3 (the
     * bucket carries its destination).
     */
    public String destination() {
        if (HTTP.equals(this.type)) {
            if (this.baseUrl == null) {
                return null;
            }
            java.net.URI uri = java.net.URI.create(this.baseUrl);
            int p = uri.getPort() > 0 ? uri.getPort() : "http".equalsIgnoreCase(uri.getScheme()) ? 80 : 443;
            return uri.getHost() == null ? null : uri.getHost().toLowerCase(java.util.Locale.ROOT) + ":" + p;
        }
        if (S3.equals(this.type) || this.host == null) {
            return null;
        }
        return this.host.strip().toLowerCase(java.util.Locale.ROOT) + ":" + effectivePort();
    }
}
