package graal.systems.system;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

/** OpenSearch (ADR 0120, lot 6): no option yet; the engine answers 501 {@code datastore.opensearch}. */
public class OpenSearchDataStoreOptions extends DataStoreOptions {
    @Override
    public String engine() {
        return "opensearch";
    }
}
