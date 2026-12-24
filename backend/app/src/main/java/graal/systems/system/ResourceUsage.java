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
 * What a tenant reserves at an instant on its infrastructures (SEC-12): its running runs
 * ({@link RunActivity#occupies}) and its running workspaces, in thousandths of vCPU and in MiB
 * ({@link RunFootprint}). {@code runs} only counts runs: it is the basis of {@code run.max.parallel}.
 */
public record ResourceUsage(int runs, int workspaces, long milliCpus, long memoryMb) {

    public static final ResourceUsage NONE = new ResourceUsage(0, 0, 0, 0);

    public RunFootprint footprint() {
        return new RunFootprint(this.milliCpus, this.memoryMb);
    }
}
