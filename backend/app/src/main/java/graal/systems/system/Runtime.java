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
 * An instance of a runtime.
 */
@Data
public class Runtime implements Serializable, Persistable<String> {
    /**
     * A incremental unique identifier.
     */
    @Id
    private String id;
    /**
     * The external job used for the build.
     */
    private String jobId;
    /**
     * The runtime name.
     */
    private String name;
    /**
     * The runtime technical name.
     */
    private String technicalName;
    /**
     * A description.
     */
    private String description;
    /**
     * Represent the instant of the creation of this runtime.
     */
    private Instant created;
    /**
     * Represent the instant when the runtime has been updated.
     */
    private Instant updated;
    /**
     * A raw bucket containing all the specific properties of the runtime.
     */
    private Metadata metadata;

    private String script;
    private String dockerfile;
    /**
     * Remote reference of a Docker image
     */
    private String reference;
    /**
     * Nullable: new, beta, preview...
     */
    private String status;
    /**
     * An iconify icon
     */
    private String icon;
    /**
     * The icon size;
     */
    private Integer iconSize;
    /**
     *
     */
    private boolean enabled;

    private Map<String, String> labels = new HashMap<>();

    /**
     * The OWNER tenant of a runtime it built (ADR 0097, 2026-10-27); {@code null} for a
     * runtime of the platform CATALOG, seen by everyone. Never read from a request body: set by
     * {@code RuntimeManager} from the tenant of the call.
     */
    private String tenantId;
    /**
     * The project where the builds of a tenant runtime run (and are counted): the build Job
     * lives there, its runs are the {@code builds}.
     */
    private String projectId;
    /**
     * The platform BASE image of a tenant runtime: a logical name from the runtimes table
     * ({@code graal.runtime.images.<name>}, e.g. {@code python}), never a free-form image reference.
     */
    private String base;

    /** {@code platform} (catalog, platform administrator) or {@code tenant} (built by the tenant). */
    public String getScope() {
        return this.tenantId == null ? SCOPE_PLATFORM : SCOPE_TENANT;
    }

    public static final String SCOPE_PLATFORM = "platform";
    public static final String SCOPE_TENANT = "tenant";

    @Transient
    public boolean isNew() {
        return true;
    }
}
