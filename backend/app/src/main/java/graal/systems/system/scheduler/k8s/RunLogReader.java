// SPDX-License-Identifier: Apache-2.0
package graal.systems.system.scheduler.k8s;

import graal.systems.system.LogCursor;
import graal.systems.system.LogEntry;
import graal.systems.system.LogLines;
import graal.systems.system.PagedLogs;
import io.fabric8.kubernetes.api.model.Container;
import io.fabric8.kubernetes.api.model.ContainerStatus;
import io.fabric8.kubernetes.api.model.Pod;
import io.fabric8.kubernetes.api.model.PodCondition;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Stream;
import lombok.extern.slf4j.Slf4j;

/**
 * A run's log as Kubernetes keeps it: <strong>all</strong> the pods of the run and
 * <strong>all</strong> their containers, init included.
 *
 * <p>Before: on a pod labeled {@code pod_type}, only the {@code <key>-driver} container was read.
 * Distributed Spark members, the Flink JobManager and TaskManagers and YARN containers
 * returned an empty log without saying so; a failure in an init container had no log at
 * all. An unreadable or stuck container ({@code ImagePullBackOff}…) now says so with a
 * {@code [graal]} line instead of an empty log.
 *
 * <p>Reading bounded per container ({@code limitBytes}) <em>from</em> the cursor: the next
 * read resumes where this one stopped. The old {@code tailingLines(10000)} kept the end and
 * lost the middle without saying so.
 */
@Slf4j
final class RunLogReader {

    /** Reading a container, {@code since} null: from the beginning; {@code tailLines} 0: no tail bound. */
    @FunctionalInterface
    interface ContainerLog {
        String read(String pod, String container, Instant since, int limitBytes, int tailLines) throws Exception;
    }

    /**
     * A source already read is re-read from its end ({@code tailLines}): with {@code sinceTime} alone, the
     * kubelet goes through the file from the beginning on every read; with {@code tailLines}, it starts
     * from the end. If all the lines of that tail are new, some may be missing before them: we then re-read
     * from the cursor, bounded in bytes.
     */
    static final int TAIL_LINES = 2000;

    /** Normal waiting states of a starting container: nothing to report. */
    private static final Set<String> STARTING = Set.of("ContainerCreating", "PodInitializing");

    private RunLogReader() {
    }

    static PagedLogs read(List<Pod> pods, String key, Instant runCreated, LogCursor cursor, int limitBytes, ContainerLog logs) {
        List<LogEntry> entries = new ArrayList<>();
        for (Pod pod : pods.stream().sorted(Comparator.comparing(p -> p.getMetadata().getName())).toList()) {
            entries.addAll(readPod(pod, key, runCreated, cursor, limitBytes, logs));
        }
        // Stable sort: within a source, the kubelet's order is kept for equal timestamps.
        entries.sort(Comparator.comparing(LogEntry::getAt));
        PagedLogs result = new PagedLogs();
        result.setLogs(entries);
        result.setCursor(cursor.advance(entries).encode());
        return result;
    }

