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
     * Le projet auquel l'espace est rattaché, facultatif (dette 41, 2026-10-06). Rattaché, l'espace
     * s'ouvre et se modifie aussi par qui peut modifier le projet ({@code /project/edit}), et se lit
     * par qui peut le lire.
     */
    private String projectId;

    private String instanceType;

    /**
     * Étiquettes libres (`Workspace.labels` du contrat). Jusqu'au 2026-11-05, le contrat les déclarait
     * sans que l'entité ni la table ne les portent : elles étaient perdues sans un mot.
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
