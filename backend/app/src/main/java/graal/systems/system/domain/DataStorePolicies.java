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
import graal.systems.system.DataStore;
import graal.systems.system.DataStoreEnginePolicy;
import graal.systems.system.DataStoreReplication;
import graal.systems.system.StandardErrorCodes;
import graal.systems.system.DataStoreEngines;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Les règles de la réplication bornée par la plateforme (ADR 0120 §3), sans état : résolution de la politique effective
 * (ligne du locataire, sinon défaut, sinon celui du code), validation d'une politique écrite par l'administrateur, et
 * validation de la demande d'un utilisateur — {@code min ≤ replicas ≤ min(max, capacité du moteur)},
 * {@code copies ≤ replicas}, édition admise. Tout refus : 400 {@code DATASTORE_INVALID} qui NOMME le champ.
 */
public final class DataStorePolicies {

    private DataStorePolicies() {
    }

    static InternalException invalid(String message) {
        return StandardErrorCodes.DATASTORE_INVALID.wrapAsException(message);
    }

    /**
     * La politique effective de {@code engine} pour {@code tenantId}, parmi {@code rows} (défaut et locataire) : la ligne
     * du locataire, sinon celle de défaut, sinon {@link DataStoreEngines#defaultPolicy}. {@code scope} dit laquelle.
     */
    public static DataStoreEnginePolicy effective(String engine, String tenantId, List<DataStoreEnginePolicy> rows) {
        DataStoreEnginePolicy own = null;
        DataStoreEnginePolicy fallback = null;
        for (DataStoreEnginePolicy row : rows) {
            if (!engine.equals(row.getEngine())) {
                continue;
            }
            if (row.getTenantId() == null) {
                fallback = row;
            } else if (row.getTenantId().equals(tenantId)) {
                own = row;
            }
        }
        DataStoreEnginePolicy chosen = own != null ? own : fallback != null ? fallback : DataStoreEngines.defaultPolicy(engine);
        chosen.setScope(own != null ? "tenant" : "default");
        chosen.setFamily(DataStoreEngines.family(engine));
        chosen.setCapability(DataStoreEngines.capability(engine));
        return chosen;
    }

    /** Toutes les politiques effectives, dans l'ordre de {@link DataStoreEngines#ENGINES}. */
    public static List<DataStoreEnginePolicy> effective(String tenantId, List<DataStoreEnginePolicy> rows) {
        return DataStoreEngines.ENGINES.stream().map(e -> effective(e, tenantId, rows)).toList();
    }

    /**
     * Une politique écrite par l'administrateur de la plateforme, normalisée : champs absents = ceux du défaut du code ;
     * {@code 1 ≤ min_replicas ≤ default_replicas ≤ max_replicas ≤ capacité}, {@code default_replicas} admis par le moteur,
     * {@code 1 ≤ max_copies ≤ min(max_replicas, capacité)}, {@code editions} parmi celles du moteur.
     */
    public static DataStoreEnginePolicy validatePolicy(String engine, DataStoreEnginePolicy body) {
        DataStoreEnginePolicy defaults = DataStoreEngines.defaultPolicy(engine);
        DataStoreEnginePolicy.Capability capability = DataStoreEngines.capability(engine);
        DataStoreEnginePolicy p = new DataStoreEnginePolicy();
        p.setEngine(engine);
        p.setEnabled(body.getEnabled() == null || body.getEnabled());
        p.setMinReplicas(body.getMinReplicas() == null ? defaults.getMinReplicas() : body.getMinReplicas());
        p.setMaxReplicas(body.getMaxReplicas() == null ? Math.max(p.getMinReplicas(), defaults.getMaxReplicas()) : body.getMaxReplicas());
        p.setDefaultReplicas(body.getDefaultReplicas() == null ? p.getMinReplicas() : body.getDefaultReplicas());
        p.setMaxCopies(body.getMaxCopies() == null ? Math.min(defaults.getMaxCopies(), p.getMaxReplicas()) : body.getMaxCopies());
        if (p.getMinReplicas() < 1) {
            throw invalid("min_replicas must be at least 1");
        }
        if (p.getMaxReplicas() > capability.getMaxReplicas()) {
            throw invalid("max_replicas must be at most " + capability.getMaxReplicas() + " (what " + engine + " supports)");
        }
        if (p.getMaxReplicas() < p.getMinReplicas()) {
            throw invalid("max_replicas must be at least min_replicas (" + p.getMinReplicas() + ")");
        }
        if (p.getDefaultReplicas() < p.getMinReplicas() || p.getDefaultReplicas() > p.getMaxReplicas()) {
            throw invalid("default_replicas must be between min_replicas and max_replicas (" + p.getMinReplicas() + ".." + p.getMaxReplicas() + ")");
        }
        if (capability.getForbiddenReplicas().contains(p.getDefaultReplicas())) {
            throw invalid("default_replicas can not be " + p.getDefaultReplicas() + " for " + engine + " (no quorum)");
        }
        int copiesCeiling = Math.min(p.getMaxReplicas(), capability.getMaxCopies());
        if (p.getMaxCopies() < 1 || p.getMaxCopies() > copiesCeiling) {
            throw invalid("max_copies must be between 1 and " + copiesCeiling);
        }
        List<String> known = DataStoreEngines.editions(engine);
        List<String> editions = new ArrayList<>();
        for (String edition : body.getEditions() == null ? List.<String>of() : body.getEditions()) {
            String e = edition == null ? "" : edition.strip().toLowerCase(Locale.ROOT);
            if (!known.contains(e)) {
                throw invalid("editions: " + (known.isEmpty() ? engine + " has no edition" : "must be among " + known));
            }
            if (!editions.contains(e)) {
                editions.add(e);
            }
        }
        if (editions.isEmpty() && !known.isEmpty()) {
            editions.addAll(defaults.getEditions());
        }
        p.setEditions(editions);
        return p;
    }

