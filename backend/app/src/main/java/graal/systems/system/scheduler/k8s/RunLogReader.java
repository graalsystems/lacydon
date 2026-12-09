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
 * Le journal d'un run tel que Kubernetes le garde : <strong>tous</strong> les pods du run et
 * <strong>tous</strong> leurs conteneurs, init compris.
 *
 * <p>Avant : sur un pod étiqueté {@code pod_type}, seul le conteneur {@code <clé>-driver} était lu.
 * Les membres Spark distribué, le JobManager et les TaskManagers Flink et les conteneurs YARN
 * rendaient un journal vide sans le dire ; un échec dans un init container n'avait pas de journal du
 * tout. Un conteneur illisible ou bloqué ({@code ImagePullBackOff}…) le dit maintenant par une ligne
 * {@code [graal]} au lieu d'un journal vide.
 *
 * <p>Lecture bornée par conteneur ({@code limitBytes}) <em>depuis</em> le curseur : la lecture
 * suivante reprend où celle-ci s'est arrêtée. L'ancien {@code tailingLines(10000)} gardait la fin et
 * perdait le milieu sans le dire.
 */
@Slf4j
final class RunLogReader {

    /** Lecture d'un conteneur, {@code since} null : depuis le début ; {@code tailLines} 0 : sans borne de fin. */
    @FunctionalInterface
    interface ContainerLog {
        String read(String pod, String container, Instant since, int limitBytes, int tailLines) throws Exception;
    }

    /**
     * Une source déjà lue est relue par sa fin ({@code tailLines}) : avec {@code sinceTime} seul, le
     * kubelet parcourt le fichier depuis le début à chaque lecture ; avec {@code tailLines}, il repart
     * de la fin. Si toutes les lignes de cette fin sont nouvelles, il peut en manquer avant : on relit
     * alors depuis le curseur, borné en octets.
     */
    static final int TAIL_LINES = 2000;

    /** Attentes normales d'un conteneur qui démarre : rien à signaler. */
    private static final Set<String> STARTING = Set.of("ContainerCreating", "PodInitializing");

    private RunLogReader() {
    }

    static PagedLogs read(List<Pod> pods, String key, Instant runCreated, LogCursor cursor, int limitBytes, ContainerLog logs) {
        List<LogEntry> entries = new ArrayList<>();
        for (Pod pod : pods.stream().sorted(Comparator.comparing(p -> p.getMetadata().getName())).toList()) {
            entries.addAll(readPod(pod, key, runCreated, cursor, limitBytes, logs));
        }
        // Tri stable : dans une source, l'ordre du kubelet est gardé à horodatage égal.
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
            notice(entries, cursor, podSource, created, "pod non planifié : " + describe(unschedulable.get().getReason(), unschedulable.get().getMessage()));
            return entries;
        }

        List<Container> inits = Optional.ofNullable(pod.getSpec().getInitContainers()).orElse(List.of());
        List<Container> mains = Optional.ofNullable(pod.getSpec().getContainers()).orElse(List.of());
        Map<String, ContainerStatus> statuses = new HashMap<>();
        Optional.ofNullable(pod.getStatus()).ifPresent(s -> Stream.concat(
                        Optional.ofNullable(s.getInitContainerStatuses()).orElse(List.of()).stream(),
                        Optional.ofNullable(s.getContainerStatuses()).orElse(List.of()).stream())
                .forEach(c -> statuses.put(c.getName(), c)));

        for (Container container : Stream.concat(inits.stream(), mains.stream()).toList()) {
            String name = container.getName();
            boolean main = !inits.contains(container) && (mains.size() == 1 || name.equals(key + "-driver"));
            String source = main ? podSource : podSource + "/" + name.replace(key + "-", "");
            ContainerStatus status = statuses.get(name);
            if (status == null || (status.getState() != null && status.getState().getWaiting() != null
                    && (status.getLastState() == null || status.getLastState().getTerminated() == null))) {
                String reason = status == null || status.getState() == null || status.getState().getWaiting() == null
                        ? null : status.getState().getWaiting().getReason();
                if (reason != null && !STARTING.contains(reason)) {
                    notice(entries, cursor, source, created, "conteneur " + name + " en attente : "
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
                log.warn("Journal illisible : {}/{} : {}", podName, name, e.getMessage());
                notice(entries, cursor, source, created, "journal du conteneur " + name + " illisible : " + e.getMessage());
            }
        }
        return entries;
    }

    /** Les lignes nouvelles d'un conteneur ; lecture tronquée : la dernière ligne, coupée, attend la suivante. */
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
                // Sans horodatage (ne devrait pas arriver avec timestamps=true) : rattachée à la précédente.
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
