// SPDX-License-Identifier: Apache-2.0
package graal.systems.system.domain.notifications;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.HexFormat;

/**
 * The signature of a webhook alert (2026-10-19). Header
 * <pre>X-Graal-Signature: t=&lt;Unix seconds&gt;,v1=&lt;hex&gt;</pre>
 * where {@code hex} = HMAC-SHA256(secret, {@code t + "." + body}), the body being the BYTES sent
 * (empty for GET and HEAD). The recipient recomputes the signature with the secret returned when the
 * notification was created, compares it in constant time and refuses a {@code t} that is too old (5 minutes
 * advised):
 * the signed timestamp prevents the replay of a captured alert. Each retry is signed again
 * (new {@code t}); {@code X-Graal-Delivery} stays the same from one retry to the next, for deduplication.
 * Same construction as the INBOUND webhook of triggers ({@code TriggerManager#sign}), in a single
 * header, Stripe style.
 */
public final class WebhookSignature {

    public static final String HEADER = "X-Graal-Signature";
    public static final String DELIVERY_HEADER = "X-Graal-Delivery";

    private WebhookSignature() {
    }

    public static String hmac(String secret, long timestamp, byte[] body) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            mac.update(Long.toString(timestamp).getBytes(StandardCharsets.UTF_8));
            mac.update((byte) '.');
            mac.update(body);
            return HexFormat.of().formatHex(mac.doFinal());
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    /** The header value: {@code t=<epoch>,v1=<hex>}. */
    public static String header(String secret, long timestamp, byte[] body) {
        return "t=" + timestamp + ",v1=" + hmac(secret, timestamp, body);
    }
}
