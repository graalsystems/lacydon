package graal.systems.system.domain;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Metadata;
import graal.systems.system.Event;
import graal.systems.system.JobRun;
import graal.systems.system.RunFailures;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * #1048: the explicit reason of a run's failure goes from the {@code failed} event to the run
 * ({@code metadata.failure}), readable through {@code GET /jobs/{id}/runs/{id}} and the MCP tool
 * {@code get_run}; written by the server only.
 */
class RunFailuresTest {

    private static Event failed(String message, Map<String, Object> metadata) {
        Event event = new Event();
        event.setType("failed");
        event.setMessage(message);
        Metadata m = new Metadata();
        metadata.forEach(m::set);
        m.set("status", "failed");
        event.setMetadata(m);
        return event;
    }

    @Test
    @DisplayName("deadline exceeded: reason, message and max duration copied onto the run")
    void deadlineIsCopiedToTheRun() {
        JobRun run = new JobRun();
        RunFailures.copy(failed(RunFailures.deadlineMessage(120L),
                Map.of(RunFailures.REASON, RunFailures.DEADLINE_EXCEEDED, RunFailures.MAX_DURATION_SECONDS, 120L)), run);

        @SuppressWarnings("unchecked")
        Map<String, Object> failure = (Map<String, Object>) run.getMetadata().any().get(RunFailures.RUN_METADATA);
        assertThat(failure).containsEntry("reason", "DEADLINE_EXCEEDED").containsEntry("max_duration_seconds", 120L);
        assertThat((String) failure.get("message")).contains("120 s");
    }

    @Test
    @DisplayName("a Kerberos reason too; without a reason ('Oops...') or outside failed: nothing")
    void onlyANamedFailure() {
        JobRun kerberos = new JobRun();
        RunFailures.copy(failed("Kerberos ticket not obtained (KERBEROS_KDC_UNREACHABLE): …", Map.of("reason", "KERBEROS_KDC_UNREACHABLE")), kerberos);
        assertThat(kerberos.getMetadata().any().get(RunFailures.RUN_METADATA))
                .isEqualTo(Map.of("reason", "KERBEROS_KDC_UNREACHABLE", "message", "Kerberos ticket not obtained (KERBEROS_KDC_UNREACHABLE): …"));

        JobRun plain = new JobRun();
        RunFailures.copy(failed("Oops...", Map.of()), plain);
        assertThat(plain.getMetadata()).isNull();

        JobRun prestop = new JobRun();
        Event cleaning = failed("Cleaning...", Map.of("reason", "X"));
        cleaning.setType("prestop");
        RunFailures.copy(cleaning, prestop);
        assertThat(prestop.getMetadata()).isNull();
    }

    @Test
    @DisplayName("a PATCH of the run neither sets nor changes metadata.failure")
    void aPatchCannotForgeTheFailure() {
        JobRun stored = new JobRun();
        stored.setMetadata(new Metadata());
        stored.getMetadata().set(RunFailures.RUN_METADATA, Map.of("reason", "DEADLINE_EXCEEDED"));
        JobRun patched = new JobRun();
        patched.setMetadata(new Metadata());
        patched.getMetadata().set(RunFailures.RUN_METADATA, Map.of("reason", "NOTHING_WRONG"));
        JobManager.keepFrozenLowCodeDefinition(stored, patched);
        assertThat(patched.getMetadata().any().get(RunFailures.RUN_METADATA)).isEqualTo(Map.of("reason", "DEADLINE_EXCEEDED"));

        JobRun none = new JobRun();
        JobRun forged = new JobRun();
        forged.setMetadata(new Metadata());
        forged.getMetadata().set(RunFailures.RUN_METADATA, Map.of("reason", "DEADLINE_EXCEEDED"));
        JobManager.keepFrozenLowCodeDefinition(none, forged);
        assertThat(forged.getMetadata().any()).doesNotContainKey(RunFailures.RUN_METADATA);
    }
}
