// SPDX-License-Identifier: Apache-2.0
package graal.systems.system;

import java.time.Instant;

/**
 * Une échéance planifiée (R2.3, ADR 0018) : la ligne de {@code s_system.job_schedule}.
 *
 * @param jobId        l'identifiant de la CIBLE : un job ({@code kind} = {@value #JOB}) ou, depuis le
 *                     2026-10-06, un workflow ({@code kind} = {@value #WORKFLOW})
 * @param cron         l'expression cron UNIX ({@code CronSchedule#getCron()}, 5 champs)
 * @param timezone     l'identifiant {@code ZoneId} dans lequel l'expression est évaluée
 * @param nextFireAt   la prochaine échéance, en UTC
 * @param kind         {@value #JOB} ou {@value #WORKFLOW}
 * @param catchUp      la politique de rattrapage des échéances manquées : {@code none}, {@code last}
 *                     (défaut) ou {@code all} ({@code JobPlanning#fires})
 */
public record PlannedJob(String tenantId, String jobId, String cron, String timezone,
                         String infrastructureId, String deviceId, Instant nextFireAt,
                         String kind, String catchUp) {

    public static final String JOB = "job";
    public static final String WORKFLOW = "workflow";

    /** Une échéance de JOB à la politique par défaut ({@code last}) — la forme d'avant le 2026-10-06. */
    public PlannedJob(String tenantId, String jobId, String cron, String timezone,
                      String infrastructureId, String deviceId, Instant nextFireAt) {
        this(tenantId, jobId, cron, timezone, infrastructureId, deviceId, nextFireAt, JOB, "last");
    }

    public PlannedJob {
        kind = kind == null ? JOB : kind;
        catchUp = catchUp == null ? "last" : catchUp;
    }

    public boolean isWorkflow() {
        return WORKFLOW.equals(this.kind);
    }
}
