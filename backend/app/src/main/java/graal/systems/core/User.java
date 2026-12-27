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
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;
import org.springframework.data.annotation.Id;
import org.springframework.data.annotation.Transient;
import org.springframework.data.domain.Persistable;

import java.io.Serializable;
import java.time.Instant;

/**
 * An instance of a user.
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class User implements Serializable, Persistable<String> {
    /**
     * A incremental unique identifier.
     */
    @Id
    private String id;
    /**
     * The origin
     */
    private String origin;
    /**
     * A user name
     */
    private String username;
    /**
     * A password
     */
    @lombok.ToString.Exclude
    private String password;
    /**
     * the idp user id
     */
    private String remoteUserId;
    /**
     * The tenant firstname.
     */
    private String firstname;
    /**
     * The tenant lastname.
     */
    private String lastname;
    /**
     * The tenant email.
     */
    private String email;
    /**
     * Free description, declared by the contract (stored since 2026-11-01). Omitted when empty
     * (NON_EMPTY, ADR 0014): responses of users without description do not change.
     */
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private String description;
    /**
     * Represent the instant of the creation of this user.
     */
    private Instant created;
    /**
     * Represent the instant when the user has been updated.
     */
    private Instant updated;
    /**
     * A raw bucket containing all the specific properties of the user.
     */
    private Metadata metadata;

    private boolean locked;

    @Transient
    public boolean isNew() {
        return true;
    }
}
