package graal.systems.system.yarn;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Metadata;
import graal.systems.system.JobRun;
import graal.systems.system.RunDelivery;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class YarnKilledRunTest {

    @Test
    @DisplayName("an application killed by a YARN client: its run changes status and nothing else")
    void onlyTheStatus() {
        JobRun run = new JobRun();
        run.setId("run");
        run.setJobId("job");
        run.setProjectId("project");
        run.setInfrastructureId("infrastructure");
        run.setDeviceId("device");
        run.setName("name");
        run.setDescription("description");
        run.setOwner("owner");
        run.setContinuous(true);
        run.setCreated(Instant.EPOCH);
        run.setUpdated(Instant.EPOCH.plusSeconds(1));
        run.setStartedAt(Instant.EPOCH.plusSeconds(2));
        run.setMetadata(new Metadata());
        run.setParameters(List.of("a=1"));
        run.setInstanceType("Standard_Development_D1_v1");
        run.setExternalRef("reference");
        run.setDelivery(new RunDelivery("accepted", Instant.EPOCH, null));
        run.setStatus("running");
        assertThat(run).as("every field of a run is set here, a new one too").hasNoNullFieldsOrProperties();

        JobRun killed = YarnApplications.killed(run);

        assertThat(killed.getStatus()).isEqualTo("killed");
        // The start is written by the events of the run only.
        assertThat(killed).usingRecursiveComparison().ignoringFields("status", "startedAt").isEqualTo(run);
    }
}