    /**
     * La demande d'un utilisateur, dans les bornes de {@code policy} : complète {@code replication} (défauts de la
     * politique, 1 copie) et refuse ce qui sort des bornes, en nommant le champ.
     */
    public static void validateRequest(DataStore dataStore, DataStoreEnginePolicy policy, String edition) {
        String engine = dataStore.getEngine();
        List<String> known = DataStoreEngines.editions(engine);
        if (!known.isEmpty()) {
            if (!known.contains(edition)) {
                throw invalid("options.edition must be among " + known);
            }
            if (policy.getEditions() == null || !policy.getEditions().contains(edition)) {
                throw invalid("options.edition " + edition + " is not allowed by the platform for " + engine
                        + " (allowed: " + (policy.getEditions() == null ? List.of() : policy.getEditions()) + ")");
            }
        }
        // L'édition (Neo4j) décide de la capacité : Community n'a qu'une réplique, Enterprise jusqu'à 7 serveurs.
        DataStoreEnginePolicy.Capability capability = DataStoreEngines.capability(engine, edition);
        DataStoreReplication replication = dataStore.getReplication() == null ? new DataStoreReplication() : dataStore.getReplication();
        int replicas = replication.getReplicas() == null ? policy.getDefaultReplicas() : replication.getReplicas();
        int copies = replication.getCopies() == null ? 1 : replication.getCopies();
        int max = Math.min(policy.getMaxReplicas(), capability.getMaxReplicas());
        if (replicas < policy.getMinReplicas() || replicas > max) {
            throw invalid("replication.replicas must be between " + policy.getMinReplicas() + " and " + max + " for " + engine
                    + (edition == null ? "" : " " + edition));
        }
        if (capability.getForbiddenReplicas().contains(replicas)) {
            throw invalid("replication.replicas can not be " + replicas + " for " + engine + " (no quorum)");
        }
        if (copies < 1) {
            throw invalid("replication.copies must be at least 1");
        }
        if (!capability.isCopies() && copies > 1) {
            throw invalid("replication.copies must be 1: " + engine + (edition == null ? "" : " " + edition) + " does not replicate data");
        }
        if (copies > replicas) {
            throw invalid("replication.copies must be at most replication.replicas (" + replicas + ")");
        }
        // Neo4j Enterprise (lot 7) : copies = primaires de la base par défaut, Raft — 2 primaires ne tolèrent aucune perte.
        if (DataStoreEngines.NEO4J.equals(engine) && graal.systems.system.Neo4jDataStoreOptions.ENTERPRISE.equals(edition) && copies == 2) {
            throw invalid("replication.copies must be 1 or 3 for neo4j enterprise (primaries: 2 tolerate no loss)");
        }
        int maxCopies = Math.min(policy.getMaxCopies(), capability.getMaxCopies());
        if (copies > maxCopies) {
            throw invalid("replication.copies must be at most " + maxCopies + " for " + engine);
        }
        replication.setReplicas(replicas);
        replication.setCopies(copies);
        dataStore.setReplication(replication);
    }

    /** Les politiques par moteur, indexées. */
    static Map<String, DataStoreEnginePolicy> byEngine(List<DataStoreEnginePolicy> policies) {
        return policies.stream().collect(Collectors.toMap(DataStoreEnginePolicy::getEngine, Function.identity(), (a, b) -> a));
    }
}
