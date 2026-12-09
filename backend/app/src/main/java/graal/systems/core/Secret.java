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
import java.util.HashMap;
import java.util.Map;

@Data
@AllArgsConstructor
@Builder
@NoArgsConstructor
public class Secret implements Serializable {

    /**
     * A incremental unique identifier.
     */
    @Id
    private String id;

    // In base64!
    private String data;
    /**
     * A name.
     */
    private String name;
    /**
     * A description.
     */
    private String description;
    /**
     * Represent the instant of the creation of this secret.
     */
    private Instant created;
    /**
     * Represent the instant when the secret has been updated.
     */
    private Instant updated;

    private Map<String, String> labels = new HashMap<>();
    /**
     * A raw bucket containing all the specific properties of the secret.
     */
    private Metadata metadata;

}
