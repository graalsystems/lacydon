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
import org.springframework.data.annotation.Id;
import org.springframework.data.annotation.Transient;
import org.springframework.data.domain.Persistable;

import java.io.Serializable;
import java.time.Instant;

/**
 * An instance of an assignment.
 */
@Data
public class RoleAssignment implements Serializable, Persistable<String> {
    /**
     * A incremental unique identifier.
     */
    @Id
    private String id;

    private String resourceId;

    private String resourceType;
    /**
     * user or identity
     */
    private String principalType;

    private String principalId;

    private String roleId;

    private Instant created;
    /**
     * Represent the instant when the assignment has been updated.
     */
    private Instant updated;
    /**
     * A raw bucket containing all the specific properties of the assignment.
     */
    private Metadata metadata;

    @Transient
    public boolean isNew() {
        return true;
    }
}
