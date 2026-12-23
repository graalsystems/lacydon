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
     * Preliminary steps of a ONE-OFF docker job (2026-10-26): each runs in ITS image, one after
     * the other, before {@link #command}, in the same pod — they share {@code /tmp} and {@code /workspace}.
     * See {@link DockerInitStep}.
     */
    private List<DockerInitStep> initSteps;
}
