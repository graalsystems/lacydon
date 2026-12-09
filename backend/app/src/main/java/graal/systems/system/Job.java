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
import java.util.List;
import java.util.Map;

@Data
public class Job implements Serializable, Persistable<String> {

    /**
     * A incremental unique identifier.
     */
    @Id
    private String id;

    private String projectId;

    private String bridgeId;
    /**
     * The job name.
     */
    private String name;
    /**
     * The scope: user or system.
     */
    private String scope;
    /**
     * A description.
     */
    private String description;

    private String owner;

    private boolean continuous;

    private Long timeoutSeconds = 3600L;

    private Integer maxRetries = 0;

    private String identityId;

    /**
     * Represent the instant of the creation of this job.
     */
    private Instant created;
    /**
     * Represent the instant when the job has been updated.
     */
    private Instant updated;

    private Options options;

    private List<Library> libraries;

    private List<String> secrets;

    private Schedule schedule = new RunOnceSchedule();
    /**
     * A raw bucket containing all the specific properties of the job.
     */
    private Metadata metadata;

    private List<String> parameters;

    private Map<String, String> labels = new HashMap<>();

    private Notifications notifications;

    /** Engagement de service (lot L5) : facultatif. */
    private Sla sla;

    @Transient
    public boolean isNew() {
        return true;
    }

}
