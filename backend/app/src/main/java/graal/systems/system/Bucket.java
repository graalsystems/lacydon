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
public class Bucket implements Serializable, Persistable<String> {

    /**
     * A incremental unique identifier.
     */
    @Id
    private String id;

    private String name;
    private String description;
    private String owner;
    private String scope;

    private Uri uri;

    private boolean locked;
    /**
     * Represent the instant of the creation of this bucket
     */
    private Instant created;
    /**
     * Represent the instant when the run has been updated.
     */
    private Instant updated;

    private Map<String, String> labels = new HashMap<>();
    /**
     * A raw bucket containing all the specific properties of the bucket.
     */
    private Metadata metadata;

    /** La connexion que graal a créée pour ce bucket GÉRÉ dans son projet (ADR 0108). Lecture seule, jamais écrite. */
    @Transient
    private String connectionId;

    @Transient
    public boolean isNew() {
        return true;
    }

}
