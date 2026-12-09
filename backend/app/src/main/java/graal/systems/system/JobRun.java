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
import java.util.List;

/**
 * An instance of a run.
 */
@Data
public class JobRun implements Serializable, Persistable<String> {
    /**
     * A incremental unique identifier.
     */
    @Id
    private String id;

    private String jobId;

    private String projectId;

    private String infrastructureId;

    private String deviceId;
    /**
     * The run name.
     */
    private String name;
    /**
     * A description.
     */
    private String description;

    private String owner;
//
    private boolean isContinuous;
    /**
     * Represent the instant of the creation of this run: variables resolution, check configuration, prepare token and secret
     */
    private Instant created;
    /**
     * Represent the instant when the run has been updated.
     */
    private Instant updated;
    /**
     * Le moment où le run a EFFECTIVEMENT démarré (événement {@code started} : conteneur principal lancé,
     * requête SQL partie, run du device en marche), colonne {@code s_system.run.started_at} (2026-10-26).
     * C'est le début de la durée FACTURÉE : la file d'attente, le tirage de l'image et le Pending n'en
     * font pas partie. Nul tant que le run n'a pas démarré. Écrit par le seul {@code EventManager} ; hors
     * du JSON de l'API ({@code @JsonIgnore}) : ni lu ni modifiable par un PATCH du run.
     */
    @com.fasterxml.jackson.annotation.JsonIgnore
    private Instant startedAt;
    /**
     * The current status of the run.
     * Can not be null.
     */
    private String status;
    /**
     * A raw bucket containing all the specific properties of the run.
     */
    private Metadata metadata;

    private List<String> parameters;

    /**
     * Le type d'instance choisi AU LANCEMENT (lot L05, F4.2) : facultatif, il remplace celui du job
     * et ceux de ses membres pour CE run (limites du pod, quotas, usage). Écrit avec le run, jamais
     * modifié ensuite.
     */
    private String instanceType;

    /**
     * La référence EXTERNE posée au lancement par l'appelant (identifiant de sa demande, d'un élément de travail…) :
     * libre, bornée à {@link ExternalRefs#MAX_LENGTH} caractères, jamais interprétée ni modifiée ensuite (colonne
     * {@code s_system.run.external_ref}, aucun UPDATE ne l'écrit). Rendue avec le run, filtrable, et écrite dans la
     * ligne d'audit de la création. {@code NON_EMPTY} : absente du JSON d'un run qui n'en porte pas (ADR 0014).
     */
    private String externalRef;

    /**
     * La livraison de la commande au device (ADR 0085, lot E4) : présente SEULEMENT pour un run sur un
     * device en mode {@code agent}, lue dans {@code s_system.device_message}. Jamais écrite par l'API.
     */
    @Transient
    private RunDelivery delivery;

    @Transient
    public boolean isNew() {
        return true;
    }
}
