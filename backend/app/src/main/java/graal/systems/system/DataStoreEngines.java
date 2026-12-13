package graal.systems.system;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.system.DataStore;
import graal.systems.system.DataStoreEnginePolicy;
import graal.systems.system.DataStoreOptions;
import graal.systems.system.EcphoriaDataStoreOptions;
import graal.systems.system.MilvusDataStoreOptions;
import graal.systems.system.Neo4jDataStoreOptions;
import graal.systems.system.OpenSearchDataStoreOptions;
import graal.systems.system.QdrantDataStoreOptions;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Les moteurs de magasins gérés que graal CONNAÎT (ADR 0120, décision D1), qu'il les sache déployer ou non : leur famille,
 * leurs éditions, ce que chacun peut en réplication ({@link #capability}) et la politique par défaut que le changelog
 * seede ({@link #defaultPolicy}). Constantes du code : un moteur qui n'est pas ici est un 400 nommé, un moteur ici sans
 * bean {@link DataStoreEngine} est un 501 {@code datastore.<engine>}.
 */
public final class DataStoreEngines {

    public static final String NEO4J = "neo4j";
    public static final String MILVUS = "milvus";
    public static final String QDRANT = "qdrant";
    public static final String OPENSEARCH = "opensearch";
    /** Ecphoria (famille {@code search}) : mémoire documentaire à recherche hybride, un seul binaire, Raft en cluster. */
    public static final String ECPHORIA = "ecphoria";

    /** L'ordre du contrat et de {@code GET /datastore-engines}. */
    public static final List<String> ENGINES = List.of(NEO4J, MILVUS, QDRANT, OPENSEARCH, ECPHORIA);

    public static final String GRAPH = "graph";
    public static final String VECTOR = "vector";
    public static final String SEARCH = "search";

    private DataStoreEngines() {
    }

    public static boolean known(String engine) {
        return engine != null && ENGINES.contains(engine);
    }

    /** Le moteur tel qu'un corps l'écrit, normalisé ; {@code null} s'il est absent. */
    public static String normalise(String engine) {
        return engine == null || engine.isBlank() ? null : engine.strip().toLowerCase(Locale.ROOT);
    }

    public static String family(String engine) {
        return switch (engine) {
            case NEO4J -> GRAPH;
            case MILVUS, QDRANT -> VECTOR;
            case OPENSEARCH, ECPHORIA -> SEARCH;
            default -> null;
        };
    }

    /** Les éditions d'un moteur ; vide quand il n'en a qu'une. */
    public static List<String> editions(String engine) {
        return NEO4J.equals(engine) ? List.of(Neo4jDataStoreOptions.COMMUNITY, Neo4jDataStoreOptions.ENTERPRISE) : List.of();
    }

    /** L'édition d'un magasin : celle de ses options (Neo4j), sinon {@code null}. */
    public static String edition(DataStore dataStore) {
        if (!NEO4J.equals(dataStore.getEngine())) {
            return null;
        }
        String edition = dataStore.getOptions() instanceof Neo4jDataStoreOptions o ? o.getEdition() : null;
        return edition == null || edition.isBlank() ? Neo4jDataStoreOptions.COMMUNITY : edition.strip().toLowerCase(Locale.ROOT);
    }

    /** Des options vides du moteur (ce qu'un magasin créé sans {@code options} reçoit). */
    public static DataStoreOptions emptyOptions(String engine) {
        return switch (engine) {
            case NEO4J -> {
                Neo4jDataStoreOptions o = new Neo4jDataStoreOptions();
                o.setEdition(Neo4jDataStoreOptions.COMMUNITY);
                yield o;
            }
            case MILVUS -> new MilvusDataStoreOptions();
            case QDRANT -> new QdrantDataStoreOptions();
            case ECPHORIA -> new EcphoriaDataStoreOptions();
            default -> new OpenSearchDataStoreOptions();
        };
    }

    /**
     * Ce que le MOTEUR sait faire en réplication v1 (ADR 0120 §3, tableau) — la politique ne peut que le restreindre :
     * <ul>
     *   <li>Qdrant : pairs Raft, 7 au plus ; copies = {@code replication_factor} des collections ;</li>
     *   <li>OpenSearch : 1, ou 3 nœuds et plus (2 refusé : pas de quorum de maîtres), copies par
     *       {@code auto_expand_replicas} ;</li>
     *   <li>Neo4j Community : une réplique, pas de copies ; Enterprise : 1 ou 3 à 7 serveurs, copies = primaires ;</li>
     *   <li>Milvus : standalone en v1, une réplique.</li>
     * </ul>
     * {@code scale_down} (lot 9) : Qdrant (shards déplacés puis pair retiré), OpenSearch (exclusion d'allocation puis de
     * vote) et Neo4j Enterprise ({@code DEALLOCATE} puis {@code DROP SERVER}) savent retirer un membre ; la politique lue
     * ne le dit vrai que si le drapeau d'exécution {@code graal.datastore.scale-down.enabled} l'est aussi.
     */
    public static DataStoreEnginePolicy.Capability capability(String engine, String edition) {
        DataStoreEnginePolicy.Capability c = new DataStoreEnginePolicy.Capability();
        c.setEditions(new ArrayList<>(editions(engine)));
        switch (engine) {
            case QDRANT -> {
                c.setMaxReplicas(7);
                c.setCopies(true);
                c.setMaxCopies(7);
                c.setScaleDown(true);
            }
            case OPENSEARCH -> {
                c.setMaxReplicas(9);
                c.setForbiddenReplicas(new ArrayList<>(List.of(2)));
                c.setCopies(true);
                c.setMaxCopies(9);
                c.setScaleDown(true);
            }
            case ECPHORIA -> {
                // Raft : un seul groupe, tout nœud porte tout le journal. Pas de copies à choisir (chaque réplique est une
                // copie) ; 2 refusé (pas de quorum). Pas de descente d'échelle : la composition du groupe est posée au
                // premier démarrage (voir EcphoriaEngine).
                c.setMaxReplicas(5);
                c.setForbiddenReplicas(new ArrayList<>(List.of(2)));
                c.setCopies(false);
                c.setMaxCopies(1);
            }
            case NEO4J -> {
                if (Neo4jDataStoreOptions.ENTERPRISE.equals(edition)) {
                    c.setMaxReplicas(7);
                    c.setForbiddenReplicas(new ArrayList<>(List.of(2)));
                    c.setCopies(true);
                    c.setMaxCopies(3);
                    c.setScaleDown(true);
                } else {
                    c.setMaxReplicas(edition == null ? 7 : 1);
                    c.setCopies(edition == null);
                    c.setMaxCopies(edition == null ? 3 : 1);
                    if (edition == null) {
                        c.setForbiddenReplicas(new ArrayList<>(List.of(2)));
                        c.setScaleDown(true);
                    }
                }
            }
            default -> {
                c.setMaxReplicas(1);
                c.setCopies(false);
                c.setMaxCopies(1);
            }
        }
        return c;
    }

    /** La capacité d'un moteur toutes éditions confondues (Neo4j : celle d'Enterprise), pour borner une politique. */
    public static DataStoreEnginePolicy.Capability capability(String engine) {
        return capability(engine, null);
    }

    /**
     * La politique PAR DÉFAUT (décision D4, seedée par le changelog {@code job-updates-2026-11-14-datastores}, et repli si
     * la ligne manque) : Qdrant 1..5 (défaut 1), copies ≤ 3 ; OpenSearch 1..5 (2 refusé par la capacité) ; Neo4j 1..1
     * Community seule (Enterprise : ligne du locataire, licence attestée) ; Milvus 1..1.
     */
    public static DataStoreEnginePolicy defaultPolicy(String engine) {
        DataStoreEnginePolicy p = new DataStoreEnginePolicy();
        p.setEngine(engine);
        p.setEnabled(true);
        p.setMinReplicas(1);
        p.setDefaultReplicas(1);
        switch (engine) {
            case QDRANT -> {
                p.setMaxReplicas(5);
                p.setMaxCopies(3);
            }
            case OPENSEARCH -> {
                p.setMaxReplicas(5);
                p.setMaxCopies(3);
            }
            case ECPHORIA -> {
                p.setMaxReplicas(5);
                p.setMaxCopies(1);
            }
            case NEO4J -> {
                p.setMaxReplicas(1);
                p.setMaxCopies(1);
                p.setEditions(new ArrayList<>(List.of(Neo4jDataStoreOptions.COMMUNITY)));
            }
            default -> {
                p.setMaxReplicas(1);
                p.setMaxCopies(1);
            }
        }
        return p;
    }
}
