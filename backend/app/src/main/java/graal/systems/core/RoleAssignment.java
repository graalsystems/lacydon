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
     * The instant the assignment stops granting; {@code null}: permanent (ADR 0134).
     */
    private Instant expiresAt;
    /**
     * Set by the reads on a row past its date, {@code null} otherwise: the database decides, with its own clock.
     */
    private Boolean expired;
    /**
     * A raw bucket containing all the specific properties of the assignment.
     */
    private Metadata metadata;

    @Transient
    public boolean isNew() {
        return true;
    }
}
