package graal.systems.core.json;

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

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonView;
import graal.systems.core.Metadata;
import graal.systems.core.Views;

import java.time.Instant;

@JsonView(Views.Public.class)
public abstract class IdentityMixin {

    @JsonView(Views.Internal.class)
    @JsonProperty("remote_identity_id")
    private String remoteIdentityId;

    /**
     * Le secret du client Keycloak de l'identite — c'est-a-dire le mot de passe d'un agent MCP.
     *
     * <p>Chantier 11 (ADR 0015) : il sortait pour TOUT lecteur de {@code GET /identities/{id}},
     * y compris un utilisateur ordinaire du locataire. Vue {@code Internal} seulement : la
     * creation le revele une fois ({@code IdentityHandler#createIdentity} pose l'indice
     * {@code Internal} quel que soit l'appelant), les administrateurs et les appels internes du
     * scheduler le relisent, personne d'autre.</p>
     *
     * <p><strong>Cette annotation doit vivre ICI et nulle part ailleurs.</strong> Les neuf modules
     * appellent chacun {@code SharedJacksonConfigurer.configure(builder)} avant d'ajouter leurs
     * propres mixins : un second {@code addMixIn(Identity.class, …)} dans un module est ecrase
     * des qu'un autre module rappelle ce configurateur — l'ordre des
     * {@code JsonMapperBuilderCustomizer} n'est pas garanti. Mesure du 2026-09-26 : la meme
     * annotation posee dans {@code iam/api} etait vraie en test unitaire et FAUSSE dans
     * l'application (le secret sortait en vue Public).</p>
     */
    @JsonView(Views.Internal.class)
    private String secret;

    @JsonProperty("tenant_id")
    private String tenantId;

    private Instant updated;
    @JsonView(Views.Internal.class)

    private Metadata metadata;
    @JsonIgnore
    abstract boolean isNew();

}
