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
import graal.systems.system.Notification;

import java.util.List;

public abstract class NotificationsMixin {

    @JsonProperty("on_start")
    private List<Notification> onStart;
    @JsonProperty("on_success")
    private List<Notification> onSuccess;
    @JsonProperty("on_failure")
    private List<Notification> onFailure;
    @JsonProperty("on_alert")
    private List<Notification> onAlert;
}
