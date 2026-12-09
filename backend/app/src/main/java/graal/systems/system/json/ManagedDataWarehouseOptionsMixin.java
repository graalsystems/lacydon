package graal.systems.system.json;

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

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * {@code instance_type} d'un entrepôt MANAGÉ (Trino, Starburst…), comme le contrat
 * ({@code ManagedOptions}). Le champ vit dans {@code ManagedDataWarehouseOptions}, pas dans
 * {@code DataWarehouseOptions} : posé sur le mixin de ce dernier, l'annotation ne s'appliquait à
 * rien — la réponse rendait {@code instanceType} et un {@code instance_type} reçu était ignoré
 * (mesuré le 2026-10-02, {@code DatawarehouseHandlerTests#createTrinoDataWarehouse}).
 */
public abstract class ManagedDataWarehouseOptionsMixin {
    @JsonProperty("instance_type")
    private String instanceType;

    /** ADR 0100, lot 2 : moteur SQL dédié, champs posés par le serveur, ajouts NON_EMPTY. */
    @JsonProperty("host")
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private String host;

    @JsonProperty("port")
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private Integer port;

    @JsonProperty("tls_certificate")
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private String tlsCertificate;
}
