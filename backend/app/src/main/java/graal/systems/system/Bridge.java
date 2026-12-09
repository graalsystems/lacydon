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
public class Bridge implements Serializable, Persistable<String> {
    /**
     * A incremental unique identifier.
     */
    @Id
    private String id;
    /**
     * The bridge type.
     */
    private String type;
    /**
     * A description.
     */
    private String description;

    private String owner;
    /**
     * Represent the instant of the creation of this bridge.
     */
    private Instant created;
    /**
     * Represent the instant when the bridge has been updated.
     */
    private Instant updated;

    private Map<String, String> configuration = new HashMap<>();
    /**
     * A raw bucket containing all the specific properties of the bridge.
     */
    private Metadata metadata;

    private boolean locked;

    @Transient
    public boolean isNew() {
        return true;
    }

}
