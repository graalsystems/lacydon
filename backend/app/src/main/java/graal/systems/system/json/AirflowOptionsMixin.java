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
 * The {@code airflow} type (lot L05): in the contract since legacy, but never registered with
 * Jackson (neither mixin nor subtype) — every creation of an Airflow job came out as 400
 * {@code InvalidTypeIdException}.
 */
@JsonTypeName("airflow")
public abstract class AirflowOptionsMixin {

    @JsonProperty("dag_id")
    private String dagId;
}
