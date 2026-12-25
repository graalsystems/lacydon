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

import com.fasterxml.jackson.annotation.JsonInclude;
import lombok.Data;
import org.springframework.data.annotation.Id;
import org.springframework.data.annotation.Transient;
import org.springframework.data.domain.Persistable;

import java.io.Serializable;
import java.time.Instant;
import java.util.List;

/**
 * An instance of a role.
 */
@Data
public class Role implements Serializable, Persistable<String> {
    /**
     * A incremental unique identifier.
     */
    @Id
    private String id;
    /**
     * The name;
     */
    private String name;
    /**
     * A description
     */
    private String description;
    /**
     * The type (internal, custom)
     */
    private String type;
    /**
     * The permissions of a custom role, set at creation; read back through {@code /roles/{id}/permissions}.
     */
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private List<String> permissions;
    /**
     * Represent the instant of the creation of this role.
     */
    private Instant created;
    /**
     * Represent the instant when the role has been updated.
     */
    private Instant updated;
    /**
     * A raw bucket containing all the specific properties of the role.
     */
    private Metadata metadata;

    @Transient
    public boolean isNew() {
        return true;
    }
}
