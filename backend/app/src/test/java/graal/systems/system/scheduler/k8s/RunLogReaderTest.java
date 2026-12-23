// SPDX-License-Identifier: Apache-2.0
package graal.systems.system.scheduler.k8s;

import graal.systems.system.LogCursor;
import graal.systems.system.LogEntry;
import graal.systems.system.PagedLogs;
import io.fabric8.kubernetes.api.model.ContainerStatusBuilder;
import io.fabric8.kubernetes.api.model.Pod;
import io.fabric8.kubernetes.api.model.PodBuilder;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;

class RunLogReaderTest {

    private static final String KEY = "k";
    private static final Instant CREATED = Instant.parse("2026-10-19T10:00:00Z");

    /** Fake kubelet: one log per "pod/container", filtered by sinceTime like the real one. */
    private static final class Kubelet implements RunLogReader.ContainerLog {
        final Map<String, String> logs = new HashMap<>();
        final List<String> reads = new ArrayList<>();

        @Override
        public String read(String pod, String container, Instant since, int limitBytes, int tailLines) {
            reads.add(pod + "/" + container + (tailLines > 0 ? "@tail" : ""));
            String all = logs.get(pod + "/" + container);
            if (all == null) {
                throw new IllegalStateException("container " + container + " is not valid for pod " + pod);
            }
            List<String> lines = List.of(all.split("\n"));
            if (tailLines > 0 && lines.size() > tailLines) {
                lines = lines.subList(lines.size() - tailLines, lines.size());
            }
            StringBuilder out = new StringBuilder();
            for (String line : lines) {
                if (since == null || !Instant.parse(line.substring(0, line.indexOf(' '))).isBefore(since)) {
                    out.append(line).append('\n');
                }
            }
            return out.length() > limitBytes ? out.substring(0, limitBytes) : out.toString();
        }
    }

    private static Pod pod(String name, List<String> inits, List<String> containers) {
        PodBuilder pod = new PodBuilder().withNewMetadata().withName(name).withCreationTimestamp(CREATED.toString()).endMetadata()
                .withNewSpec().endSpec().withNewStatus().endStatus();
        inits.forEach(c -> pod.editSpec().addNewInitContainer().withName(c).endInitContainer().endSpec()
                .editStatus().addToInitContainerStatuses(new ContainerStatusBuilder().withName(c)
                        .withNewState().withNewTerminated().withExitCode(0).endTerminated().endState().build()).endStatus());
        containers.forEach(c -> pod.editSpec().addNewContainer().withName(c).endContainer().endSpec()
                .editStatus().addToContainerStatuses(new ContainerStatusBuilder().withName(c)
                        .withNewState().withNewRunning().endRunning().endState().build()).endStatus());
        return pod.build();
    }

    private static String sources(PagedLogs logs) {
        return String.join(",", logs.getLogs().stream().map(LogEntry::getSource).distinct().sorted().toList());
    }

    @Test
    @DisplayName("distributed Spark: master, workers and init containers are read (before: empty, without saying so)")
    void readsEveryContainerOfEveryPod() {
        Kubelet kubelet = new Kubelet();
        kubelet.logs.put("k-abcde/fetch-job-xml", "2026-10-19T10:00:01Z fetched\n");
        kubelet.logs.put("k-abcde/k-driver", "2026-10-19T10:00:02Z driver up\n");
        kubelet.logs.put("k-abcde/k-sidecar", "2026-10-19T10:00:02.5Z sidecar\n");
        kubelet.logs.put("k-master/k-master", "2026-10-19T10:00:03Z master up\n");
        kubelet.logs.put("k-worker-0/k-worker", "2026-10-19T10:00:04Z WARN worker slow\n");
        List<Pod> pods = List.of(
                pod("k-abcde", List.of("fetch-job-xml"), List.of("k-driver", "k-sidecar")),
                pod("k-master", List.of(), List.of("k-master")),
                pod("k-worker-0", List.of(), List.of("k-worker")));

        PagedLogs logs = RunLogReader.read(pods, KEY, CREATED, LogCursor.start(), 1 << 20, kubelet);

        assertThat(sources(logs)).isEqualTo("abcde,abcde/fetch-job-xml,abcde/sidecar,master,worker-0");
        assertThat(logs.getLogs()).extracting(LogEntry::getMessage)
                .as("merged by timestamp").containsExactly("fetched", "driver up", "sidecar", "master up", "WARN worker slow");
        assertThat(logs.getLogs().get(4).getLevel()).isEqualTo("warn");
    }

    @Test
    @DisplayName("next read with the cursor: nothing re-read, lines with the same timestamp arrive")
    void cursorFollowsEachSource() {
        Kubelet kubelet = new Kubelet();
        kubelet.logs.put("k-abcde/k-driver", "2026-10-19T10:00:02Z a\n2026-10-19T10:00:02Z b\n");
        List<Pod> pods = List.of(pod("k-abcde", List.of(), List.of("k-driver")));
        PagedLogs first = RunLogReader.read(pods, KEY, CREATED, LogCursor.start(), 1 << 20, kubelet);
        assertThat(first.getLogs()).extracting(LogEntry::getMessage).containsExactly("a", "b");

        kubelet.logs.put("k-abcde/k-driver", "2026-10-19T10:00:02Z a\n2026-10-19T10:00:02Z b\n2026-10-19T10:00:02Z c\n2026-10-19T10:00:03Z d\n");
        PagedLogs second = RunLogReader.read(pods, KEY, CREATED, LogCursor.parse(first.getCursor()), 1 << 20, kubelet);
        assertThat(second.getLogs()).extracting(LogEntry::getMessage).containsExactly("c", "d");

        PagedLogs third = RunLogReader.read(pods, KEY, CREATED, LogCursor.parse(second.getCursor()), 1 << 20, kubelet);
        assertThat(third.getLogs()).isEmpty();
        assertThat(third.getCursor()).isEqualTo(second.getCursor());
    }

