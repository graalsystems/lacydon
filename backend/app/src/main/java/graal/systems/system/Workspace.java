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
public class Workspace implements Serializable, Persistable<String> {
    /**
     * A incremental unique identifier.
     */
    @Id
    private String id;

    /**
     * The workspace name.
     */
    private String name;
    /**
     * The workspace type.
     */
    private String type;
    /**
     * The workspace version.
     */
    private String version;
    /**
     * A description.
     */
    private String description;
    /**
     * The workspace status.
     */
    private String owner;
    /**
     * The public url.
     */
    private String publicUrl;
    /**
     * The workspace status.
     */
    private String status;

    private String infrastructureId;

    /**
     * The project the workspace is attached to, optional (debt 41, 2026-10-06). When attached, the workspace
     * can also be opened and modified by whoever can modify the project ({@code /project/edit}), and read
     * by whoever can read it.
     */
    private String projectId;

    private String instanceType;

    /**
     * Free-form labels (`Workspace.labels` in the contract). Until 2026-11-05, the contract declared them
     * without the entity or the table carrying them: they were lost without a word.
     */
    private Map<String, String> labels = new HashMap<>();

    /**
     * Represent the instant of the creation of this workspace.
     */
    private Instant created;
    /**
     * Represent the instant when the workspace has been updated.
     */
    private Instant updated;
    /**
     * A raw bucket containing all the specific properties of the workspace.
     */
    private Metadata metadata;

    @Transient
    public boolean isNew() {
        return true;
    }

}
