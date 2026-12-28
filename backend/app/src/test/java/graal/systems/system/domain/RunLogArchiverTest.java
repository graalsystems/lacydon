// SPDX-License-Identifier: Apache-2.0
package graal.systems.system.domain;

import graal.systems.core.Metadata;
import graal.systems.core.Tenant;
import graal.systems.system.Job;
import graal.systems.system.JobRun;
import graal.systems.system.LogCursor;
import graal.systems.system.LogEntry;
import graal.systems.system.LogLines;
import graal.systems.system.PagedLogs;
import graal.systems.system.adapter.JobRepositoryAdapter;
import graal.systems.system.adapter.JobSchedulerAdapter;
import graal.systems.system.adapter.RunLogArchiveAdapter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.IntStream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import reactor.core.publisher.Mono;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class RunLogArchiverTest {

    private static final Instant T = Instant.parse("2026-10-19T10:00:00Z");

    private final JobSchedulerAdapter scheduler = Mockito.mock(JobSchedulerAdapter.class);
    private final RunLogArchiveAdapter archive = Mockito.mock(RunLogArchiveAdapter.class);
    private final Tenant tenant = new Tenant();
    private final Job job = new Job();
    private final JobRun run = new JobRun();
    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    private RunLogArchiver archiver;

    private double archives(String outcome) {
        var counter = meters.find("graal.logs.archives").tag("outcome", outcome).counter();
        return counter == null ? 0 : counter.count();
    }

    @BeforeEach
    void setUp() {
        tenant.setMetadata(new Metadata());
        job.setId("job");
        job.setProjectId("prj");
        run.setId("run");
        StaticListableBeanFactory beans = new StaticListableBeanFactory();
        beans.addBean("archive", archive);
        when(archive.isSupported(any())).thenReturn(true);
        archiver = new RunLogArchiver(Mockito.mock(JobRepositoryAdapter.class), scheduler, beans.getBeanProvider(RunLogArchiveAdapter.class));
        archiver.setMeterRegistry(meters);
    }

    private static PagedLogs page(String cursor, String... messages) {
        PagedLogs logs = new PagedLogs();
        logs.setLogs(java.util.Arrays.stream(messages).map(m -> LogLines.entry(T, "driver", m, "info")).toList());
        logs.setCursor(cursor);
        return logs;
    }

    @Test
    @DisplayName("archive: the log read to the end, read after read, then stored")
    void archivesTheWholeLog() {
        when(scheduler.getLogs(any(), any(), any(), isNull())).thenReturn(Mono.just(page("c1", "a", "b")));
        when(scheduler.getLogs(any(), any(), any(), eq("c1"))).thenReturn(Mono.just(page("c2", "c")));
        when(scheduler.getLogs(any(), any(), any(), eq("c2"))).thenReturn(Mono.just(page("c2")));
        List<List<LogEntry>> written = new ArrayList<>();
        when(archive.write(any(), eq("prj"), eq("run"), anyList())).thenAnswer(i -> {
            written.add(i.getArgument(3));
            return Mono.empty();
        });

        archiver.archive(tenant, job, run).block(Duration.ofSeconds(5));

        assertThat(written).hasSize(1);
        assertThat(written.getFirst()).extracting(LogEntry::getMessage).containsExactly("a", "b", "c");
        assertThat(archives("archived")).as("graal.logs.archives{outcome=archived}").isEqualTo(1);
    }

    @Test
    @DisplayName("best-effort archive: S3 failing or unreadable log → nothing propagates, the run cleanup goes on")
    void neverFails() {
        when(scheduler.getLogs(any(), any(), any(), isNull())).thenReturn(Mono.just(page("c1", "a")));
        when(scheduler.getLogs(any(), any(), any(), eq("c1"))).thenReturn(Mono.just(page("c1")));
        when(archive.write(any(), any(), any(), anyList())).thenReturn(Mono.error(new IllegalStateException("S3 unreachable")));
        archiver.archive(tenant, job, run).block(Duration.ofSeconds(5));

        when(scheduler.getLogs(any(), any(), any(), isNull())).thenReturn(Mono.error(new IllegalStateException("apiserver")));
        archiver.archive(tenant, job, run).block(Duration.ofSeconds(5));
        assertThat(archives("failed")).as("graal.logs.archives{outcome=failed}").isEqualTo(2);
    }

    @Test
    @DisplayName("empty log (pods already gone) or tenant without object storage: nothing is written")
    void nothingToArchive() {
        when(scheduler.getLogs(any(), any(), any(), isNull())).thenReturn(Mono.just(page(null)));
        archiver.archive(tenant, job, run).block(Duration.ofSeconds(5));
        when(archive.isSupported(any())).thenReturn(false);
        archiver.archive(tenant, job, run).block(Duration.ofSeconds(5));
        verify(archive, never()).write(any(), any(), any(), anyList());
        assertThat(archives("empty")).isEqualTo(1);
        assertThat(archives("skipped")).isEqualTo(1);
    }

    @Test
    @DisplayName("reading the archive by cursor: same rules as live (source, timestamp, rank), bounded page")
    void pagesTheArchiveWithTheCursor() {
        List<LogEntry> entries = new ArrayList<>(List.of(
                LogLines.entry(T, "driver", "a", "info"),
                LogLines.entry(T, "driver", "b", "info"),
                LogLines.entry(T, "worker-0", "w", "info"),
                LogLines.entry(T.plusSeconds(1), "driver", "c", "info")));
        PagedLogs first = RunLogArchiver.page(entries, LogCursor.parse(null));
        assertThat(first.getLogs()).hasSize(4);

        String afterA = LogCursor.start().advance(List.of(entries.getFirst())).encode();
        PagedLogs rest = RunLogArchiver.page(entries, LogCursor.parse(afterA));
        assertThat(rest.getLogs()).extracting(LogEntry::getMessage).containsExactly("b", "w", "c");
        assertThat(RunLogArchiver.page(entries, LogCursor.parse(rest.getCursor())).getLogs()).isEmpty();

        List<LogEntry> many = IntStream.range(0, RunLogArchiver.PAGE + 5).mapToObj(i -> LogLines.entry(T.plusMillis(i), "driver", "l" + i, "info")).toList();
        PagedLogs bounded = RunLogArchiver.page(many, LogCursor.parse(null));
        assertThat(bounded.getLogs()).hasSize(RunLogArchiver.PAGE);
        assertThat(RunLogArchiver.page(many, LogCursor.parse(bounded.getCursor())).getLogs()).hasSize(5);
    }

    @Test
    @DisplayName("whole log of a finished run: the archive if it exists, otherwise Kubernetes")
    void fullLogPrefersTheArchive() {
        run.setStatus("complete");
        when(archive.read(any(), eq("prj"), eq("run"))).thenReturn(Mono.just(List.of(LogLines.entry(T, "driver", "archived", "info"))));
        assertThat(archiver.fullLog(tenant, job, run).block()).extracting(LogEntry::getMessage).containsExactly("archived");
        verify(scheduler, never()).getLogs(any(), any(), any(), any());

        when(archive.read(any(), any(), any())).thenReturn(Mono.empty());
        when(scheduler.getLogs(any(), any(), any(), isNull())).thenReturn(Mono.just(page("c1", "direct")));
        when(scheduler.getLogs(any(), any(), any(), eq("c1"))).thenReturn(Mono.just(page("c1")));
        assertThat(archiver.fullLog(tenant, job, run).block()).extracting(LogEntry::getMessage).containsExactly("direct");
    }

    @Test
    @DisplayName("whole log of a run that is not over: Kubernetes first, the archive of a cancel that failed only without it")
    void fullLogOfARunThatGoesOnIsReadLive() {
        run.setStatus("running");
        when(archive.read(any(), eq("prj"), eq("run"))).thenReturn(Mono.just(List.of(LogLines.entry(T, "driver", "before the cancel", "info"))));
        when(scheduler.getLogs(any(), any(), any(), isNull())).thenReturn(Mono.just(page("c1", "before the cancel", "since")));
        when(scheduler.getLogs(any(), any(), any(), eq("c1"))).thenReturn(Mono.just(page("c1")));
        assertThat(archiver.fullLog(tenant, job, run).block()).extracting(LogEntry::getMessage).containsExactly("before the cancel", "since");

        when(scheduler.getLogs(any(), any(), any(), isNull())).thenReturn(Mono.error(new IllegalStateException("apiserver")));
        assertThat(archiver.fullLog(tenant, job, run).block()).extracting(LogEntry::getMessage).containsExactly("before the cancel");
        when(scheduler.getLogs(any(), any(), any(), isNull())).thenReturn(Mono.just(page(null)));
        assertThat(archiver.fullLog(tenant, job, run).block()).extracting(LogEntry::getMessage).containsExactly("before the cancel");

        when(archive.read(any(), any(), any())).thenReturn(Mono.empty());
        assertThat(archiver.fullLog(tenant, job, run).block()).as("nothing anywhere").isEmpty();
        when(scheduler.getLogs(any(), any(), any(), isNull())).thenReturn(Mono.error(new IllegalStateException("apiserver")));
        assertThatThrownBy(() -> archiver.fullLog(tenant, job, run).block()).hasMessageContaining("apiserver");
    }
}