    @Test
    @DisplayName("bounded read: the cut line waits for the next read, the middle is no longer lost")
    void boundedReadResumes() {
        Kubelet kubelet = new Kubelet();
        StringBuilder all = new StringBuilder();
        for (int i = 0; i < 10; i++) {
            all.append("2026-10-19T10:00:0").append(i).append("Z line-").append(i).append('\n');
        }
        kubelet.logs.put("k-abcde/k-driver", all.toString());
        List<Pod> pods = List.of(pod("k-abcde", List.of(), List.of("k-driver")));
        List<String> seen = new ArrayList<>();
        LogCursor cursor = LogCursor.start();
        for (int i = 0; i < 20 && seen.size() < 10; i++) {
            PagedLogs page = RunLogReader.read(pods, KEY, CREATED, cursor, 70, kubelet);
            page.getLogs().forEach(l -> seen.add(l.getMessage()));
            cursor = LogCursor.parse(page.getCursor());
        }
        assertThat(seen).containsExactly("line-0", "line-1", "line-2", "line-3", "line-4", "line-5", "line-6", "line-7", "line-8", "line-9");
    }

    @Test
    @DisplayName("image not found, pod not scheduled, unreadable log: a [graal] line instead of an empty log")
    void blockedContainersSaySo() {
        Pod pulling = new PodBuilder(pod("k-abcde", List.of(), List.of())).editSpec().addNewContainer().withName("k-driver").endContainer().endSpec()
                .editStatus().addToContainerStatuses(new ContainerStatusBuilder().withName("k-driver")
                        .withNewState().withNewWaiting().withReason("ImagePullBackOff").withMessage("image missing").endWaiting().endState().build())
                .endStatus().build();
        Pod creating = new PodBuilder(pod("k-fghij", List.of(), List.of())).editSpec().addNewContainer().withName("k-driver").endContainer().endSpec()
                .editStatus().addToContainerStatuses(new ContainerStatusBuilder().withName("k-driver")
                        .withNewState().withNewWaiting().withReason("ContainerCreating").endWaiting().endState().build())
                .endStatus().build();
        Pod pending = new PodBuilder(pod("k-pend", List.of(), List.of("k-driver"))).editStatus()
                .addNewCondition().withType("PodScheduled").withStatus("False").withReason("Unschedulable").withMessage("0/3 nodes").endCondition()
                .endStatus().build();
        Pod broken = pod("k-broken", List.of(), List.of("k-driver"));
        Kubelet kubelet = new Kubelet();

        PagedLogs logs = RunLogReader.read(List.of(pulling, creating, pending, broken), KEY, CREATED, LogCursor.start(), 1 << 20, kubelet);

        assertThat(logs.getLogs()).extracting(LogEntry::getMessage).containsExactlyInAnyOrder(
                "[graal] container k-driver waiting: ImagePullBackOff — image missing",
                "[graal] pod not scheduled: Unschedulable — 0/3 nodes",
                "[graal] log of container k-driver unreadable: container k-driver is not valid for pod k-broken");
        assertThat(logs.getLogs()).allMatch(l -> "warn".equals(l.getLevel()));
        assertThat(kubelet.reads).as("a waiting container is not read").containsExactly("k-broken/k-driver");

        PagedLogs again = RunLogReader.read(List.of(pulling, pending), KEY, CREATED, LogCursor.parse(logs.getCursor()), 1 << 20, kubelet);
        assertThat(again.getLogs()).as("reported once").isEmpty();
    }

    @Test
    @DisplayName("resume from the end of the log; more new lines than the tail read: full re-read, nothing lost")
    void tailThenFullReadOnGap() {
        Kubelet kubelet = new Kubelet();
        kubelet.logs.put("k-abcde/k-driver", "2026-10-19T10:00:00Z first\n");
        List<Pod> pods = List.of(pod("k-abcde", List.of(), List.of("k-driver")));
        PagedLogs first = RunLogReader.read(pods, KEY, CREATED, LogCursor.start(), 1 << 24, kubelet);
        assertThat(kubelet.reads).containsExactly("k-abcde/k-driver");

        StringBuilder all = new StringBuilder("2026-10-19T10:00:00Z first\n");
        int burst = RunLogReader.TAIL_LINES + 500;
        for (int i = 0; i < burst; i++) {
            all.append(CREATED.plusSeconds(1).plusMillis(i)).append(" burst-").append(i).append('\n');
        }
        kubelet.logs.put("k-abcde/k-driver", all.toString());
        kubelet.reads.clear();
        PagedLogs second = RunLogReader.read(pods, KEY, CREATED, LogCursor.parse(first.getCursor()), 1 << 24, kubelet);
        assertThat(kubelet.reads).containsExactly("k-abcde/k-driver@tail", "k-abcde/k-driver");
        assertThat(second.getLogs()).hasSize(burst);
        assertThat(second.getLogs().get(0).getMessage()).isEqualTo("burst-0");

        kubelet.reads.clear();
        RunLogReader.read(pods, KEY, CREATED, LogCursor.parse(second.getCursor()), 1 << 24, kubelet);
        assertThat(kubelet.reads).as("nothing new: the tail is enough").containsExactly("k-abcde/k-driver@tail");
    }
}
