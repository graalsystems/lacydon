// SPDX-License-Identifier: Apache-2.0
package graal.systems.system.domain.notifications;

import graal.systems.core.Tenant;
import graal.systems.system.Job;
import graal.systems.system.JobRun;
import graal.systems.system.Workflow;
import graal.systems.system.WorkflowRun;
import org.apache.commons.lang3.StringUtils;
import tools.jackson.databind.json.JsonMapper;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Ce que dit une alerte de run (2026-10-10, registre F3.10), le même contenu pour toutes les
 * destinations : le corps JSON d'un webhook ou d'un Event Hub, le texte d'un courriel. Avant, un
 * webhook partait SANS corps (ni run, ni statut) et un courriel tenait en une ligne.
 *
 * <p>{@code event} : {@code run.started}, {@code run.complete}, {@code run.failed}, ou
 * {@code workflow_run.*}. Jamais de secret, de paramètre ni de métadonnée du run.
 */
public final class AlertPayload {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private AlertPayload() {
    }

    static String status(String phase) {
        return switch (phase) {
            case "start" -> "started";
            case "success" -> "complete";
            default -> "failed";
        };
    }

    public static Map<String, Object> of(Tenant tenant, Job job, JobRun run, String phase, String console) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("event", "run." + status(phase));
        out.put("tenant_id", tenant.getId());
        put(out, "project_id", job.getProjectId());
        put(out, "job_id", job.getId());
        put(out, "job_name", job.getName());
        put(out, "run_id", run.getId());
        put(out, "run_name", run.getName());
        put(out, "status", run.getStatus() == null ? status(phase) : run.getStatus());
        out.put("at", Instant.now().toString());
        if (StringUtils.isNotBlank(console) && job.getProjectId() != null) {
            out.put("url", StringUtils.removeEnd(console, "/") + "/" + tenant.getId() + "/projects/" + job.getProjectId()
                    + "/jobs/" + job.getId() + "/runs/" + run.getId());
        }
        return out;
    }

    public static Map<String, Object> of(Tenant tenant, Workflow workflow, WorkflowRun run, String phase, String console) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("event", "workflow_run." + status(phase));
        out.put("tenant_id", tenant.getId());
        put(out, "project_id", workflow.getProjectId());
        put(out, "workflow_id", workflow.getId());
        put(out, "workflow_name", workflow.getName());
        put(out, "run_id", run.getId());
        put(out, "run_name", run.getName());
        put(out, "status", run.getStatus() == null ? status(phase) : run.getStatus());
        out.put("at", Instant.now().toString());
        if (StringUtils.isNotBlank(console) && workflow.getProjectId() != null) {
            out.put("url", StringUtils.removeEnd(console, "/") + "/" + tenant.getId() + "/projects/" + workflow.getProjectId()
                    + "/workflows/" + workflow.getId() + "/runs/" + run.getId());
        }
        return out;
    }

    /**
     * Une alerte de SLA (lot L5, 2026-10-21). {@code type} : {@code late}, {@code slow}, {@code failed},
     * {@code recovered}. {@code target_kind} : {@code job} ou {@code workflow}. {@code detail} : une phrase
     * (seuil franchi), sans donnée du run. Les clés {@code job_name}/{@code workflow_name} et {@code status}
     * sont celles que le sujet et le texte des courriels lisent déjà.
     */
    public static Map<String, Object> sla(Tenant tenant, String kind, String projectId, String targetId, String name,
                                          String type, String detail, Instant at, String console) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("event", "sla." + type);
        out.put("tenant_id", tenant.getId());
        put(out, "project_id", projectId);
        out.put("target_kind", kind);
        out.put(kind + "_id", targetId);
        put(out, kind + "_name", name);
        out.put("status", type);
        put(out, "detail", detail);
        out.put("at", at.toString());
        if (StringUtils.isNotBlank(console) && projectId != null) {
            out.put("url", StringUtils.removeEnd(console, "/") + "/" + tenant.getId() + "/projects/" + projectId
                    + "/" + kind + "s/" + targetId);
        }
        return out;
    }

    private static void put(Map<String, Object> out, String key, Object value) {
        if (value != null) {
            out.put(key, value);
        }
    }

    public static String json(Map<String, Object> payload) {
        return JSON.writeValueAsString(payload);
    }

    /** Le sujet par défaut d'un courriel : {@code [graal] Job « nom » : failed}. */
    public static String subject(Map<String, Object> payload) {
        boolean workflow = String.valueOf(payload.get("event")).startsWith("workflow_run") || "workflow".equals(payload.get("target_kind"));
        Object name = payload.getOrDefault(workflow ? "workflow_name" : "job_name", payload.get(workflow ? "workflow_id" : "job_id"));
        return "[graal] " + (workflow ? "Workflow" : "Job") + " « " + name + " » : " + payload.get("status");
    }

    /** Le texte d'un courriel : une ligne par champ, dans l'ordre. */
    public static String text(Map<String, Object> payload) {
        StringBuilder text = new StringBuilder(subject(payload).substring("[graal] ".length())).append("\n\n");
        payload.forEach((k, v) -> text.append(k).append(" : ").append(v).append('\n'));
        return text.toString();
    }
}
