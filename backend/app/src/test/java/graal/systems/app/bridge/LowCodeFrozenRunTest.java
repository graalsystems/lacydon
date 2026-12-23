// SPDX-License-Identifier: Apache-2.0
package graal.systems.app.bridge;

import graal.systems.code.adapter.LowCodeRunRepositoryAdapter;
import graal.systems.core.InternalException;
import graal.systems.system.Job;
import graal.systems.system.JobRun;
import graal.systems.system.LowCodeCredentials;
import graal.systems.system.LowCodeOptions;
import graal.systems.system.domain.JobManager;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Security review of 2026-09-30, point 3: the init container receives the code of the definition FROZEN
 * when the run was launched (with its digest), not of the job's current definition.
 */
class LowCodeFrozenRunTest {

    private static final JsonMapper MAPPER = JsonMapper.builder().build();
    private static final String V1 = "{\"id\":\"v1\",\"tasks\":[]}";

    static Job job(String definition) {
        LowCodeOptions options = new LowCodeOptions();
        options.setMode("pandas");
        options.setDefinition(MAPPER.readTree(definition));
        Job job = new Job();
        job.setId("job-id");
        job.setIdentityId("identity-id");
        job.setOptions(options);
        return job;
    }

    @Test
    @DisplayName("the launch freezes definition, digest, identity and mode; the current definition no longer enters into it")
    void theLaunchFreezesTheDefinition() {
        Job job = job(V1);
        JobRun run = new JobRun();
        JobManager.freezeLowCodeDefinition(job, run);
        // The author changes the DAG AFTER the launch: the run keeps the launched version.
        ((LowCodeOptions) job.getOptions()).setDefinition(MAPPER.readTree("{\"id\":\"v2\",\"tasks\":[]}"));
        job.setIdentityId("other-identity");

        Optional<LowCodeRunRepositoryAdapter.LowCodeRun> frozen = SystemBridges.frozen(run);
        assertThat(frozen).hasValueSatisfying(r -> {
            assertThat(r.definition()).isEqualTo(V1);
            assertThat(r.identityId()).isEqualTo("identity-id");
            assertThat(r.mode()).isEqualTo("pandas");
        });
        assertThat(run.getMetadata().any()).containsEntry(LowCodeCredentials.RUN_DEFINITION_SHA256, LowCodeCredentials.sha256(V1));
    }

    @Test
    @DisplayName("a digest that does not match, or a run without a frozen definition: nothing (404)")
    void aTamperedOrUnfrozenRunGivesNothing() {
        JobRun run = new JobRun();
        JobManager.freezeLowCodeDefinition(job(V1), run);
        run.getMetadata().set(LowCodeCredentials.RUN_DEFINITION, "{\"id\":\"other\",\"tasks\":[]}");
        assertThat(SystemBridges.frozen(run)).isEmpty();
        assertThat(SystemBridges.frozen(new JobRun())).isEmpty();
    }

    @Test
    @DisplayName("a frozen definition that carries a literal key is refused at translation (LowCodeCredentials.check)")
    void aFrozenLiteralIsRefused() {
        String literal = "{\"tasks\":[{\"params\":{\"connector\":{\"type\":\"s3\",\"options\":{\"bucket\":\"b\",\"secret_key\":\"PLACEHOLDER\"}}}}]}";
        JobRun run = new JobRun();
        JobManager.freezeLowCodeDefinition(job(literal), run);
        assertThatThrownBy(() -> SystemBridges.frozen(run)).isInstanceOf(InternalException.class)
                .hasMessageContaining("LOWCODE_LITERAL_CREDENTIALS");
    }
}
