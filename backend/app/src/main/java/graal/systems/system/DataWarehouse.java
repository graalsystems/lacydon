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

import graal.systems.core.Metadata;
import lombok.Data;
import org.springframework.data.annotation.Id;
import org.springframework.data.annotation.Transient;
import org.springframework.data.domain.Persistable;

import java.io.Serializable;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;

@Data
public class DataWarehouse implements Serializable, Persistable<String> {
    /**
     * A incremental unique identifier.
     */
    @Id
    private String id;

    /**
     * The DWH name.
     */
    private String name;
    /**
     * The DWH version.
     */
    private String version;
    /**
     * The DWH type: managed or external.
     */
    private String type;
    /**
     * A description.
     */
    private String description;
    /**
     * The DWH status.
     */
    private String owner;
    /**
     * The public url.
     */
    private String publicUrl;
    /**
     * The DWH status.
     */
    private String status;

    private DataWarehouseOptions options;

    private String infrastructureId;

    private String identityId;
    private String username;
    private String password;

    /**
     * Represent the instant of the creation of this DWH.
     */
    private Instant created;
    /**
     * Represent the instant when the DWH has been updated.
     */
    private Instant updated;
    /**
     * A raw bucket containing all the specific properties of the DWH.
     */
    private Metadata metadata;

    private Map<String, String> labels = new HashMap<>();

    /**
     * The connection that graal created for this MANAGED warehouse in its project (ADR 0108). Read-only, computed
     * when
     * the detail is read and at creation, never written into the warehouse's row.
     */
    @Transient
    private String connectionId;

    /**
     * Whether the dedicated engine was last configured to ask graal-api before each read (ADR 0133): written by what
     * renders its configuration, never by the user.
     */
    @com.fasterxml.jackson.annotation.JsonIgnore
    private boolean engineDecisions;

    @Transient
    public boolean isNew() {
        return true;
    }

}
