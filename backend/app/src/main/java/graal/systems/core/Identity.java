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
public class Identity implements Serializable {
    /**
     * The identity id.
     */
    private String id;
    /**
     * The tenant id.
     */
    private String tenantId;
    /**
     * The identity type.
     */
    private String type;
    /**
     * The identity name.
     */
    private String name;
    /**
     * the idp identity id
     */
    private String remoteIdentityId;
    /**
     * the secret
     */
    private String secret;
    /**
     * A description.
     */
    private String description;
    /**
     * Represent the instant of the creation of this identity.
     */
    private Instant created;
    /**
     * Represent the instant when the identity has been updated.
     */
    private Instant updated;
    /**
     * A raw bucket containing all the specific properties of the identity.
     */
    private Metadata metadata;

    private boolean locked;

}
