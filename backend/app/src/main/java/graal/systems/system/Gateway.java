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
import lombok.Data;
import org.springframework.data.annotation.Id;
import org.springframework.data.annotation.Transient;
import org.springframework.data.domain.Persistable;

import java.io.Serializable;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;

@Data
public class Gateway implements Serializable, Persistable<String> {
    /**
     * A incremental unique identifier.
     */
    @Id
    private String id;
    /**
     * The name.
     */
    private String name;
    /**
     * A description.
     */
    private String description;

    private String owner;
    /**
     * Represent the instant of the creation of this gateway.
     */
    private Instant created;
    /**
     * Represent the instant when the gateway has been updated.
     */
    private Instant updated;

    // openvpn, wireguard
    private String type;

    private String configuration;

    private Map<String, String> labels = new HashMap<>();
    /**
     * A raw bucket containing all the specific properties of the gateway.
     */
    private Metadata metadata;

    @Transient
    public boolean isNew() {
        return true;
    }

}
