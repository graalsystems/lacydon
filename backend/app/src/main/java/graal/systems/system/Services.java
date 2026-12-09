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

@Data
public class Services {
    private boolean logging;
    private boolean workflow;
    private Runtimes runtimes = new Runtimes();
    private boolean nvidia;
    private boolean scheduler;

    @Data
    public static class Runtimes {
        private boolean spark;
        private boolean mxnet;
        private boolean tensorflow;
        private boolean xgboost;
        private boolean mpi;
        private boolean pytorch;
    }
}
