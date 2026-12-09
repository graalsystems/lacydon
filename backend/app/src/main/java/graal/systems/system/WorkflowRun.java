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
import java.util.List;

/**
 * An instance of a run.
 */
@Data
public class WorkflowRun implements Serializable, Persistable<String> {
    /**
     * A incremental unique identifier.
     */
    @Id
    private String id;

    private String workflowId;

    private String infrastructureId;

    private String deviceId;

    private String projectId;
    /**
     * The run name.
     */
    private String name;
    /**
     * A description.
     */
    private String description;

    private String owner;
    /**
     * Represent the instant of the creation of this run: variables resolution, check configuration, prepare token and secret
     */
    private Instant created;
    /**
     * Represent the instant when the run has been updated.
     */
    private Instant updated;
    /**
     * The current status of the run.
     * Can not be null.
     */
    private String status;
    /**
     * A raw bucket containing all the specific properties of the run.
     */
    private Metadata metadata;

    private List<String> parameters;

    @Transient
    public boolean isNew() {
        return true;
    }
}
