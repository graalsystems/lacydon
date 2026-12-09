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
public class Experiment implements Serializable, Persistable<String> {
    /**
     * A incremental unique identifier.
     */
    @Id
    private String id;

    /**
     * The Experiment name.
     */
    private String name;
    /**
     * The ProjectId.
     */
    private String projectId;
    /**
     * A description.
     */
    private String description;
    /**
     * The Experiment owner.
     */
    private String owner;
    /**
     * Represent the instant of the creation of this Experiment.
     */
    private Instant created;
    /**
     * Represent the instant when the Experiment has been updated.
     */
    private Instant updated;
    /**
     * A raw bucket containing all the specific properties of the Experiment.
     */
    private Metadata metadata;

    private Map<String, String> labels = new HashMap<>();
    @Transient
    public boolean isNew() {
        return true;
    }
}
