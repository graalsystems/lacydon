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

import lombok.Data;

@Data
public class PostgreSQLOptions extends ExternalDataWarehouseOptions {

    /** Moteur GÉRÉ seulement : {@value #ENGINE_ZALANDO} = un cluster Zalando adopté en standby (ADR 0119) ; absent = le StatefulSet. */
    public static final String ENGINE_ZALANDO = "zalando";

    private String engine;

    /** Cluster adopté seulement : de quoi suivre le cluster source (jamais de secret : une référence au coffre). */
    private AdoptOptions adopt;

    /** Cluster adopté seulement, posé par le SERVEUR : vrai jusqu'à la promotion (lecture seule). Jamais lu d'un corps. */
    private Boolean standby;

    /** Vrai pour un entrepôt géré dont le moteur est un cluster Zalando adopté. */
    @com.fasterxml.jackson.annotation.JsonIgnore
    public boolean isAdopted() {
        return ENGINE_ZALANDO.equals(engine);
    }
}
