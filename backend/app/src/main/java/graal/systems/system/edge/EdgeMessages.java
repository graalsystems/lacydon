package graal.systems.system.edge;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Les messages du protocole v1 (§4) : champs communs {@code v, id, kind, tenant, device, at}, champs
 * propres au {@code kind} ({@code not_after} d'un {@code run}, {@code generation} d'un {@code desired})
 * au même niveau, puis {@code body}. Ce sont les OCTETS de ce JSON qui sont signés.
 */
public final class EdgeMessages {

    public static final int VERSION = 1;
    public static final String RUN = "run";
    public static final String CANCEL = "cancel";
    public static final String DESIRED = "desired";

    private EdgeMessages() {
    }

    private static Map<String, Object> header(String id, String kind, String tenant, String device, Instant at) {
        Map<String, Object> message = new LinkedHashMap<>();
        message.put("v", VERSION);
        message.put("id", id);
        message.put("kind", kind);
        message.put("tenant", tenant);
        message.put("device", device);
        message.put("at", at.toEpochMilli());
        return message;
    }

    /** {@code run} : {@code not_after} en secondes Unix (§4.1), {@code body = {run_id, job_id, project_id, spec}}. */
    public static byte[] run(String id, String tenant, String device, Instant at, Instant notAfter,
                             String runId, String jobId, String projectId, Map<String, Object> spec) {
        Map<String, Object> message = header(id, RUN, tenant, device, at);
        message.put("not_after", notAfter.getEpochSecond());
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("run_id", runId);
        body.put("job_id", jobId);
        body.put("project_id", projectId);
        body.put("spec", spec);
        message.put("body", body);
        return EdgeJson.write(message);
    }

    public static byte[] cancel(String id, String tenant, String device, Instant at, String runId) {
        Map<String, Object> message = header(id, CANCEL, tenant, device, at);
        message.put("body", Map.of("run_id", runId));
        return EdgeJson.write(message);
    }

    /** {@code desired} : l'état COMPLET des services voulus, {@code generation} croissante (§4.1). */
    public static byte[] desired(String id, String tenant, String device, Instant at, long generation, List<Map<String, Object>> services) {
        Map<String, Object> message = header(id, DESIRED, tenant, device, at);
        message.put("generation", generation);
        message.put("body", Map.of("services", services));
        return EdgeJson.write(message);
    }

    /** La taille de l'enveloppe signée d'un message de {@code payloadBytes} octets (base64 + signature DER ≤ 72 + kid). */
    public static long envelopeSize(int payloadBytes) {
        return 4L * ((payloadBytes + 2) / 3) + 128;
    }
}
