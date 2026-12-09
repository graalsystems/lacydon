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
public class Endpoint implements Serializable, Persistable<String> {
    /**
     * A incremental unique identifier.
     */
    @Id
    private String id;

    /**
     * The serving job name.
     */
    private String name;
    /**
     * The serving job type.
     */
    private String type;
    /**
     * The serving job version.
     */
    private String version;
    /**
     * A description.
     */
    private String description;
    /**
     * The serving job owner.
     */
    private String owner;
    /**
     * The library.
     */
    private Library library;
    /**
     * The Uri.
     */
    private Uri uri;
    /**
     * The public url.
     */
    private String publicUrl;
    /**
     * The serving job status.
     */
    private String status;

    private String infrastructureId;
    private String deviceId;

    private String instanceType;

    /** F7.4 (ADR 0063) : le modèle servi, identifiant du registre ({@code <projet>.<nom>}). */
    private String modelId;
    /** La version servie (numéro MLflow). */
    private String modelVersion;
    /** Répliques voulues ; 0 = arrêté. Absent à la création : 1. */
    private Integer replicas;

    /**
     * Represent the instant of the creation of this serving job.
     */
    private Instant created;
    /**
     * Represent the instant when the serving job has been updated.
     */
    private Instant updated;
    /**
     * A raw bucket containing all the specific properties of the serving job.
     */
    private Metadata metadata;

    private Map<String, String> labels = new HashMap<>();
    @Transient
    public boolean isNew() {
        return true;
    }

}
