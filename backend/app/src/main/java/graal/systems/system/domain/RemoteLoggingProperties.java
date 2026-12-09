package graal.systems.system.domain;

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
import org.springframework.boot.context.properties.ConfigurationProperties;

@Data
@ConfigurationProperties("remote-logging")
public class RemoteLoggingProperties {
    private Fallback fallback = new Fallback();

    @Data
    public static class Fallback {
        private boolean enabled = false;
    }
}
