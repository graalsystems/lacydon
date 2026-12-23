// SPDX-License-Identifier: Apache-2.0
package graal.systems.yarn;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.Optional;

/**
 * The YARN bridge tokens (ADR 0054): {@code gyt1.<base64url payload>.<base64url HMAC-SHA256>}, issued by
 * graal-api ({@code GET /bridges/{id}} returns the Hadoop token file) and verified here as there,
 * with the same key ({@code GRAAL_YARN_TOKEN_KEY}, at least 32 bytes, never in git).
 *
 * <p>The payload names the tenant ({@code t}), the bridge ({@code b}), the project ({@code p}), the graal
 * identity ({@code i}) on whose behalf the runs are created, and the expiry ({@code exp}, seconds).
 * The Hadoop password of the token (SASL DIGEST-MD5) is DERIVED from the key: {@link #password}.</p>
 */
public final class BridgeTokens {

    public static final String PREFIX = "gyt1.";
    private static final ObjectMapper JSON = new ObjectMapper();

    private final byte[] key;

    public BridgeTokens(byte[] key) {
        if (key == null || key.length < 32) {
            throw new IllegalArgumentException("GRAAL_YARN_TOKEN_KEY must be at least 32 bytes");
        }
        this.key = key.clone();
    }

    public static final class Claims {
        public final String tenant;
        public final String bridge;
        public final String project;
        public final String identity;
        public final long exp;
        public final String token;

        Claims(String tenant, String bridge, String project, String identity, long exp, String token) {
            this.tenant = tenant;
            this.bridge = bridge;
            this.project = project;
            this.identity = identity;
            this.exp = exp;
            this.token = token;
        }
    }

    private byte[] hmac(String data) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(this.key, "HmacSHA256"));
            return mac.doFinal(data.getBytes(StandardCharsets.UTF_8));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    /** A signed token (test and bench tool; in production, graal-api issues). */
    public String mint(String tenant, String bridge, String project, String identity, long exp, String nonce) {
        try {
            String payload = JSON.createObjectNode().put("t", tenant).put("b", bridge).put("p", project)
                    .put("i", identity).put("exp", exp).put("n", nonce).toString();
            String body = PREFIX + Base64.getUrlEncoder().withoutPadding().encodeToString(payload.getBytes(StandardCharsets.UTF_8));
            return body + "." + Base64.getUrlEncoder().withoutPadding().encodeToString(hmac(body));
        } catch (RuntimeException e) {
            throw new IllegalStateException(e);
        }
    }

    /** The claims of a token whose signature is good and which has not expired. */
    public Optional<Claims> verify(String token, long nowSeconds) {
        if (token == null || !token.startsWith(PREFIX)) {
            return Optional.empty();
        }
        int dot = token.lastIndexOf('.');
        if (dot <= PREFIX.length()) {
            return Optional.empty();
        }
        String body = token.substring(0, dot);
        byte[] sig;
        try {
            sig = Base64.getUrlDecoder().decode(token.substring(dot + 1));
        } catch (IllegalArgumentException e) {
            return Optional.empty();
        }
        if (!MessageDigest.isEqual(sig, hmac(body))) {
            return Optional.empty();
        }
        try {
            JsonNode n = JSON.readTree(Base64.getUrlDecoder().decode(body.substring(PREFIX.length())));
            long exp = n.path("exp").asLong(0);
            if (exp <= nowSeconds) {
                return Optional.empty();
            }
            String t = n.path("t").asText(""), b = n.path("b").asText(""), p = n.path("p").asText(""), i = n.path("i").asText("");
            if (t.isEmpty() || b.isEmpty() || i.isEmpty()) {
                return Optional.empty();
            }
            return Optional.of(new Claims(t, b, p, i, exp, token));
        } catch (Exception e) {
            return Optional.empty();
        }
    }

    /** The identity of a payload, WITHOUT verification (see {@link GraalYarnTokenIdentifier#getUser}). */
    static String unverifiedIdentity(String token) {
        try {
            int dot = token.lastIndexOf('.');
            JsonNode n = JSON.readTree(Base64.getUrlDecoder().decode(token.substring(PREFIX.length(), dot)));
            return n.path("i").asText("");
        } catch (Exception e) {
            return "";
        }
    }

    /** The Hadoop password (SASL DIGEST-MD5) of a token: HMAC-SHA256(key, "pw|" + token). */
    public byte[] password(String token) {
        return hmac("pw|" + token);
    }
}
