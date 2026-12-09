package graal.systems.system;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import lombok.Data;

import java.io.Serializable;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/**
 * La politique d'un moteur de magasin géré (ADR 0120 §3, décision D4) : l'administrateur de la PLATEFORME borne chaque
 * moteur (activé, réplicas min / max / défaut, copies max, éditions admises), par défaut ({@code tenant_id} absent) ou
 * pour un locataire ; l'utilisateur choisit dans ces bornes. Table {@code s_system.datastore_engine_policy}, lue
 * locataire d'abord, puis défaut.
 *
 * <p>Neo4j Enterprise (BYOL) : {@code licence_reference} posée par l'administrateur pour UN locataire ; graal note qui
 * l'a attestée et quand ({@code licence_attested_by}, {@code licence_attested_at}). Une attestation, pas une
 * vérification technique de la licence.</p>
 *
 * <p>En lecture ({@code GET /datastore-engines}), le serveur ajoute {@code family}, {@code scope} ({@code default} ou
 * {@code tenant}), {@code capability} et {@code available} / {@code unavailable_reason}.</p>
 */
@Data
public class DataStoreEnginePolicy implements Serializable {
    private String engine;
    private String tenantId;
    private Boolean enabled;
    private Integer minReplicas;
    private Integer maxReplicas;
    private Integer defaultReplicas;
    private Integer maxCopies;
    private List<String> editions = new ArrayList<>();
    private String licenceReference;
    private String licenceAttestedBy;
    private Instant licenceAttestedAt;
    private Instant updated;

    // --- posés par le serveur, à la lecture ---------------------------------------------------------
    private String family;
    private String scope;
    private Capability capability;
    private Boolean available;
    private String unavailableReason;

    /** Ce que le MOTEUR sait faire, quelle que soit la politique (constantes du code). */
    @Data
    public static class Capability implements Serializable {
        private int maxReplicas;
        private List<Integer> forbiddenReplicas = new ArrayList<>();
        private boolean copies;
        private int maxCopies;
        private List<String> editions = new ArrayList<>();
        private boolean scaleDown;
    }

    public boolean licenceAttested() {
        return this.licenceReference != null && !this.licenceReference.isBlank() && this.licenceAttestedAt != null;
    }
}
