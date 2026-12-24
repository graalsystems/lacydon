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
 * Neo4j (ADR 0120, lot 7): {@code edition} = {@code community} (default, one replica) or {@code enterprise} (BYOL:
 * 501 {@code datastore.neo4j-enterprise} without an attested license for the tenant).
 */
@Getter
@Setter
public class Neo4jDataStoreOptions extends DataStoreOptions {
    public static final String COMMUNITY = "community";
    public static final String ENTERPRISE = "enterprise";

    private String edition;

    @Override
    public String engine() {
        return "neo4j";
    }
}
