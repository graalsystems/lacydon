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

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonTypeName;

/**
 * Les noms du contrat ({@code merged.yaml}, {@code RayOptions}) : {@code package_name},
 * {@code module_name}… L'ancien mixin nommait un champ {@code module} que {@code RayOptions} n'a pas :
 * Jackson l'ignorait, les propriétés du contrat (inconnues sous leur nom snake_case) étaient
 * ignorées aussi, et un job ray créé par l'API n'avait jamais de module à lancer (D1, v1.1).
 */
@JsonTypeName("ray")
public abstract class RayOptionsMixin {

    @JsonProperty("package_name")
    private String packageName;
    @JsonProperty("module_name")
    private String moduleName;
    @JsonProperty("function_name")
    private String functionName;
    @JsonProperty("number_workers")
    private Integer numberWorkers;
    @JsonProperty("number_workers_max")
    private Integer numberWorkersMax;
    @JsonProperty("driver_instance_type")
    private String driverInstanceType;
    @JsonProperty("worker_instance_type")
    private String workerInstanceType;

}
