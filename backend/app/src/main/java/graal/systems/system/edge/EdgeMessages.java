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
 * The messages of protocol v1 (§4): common fields {@code v, id, kind, tenant, device, at}, fields
 * specific to the {@code kind} ({@code not_after} of a {@code run}, {@code generation} of a {@code desired})
 * at the same level, then {@code body}. It is the BYTES of this JSON that are signed.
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

    /** {@code run}: {@code not_after} in Unix seconds (§4.1), {@code body = {run_id, job_id, project_id, spec}}. */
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

    /** {@code desired}: the COMPLETE state of the wanted services, increasing {@code generation} (§4.1). */
    public static byte[] desired(String id, String tenant, String device, Instant at, long generation, List<Map<String, Object>> services) {
        Map<String, Object> message = header(id, DESIRED, tenant, device, at);
        message.put("generation", generation);
        message.put("body", Map.of("services", services));
        return EdgeJson.write(message);
    }

    /** The size of the signed envelope of a message of {@code payloadBytes} bytes (base64 + DER signature ≤ 72 + kid). */
    public static long envelopeSize(int payloadBytes) {
        return 4L * ((payloadBytes + 2) / 3) + 128;
    }
}
