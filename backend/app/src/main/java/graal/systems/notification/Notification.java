package graal.systems.notification;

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

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import lombok.Data;

import java.io.Serializable;
import java.time.Instant;
import java.util.Map;

@Data
public class Notification implements Serializable {

    private String icon;
    private String to;
    private String subject;
    private String body;
    private Map<String, Object> vars;

    /** Its number in the inbox, which grows with each writing. Read from the table, like {@link #created}. */
    @JsonProperty(access = JsonProperty.Access.READ_ONLY)
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private Long id;

    /** The organization it was written in, which {@link #link} belongs to. Read from the table. */
    @JsonProperty(value = "tenant_id", access = JsonProperty.Access.READ_ONLY)
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private String tenantId;

    /** When the inbox wrote it. Read from the table: a sender's value is ignored. */
    @JsonProperty(access = JsonProperty.Access.READ_ONLY)
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private Instant created;

    /** Who sent it through the API; {@code null} when the platform did. Set by the server: a caller's value is ignored. */
    @JsonProperty(access = JsonProperty.Access.READ_ONLY)
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private Sender sender;

    /** The page of the console it is about, as a path inside the organization: {@code /projects/…}. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private String link;

}
