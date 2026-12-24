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
 * The managed store engines that graal KNOWS (ADR 0120, decision D1), whether it can deploy them or not:
 * their family,
 * their editions, what each can do for replication ({@link #capability}) and the default policy that the
 * changelog
 * seeds ({@link #defaultPolicy}). Code constants: an engine that is not here is an explicit 400, an engine
 * here without
 * a {@link DataStoreEngine} bean is a 501 {@code datastore.<engine>}.
 */
public final class DataStoreEngines {

    public static final String NEO4J = "neo4j";
    public static final String MILVUS = "milvus";
    public static final String QDRANT = "qdrant";
    public static final String OPENSEARCH = "opensearch";
    /** Ecphoria ({@code search} family): a document memory with hybrid search, a single binary, Raft in a cluster. */
    public static final String ECPHORIA = "ecphoria";

    /** The order of the contract and of {@code GET /datastore-engines}. */
    public static final List<String> ENGINES = List.of(NEO4J, MILVUS, QDRANT, OPENSEARCH, ECPHORIA);

    public static final String GRAPH = "graph";
    public static final String VECTOR = "vector";
    public static final String SEARCH = "search";

    private DataStoreEngines() {
    }

    public static boolean known(String engine) {
        return engine != null && ENGINES.contains(engine);
    }

    /** The engine as a body writes it, normalized; {@code null} if absent. */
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

    /** The editions of an engine; empty when it has only one. */
    public static List<String> editions(String engine) {
        return NEO4J.equals(engine) ? List.of(Neo4jDataStoreOptions.COMMUNITY, Neo4jDataStoreOptions.ENTERPRISE) : List.of();
    }

    /** The edition of a store: that of its options (Neo4j), otherwise {@code null}. */
    public static String edition(DataStore dataStore) {
        if (!NEO4J.equals(dataStore.getEngine())) {
            return null;
        }
        String edition = dataStore.getOptions() instanceof Neo4jDataStoreOptions o ? o.getEdition() : null;
        return edition == null || edition.isBlank() ? Neo4jDataStoreOptions.COMMUNITY : edition.strip().toLowerCase(Locale.ROOT);
    }

    /** Empty options of the engine (what a store created without {@code options} receives). */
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
     * What the ENGINE can do in v1 replication (ADR 0120 §3, table) — the policy can only restrict it:
     * <ul>
     *   <li>Qdrant: Raft peers, 7 at most; copies = the collections' {@code replication_factor};</li>
     *   <li>OpenSearch: 1, or 3 nodes and more (2 refused: no master quorum), copies through
     *       {@code auto_expand_replicas};</li>
     *   <li>Neo4j Community: one replica, no copies; Enterprise: 1 or 3 to 7 servers, copies = primaries;</li>
     *   <li>Milvus: standalone in v1, one replica.</li>
     * </ul>
     * {@code scale_down} (lot 9): Qdrant (shards moved then peer removed), OpenSearch (allocation then voting
     * exclusion) and Neo4j Enterprise ({@code DEALLOCATE} then {@code DROP SERVER}) know how to remove a member;
     * the policy
     * read only says it is true if the {@code graal.datastore.scale-down.enabled} runtime flag is true too.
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
                // Raft: a single group, every node carries the whole log. No copies to choose (each replica is a
                // copy); 2 refused (no quorum). No scale-down: the composition of the group is set at the
                // first startup (see EcphoriaEngine).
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

    /** The capability of an engine across all editions (Neo4j: that of Enterprise), to bound a policy. */
    public static DataStoreEnginePolicy.Capability capability(String engine) {
        return capability(engine, null);
    }

    /**
     * The DEFAULT policy (decision D4, seeded by the changelog {@code job-updates-2026-11-14-datastores}, and
     * fallback if
     * the row is missing): Qdrant 1..5 (default 1), copies ≤ 3; OpenSearch 1..5 (2 refused by the capability);
     * Neo4j 1..1
     * Community only (Enterprise: tenant row, license attested); Milvus 1..1.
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
