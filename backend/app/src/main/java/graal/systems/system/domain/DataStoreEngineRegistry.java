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
 * The IMPLEMENTED managed data store engines (one {@link DataStoreEngine} bean each, ADR 0120 §2). A known
 * engine ({@link DataStoreEngines#ENGINES}) without a bean, or whose bean says it is unavailable (image
 * absent or outside Harbor), answers 501 {@code datastore.<engine>}.
 */
@Component
public class DataStoreEngineRegistry {

    /** The reason for a known engine whose StatefulSet graal cannot yet render. */
    public static final String NOT_IMPLEMENTED = "engine not implemented yet";

    private final Map<String, DataStoreEngine> engines = new LinkedHashMap<>();

    @org.springframework.beans.factory.annotation.Autowired
    public DataStoreEngineRegistry(ObjectProvider<DataStoreEngine> engines) {
        engines.orderedStream().forEach(this::register);
    }

    /**
     * An engine whose module is switched off by its flag arrives as a 501 stub ({@code DisabledModulePorts}):
     * its {@code id()} throws, it is not registered — the engine then answers 501 like an engine without
     * implementation.
     */
    private void register(DataStoreEngine engine) {
        try {
            this.engines.put(engine.id(), engine);
        } catch (RuntimeException e) {
            // stub of a switched-off module: nothing to register
        }
    }

    /** For tests: the given engines. */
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

    /** The reason for the 501 of a known engine, or {@code null} if it serves. */
    public String unavailable(String engine) {
        DataStoreEngine e = engine == null ? null : this.engines.get(engine);
        if (e == null) {
            return NOT_IMPLEMENTED;
        }
        return e.unavailable();
    }

    /** The engine if it serves; otherwise 501 {@code datastore.<engine>}. */
    public DataStoreEngine require(String engine) {
        DataStoreEngine e = engine == null ? null : this.engines.get(engine);
        if (e == null || e.unavailable() != null) {
            throw new FeatureDisabledException("datastore." + engine);
        }
        return e;
    }
}
