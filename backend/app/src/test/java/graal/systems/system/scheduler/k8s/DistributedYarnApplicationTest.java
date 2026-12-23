package graal.systems.system.scheduler.k8s;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.system.Job;
import graal.systems.system.JobRun;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * YARN bridge, distributed mode (ADR 0054, phase 2): a run carries a distributed application only if it is a run
 * of a bridge job and its parameter (set by graal-api) describes it in {@code distributed} mode.
 */
class DistributedYarnApplicationTest {

    private static Job bridgeJob() {
        Job job = new Job();
        job.setId("j");
        job.setLabels(Map.of("graal.systems/yarn-bridge", "br-1", "graal.systems/yarn-bucket", "b"));
        return job;
    }

    private static JobRun run(String json) {
        JobRun run = new JobRun();
        run.setId("r");
        run.setParameters(List.of(Base64.getEncoder().encodeToString(json.getBytes(StandardCharsets.UTF_8))));
        return run;
    }

    @Test
    @DisplayName("distributed application: id returned; local mode, ordinary job or forged parameter: nothing")
    void onlyDistributedApplicationsOfABridgeJob() {
        assertThat(KubernetesJobSchedulerAdapter.distributedYarnApplication(bridgeJob(),
                run("{\"application_id\":\"application_1_0001\",\"mode\":\"distributed\"}"))).contains("application_1_0001");
        assertThat(KubernetesJobSchedulerAdapter.distributedYarnApplication(bridgeJob(),
                run("{\"application_id\":\"application_1_0001\",\"mode\":\"local\"}"))).isEmpty();
        Job plain = new Job();
        plain.setId("p");
        assertThat(KubernetesJobSchedulerAdapter.distributedYarnApplication(plain,
                run("{\"application_id\":\"application_1_0001\",\"mode\":\"distributed\"}"))).isEmpty();
        assertThat(KubernetesJobSchedulerAdapter.distributedYarnApplication(bridgeJob(),
                run("{\"application_id\":\"../../etc\",\"mode\":\"distributed\"}"))).isEmpty();
        JobRun garbage = new JobRun();
        garbage.setParameters(List.of("not base64!"));
        assertThat(KubernetesJobSchedulerAdapter.distributedYarnApplication(bridgeJob(), garbage)).isEmpty();
    }
}
