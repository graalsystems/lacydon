package graal.systems.system;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import lombok.Getter;
import lombok.Setter;

/**
 * Qdrant (ADR 0120, lot 3). Qdrant has NO global replication factor: {@code replication_factor} is set by
 * the server to {@code replication.copies} (read-only) and it is the value that the low-code and the console pass at
 * the creation of a collection ({@code PUT /collections/{name}}).
 */
@Getter
@Setter
public class QdrantDataStoreOptions extends DataStoreOptions {
    private Integer replicationFactor;

    @Override
    public String engine() {
        return "qdrant";
    }
}
