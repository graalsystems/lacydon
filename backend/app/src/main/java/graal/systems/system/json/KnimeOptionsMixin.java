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

import com.fasterxml.jackson.annotation.JsonTypeName;
import tools.jackson.databind.annotation.JsonDeserialize;
import tools.jackson.databind.annotation.JsonSerialize;

import java.util.Map;

@JsonTypeName("knime")
public abstract class KnimeOptionsMixin {

    /** Contrat : une liste de {@code "clé=valeur"} ; table côté backend (lot L05, {@link KnimePreferencesJson}). */
    @JsonDeserialize(using = KnimePreferencesJson.Deserializer.class)
    @JsonSerialize(using = KnimePreferencesJson.Serializer.class)
    private Map<String, String> preferences;
}
