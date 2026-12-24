package graal.systems.system;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import java.io.Serializable;

/**
 * The engine-specific options of a managed store (ADR 0120), discriminated by {@code engine} (like the {@code
 * type} of
 * a warehouse's options). Absent at creation: the engine's defaults.
 */
public abstract class DataStoreOptions implements Serializable {

    /** The engine that these options describe; must be that of the store. */
    public abstract String engine();
}
