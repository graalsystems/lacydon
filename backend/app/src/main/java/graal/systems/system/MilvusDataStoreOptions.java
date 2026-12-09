package graal.systems.system;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

/** Milvus standalone (ADR 0120, lot 8) : pas encore d'option ; le moteur répond 501 {@code datastore.milvus}. */
public class MilvusDataStoreOptions extends DataStoreOptions {
    @Override
    public String engine() {
        return "milvus";
    }
}
