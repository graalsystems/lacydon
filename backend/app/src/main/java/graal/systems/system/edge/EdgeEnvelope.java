package graal.systems.system.edge;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import tools.jackson.databind.JsonNode;

import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * L'enveloppe signée du protocole v1 (§3), dans les deux sens :
 * {@code {"payload": b64(octets), "sig": b64(DER ECDSA P-256/SHA-256 sur CES octets), "kid": …}}. On
 * signe les octets transmis, sans canonicalisation JSON.
 */
public record EdgeEnvelope(byte[] payload, byte[] sig, String kid) {

    /** L'enveloppe la plus grosse qu'on lit (l'agent applique la même borne). */
    public static final int MAX_BYTES = 1024 * 1024;

    /** Signe {@code payload} par la clé de la plateforme. */
    public static EdgeEnvelope sign(EdgeKeys keys, byte[] payload) {
        return new EdgeEnvelope(payload, keys.sign(payload), keys.kid());
    }

    public byte[] toJson() {
        Map<String, String> json = new LinkedHashMap<>();
        json.put("payload", Base64.getEncoder().encodeToString(this.payload));
        json.put("sig", Base64.getEncoder().encodeToString(this.sig));
        json.put("kid", this.kid);
        return EdgeJson.write(json);
    }

    /**
     * @throws EdgeProtocolException {@code ENVELOPE_INVALID} : trop gros, pas du JSON, champ absent ou
     *                               pas en base64
     */
    public static EdgeEnvelope parse(byte[] json) {
        if (json == null || json.length == 0 || json.length > MAX_BYTES) {
            throw new EdgeProtocolException("ENVELOPE_INVALID", "empty or larger than " + MAX_BYTES + " bytes");
        }
        JsonNode node = EdgeJson.read(json);
        if (node == null || !node.isObject()) {
            throw new EdgeProtocolException("ENVELOPE_INVALID", "not a JSON object");
        }
        JsonNode payload = node.get("payload");
        JsonNode sig = node.get("sig");
        JsonNode kid = node.get("kid");
        if (payload == null || !payload.isString() || sig == null || !sig.isString() || kid == null || !kid.isString()) {
            throw new EdgeProtocolException("ENVELOPE_INVALID", "payload, sig and kid strings are required");
        }
        try {
            return new EdgeEnvelope(Base64.getDecoder().decode(payload.asString()), Base64.getDecoder().decode(sig.asString()), kid.asString());
        } catch (IllegalArgumentException e) {
            throw new EdgeProtocolException("ENVELOPE_INVALID", "payload or sig is not base64");
        }
    }
}
