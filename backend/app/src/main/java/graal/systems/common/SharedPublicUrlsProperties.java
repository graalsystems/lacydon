package graal.systems.common;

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
@ConfigurationProperties("public.urls")
public class SharedPublicUrlsProperties {
    private String documentation;
    private String console;
    private String admin;
    private String access;
    private String examples;
    private String domain;
    private String protocol = "https";
}
