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
 * Revue de sécurité du 2026-09-30, point 3 : l'init-container reçoit le code de la définition FIGÉE
 * au lancement du run (avec son empreinte), pas de la définition courante du job.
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
    @DisplayName("le lancement fige définition, empreinte, identité et mode ; la définition courante n'y entre plus")
    void theLaunchFreezesTheDefinition() {
        Job job = job(V1);
        JobRun run = new JobRun();
        JobManager.freezeLowCodeDefinition(job, run);
        // L'auteur change le DAG APRÈS le lancement : le run garde la version lancée.
        ((LowCodeOptions) job.getOptions()).setDefinition(MAPPER.readTree("{\"id\":\"v2\",\"tasks\":[]}"));
        job.setIdentityId("autre-identite");

        Optional<LowCodeRunRepositoryAdapter.LowCodeRun> frozen = SystemBridges.frozen(run);
        assertThat(frozen).hasValueSatisfying(r -> {
            assertThat(r.definition()).isEqualTo(V1);
            assertThat(r.identityId()).isEqualTo("identity-id");
            assertThat(r.mode()).isEqualTo("pandas");
        });
        assertThat(run.getMetadata().any()).containsEntry(LowCodeCredentials.RUN_DEFINITION_SHA256, LowCodeCredentials.sha256(V1));
    }

    @Test
    @DisplayName("une empreinte qui ne correspond pas, ou un run sans définition figée : rien (404)")
    void aTamperedOrUnfrozenRunGivesNothing() {
        JobRun run = new JobRun();
        JobManager.freezeLowCodeDefinition(job(V1), run);
        run.getMetadata().set(LowCodeCredentials.RUN_DEFINITION, "{\"id\":\"autre\",\"tasks\":[]}");
        assertThat(SystemBridges.frozen(run)).isEmpty();
        assertThat(SystemBridges.frozen(new JobRun())).isEmpty();
    }

    @Test
    @DisplayName("une définition figée qui porte une clé littérale est refusée à la traduction (LowCodeCredentials.check)")
    void aFrozenLiteralIsRefused() {
        String literal = "{\"tasks\":[{\"params\":{\"connector\":{\"type\":\"s3\",\"options\":{\"bucket\":\"b\",\"secret_key\":\"PLACEHOLDER\"}}}}]}";
        JobRun run = new JobRun();
        JobManager.freezeLowCodeDefinition(job(literal), run);
        assertThatThrownBy(() -> SystemBridges.frozen(run)).isInstanceOf(InternalException.class)
                .hasMessageContaining("LOWCODE_LITERAL_CREDENTIALS");
    }
}
