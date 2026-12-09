package graal.systems.system.domain;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.system.adapter.DataStoreEngine;
import graal.systems.core.FeatureDisabledException;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Les moteurs de magasins gérés IMPLÉMENTÉS (un bean {@link DataStoreEngine} chacun, ADR 0120 §2). Un moteur connu
 * ({@link DataStoreEngines#ENGINES}) sans bean, ou dont le bean se dit indisponible (image absente ou hors Harbor),
 * répond 501 {@code datastore.<engine>}.
 */
@Component
public class DataStoreEngineRegistry {

    /** Le motif d'un moteur connu dont graal ne sait pas encore rendre le StatefulSet. */
    public static final String NOT_IMPLEMENTED = "engine not implemented yet";

    private final Map<String, DataStoreEngine> engines = new LinkedHashMap<>();

    @org.springframework.beans.factory.annotation.Autowired
    public DataStoreEngineRegistry(ObjectProvider<DataStoreEngine> engines) {
        engines.orderedStream().forEach(this::register);
    }

    /**
     * Un moteur dont le module est coupé par son drapeau arrive en bouchon 501 ({@code DisabledModulePorts}) : son
     * {@code id()} lève, il n'est pas enregistré — le moteur répond alors 501 comme un moteur sans implémentation.
     */
    private void register(DataStoreEngine engine) {
        try {
            this.engines.put(engine.id(), engine);
        } catch (RuntimeException e) {
            // bouchon d'un module coupé : rien à enregistrer
        }
    }

    /** Pour les tests : les moteurs donnés. */
    public static DataStoreEngineRegistry of(List<DataStoreEngine> engines) {
        DataStoreEngineRegistry registry = new DataStoreEngineRegistry(null, true);
        engines.forEach(registry::register);
        return registry;
    }

    private DataStoreEngineRegistry(Object unused, boolean empty) {
    }

    public Optional<DataStoreEngine> find(String engine) {
        return Optional.ofNullable(engine == null ? null : this.engines.get(engine));
    }

    /** Le motif du 501 d'un moteur connu, ou {@code null} s'il sert. */
    public String unavailable(String engine) {
        DataStoreEngine e = engine == null ? null : this.engines.get(engine);
        if (e == null) {
            return NOT_IMPLEMENTED;
        }
        return e.unavailable();
    }

    /** Le moteur s'il sert ; sinon 501 {@code datastore.<engine>}. */
    public DataStoreEngine require(String engine) {
        DataStoreEngine e = engine == null ? null : this.engines.get(engine);
        if (e == null || e.unavailable() != null) {
            throw new FeatureDisabledException("datastore." + engine);
        }
        return e;
    }
}
