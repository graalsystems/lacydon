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

import lombok.Data;
import org.springframework.data.annotation.Id;
import org.springframework.data.annotation.Transient;
import org.springframework.data.domain.Persistable;

import java.io.Serializable;
import java.math.BigDecimal;
import java.time.Instant;

@Data
public class NetworkRule implements Serializable, Persistable<String> {
    /**
     * A incremental unique identifier.
     */
    @Id
    private String id;
    /**
     * Represent the instant of the creation of this rule.
     */
    private Instant created;

    // egress, ingress
    private String type;

    private String description;

    // ex 164.79.76.189/32
    private String sourceCidr;

    // ex CIDR 164.79.76.189/32
    private String destinationCidr;

    private String protocol;

    private int sourcePort;
    private int targetPort;

    @Transient
    public boolean isNew() {
        return true;
    }

}
