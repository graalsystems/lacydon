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

import lombok.Data;
import org.springframework.data.annotation.Id;
import org.springframework.data.annotation.Transient;
import org.springframework.data.domain.Persistable;

import java.io.Serializable;

/**
 * An instance of a quota.
 */
@Data
public class Quota implements Serializable, Persistable<String> {
    /**
     * A incremental unique identifier.
     */
    @Id
    private String id;
    /**
     * A tenant id
     */
    private String tenantId;
    /**
     * A key
     */
    private String key;
    /**
     * the level
     */
    private String level;
    /**
     * the scope
     */
    private String scope;
    /**
     * The quota name
     */
    private String name;
    /**
     * The quota description.
     */
    private String description;
    /**
     * The sku name
     */
    private String sku;
    /**
     * The limit of this quota.
     */
    private int limit;
    /**
     * The current value of this quota.
     */
    private int current;

    @Transient
    public boolean isNew() {
        return true;
    }
}
