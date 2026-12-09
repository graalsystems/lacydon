// SPDX-License-Identifier: Apache-2.0
package graal.systems.system.domain;

import com.cronutils.model.time.ExecutionTime;
import graal.systems.system.CronSchedule;
import graal.systems.system.Crons;
import graal.systems.system.Job;
import graal.systems.system.PlannedJob;
import graal.systems.system.Schedule;
import graal.systems.system.Workflow;

import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;

/**
 * Le calcul des échéances d'un job ou d'un workflow planifié (R2.3, ADR 0018), sans état et sans
 * horloge implicite.
 *
 * <p><b>La prochaine échéance</b> est toujours la première STRICTEMENT après l'instant donné : après un
 * arrêt, elle est recalculée depuis maintenant.
 *
 * <p><b>Le rattrapage</b> (2026-10-06, `feat/planification-rattrapage`) : quand l'échéance réservée est
 * en retard (graal-api arrêté, leader perdu, planificateur en retard), {@link #fires} dit quelles
 * occurrences manquées donnent un run, selon la politique de la planification :
 * <ul>
 *   <li>{@value #NONE} : seulement une occurrence À L'HEURE (moins de {@code grace} de retard) — les
 *       manquées sont perdues ;</li>
 *   <li>{@value #LAST} (défaut) : la plus récente occurrence manquée, si elle est dans la fenêtre — un
 *       arrêt d'une nuit sur un job « toutes les minutes » donne UN run, pas 600 ;</li>
 *   <li>{@value #ALL} : chaque occurrence manquée dans la fenêtre, plafonnée à {@code max} (les plus
 *       récentes).</li>
 * </ul>
 * Au-delà de la fenêtre ({@code graal.system.planner.catch-up-window}, 24 h par défaut), rien n'est
 * rattrapé. Chaque run reçoit sa date LOGIQUE (l'occurrence), pas l'heure de son lancement.
 */
public final class JobPlanning {

    public static final String NONE = "none";
    public static final String LAST = "last";
    public static final String ALL = "all";
    public static final Set<String> POLICIES = Set.of(NONE, LAST, ALL);

    private JobPlanning() {
    }

    /** L'échéance suivante strictement après {@code after}, ou vide si l'expression n'en a plus. */
    public static Optional<Instant> nextFire(String cron, String timezone, Instant after) {
        ZoneId zone = ZoneId.of(timezone);
        return ExecutionTime.forCron(Crons.parse(cron))
                .nextExecution(ZonedDateTime.ofInstant(after, zone))
                .map(ZonedDateTime::toInstant);
    }

    /** L'échéance suivante d'une ligne déjà planifiée. */
    public static Optional<Instant> nextFire(PlannedJob planned, Instant after) {
        return nextFire(planned.cron(), planned.timezone(), after);
    }

    /**
     * Les occurrences de {@code cron} dans {@code [from, to]} (bornes comprises), dans l'ordre, au plus
     * {@code limit + 1} : l'appelant sait ainsi s'il y en a plus que {@code limit}.
     */
    public static List<Instant> occurrences(String cron, String timezone, Instant from, Instant to, int limit) {
        List<Instant> found = new ArrayList<>();
        Instant cursor = from.minusNanos(1);
        while (found.size() <= limit) {
            Optional<Instant> next = nextFire(cron, timezone, cursor);
            if (next.isEmpty() || next.get().isAfter(to)) {
                break;
            }
            found.add(next.get());
            cursor = next.get();
        }
        return found;
    }

    /**
     * Les dates logiques à lancer pour une échéance réservée DUE ({@code planned.nextFireAt() <= now}).
     *
     * @param grace  le retard normal d'un tic (deux intervalles du planificateur) : une occurrence moins
     *               en retard que cela est « à l'heure », pas manquée
     * @param window la fenêtre de rattrapage : rien de plus ancien que {@code now - window} n'est lancé
     * @param max    le plafond de la politique {@value #ALL}
     */
    public static List<Instant> fires(PlannedJob planned, Instant now, Duration grace, Duration window, int max) {
        Instant due = planned.nextFireAt();
        // Les occurrences entre l'échéance due et maintenant : au plus quelques-unes en marche normale.
        // On ne parcourt que la fenêtre (plus un), pas une année d'arrêt minute par minute.
        Instant oldest = now.minus(window);
        Instant from = due.isBefore(oldest) ? oldest : due;
        List<Instant> missed = occurrences(planned.cron(), planned.timezone(), from, now, Math.max(max, 1) * 4 + 1);
        if (missed.isEmpty()) {
            return List.of();
        }
        Instant latest = missed.getLast();
        boolean onTime = !latest.isBefore(now.minus(grace));
        return switch (policy(planned.catchUp())) {
            case NONE -> onTime ? List.of(latest) : List.of();
            case ALL -> missed.size() <= max ? missed : missed.subList(missed.size() - max, missed.size());
            default -> List.of(latest);
        };
    }

    /** La politique normalisée ; une valeur inconnue (ligne d'avant ou corrompue) vaut {@value #LAST}. */
    static String policy(String catchUp) {
        if (catchUp == null) {
            return LAST;
        }
        String p = catchUp.toLowerCase(Locale.ROOT);
        return POLICIES.contains(p) ? p : LAST;
    }

    /** Vrai si la politique demandée par un appelant est absente ou connue. */
    public static boolean isValidPolicy(String catchUp) {
        return catchUp == null || POLICIES.contains(catchUp.toLowerCase(Locale.ROOT));
    }

    /**
     * Refuse (400, {@code code}) une politique de rattrapage inconnue AVANT toute écriture : sinon la
     * valeur partait en base avec le job et la ligne de planification la lisait comme {@value #LAST}.
     */
    public static reactor.core.publisher.Mono<Void> checkCatchUp(Schedule schedule, graal.systems.system.StandardErrorCodes code) {
        if (schedule instanceof CronSchedule cron && !isValidPolicy(cron.getCatchUp())) {
            return reactor.core.publisher.Mono.error(code.wrapAsException("catch_up must be one of none, last, all"));
        }
        return reactor.core.publisher.Mono.empty();
    }

    /**
     * La ligne à écrire pour {@code job} : vide si le job n'est pas planifié par cron (il faut alors
     * SUPPRIMER sa ligne, pour qu'un PATCH qui retire le cron arrête bien les déclenchements).
     */
    public static Optional<PlannedJob> plan(String tenantId, Job job, Instant now) {
        return plan(tenantId, job.getId(), job.getSchedule(), PlannedJob.JOB, now);
    }

    /** La même chose pour un workflow (2026-10-06 : son cron n'était lu par personne). */
    public static Optional<PlannedJob> plan(String tenantId, Workflow workflow, Instant now) {
        return plan(tenantId, workflow.getId(), workflow.getSchedule(), PlannedJob.WORKFLOW, now);
    }

    private static Optional<PlannedJob> plan(String tenantId, String id, Schedule schedule, String kind, Instant now) {
        if (!(schedule instanceof CronSchedule cronSchedule) || cronSchedule.getCron() == null) {
            return Optional.empty();
        }
        String cron = cronSchedule.getCron().asString();
        String timezone = (cronSchedule.getTimezone() == null ? ZoneId.of("UTC") : cronSchedule.getTimezone()).getId();
        return nextFire(cron, timezone, now).map(next -> new PlannedJob(tenantId, id, cron, timezone,
                cronSchedule.getInfrastructureId(), cronSchedule.getDeviceId(), next, kind, policy(cronSchedule.getCatchUp())));
    }
}
