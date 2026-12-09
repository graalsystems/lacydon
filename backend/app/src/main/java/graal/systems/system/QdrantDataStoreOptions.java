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
 * Qdrant (ADR 0120, lot 3). Qdrant n'a PAS de facteur de réplication global : {@code replication_factor} est posé par
 * le serveur à {@code replication.copies} (lecture seule) et c'est la valeur que le low-code et la console passent à
 * la création d'une collection ({@code PUT /collections/{name}}).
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
