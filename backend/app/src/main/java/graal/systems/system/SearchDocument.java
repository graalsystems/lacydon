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

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;
import org.springframework.data.annotation.Id;

import java.io.Serializable;
import java.util.HashMap;
import java.util.Map;

@Data
@AllArgsConstructor
@NoArgsConstructor
public class SearchDocument implements Serializable {
    /**
     * A incremental unique identifier.
     */
    @Id
    private String id;
    /**
     * The object type.
     */
    private String type;
    /**
     * The object name.
     */
    private String name;
    /**
     * The object description.
     */
    private String description;
    /**
     * The object labels.
     */
    private Map<String, String> labels;
    /**
     * The tenant Id.
     */
    private String tenantId;
}
