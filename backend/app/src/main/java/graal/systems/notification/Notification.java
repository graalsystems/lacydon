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

import lombok.Data;

import java.io.Serializable;
import java.util.Map;

@Data
public class Notification implements Serializable {

    private String icon;
    private String to;
    private String subject;
    private String body;
    private Map<String, Object> vars;

}
