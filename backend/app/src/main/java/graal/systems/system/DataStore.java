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
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Un magasin GÉRÉ non SQL (ADR 0120) : une base graphe ({@code neo4j}), vectorielle ({@code milvus}, {@code qdrant}) ou
 * de recherche ({@code opensearch}) que graal déploie en StatefulSet dans le namespace d'une infrastructure fiable et
 * privée au locataire (même lieu que les entrepôts gérés, ADR 0100). Ressource à part des entrepôts : ni requête SQL, ni
 * tables, ni rotation.
 *
 * <p>L'utilisateur choisit le moteur, la taille, le stockage et la réplication ({@code replication}) dans les bornes que
 * l'administrateur de la plateforme fixe par moteur ({@link DataStoreEnginePolicy}). Le serveur pose {@code family},
 * {@code version}, {@code status}, {@code endpoints}, {@code tls_certificate} et {@code connection_id}.</p>
 */
@Data
public class DataStore implements Serializable {

    public static final String RUNNING = "running";
    public static final String STARTING = "starting";
    public static final String DEGRADED = "degraded";
    public static final String STOPPED = "stopped";
    public static final String FAILED = "failed";
    public static final String UNKNOWN = "unknown";

    private String id;
    private String name;
    private String description;
    /** Le projet de rattachement (ADR 0108 : la connexion gérée y vit) ; reflété dans le label {@code graal.systems/project}. */
    private String projectId;
    private String infrastructureId;
    /** {@code neo4j}, {@code milvus}, {@code qdrant}, {@code opensearch}. */
    private String engine;
    /** {@code graph}, {@code vector}, {@code search} : déduite du moteur, posée par le serveur. */
    private String family;
    private String instanceType;
    private String storageSize;
    private String storageClass;
    private DataStoreReplication replication;
    /** Les options propres au moteur (discriminant {@code engine}) ; absentes : celles par défaut du moteur. */
    private DataStoreOptions options;

    // --- posés par le serveur ---------------------------------------------------------------------
    private String version;
    private String status;
    private List<DataStoreEndpoint> endpoints = new ArrayList<>();
    /** Le certificat AUTO-SIGNÉ (PEM, public) du magasin : graal-api l'épingle, un client du locataire peut aussi. */
    private String tlsCertificate;
    /** La connexion gérée du magasin dans son projet (ADR 0108) ; jamais écrite dans la ligne du magasin. */
    private String connectionId;

    private String owner;
    private Map<String, String> labels = new HashMap<>();
    private Instant created;
    private Instant updated;

    // --- internes, jamais au contrat --------------------------------------------------------------
    /** Vrai après un {@code POST …/stop} réussi : le magasin sort de la somme des quotas. */
    private boolean stopped;
    /**
     * Le secret TENU ({@link HeldSecrets#DATASTORE_READ_LABEL}) du compte (ou de la clé) en lecture seule ; {@code null}
     * pour un moteur à compte unique (Neo4j Community : le secret d'écriture sert aussi la lecture).
     */
    private String readSecretId;
    /** Le secret TENU ({@link HeldSecrets#DATASTORE_WRITE_LABEL}) du compte (ou de la clé) d'écriture. */
    private String writeSecretId;
    /**
     * Le secret TENU ({@link HeldSecrets#DATASTORE_ADMIN_LABEL}) du compte d'administration, quand le moteur en a un
     * distinct de l'écriture (OpenSearch, Neo4j Enterprise, Milvus) ; {@code null} sinon.
     */
    private String adminSecretId;

    /** Le nombre de réplicas voulu : celui de {@code replication}, sinon 1. */
    public int wantedReplicas() {
        return this.replication == null || this.replication.getReplicas() == null ? 1 : this.replication.getReplicas();
    }

    /** Les copies voulues : celles de {@code replication}, sinon 1. */
    public int wantedCopies() {
        return this.replication == null || this.replication.getCopies() == null ? 1 : this.replication.getCopies();
    }
}
