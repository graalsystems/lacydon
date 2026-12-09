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

import lombok.Getter;
import lombok.Setter;

@Getter
@Setter
public abstract class ExternalStreamOptions extends StreamOptions {
    private String host;
    private Integer port;
    // Pas de champ `type` (2026-10-03) : c'est le discriminant polymorphe de StreamOptions
    // (@JsonTypeInfo property = "type"). Le champ homonyme, jamais lu (le pilote se choisit par
    // instanceof, ExternalJdbc), s'écrivait APRÈS le discriminant, à null : un aller-retour JSON
    // perdait le type, et tout PATCH d'un entrepôt externe sortait en 500 (InvalidTypeIdException).
}
