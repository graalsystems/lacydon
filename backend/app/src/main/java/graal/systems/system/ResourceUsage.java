package graal.systems.system;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

/**
 * Ce qu'un locataire réserve à un instant sur ses infrastructures (SEC-12) : ses runs en cours
 * ({@link RunActivity#occupies}) et ses espaces de travail en marche, en millièmes de vCPU et en Mio
 * ({@link RunFootprint}). {@code runs} ne compte que les runs : c'est la base de {@code run.max.parallel}.
 */
public record ResourceUsage(int runs, int workspaces, long milliCpus, long memoryMb) {

    public static final ResourceUsage NONE = new ResourceUsage(0, 0, 0, 0);

    public RunFootprint footprint() {
        return new RunFootprint(this.milliCpus, this.memoryMb);
    }
}
