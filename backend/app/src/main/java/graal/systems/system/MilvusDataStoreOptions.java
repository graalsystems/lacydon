package graal.systems.system;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

/** Milvus standalone (ADR 0120, lot 8): no option yet; the engine answers 501 {@code datastore.milvus}. */
public class MilvusDataStoreOptions extends DataStoreOptions {
    @Override
    public String engine() {
        return "milvus";
    }
}
