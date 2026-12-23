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

@JsonTypeName("hadoop")
public abstract class HadoopOptionsMixin {

    @JsonProperty("application_type")
    private String applicationType;
    @JsonProperty("application_id")
    private String applicationId;
    @JsonProperty("job_id")
    private String jobId;
    // Type retired (501 job-type/hadoop): the field, outside the contract, came out in camelCase (OptionsSnakeCaseTest).
    @JsonProperty("container_instance_type")
    private String containerInstanceType;
}
