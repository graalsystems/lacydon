package graal.systems.system.domain;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Tenant;
import graal.systems.core.date.InstantFactory;
import graal.systems.system.JobRun;
import graal.systems.system.adapter.RunRetentionRepositoryAdapter;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import reactor.core.publisher.Mono;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** Lots L3 and L4: what the manager keeps, at what size, and what it returns. */
class RunRetentionManagerTest {

    private static final Instant NOW = Instant.parse("2026-10-21T12:00:00Z");

    private final RunRetentionRepositoryAdapter repository = Mockito.mock(RunRetentionRepositoryAdapter.class);
    private final InstantFactory instants = Mockito.mock(InstantFactory.class);
    private final Tenant tenant = tenant();
    private final JobRun run = run();

    private static Tenant tenant() {
        Tenant t = new Tenant();
        t.setId("t-1");
        return t;
    }

    private static JobRun run() {
        JobRun r = new JobRun();
        r.setId("run-1");
        r.setJobId("job-1");
        r.setCreated(Instant.parse("2026-10-21T11:00:00Z"));
        return r;
    }

    private RunRetentionManager manager(int maxBytes, int days) {
        Mockito.when(this.instants.now()).thenReturn(NOW);
        return new RunRetentionManager(this.repository, this.instants, maxBytes, days);
    }

    @Test
    @DisplayName("a log under the cap is kept as is, without notice")
    void smallLogIsKept() {
        assertThat(RunRetentionManager.truncate("a\nb\n", 1000)).isEqualTo(new RunRetentionManager.Truncated("a\nb\n", false));
    }

    @Test
    @DisplayName("1 MiB: the END is kept, the beginning removed and flagged by an explicit line, the total stays under the cap")
    void logOverOneMibKeepsTheTail() {
        StringBuilder sb = new StringBuilder();
        int i = 0;
        while (sb.length() < 2 * 1024 * 1024) {
            sb.append("2026-10-21T10:00:00Z line ").append(i++).append('\n');
        }
        String log = sb.toString();
        String last = "2026-10-21T10:00:00Z line " + (i - 1);

        RunRetentionManager.Truncated kept = RunRetentionManager.truncate(log, RunRetentionManager.DEFAULT_LOG_MAX_BYTES);

        assertThat(kept.truncated()).isTrue();
        assertThat(kept.content().getBytes(StandardCharsets.UTF_8).length).isLessThanOrEqualTo(RunRetentionManager.DEFAULT_LOG_MAX_BYTES);
        assertThat(kept.content()).startsWith("[graal] start of the log truncated: ");
        assertThat(kept.content()).endsWith(last + "\n");
        // the first kept line is whole
        String firstKept = kept.content().split("\n")[1];
        assertThat(firstKept).startsWith("2026-10-21T10:00:00Z line ").matches(".* line \\d+");
        // the beginning is no longer there
        assertThat(kept.content()).doesNotContain("line 0\n");
    }

    @Test
    @DisplayName("the cut never splits a UTF-8 character in two")
    void cutNeverSplitsACharacter() {
        String log = "é".repeat(5000);
        RunRetentionManager.Truncated kept = RunRetentionManager.truncate(log, 1000);

        assertThat(kept.truncated()).isTrue();
        assertThat(kept.content()).doesNotContain("�");
        assertThat(kept.content().getBytes(StandardCharsets.UTF_8).length).isLessThanOrEqualTo(1000);
    }

    @Test
    @DisplayName("record: truncated log and execution report stored under the tenant and the run; nothing to store, nothing written")
    void recordStoresBoth() {
        Mockito.when(this.repository.saveLog(Mockito.any(), Mockito.any(), Mockito.any(), Mockito.any(), Mockito.anyBoolean(), Mockito.any())).thenReturn(Mono.empty());
        Mockito.when(this.repository.saveReport(Mockito.any(), Mockito.any(), Mockito.any(), Mockito.any(), Mockito.any())).thenReturn(Mono.empty());
        RunRetentionManager manager = manager(2000, 30);

        manager.record(this.tenant, this.run, "x".repeat(5000), Map.of("steps", List.of())).block();

        Mockito.verify(this.repository).saveLog(Mockito.eq(this.tenant), Mockito.eq("job-1"), Mockito.eq("run-1"),
                Mockito.argThat(c -> c.getBytes(StandardCharsets.UTF_8).length <= 2000 && c.startsWith("[graal]")), Mockito.eq(true), Mockito.eq(NOW));
        Mockito.verify(this.repository).saveReport(this.tenant, "job-1", "run-1", "{\"steps\":[]}", NOW);

        Mockito.clearInvocations(this.repository);
        manager.record(this.tenant, this.run, "", Map.of("pas", "un document")).block();
        Mockito.verifyNoInteractions(this.repository);
    }

