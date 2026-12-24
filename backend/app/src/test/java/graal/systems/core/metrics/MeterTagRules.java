package graal.systems.core.metrics;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import java.util.Locale;

/**
 * The metric cardinality rule of graal-api, shared by the tests: no tag key names
 * a tenant, a run, a job, a user or a project. These ids are unbounded;
 * they go to traces (span attributes), logs and the database.
 */
public final class MeterTagRules {

    private MeterTagRules() {
    }

    /**
     * {@code tenant*}, {@code run} / {@code run_*} / {@code runid}, {@code job_id}, {@code user*},
     * {@code project*} (case and separators ignored). "run" is a WORD: {@code runtime} (the tag of
     * {@code jvm.info}) is not a run id.
     */
    public static boolean forbidden(String key) {
        String k = key.toLowerCase(Locale.ROOT).replace('.', '_').replace('-', '_');
        return k.startsWith("tenant") || k.equals("run") || k.startsWith("run_") || k.equals("runid")
                || k.equals("job_id") || k.equals("jobid") || k.startsWith("user") || k.startsWith("project");
    }
}
