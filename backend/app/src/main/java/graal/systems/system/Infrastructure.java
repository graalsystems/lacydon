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
import graal.systems.core.Target;
import lombok.Data;

import java.io.Serializable;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

@Data
public class Infrastructure implements Serializable, WithTargetAndMetadata {
    /**
     * A incremental unique identifier.
     */
    private String id;
    /**
     * The infrastructure type, can be: Private, Azure, AWS, GCP, Hetzner...
     */
    private String type;
    /**
     * The infrastructure logical location, ex: Helsinki DC3, GRA1 DC3, Geneva CH-GVA-2...
     */
    private String location;
    /**
     * The infrastructure country location, ex: fr, ch...
     */
    private String country;
    /**
     * The infrastructure latitude
     */
    private BigDecimal latitude;
    /**
     * The infrastructure longitude
     */
    private BigDecimal longitude;
    /**
     * The infrastructure name.
     */
    private String name;
    /**
     * The infrastructure description.
     */
    private String description;

    private Map<String, String> labels = new HashMap<>();

    private Target target;
    /**
     * Represent the instant of the creation of this infrastructure.
     */
    private Instant created;
    /**
     * Represent the instant when the infrastructure has been updated.
     */
    private Instant updated;

    private List<String> allowedInstanceTypes;
    /**
     * A raw bucket containing all the specific properties of the infrastructure.
     */
    private Metadata metadata;

    private boolean locked;

    /**
     * Le cluster de la cible est-il de confiance (2026-10-24, ADR 0025) ? {@code false} dès qu'un
     * NON-administrateur de la plateforme a écrit la cible (kubeconfig, namespace, contexte, mode) : le
     * cluster est alors contrôlé par un membre du locataire, et aucun secret de la plateforme ni du
     * locataire n'y part (clés RGW, identité du job, identifiants de registre, mots de passe). Posé par
     * {@code InfrastructureManager} à chaque écriture, jamais lu d'un corps de requête (mixin en
     * lecture seule) ; {@code true} par défaut, comme la colonne pour les lignes d'avant.
     */
    private boolean trusted = true;
}
