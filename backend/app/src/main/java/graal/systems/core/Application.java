package graal.systems.core;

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

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;
import org.springframework.data.annotation.Id;

import java.io.Serializable;
import java.time.Instant;


@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class Application implements Serializable {

    @Id
    private String id;

    /**
     * The tenant id.
     */
    private String tenantId;

    private String userId;

    private String remoteApplicationId;
    private String remoteApplicationSecret;
    private String name;

    /**
     * A description.
     */
    private String description;
    /**
     * Represent the instant of the creation of this application.
     */
    private Instant created;
    /**
     * Represent the instant when the application has been updated.
     */
    private Instant updated;
    /**
     * A raw bucket containing all the specific properties of the application.
     */
    private Metadata metadata;
}
