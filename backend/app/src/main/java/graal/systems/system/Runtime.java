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
     * Le locataire PROPRIÉTAIRE d'un runtime construit par lui (ADR 0097, 2026-10-27) ; {@code null} pour un
     * runtime du CATALOGUE de la plateforme, vu par tous. Jamais lu dans un corps de requête : posé par
     * {@code RuntimeManager} d'après le locataire de l'appel.
     */
    private String tenantId;
    /**
     * Le projet où tournent (et sont comptés) les constructions d'un runtime du locataire : le Job de
     * construction y vit, ses runs sont les {@code builds}.
     */
    private String projectId;
    /**
     * L'image de BASE de la plateforme d'un runtime du locataire : un nom logique de la table des runtimes
     * ({@code graal.runtime.images.<nom>}, p. ex. {@code python}), jamais une référence d'image libre.
     */
    private String base;

    /** {@code platform} (catalogue, administrateur de la plateforme) ou {@code tenant} (construit par le locataire). */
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
