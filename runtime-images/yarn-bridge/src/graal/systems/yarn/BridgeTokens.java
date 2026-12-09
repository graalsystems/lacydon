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
 * Les jetons de pont YARN (ADR 0054) : {@code gyt1.<charge base64url>.<HMAC-SHA256 base64url>}, émis par
 * graal-api ({@code GET /bridges/{id}} rend le fichier de jetons Hadoop) et vérifiés ici comme là-bas,
 * avec la même clé ({@code GRAAL_YARN_TOKEN_KEY}, au moins 32 octets, jamais dans git).
 *
 * <p>La charge nomme le locataire ({@code t}), le pont ({@code b}), le projet ({@code p}), l'identité
 * graal ({@code i}) au nom de laquelle les runs sont créés, et l'expiration ({@code exp}, secondes).
 * Le mot de passe Hadoop du jeton (DIGEST-MD5 de SASL) se DÉRIVE de la clé : {@link #password}.</p>
 */
public final class BridgeTokens {

    public static final String PREFIX = "gyt1.";
    private static final ObjectMapper JSON = new ObjectMapper();

    private final byte[] key;

    public BridgeTokens(byte[] key) {
        if (key == null || key.length < 32) {
            throw new IllegalArgumentException("GRAAL_YARN_TOKEN_KEY doit faire au moins 32 octets");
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

    /** Un jeton signé (outil de test et de banc ; en production, graal-api émet). */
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

    /** Les revendications d'un jeton dont la signature est bonne et qui n'a pas expiré. */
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

    /** L'identité d'une charge, SANS vérification (voir {@link GraalYarnTokenIdentifier#getUser}). */
    static String unverifiedIdentity(String token) {
        try {
            int dot = token.lastIndexOf('.');
            JsonNode n = JSON.readTree(Base64.getUrlDecoder().decode(token.substring(PREFIX.length(), dot)));
            return n.path("i").asText("");
        } catch (Exception e) {
            return "";
        }
    }

    /** Le mot de passe Hadoop (SASL DIGEST-MD5) d'un jeton : HMAC-SHA256(clé, "pw|" + jeton). */
    public byte[] password(String token) {
        return hmac("pw|" + token);
    }
}
