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
 * La raison NOMMÉE d'un run qui échoue faute de ticket Kerberos (ADR 0114, lot K1) : au lieu de « Oups... », l'événement
 * {@code failed} du run dit le code et ce qu'il veut dire, et le porte dans ses métadonnées ({@code reason}).
 *
 * <p>Source : le message de fin ({@code /dev/termination-log}) que {@code kerberos-ticket.sh} écrit dans ses deux
 * conteneurs — l'init-container {@code kinit} (premier ticket : le pod échoue avant le conteneur principal) et le
 * sidecar {@code krb5-renew} (renouvellement en échec au moment où le run échoue). Forme : {@code KERBEROS_<CODE>: <message
 * de kinit>}. Le message de kinit ne porte que des noms (principal, realm, fichier), jamais une clé.</p>
 */
final class KerberosRunFailures {

    static final String KINIT = "kinit";
    static final String RENEW = "krb5-renew";
    /** ADR 0114, lot K3b : l'init-container qui pose les jetons de délégation d'un Secret du cluster du client. */
    static final String TOKENS = "hadoop-tokens";

    /** Les codes du script, et ce qu'ils disent à l'utilisateur (anglais, comme les autres événements de run). */
    static final Map<String, String> CODES = graal.systems.system.KerberosFailures.CODES;

    private static final Pattern MESSAGE = Pattern.compile("^(KERBEROS_[A-Z_]{3,40}): ?(.*)$", Pattern.DOTALL);
    private static final int MAX = 400;

    /** Une panne nommée : son code, le message de kinit, le conteneur qui l'a vue. */
    record Failure(String code, String detail, String container) {

        /** Le message de l'événement {@code failed} du run. */
        String eventMessage() {
            String what = CODES.getOrDefault(this.code, "kinit failed");
            String head = KINIT.equals(this.container) ? "Kerberos ticket not obtained"
                    : TOKENS.equals(this.container) ? "Hadoop delegation tokens not mounted" : "Kerberos ticket renewal failed";
            return head + " (" + this.code + "): " + what + (this.detail.isBlank() ? "" : " — " + this.detail);
        }
    }

    private KerberosRunFailures() {
    }

    /** Un message de fin du script, ou rien (vide, autre forme, code inconnu). */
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
     * La panne Kerberos des pods du run, le plus récent d'abord : l'init-container {@code kinit} sorti en échec, sinon le
     * sidecar {@code krb5-renew} qui dit un renouvellement en échec (état courant ou précédent : il a pu redémarrer).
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
                    // L'état courant ; s'il ATTEND une relance (CrashLoopBackOff), le précédent : un pod de Deployment
                    // (JobManager, TaskManager de Flink) relance son init-container en échec, l'échec n'est plus que dans
                    // lastState (lot K1, 2026-11-23). Un kinit qui a fini par réussir, ou qui réessaie en ce moment, n'a
                    // pas (encore) de cause : revue sécurité du 2026-11-23, n° 5.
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
     * Un renouvellement en échec n'est LA raison d'un run en échec que si le ticket était échu quand le run a fini (sa
     * fin = celle du dernier conteneur ordinaire terminé) : sinon le run a échoué pour autre chose, ticket encore valide,
     * et l'événement garderait une fausse cause (contre-revue sécurité du 2026-11-22, B-5). Heure illisible : retenu.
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
