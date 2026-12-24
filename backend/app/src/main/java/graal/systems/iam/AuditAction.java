package graal.systems.iam;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import lombok.Builder;

import java.time.Instant;

/**
 * A row of the audit log of ACTIONS (R2.4, review of 2026-09-28 §1.10): who (human or
 * agent), when, on what, with what result. Table {@code s_iam.audit_action}, append-only.
 *
 * <p><strong>No sensitive data</strong>: neither request body, nor query string, nor
 * header, nor token, nor secret. The path is that of the request WITHOUT its query; the ids
 * are those of the resources, never their values.</p>
 *
 * @param principalType {@code USER} (a human, through the console), {@code CLIENT} (a machine token:
 *                      MCP agent, Application, identity) or {@code DEVICE}
 * @param principalId   the id under which RBAC checks the caller (internal user, or
 *                      {@code azp} of a machine token)
 * @param result        {@code ALLOWED} or {@code DENIED} (RBAC refusal); the HTTP status says the rest
 */
@Builder(toBuilder = true)
@JsonInclude(JsonInclude.Include.NON_NULL)
public record AuditAction(
        String id,
        @JsonProperty("tenant_id") String tenantId,
        Instant created,
        @JsonProperty("principal_type") String principalType,
        @JsonProperty("principal_id") String principalId,
        @JsonProperty("principal_name") String principalName,
        String azp,
        @JsonProperty("project_id") String projectId,
        @JsonProperty("resource_type") String resourceType,
        @JsonProperty("resource_id") String resourceId,
        String action,
        @JsonProperty("operation_id") String operationId,
        String method,
        String path,
        String result,
        @JsonProperty("http_status") Integer httpStatus,
        @JsonProperty("request_id") String requestId,
        String ip,
        /* F8.10 (2026-10-10): HUMAN, AGENT or DEVICE — who acted, deduced from the token (never from a header). */
        String actor,
        /* F8.10 (2026-10-10) : READ (GET, HEAD) ou WRITE. */
        String kind,
        /* 2026-12-05: the external reference set when a run is launched (POST /jobs/{id}/runs), otherwise absent. */
        @JsonProperty("external_ref") String externalRef) {

    public static final String ALLOWED = "ALLOWED";
    public static final String DENIED = "DENIED";

    public static final String HUMAN = "HUMAN";
    public static final String AGENT = "AGENT";
    public static final String DEVICE = "DEVICE";
    /** ADR 0121 §7: the tenant's directory, through its SCIM server (principal type AND actor). */
    public static final String SCIM = "SCIM";
    public static final String READ = "READ";
    public static final String WRITE = "WRITE";

    /**
     * The actor of a principal type: a USER token is a human (console, or a tool
     * that presents their own token); a CLIENT token is an agent (MCP server in
     * {@code client_credentials}, graal Application, identity of a job); a signed device is a
     * device. Also used to re-read the rows from before the {@code actor} column.
     */
    public static String actorOf(String principalType) {
        if (principalType == null) {
            return null;
        }
        return switch (principalType) {
            case "USER" -> HUMAN;
            case "DEVICE" -> DEVICE;
            case "SCIM" -> SCIM;
            default -> AGENT;
        };
    }

    /** The nature of an HTTP method: {@code GET} and {@code HEAD} read, the rest write. */
    public static String kindOf(String method) {
        return method == null ? null : ("GET".equals(method) || "HEAD".equals(method) ? READ : WRITE);
    }
}