    private static List<LogEntry> readPod(Pod pod, String key, Instant runCreated, LogCursor cursor, int limitBytes, ContainerLog logs) {
        String podName = pod.getMetadata().getName();
        String podSource = podName.replace(key + "-", "");
        Instant created = Optional.ofNullable(pod.getMetadata().getCreationTimestamp()).map(Instant::parse).orElse(runCreated);
        List<LogEntry> entries = new ArrayList<>();

        Optional<PodCondition> unschedulable = Optional.ofNullable(pod.getStatus()).map(s -> s.getConditions()).stream()
                .flatMap(List::stream)
                .filter(c -> "PodScheduled".equals(c.getType()) && "False".equals(c.getStatus()))
                .findFirst();
        if (unschedulable.isPresent()) {
            notice(entries, cursor, podSource, created, "pod not scheduled: " + describe(unschedulable.get().getReason(), unschedulable.get().getMessage()));
            return entries;
        }

        List<Container> inits = Optional.ofNullable(pod.getSpec().getInitContainers()).orElse(List.of());
        List<Container> currentLines = Optional.ofNullable(pod.getSpec().getContainers()).orElse(List.of());
        Map<String, ContainerStatus> statuses = new HashMap<>();
        Optional.ofNullable(pod.getStatus()).ifPresent(s -> Stream.concat(
                        Optional.ofNullable(s.getInitContainerStatuses()).orElse(List.of()).stream(),
                        Optional.ofNullable(s.getContainerStatuses()).orElse(List.of()).stream())
                .forEach(c -> statuses.put(c.getName(), c)));

        for (Container container : Stream.concat(inits.stream(), currentLines.stream()).toList()) {
            String name = container.getName();
            boolean main = !inits.contains(container) && (currentLines.size() == 1 || name.equals(key + "-driver"));
            String source = main ? podSource : podSource + "/" + name.replace(key + "-", "");
            ContainerStatus status = statuses.get(name);
            if (status == null || (status.getState() != null && status.getState().getWaiting() != null
                    && (status.getLastState() == null || status.getLastState().getTerminated() == null))) {
                String reason = status == null || status.getState() == null || status.getState().getWaiting() == null
                        ? null : status.getState().getWaiting().getReason();
                if (reason != null && !STARTING.contains(reason)) {
                    notice(entries, cursor, source, created, "container " + name + " waiting: "
                            + describe(reason, status.getState().getWaiting().getMessage()));
                }
                continue;
            }
            Instant since = Optional.ofNullable(cursor.since(source)).orElse(runCreated);
            boolean resumed = cursor.since(source) != null;
            try {
                List<LogEntry> read = lines(logs.read(podName, name, since, limitBytes, resumed ? TAIL_LINES : 0), source, cursor, limitBytes);
                if (resumed && read.size() >= TAIL_LINES) {
                    read = lines(logs.read(podName, name, since, limitBytes, 0), source, cursor, limitBytes);
                }
                entries.addAll(read);
            } catch (Exception e) {
                log.warn("Unreadable log: {}/{}: {}", podName, name, e.getMessage());
                notice(entries, cursor, source, created, "log of container " + name + " unreadable: " + e.getMessage());
            }
        }
        return entries;
    }

    /** The new lines of a container; truncated read: the last line, cut off, waits for the next one. */
    static List<LogEntry> lines(String raw, String source, LogCursor cursor, int limitBytes) {
        if (raw == null || raw.isEmpty()) {
            return List.of();
        }
        String[] split = raw.split("\n", -1);
        int count = split.length;
        if (raw.endsWith("\n")) {
            count--;
        } else if (raw.getBytes(StandardCharsets.UTF_8).length >= limitBytes && count > 1) {
            count--;
        }
        List<LogEntry> entries = new ArrayList<>();
        Instant previous = null;
        int rank = 0;
        for (int i = 0; i < count; i++) {
            String line = split[i].endsWith("\r") ? split[i].substring(0, split[i].length() - 1) : split[i];
            Instant at = LogLines.timestamp(line);
            String message = at == null ? line : LogLines.message(line);
            if (at == null) {
                // Without a timestamp (should not happen with timestamps=true): attached to the previous one.
                if (previous == null) {
                    continue;
                }
                at = previous;
            }
            rank = at.equals(previous) ? rank + 1 : 0;
            previous = at;
            if (cursor.accepts(source, at, rank)) {
                entries.add(LogLines.entry(at, source, message, LogLines.level(message)));
            }
        }
        return entries;
    }

    private static void notice(List<LogEntry> entries, LogCursor cursor, String source, Instant at, String message) {
        if (cursor.accepts(source, at, 0)) {
            entries.add(LogLines.entry(at, source, "[graal] " + message, "warn"));
        }
    }

    private static String describe(String reason, String message) {
        return message == null || message.isBlank() ? String.valueOf(reason) : reason + " — " + message;
    }
}
