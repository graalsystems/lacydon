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
 * An instance of a version.
 */
@Data
public class RuntimeVersion implements Serializable, Persistable<String> {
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
     * The version technical name.
     */
    private String technicalName;
    /**
     * A description.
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

    private boolean enabled;

    /**
     * The declared dependencies of the version (ADR 0097): written with the version, read back by
     * {@code GET …/dependencies}. Pinned ({@code ==}) pip packages only.
     */
    private java.util.List<Dependency> dependencies;
    /**
     * The built image, PINNED by digest ({@code <repository>@sha256:…}): set by the platform at the end
     * of a successful build, never by the caller. A job uses it through {@code options.docker_image}.
     */
    private String image;
    /** The build run that produced {@link #image}. */
    private String buildId;

    @Transient
    public boolean isNew() {
        return true;
    }
}
