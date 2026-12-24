package graal.systems.system.scheduler.k8s;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import io.fabric8.kubernetes.api.model.ContainerState;
import io.fabric8.kubernetes.api.model.ContainerStateTerminated;
import io.fabric8.kubernetes.api.model.ContainerStatus;
import io.fabric8.kubernetes.api.model.Pod;

import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The EXPLICIT reason of a run that fails for lack of a Kerberos ticket (ADR 0114, lot K1): instead of
 * "Oops...", the run's {@code failed} event says the code and what it means, and carries it in its metadata
 * ({@code reason}).
 *
 * <p>Source: the termination message ({@code /dev/termination-log}) that {@code kerberos-ticket.sh} writes in
 * its two containers — the {@code kinit} init container (first ticket: the pod fails before the main
 * container) and the {@code krb5-renew} sidecar (renewal failing when the run fails). Form: {@code
 * KERBEROS_<CODE>: <kinit message>}. The kinit message only carries names (principal, realm, file), never a
 * key.</p>
 */
final class KerberosRunFailures {

    static final String KINIT = "kinit";
    static final String RENEW = "krb5-renew";
    /** ADR 0114, lot K3b: the init container that places the delegation tokens of a Secret of the customer's cluster. */
    static final String TOKENS = "hadoop-tokens";

    /** The script's codes, and what they tell the user (English, like the other run events). */
    static final Map<String, String> CODES = graal.systems.system.KerberosFailures.CODES;

    private static final Pattern MESSAGE = Pattern.compile("^(KERBEROS_[A-Z_]{3,40}): ?(.*)$", Pattern.DOTALL);
    private static final int MAX = 400;

    /** A named failure: its code, the kinit message, the container that saw it. */
    record Failure(String code, String detail, String container) {

        /** The message of the run's {@code failed} event. */
        String eventMessage() {
            String what = CODES.getOrDefault(this.code, "kinit failed");
            String head = KINIT.equals(this.container) ? "Kerberos ticket not obtained"
                    : TOKENS.equals(this.container) ? "Hadoop delegation tokens not mounted" : "Kerberos ticket renewal failed";
            return head + " (" + this.code + "): " + what + (this.detail.isBlank() ? "" : " — " + this.detail);
        }
    }

    private KerberosRunFailures() {
    }

    /** A termination message of the script, or nothing (empty, another form, unknown code). */
    static Optional<Failure> parse(String terminationMessage, String container) {
        if (terminationMessage == null) {
            return Optional.empty();
        }
        Matcher m = MESSAGE.matcher(terminationMessage.strip());
        if (!m.matches() || !CODES.containsKey(m.group(1))) {
            return Optional.empty();
        }
        String detail = m.group(2).replaceAll("\\p{Cntrl}", " ").strip();
        return Optional.of(new Failure(m.group(1), detail.length() > MAX ? detail.substring(0, MAX) + "…" : detail, container));
    }

    /**
     * The Kerberos failure of the run's pods, most recent first: the {@code kinit} init container exited in
     * failure, otherwise the {@code krb5-renew} sidecar saying a renewal is failing (current or previous state:
     * it may have restarted).
     */
    static Optional<Failure> of(List<Pod> pods) {
        List<Pod> recent = pods.stream()
                .filter(p -> p.getStatus() != null && p.getStatus().getInitContainerStatuses() != null)
                .sorted(Comparator.comparing((Pod p) -> p.getMetadata() == null || p.getMetadata().getCreationTimestamp() == null
                        ? "" : p.getMetadata().getCreationTimestamp()).reversed())
                .toList();
        for (Pod pod : recent) {
            for (ContainerStatus status : pod.getStatus().getInitContainerStatuses()) {
                if (KINIT.equals(status.getName()) || TOKENS.equals(status.getName())) {
                    // The current state; if it is WAITING for a restart (CrashLoopBackOff), the previous one: a Deployment pod
                    // (JobManager, TaskManager of Flink) restarts its failed init container, the failure is then only in
                    // lastState (lot K1, 2026-11-23). A kinit that ended up succeeding, or that is retrying right now, has no
                    // cause (yet): security review of 2026-11-23, no. 5.
                    ContainerStateTerminated now = terminated(status.getState());
                    boolean waiting = status.getState() != null && status.getState().getWaiting() != null;
                    ContainerStateTerminated t = now != null ? now : waiting ? terminated(status.getLastState()) : null;
                    if (t != null && t.getExitCode() != null && t.getExitCode() != 0) {
                        String container = status.getName();
                        return parse(t.getMessage(), container).or(() -> Optional.of(
                                new Failure("KERBEROS_KINIT_FAILED", "exit code " + t.getExitCode(), container)));
                    }
                }
            }
            for (ContainerStatus status : pod.getStatus().getInitContainerStatuses()) {
                if (RENEW.equals(status.getName())) {
                    for (ContainerState state : java.util.Arrays.asList(status.getState(), status.getLastState())) {
                        ContainerStateTerminated t = terminated(state);
                        Optional<Failure> f = t == null ? Optional.empty() : parse(t.getMessage(), RENEW);
                        if (f.isPresent() && ticketExpiredBeforeTheRunEnded(f.get(), pod)) {
                            return f;
                        }
                    }
                }
            }
        }
        return Optional.empty();
    }

    private static final Pattern VALID_UNTIL = Pattern.compile("valid until (\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}Z)");

    /**
     * A failing renewal is THE reason of a failed run only if the ticket had expired when the run ended (its
     * end = that of the last ordinary container to terminate): otherwise the run failed for something else,
     * ticket still valid, and the event would keep a false cause (security counter-review of 2026-11-22, B-5).
     * Unreadable time: retained.
     */
    static boolean ticketExpiredBeforeTheRunEnded(Failure failure, Pod pod) {
        Matcher m = VALID_UNTIL.matcher(failure.detail());
        if (!m.find() || pod.getStatus() == null || pod.getStatus().getContainerStatuses() == null) {
            return true;
        }
        java.time.Instant validUntil;
        try {
            validUntil = java.time.Instant.parse(m.group(1));
        } catch (java.time.format.DateTimeParseException e) {
            return true;
        }
        Optional<java.time.Instant> ended = pod.getStatus().getContainerStatuses().stream()
                .map(s -> terminated(s.getState()))
                .filter(t -> t != null && t.getFinishedAt() != null)
                .map(t -> {
                    try {
                        return java.time.OffsetDateTime.parse(t.getFinishedAt()).toInstant();
                    } catch (java.time.format.DateTimeParseException e) {
                        return null;
                    }
                })
                .filter(java.util.Objects::nonNull)
                .max(Comparator.naturalOrder());
        return ended.map(end -> !end.isBefore(validUntil)).orElse(true);
    }

    private static ContainerStateTerminated terminated(ContainerState state) {
        return state == null ? null : state.getTerminated();
    }
}
