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
public class Stream implements Serializable, Persistable<String>  {

    /**
     * A incremental unique identifier.
     */
    @Id
    private String id;

    /**
     * The stream name.
     */
    private String name;
    /**
     * The stream version.
     */
    private String version;
    /**
     * The stream type: managed or external.
     */
    private String type;
    /**
     * A description.
     */
    private String description;
    /**
     * The stream status.
     */
    private String owner;
    /**
     * The public url.
     */
    private String publicUrl;
    /**
     * The stream status.
     */
    private String status;

    private StreamOptions options;

    private String infrastructureId;

    private String identityId;
    private String username;
    private String password;

    /**
     * Represent the instant of the creation of this stream.
     */
    private Instant created;
    /**
     * Represent the instant when the stream has been updated.
     */
    private Instant updated;
    /**
     * A raw bucket containing all the specific properties of the stream.
     */
    private Metadata metadata;

    private Map<String, String> labels = new HashMap<>();

    /** La connexion que graal a créée pour ce flux GÉRÉ dans son projet (ADR 0108). Lecture seule, jamais écrite. */
    @Transient
    private String connectionId;

    @Transient
    public boolean isNew() {
        return true;
    }

}
