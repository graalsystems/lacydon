package graal.systems.system.json;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonTypeName;

/**
 * Le type {@code airflow} (lot L05) : au contrat depuis le legacy, mais jamais enregistré auprès de
 * Jackson (ni mixin, ni sous-type) — toute création d'un job Airflow sortait en 400
 * {@code InvalidTypeIdException}.
 */
@JsonTypeName("airflow")
public abstract class AirflowOptionsMixin {

    @JsonProperty("dag_id")
    private String dagId;
}
