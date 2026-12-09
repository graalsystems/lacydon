package graal.systems.system.json;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * S3 — arbitrage 3 du contrat. Convention du depot : le champ Java reste en camelCase, le nom sur
 * le fil est pose ici ({@code executor_instance_type} de {@code LowCodeOptionsMixin} suit la meme
 * regle).
 *
 * <p>{@code NON_EMPTY} : un graphe dont {@code metadata} ne porte pas la cle sort exactement comme
 * avant, sans {@code compatible_framework}. L'addition est donc invisible pour les appelants qui
 * ne la demandent pas.</p>
 */
public abstract class GraphMixin {

    @JsonProperty("compatible_framework")
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private java.util.List<String> compatibleFramework;
}
