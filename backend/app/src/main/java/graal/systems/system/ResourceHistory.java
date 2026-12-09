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
import java.time.Instant;

@Data
public class ResourceHistory implements Serializable, Persistable<String> {
    /**
     * A incremental unique identifier.
     */
    @Id
    private String id;
    /**
     * The type of the resource.
     */
    private String resourceType;
    /**
     * The id of the resource.
     */
    private String resourceId;
    /**
     * Represent the instant of the creation of this history.
     */
    private Instant created;

    @Transient
    public boolean isNew() {
        return true;
    }
}
