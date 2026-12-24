package graal.systems.system;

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
import graal.systems.core.Target;
import lombok.Data;

import java.io.Serializable;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

@Data
public class Infrastructure implements Serializable, WithTargetAndMetadata {
    /**
     * A incremental unique identifier.
     */
    private String id;
    /**
     * The infrastructure type, can be: Private, Azure, AWS, GCP, Hetzner...
     */
    private String type;
    /**
     * The infrastructure logical location, ex: Helsinki DC3, GRA1 DC3, Geneva CH-GVA-2...
     */
    private String location;
    /**
     * The infrastructure country location, ex: fr, ch...
     */
    private String country;
    /**
     * The infrastructure latitude
     */
    private BigDecimal latitude;
    /**
     * The infrastructure longitude
     */
    private BigDecimal longitude;
    /**
     * The infrastructure name.
     */
    private String name;
    /**
     * The infrastructure description.
     */
    private String description;

    private Map<String, String> labels = new HashMap<>();

    private Target target;
    /**
     * Represent the instant of the creation of this infrastructure.
     */
    private Instant created;
    /**
     * Represent the instant when the infrastructure has been updated.
     */
    private Instant updated;

    private List<String> allowedInstanceTypes;
    /**
     * A raw bucket containing all the specific properties of the infrastructure.
     */
    private Metadata metadata;

    private boolean locked;

    /**
     * Is the target's cluster trusted (2026-10-24, ADR 0025)? {@code false} as soon as a
     * NON-administrator of the platform has written the target (kubeconfig, namespace, context, mode): the
     * cluster is then controlled by a tenant member, and no secret of the platform or of the
     * tenant goes there (RGW keys, job identity, registry credentials, passwords). Set by
     * {@code InfrastructureManager} on every write, never read from a request body (read-only
     * mixin); {@code true} by default, like the column for earlier rows.
     */
    private boolean trusted = true;
}
