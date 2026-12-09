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

import java.util.List;

@Data
public class DockerOptions extends Options {
    private String credentials;
    private String image;
    private String port;
    private String command;
    /**
     * Étapes préalables d'un job docker PONCTUEL (2026-10-26) : chacune tourne dans SON image, l'une après
     * l'autre, avant {@link #command}, dans le même pod — elles partagent {@code /tmp} et {@code /workspace}.
     * Voir {@link DockerInitStep}.
     */
    private List<DockerInitStep> initSteps;
}
