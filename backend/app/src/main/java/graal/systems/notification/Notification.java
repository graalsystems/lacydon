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

    /** When the inbox wrote it. Read from the table: a sender's value is ignored. */
    @JsonProperty(access = JsonProperty.Access.READ_ONLY)
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private Instant created;

    /** The page of the console it is about, as a path inside the organization: {@code /projects/…}. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private String link;

}
