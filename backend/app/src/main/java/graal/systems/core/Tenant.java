package graal.systems.core;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import lombok.Data;

import java.io.Serializable;
import java.time.Instant;

@Data
public class Tenant implements Serializable {
    /**
     * A incremental unique identifier.
     */
    private String id;
    /**
     * The tenant name.
     */
    private String name;
    /**
     * The tenant name.
     */
    private String type;
    /**
     * The realm name.
     */
    private String realm;
    /**
     * The tenant email.
     */
    private String email;
    /**
     * A description.
     */
    private String description;
    /**
     * A sku.
     */
    private String sku;
    /**
     * Represent the instant of the creation of this tenant.
     */
    private Instant created;
    /**
     * Represent the instant when the tenant has been updated.
     */
    private Instant updated;
    /**
     * A raw bucket containing all the specific properties of the tenant.
     */
    private Metadata metadata;

    /**
     * {@code from}, or the creation of this organization when that is later. Some logs outlive their organization: one
     * created later under the same id starts at its own creation. Nothing is bounded when that date is unknown.
     */
    public Instant sinceItsCreation(Instant from) {
        return this.created == null || (from != null && from.isAfter(this.created)) ? from : this.created;
    }
}
