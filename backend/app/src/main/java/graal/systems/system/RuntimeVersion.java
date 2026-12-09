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
     * Les dépendances déclarées de la version (ADR 0097) : écrites avec la version, relues par
     * {@code GET …/dependencies}. Paquets pip épinglés ({@code ==}) seulement.
     */
    private java.util.List<Dependency> dependencies;
    /**
     * L'image construite, ÉPINGLÉE par digest ({@code <dépôt>@sha256:…}) : posée par la plateforme à la fin
     * d'une construction réussie, jamais par l'appelant. Un job s'en sert par {@code options.docker_image}.
     */
    private String image;
    /** Le run de construction qui a produit {@link #image}. */
    private String buildId;

    @Transient
    public boolean isNew() {
        return true;
    }
}
