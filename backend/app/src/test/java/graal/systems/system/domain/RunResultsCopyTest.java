package graal.systems.system.domain;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Metadata;
import graal.systems.system.DaskOptions;
import graal.systems.system.Event;
import graal.systems.system.Job;
import graal.systems.system.JobRun;
import graal.systems.system.RayOptions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** The results published by a run (dbt, dask) pass from the end event to the run; local only bills one pod. */
class RunResultsCopyTest {

    @Test
    @DisplayName("the results of the end event go into the run metadata, without touching the rest")
    void resultsGoIntoTheRun() {
        Event event = new Event();
        Metadata metadata = new Metadata();
        metadata.set("status", "complete");
        metadata.set("results", Map.of("type", "dbt"));
        event.setMetadata(metadata);
        JobRun run = new JobRun();
        Metadata runMetadata = new Metadata();
        runMetadata.set("lowcode_mode", "pandas");
        run.setMetadata(runMetadata);

        EventManager.copyResults(event, run);

        assertThat(run.getMetadata().any()).containsEntry("results", Map.of("type", "dbt")).containsEntry("lowcode_mode", "pandas");
    }

    @Test
    @DisplayName("an event without results creates nothing; a run without metadata receives some")
    void noResultsNoChange() {
        Event event = new Event();
        event.setMetadata(new Metadata());
        JobRun run = new JobRun();
        EventManager.copyResults(event, run);
        assertThat(run.getMetadata()).isNull();

        event.getMetadata().set("results", Map.of("type", "dask"));
        EventManager.copyResults(event, run);
        assertThat(run.getMetadata().any()).containsKey("results");
    }

    @Test
    @DisplayName("dask and ray (one worker) in local mode: a single billed pod, that of instance_type")
    void localRunsBillOnePod() {
        DaskOptions dask = new DaskOptions();
        dask.setInstanceType("D1");
        dask.setDriverInstanceType("D2");
        dask.setWorkerInstanceType("D4");
        dask.setNumberWorkers(3);
        Job daskJob = new Job();
        daskJob.setOptions(dask);
        assertThat(EventManager.getInstanceTypes(daskJob)).containsExactly(Map.entry("D1", 1));

        RayOptions ray = new RayOptions();
        ray.setInstanceType("D1");
        ray.setWorkerInstanceType("D4");
        ray.setNumberWorkers(1);
        Job rayJob = new Job();
        rayJob.setOptions(ray);
        assertThat(EventManager.getInstanceTypes(rayJob)).containsExactly(Map.entry("D1", 1));

        // Since 06/12, Ray from 2 workers on is distributed: head + workers, all of the workers' type.
        ray.setNumberWorkers(5);
        assertThat(EventManager.getInstanceTypes(rayJob)).containsExactly(Map.entry("D4", 6));
    }
}
