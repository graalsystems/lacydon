// SPDX-License-Identifier: Apache-2.0
package graal.systems.system.domain.notifications;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.HexFormat;

/**
 * La signature d'une alerte par webhook (2026-10-19). En-tête
 * <pre>X-Graal-Signature: t=&lt;secondes Unix&gt;,v1=&lt;hex&gt;</pre>
 * où {@code hex} = HMAC-SHA256(secret, {@code t + "." + corps}), le corps étant les OCTETS envoyés
 * (vide pour GET et HEAD). Le destinataire recalcule la signature avec le secret rendu à la création de
 * la notification, la compare en temps constant et refuse un {@code t} trop ancien (5 minutes conseillées) :
 * l'horodatage signé empêche le rejeu d'une alerte capturée. Chaque reprise est signée de nouveau
 * (nouveau {@code t}) ; {@code X-Graal-Delivery} reste le même d'une reprise à l'autre, pour dédoublonner.
 * Même construction que le webhook ENTRANT des déclencheurs ({@code TriggerManager#sign}), en un seul
 * en-tête, à la manière de Stripe.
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

    /** La valeur de l'en-tête : {@code t=<epoch>,v1=<hex>}. */
    public static String header(String secret, long timestamp, byte[] body) {
        return "t=" + timestamp + ",v1=" + hmac(secret, timestamp, body);
    }
}