    @Test
    @DisplayName("a write failure does not fail the end of the run")
    void aFailedWriteDoesNotFail() {
        Mockito.when(this.repository.saveLog(Mockito.any(), Mockito.any(), Mockito.any(), Mockito.any(), Mockito.anyBoolean(), Mockito.any()))
                .thenReturn(Mono.error(new IllegalStateException("base unavailable")));

        manager(2000, 30).record(this.tenant, this.run, "line", null).block();
    }

    @Test
    @DisplayName("reading the database: timestamped lines in the API format, cursor on the last one, truncation line attached to the next")
    void storedLogsAreServedAsEntries() {
        Mockito.when(this.repository.findLog(this.tenant, "run-1")).thenReturn(Mono.just(
                "[graal] start of the log truncated: 10 bytes omitted\n2026-10-21T11:00:01.5Z first\n2026-10-21T11:00:02Z second\n"));

        var page = manager(2000, 30).findLogs(this.tenant, this.run).block();

        assertThat(page.getLogs()).extracting("message").containsExactly("[graal] start of the log truncated: 10 bytes omitted", "first", "second");
        assertThat(page.getLogs().get(0).getAt()).isEqualTo(this.run.getCreated());
        assertThat(page.getLogs().get(2).getAt()).isEqualTo(Instant.parse("2026-10-21T11:00:02Z"));
        assertThat(page.getCursor()).isNotBlank();
    }

    @Test
    @DisplayName("nothing in the database: empty read (the route then answers as before); without a report: 200 with empty lists")
    void nothingKept() {
        Mockito.when(this.repository.findLog(this.tenant, "run-1")).thenReturn(Mono.empty());
        Mockito.when(this.repository.findReport(this.tenant, "run-1")).thenReturn(Mono.empty());
        RunRetentionManager manager = manager(2000, 30);

        assertThat(manager.findLogs(this.tenant, this.run).block()).isNull();
        var report = manager.findReport(this.tenant, this.run).block();
        assertThat(report.getRunId()).isEqualTo("run-1");
        assertThat(report.isAvailable()).isFalse();
        assertThat(report.getSteps()).isEmpty();
    }

    @Test
    @DisplayName("purge: everything older than 30 days; 0 days disables the purge")
    void purgeIsThirtyDays() {
        Mockito.when(this.repository.purgeBefore(Mockito.any())).thenReturn(Mono.just(7L));
        Mockito.when(this.repository.purgeMeasuresBefore(Mockito.any())).thenReturn(Mono.just(0L));
        RunRetentionManager manager = manager(2000, 30);

        assertThat(manager.purgeExpired().block()).isEqualTo(7L);
        Mockito.verify(this.repository).purgeBefore(NOW.minus(Duration.ofDays(30)));

        Mockito.clearInvocations(this.repository);
        assertThat(manager(2000, 0).purgeExpired().block()).isZero();
        Mockito.verifyNoInteractions(this.repository);
    }

    @Test
    @DisplayName("deletion of a job, of several, of a run, of a tenant: the storage is purged; a failure does not fail the deletion")
    void forgetDelegatesAndNeverFails() {
        RunRetentionManager manager = manager(2000, 30);
        Mockito.when(this.repository.deleteForJobs(this.tenant, java.util.List.of("job-1"))).thenReturn(Mono.just(2L));
        Mockito.when(this.repository.deleteForJobs(this.tenant, java.util.List.of("a", "b"))).thenReturn(Mono.just(4L));
        Mockito.when(this.repository.deleteForRun(this.tenant, "run-1")).thenReturn(Mono.just(2L));
        Mockito.when(this.repository.deleteForTenant(this.tenant)).thenReturn(Mono.error(new IllegalStateException("base unavailable")));

        manager.forgetJob(this.tenant, "job-1").block();
        manager.forgetJobs(this.tenant, java.util.List.of("a", "b")).block();
        manager.forgetRun(this.tenant, "run-1").block();
        manager.forgetTenant(this.tenant).block(); // the failure is logged, not propagated

        Mockito.verify(this.repository).deleteForJobs(this.tenant, java.util.List.of("job-1"));
        Mockito.verify(this.repository).deleteForJobs(this.tenant, java.util.List.of("a", "b"));
        Mockito.verify(this.repository).deleteForRun(this.tenant, "run-1");
        Mockito.verify(this.repository).deleteForTenant(this.tenant);
    }
}
