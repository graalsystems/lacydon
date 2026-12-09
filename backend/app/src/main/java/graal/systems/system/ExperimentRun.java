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
public class ExperimentRun implements Serializable, Persistable<String> {
    /**
     * A incremental unique identifier.
     */
    @Id
    private String id;
    /**
     * The ProjectId.
     */
    private String projectId;
    /**
     * The ExperimentId.
     */
    private String experimentId;
    /**
     * The Artifact Uri for the run.
     */
    private String artifactUri;
    /**
     * The Experiment run name.
     */
    private String name;
    /**
     * A description.
     */
    private String description;
    /**
     * Represent the instant of the creation of this Experiment Run.
     */
    private Instant start;
    private Instant end;
    /**
     * Represent the instant when the Experiment Run has been updated.
     */
    private Instant update;
    /**
     * The current status of the Experiment run.
     * Can not be null.
     */
    private String status;
    /**
     * A raw bucket containing all the specific properties of the Experiment.
     */
    private Metadata metadata;

    private Map<String, String> labels = new HashMap<>();
    /** Le job graal dont un run a créé ce run d'expérience (tag {@code graal.job_id} posé par le proxy MLflow, ADR 0042 §2). */
    private String jobId;
    /** Le run de ce job (tag {@code graal.job_run_id}). */
    private String jobRunId;
    @Transient
    public boolean isNew() {
        return true;
    }
}
