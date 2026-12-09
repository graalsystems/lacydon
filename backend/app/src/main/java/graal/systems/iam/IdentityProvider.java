package graal.systems.iam;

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

import graal.systems.core.Metadata;
import lombok.Data;

import java.io.Serializable;
import java.time.Instant;

@Data
public class IdentityProvider implements Serializable {
    /**
     * The identity provider id.
     */
    private String id;
    /**
     * The tenant id.
     */
    private String tenantId;
    /**
     * The identity provider type.
     */
    private String type;
    /**
     * The identity  providername.
     */
    private String name;
    /**
     * The client id.
     */
    private String clientId;
    /**
     * the client secret
     */
    private String clientSecret;
    /**
     * A description.
     */
    private String description;
    /**
     * Represent the instant of the creation of this identity provider.
     */
    private Instant created;
    /**
     * Represent the instant when the identity provider has been updated.
     */
    private Instant updated;
    /**
     * A raw bucket containing all the specific properties of the identity provider.
     */
    private Metadata metadata;

}
