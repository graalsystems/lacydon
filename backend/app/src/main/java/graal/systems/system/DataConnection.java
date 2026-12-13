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
 * Une connexion de données d'un PROJET (lot L07, 2026-10-10, ADR 0071) : la description d'une source
 * ou d'une destination que les runs low-code et l'inspection de graal-api joignent — une base
 * (PostgreSQL, MySQL, MariaDB, SQL Server, Oracle), un bucket graal (S3), un serveur SFTP, une API
 * REST, un HDFS.
 *
 * <p><b>Jamais de secret ici.</b> {@code secretId} désigne un secret de la plateforme
 * ({@code POST /secrets}), lié au même projet ({@code graal.systems/project}) et à la même
 * destination ({@code lowcode-host} = {@link #destination()}) — la règle des secrets low-code
 * (57b6b1a7), qui interdit d'envoyer un mot de passe ailleurs que là où il a été déclaré.</p>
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
    public static final String HDFS = "hdfs";
    /** Le métastore Hive d'un client (Thrift, ADR 0106, lot H2a) : lu, jamais écrit. */
    public static final String HIVE_METASTORE = "hive-metastore";
    /** Les versions majeures déclarables d'un métastore Hive ({@link #getHiveVersion()}). */
    public static final List<String> HIVE_VERSIONS = List.of("1", "2", "3", "4");
    /** Le client Hive 3.1.3 de l'image {@code spark-py} (runtime-images/spark-py/Dockerfile), pour un métastore 4.x. */
    public static final String HIVE_4_CLIENT_JARS = "file:///opt/graal/hive-3.1/*.jar";

    /** Un Trino dédié ou un Starburst GÉRÉ (ADR 0108) : connexion créée par graal seulement. */
    public static final String TRINO = "trino";
    /**
     * Un flux Kafka GÉRÉ (ADR 0108) : connexion créée par graal. Ou, KERBÉRISÉE ({@code kerberos_managed} ou
     * {@code kerberos_principal}), un broker Kafka EXTERNE en SASL GSSAPI déclaré par l'utilisateur (banc K0 de
     * l'ADR 0114) : le run reçoit le ticket et la sortie vers {@code host:port}, son client Kafka lit le cache.
     */
    public static final String KAFKA = "kafka";
    /** Un flux Pulsar GÉRÉ (ADR 0108) : connexion créée par graal seulement. */
    public static final String PULSAR = "pulsar";
    /**
     * Les types qui s'authentifient par Kerberos quand un principal (ou {@code kerberos_managed}) est posé : HDFS et le
     * métastore Hive (ADR 0105), et depuis le banc K0 de l'ADR 0114 (2026-11-09) un broker Kafka EXTERNE en SASL GSSAPI.
     */
    public static final Set<String> KERBEROS_TYPES = Set.of(HDFS, HIVE_METASTORE, KAFKA);

    /** ADR 0120 : les magasins gérés non SQL, connexions créées par graal seulement (désignées par {@code data_store_id}). */
    public static final String NEO4J = "neo4j";
    public static final String MILVUS = "milvus";
    public static final String QDRANT = "qdrant";
    public static final String OPENSEARCH = "opensearch";
    public static final String ECPHORIA = "ecphoria";
    public static final Set<String> DATASTORES = Set.of(NEO4J, MILVUS, QDRANT, OPENSEARCH, ECPHORIA);

    public static final Set<String> DATABASES = Set.of(POSTGRESQL, MYSQL, MARIADB, SQLSERVER, ORACLE);
    public static final List<String> TYPES = List.of(POSTGRESQL, MYSQL, MARIADB, SQLSERVER, ORACLE, S3, SFTP, HTTP, HDFS, HIVE_METASTORE, TRINO, KAFKA, PULSAR,
            NEO4J, MILVUS, QDRANT, OPENSEARCH, ECPHORIA);
    /**
     * Les types qu'un utilisateur ne déclare pas : graal les crée pour ses ressources gérées (ADR 0108). Exception : un
     * {@code kafka} KERBÉRISÉ (broker externe en SASL GSSAPI, banc K0 de l'ADR 0114).
     */
    public static final Set<String> MANAGED_ONLY_TYPES = Set.of(TRINO, KAFKA, PULSAR, NEO4J, MILVUS, QDRANT, OPENSEARCH, ECPHORIA);
    /** Les bases qui peuvent désigner un entrepôt GÉRÉ par {@code data_warehouse_id} (ADR 0108). */
    public static final Set<String> MANAGED_DATABASES = Set.of(POSTGRESQL, MYSQL, MARIADB);

    /** OAuth 2.0 {@code client_credentials} (RFC 6749 §4.4, Microsoft Entra) : le jeton est obtenu par le run (ADR 0112). */
    public static final String OAUTH2_CLIENT_CREDENTIALS = "oauth2-client-credentials";
    /** Assertion JWT RS256 échangée (RFC 7523, compte de service Google) : le jeton est obtenu par le run (ADR 0112). */
    public static final String OAUTH2_JWT_BEARER = "oauth2-jwt-bearer";
    /** Les modes dont le jeton est OBTENU auprès de {@code token_url} (ADR 0112). */
    public static final Set<String> OAUTH_AUTH_TYPES = Set.of(OAUTH2_CLIENT_CREDENTIALS, OAUTH2_JWT_BEARER);
    /**
     * Authentification d'une API REST : rien, jeton porteur, basique, jeton dans un en-tête nommé, ou un jeton OAuth
     * obtenu par {@code client_credentials} ou par une assertion JWT (ADR 0112).
     */
    public static final List<String> AUTH_TYPES = List.of("none", "bearer", "basic", "header", OAUTH2_CLIENT_CREDENTIALS, OAUTH2_JWT_BEARER);

    private String id;
    private String name;
    private String description;
    private String type;
    private String projectId;

    /** Base, SFTP, HDFS (namenode) : l'hôte. */
    private String host;
    /** Base : le port SQL ; SFTP : 22 ; HDFS : le port HTTP de WebHDFS (9870). Absent : défaut du type. */
    private Integer port;
    /** Base : la base (Oracle : le nom de service). */
    private String database;
    /** Base : le schéma par défaut de l'inspection. */
    private String schema;
    /** Base, SFTP, API REST (basique), HDFS (utilisateur simple). */
    private String username;
    /** Le secret de la plateforme qui porte le mot de passe, la clé privée ou le jeton. */
    private String secretId;
    /** S3 : le bucket graal ({@code /buckets}). */
    private String bucketId;
    /** API REST : {@code https://hôte[:port]}, sans chemin. */
    private String baseUrl;
    /** S3, SFTP, HDFS : préfixe ou dossier de base ; API REST : chemin d'aperçu par défaut. */
    private String path;
    /** SFTP : l'empreinte épinglée de la clé d'hôte ({@code SHA256:…}), relevée par le test. */
    private String hostKey;
    /** Base : {@code disable}, {@code require}, {@code verify}. */
    private String sslMode;
    /** API REST : {@link #AUTH_TYPES}. */
    private String authType;
    /** API REST, {@code authType = header} : le nom de l'en-tête. */
    private String authHeader;
    /**
     * API REST, modes OAuth (ADR 0112) : le point de jeton, {@code https://hôte[:port]/chemin}. Le secret part LÀ : son
     * label {@code lowcode-host} est la destination de cette URL ({@link #secretDestination()}).
     */
    private String tokenUrl;
    /** API REST, modes OAuth : l'identifiant du client ({@code client_credentials}) ou l'émetteur {@code iss} de l'assertion. */
    private String clientId;
    /** API REST, modes OAuth : les portées, séparées par une espace (RFC 6749 §3.3). */
    private String scope;
    /** API REST, {@code oauth2-jwt-bearer} : le {@code sub} de l'assertion (délégation), facultatif. */
    private String tokenSubject;
    /** HDFS : le port RPC (8020), celui que Spark emploie. */
    private Integer rpcPort;
    /**
     * API REST : l'adresse IP où joindre l'hôte de {@code base_url}, à la place du DNS (2026-10-27). Pour un service
     * dont le nom ne se résout pas depuis le cluster (DNS à deux vues) ou dont l'adresse publique prend un mauvais
     * chemin (mesuré le 2026-10-27 : un catalogue d'un exploitant répondait sur une adresse par un routage asymétrique,
     * pare-feu à l'aller et retour direct, qui perdait les corps de requête de plus de quelques Ko, et sur l'adresse de
     * son ingress interne sans perte). Le run reçoit {@code hostAliases} (nom → adresse) et un egress /32 sur le port de
     * {@code base_url} ; le certificat TLS reste vérifié contre le nom. Voir {@link RunConnections}.
     */
    private String address;
    /**
     * HDFS kerbérisé (ADR 0105, lot H1) : le principal du compte de service, {@code nom[/instance]@REALM}. Présent, la
     * connexion s'authentifie par Kerberos (keytab = le secret {@code secretId}, binaire encodé en base64 dans la
     * valeur du secret) ; absent, authentification simple ({@code username}).
     */
    private String kerberosPrincipal;
    /** HDFS kerbérisé : les KDC du realm, {@code hôte[:port]} (88 par défaut), joints en TCP seulement. */
    private List<String> kerberosKdcs;
    /** HDFS kerbérisé : le principal du namenode pour le RPC ({@code nn/_HOST@REALM} par défaut). */
    private String kerberosServicePrincipal;
    /**
     * Lot KG1 (2026-11-08) : l'identité Kerberos vient du KDC GÉRÉ du locataire, pas d'une keytab fournie. Vrai ou absent
     * (jamais faux) ; exclusif de {@code kerberos_principal}, {@code kerberos_kdcs} et {@code secret_id}. À la lecture
     * par un run ({@code internalFindConnections}), le principal ({@code run/<projet>@REALM}) et le KDC
     * ({@code <kdc>.<ns>.svc.cluster.local:88}) sont posés EN MÉMOIRE : les sources (HDFS, métastore, Spark) la voient
     * comme une connexion kerbérisée ; la keytab est écrite par graal-api ({@code KdcKeys}) au lancement.
     */
    private Boolean kerberosManaged;
    /**
     * ADR 0114, lot K2 (2026-11-25) : l'identité Kerberos du projet que la connexion désigne
     * ({@code /projects/{projectId}/kerberos-identities}), exclusive de {@code kerberos_principal}, {@code kerberos_kdcs},
     * {@code kerberos_managed} et {@code secret_id} ({@code DataConnections#validate}), du MÊME projet
     * ({@code DataConnectionManager#checkReferences}). Lue pour un RUN (PR 3 du lot K2), l'identité est PROJETÉE en mémoire
     * ({@link #getKerberosProjection()}) : principal et KDC posés comme pour une connexion d'avant, la source de la clé
     * (keytab, mot de passe, KDC géré) et les realms rendus à part. Non projetée (identité introuvable, autre projet,
     * source du lot K3) : 400 {@code RUN_CONNECTION_INVALID} ({@code RunConnections#select}), jamais une authentification
     * simple.
     */
    private String kerberosIdentityId;
    /**
     * ADR 0114, lot K2 (PR 3) : la projection de l'identité Kerberos posée par la lecture d'un run
     * ({@code DataConnectionManager#internalFindConnections}). TRANSITOIRE : jamais écrite, jamais rendue, jamais
     * comparée ({@code equals}) ; {@code null} pour une connexion lue par l'API.
     */
    @com.fasterxml.jackson.annotation.JsonIgnore
    private transient KerberosProjection kerberosProjection;
    /** HDFS : les datanodes (hôtes) que les runs joignent après la redirection du namenode ; absents : le namenode seul. */
    private List<String> datanodes;
    /**
     * Métastore Hive : ses tables sont PUBLIÉES dans la couche {@code hive} du catalogue du locataire (ADR 0106,
     * lot H2b). Vrai ou absent (jamais faux, pour que les connexions existantes se relisent à l'identique).
     */
    private Boolean catalogSync;
    /**
     * Métastore Hive : sa version MAJEURE ({@code 1} à {@code 4}), déclarée par l'auteur de la connexion (2026-11-07).
     * Absente : le client Hive intégré de Spark (2.3.9), qui sert les métastores 1.2 à 3.1. {@code 4} : le métastore 4.x
     * ne sert plus {@code get_table}, que ce client appelle ; les runs Spark qui le lisent chargent alors le client
     * Hive 3.1.3 isolé de l'image {@code spark-py} ({@link #HIVE_4_CLIENT_JARS}), et {@code migrate}
     * d'{@code iceberg-migration} est refusé (le {@code HiveCatalog} d'Iceberg n'a que le client 2.3.9).
     */
    private String hiveVersion;

    /**
     * L'entrepôt GÉRÉ du MÊME locataire que la connexion désigne (ADR 0108) : une base {@code postgresql},
     * {@code mysql} ou {@code mariadb} déployée par graal, ou un Trino dédié / Starburst ({@code trino}). L'hôte et le
     * port sont alors ceux de l'entrepôt (posés par le serveur) ; graal-api le joint par la politique de l'entrepôt géré
     * ({@code DestinationPolicy#managed}), en TLS épinglé sur SON certificat — jamais par {@code allowed-cidrs}.
     */
    private String dataWarehouseId;
    /** Le flux GÉRÉ ({@code kafka}, {@code pulsar}) que la connexion désigne (ADR 0108). */
    private String streamId;
    /** Le magasin GÉRÉ ({@code neo4j}, {@code milvus}, {@code qdrant}, {@code opensearch}) que la connexion désigne (ADR 0120). */
    private String dataStoreId;
    /**
     * Vrai pour la connexion que graal a créée lui-même pour sa ressource gérée (ADR 0108) : hôte, port, utilisateur,
     * secret et ressource sont posés par le serveur, et elle part avec la ressource. Lecture seule.
     */
    private Boolean managed;

    private String owner;
    private Instant created;
    private Instant updated;

    /** HDFS ou métastore Hive kerbérisés : un principal est posé. */
    /** Un métastore Hive 4.x, que le client intégré de Spark ne sait plus lire ({@link #getHiveVersion()}). */
    public boolean hive4() {
        return HIVE_METASTORE.equals(this.type) && "4".equals(this.hiveVersion);
    }

    /** La connexion désigne une identité Kerberos du projet (ADR 0114, lot K2). Pas un accesseur de bean. */
    public boolean designatesKerberosIdentity() {
        return this.kerberosIdentityId != null && !this.kerberosIdentityId.isBlank();
    }

    /** Kerberos par le KDC géré du locataire (lot KG1). Pas un accesseur de bean. */
    public boolean managedKerberos() {
        return this.type != null && KERBEROS_TYPES.contains(this.type) && Boolean.TRUE.equals(this.kerberosManaged);
    }

    public boolean kerberos() {
        return this.type != null && KERBEROS_TYPES.contains(this.type)
                && this.kerberosPrincipal != null && !this.kerberosPrincipal.isBlank();
    }

    /** Le realm Kerberos : ce qui suit {@code @} dans le principal, ou {@code null}. */
    public String kerberosRealm() {
        if (!kerberos()) {
            return null;
        }
        int at = this.kerberosPrincipal.lastIndexOf('@');
        return at < 0 ? null : this.kerberosPrincipal.substring(at + 1);
    }

    /**
     * Le principal du service : celui posé, sinon le défaut de Hadoop — {@code nn/_HOST@REALM} pour le RPC du namenode,
     * {@code hive/_HOST@REALM} pour le métastore, {@code kafka/_HOST@REALM} pour un broker Kafka.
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

    /** Une API REST dont le jeton est obtenu auprès de {@code token_url} (ADR 0112). Pas un accesseur de bean. */
    public boolean oauth() {
        return HTTP.equals(this.type) && this.authType != null && OAUTH_AUTH_TYPES.contains(this.authType);
    }

    /** {@code hôte:port} de {@code token_url} (minuscules), ou {@code null}. */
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
     * La destination que le SECRET de la connexion doit porter dans son label {@code lowcode-host} : là où il part.
     * {@link #destination()}, sauf pour les modes OAuth (ADR 0112) : l'hôte de {@code token_url}, où partent le secret
     * client ou l'assertion — sinon qui modifie la connexion changerait {@code token_url} sans changer {@code base_url}.
     */
    public String secretDestination() {
        return oauth() ? tokenDestination() : destination();
    }

    /**
     * Pour un mode OAuth (ADR 0112, revue du 2026-11-05) : la destination du JETON, {@link #destination()} de
     * {@code base_url}, que le secret doit porter en plus dans son label {@code lowcode-api-host} ; {@code null} sinon.
     */
    public String secretApiDestination() {
        return oauth() ? destination() : null;
    }

    /** La connexion que graal a créée pour sa ressource gérée (ADR 0108). Pas un accesseur de bean : JSON l'ignore. */
    public boolean platformManaged() {
        return Boolean.TRUE.equals(this.managed);
    }

    public boolean relational() {
        return this.type != null && DATABASES.contains(this.type);
    }

    /** Le port effectif : celui posé, sinon le défaut du type. */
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
     * La destination canonique {@code hôte:port} (minuscules) : celle que le secret doit porter dans
     * son label {@code lowcode-host}, et que la NetworkPolicy d'un run ouvre. {@code null} pour S3 (le
     * bucket porte sa destination).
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
