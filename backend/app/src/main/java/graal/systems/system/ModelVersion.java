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

/**
 * An instance of a version.
 */
@Data
public class ModelVersion implements Serializable, Persistable<String> {
    /**
     * A incremental unique identifier.
     */
    @Id
    private String id;
    /**
     * The version name.
     */
    private String name;
    /**
     * The version description.
     */
    private String description;
    /**
     * Represent the instant of the creation of this version.
     */
    private Instant created;
    /**
     * Represent the instant when the version has been updated.
     */
    private Instant updated;
    /**
     * A raw bucket containing all the specific properties of the version.
     */
    private Metadata metadata;
    /** The model of the version ({@code <project>.<name>}). */
    private String modelId;
    /** The owner project of the model. */
    private String projectId;
    /** The source, of the project only: {@code runs:/}, {@code mlflow-artifacts:/<experiment>/}, {@code models:/}. */
    private String source;
    /** The source experiment run (MLflow run), if there is one. */
    private String runId;
    /** The experiment of this run. */
    private String experimentId;
    /** The stage ({@code current_stage} of MLflow): None, Staging, Production, Archived. */
    private String stage;
    /** The registration state ({@code READY}…). */
    private String status;
    /** The aliases of the model that designate this version. */
    private java.util.List<String> aliases = new java.util.ArrayList<>();

    @Transient
    public boolean isNew() {
        return true;
    }
}
