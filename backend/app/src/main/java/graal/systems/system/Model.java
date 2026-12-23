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

/**
 * An instance of a model.
 */
@Data
public class Model implements Serializable, Persistable<String> {
    /**
     * A incremental unique identifier.
     */
    @Id
    private String id;
    /**
     * The model name.
     */
    private String name;
    /**
     * A description.
     */
    private String description;
    /**
     * Represent the instant of the creation of this model.
     */
    private Instant created;
    /**
     * Represent the instant when the model has been updated.
     */
    private Instant updated;
    /**
     * A raw bucket containing all the specific properties of the model.
     */
    private Metadata metadata;

    private Map<String, String> labels = new HashMap<>();
    /**
     * The owner project (mandatory at creation, immutable): the model is the MLflow registered model
     * {@code <tenant>.<project>.<name>}, its graal identifier is {@code <project>.<name>}
     * (ADR 0042).
     */
    private String projectId;

    @Transient
    public boolean isNew() {
        return true;
    }
}
