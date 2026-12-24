package graal.systems.system.yarn;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/**
 * The tokens of the YARN bridge (ADR 0054): {@code gyt1.<base64url payload>.<base64url HMAC-SHA256>}. graal-api
 * ISSUES them (in the Hadoop token file that {@code GET /bridges/{id}} returns) and VERIFIES them
 * ({@code /yarn/v1/**} routes); the bridge ({@code runtime-images/yarn-bridge}, same format, same key) verifies
 * them during Hadoop's SASL handshake. The key ({@code graal.yarn.token-key}, ≥ 32 bytes) is
 * never in git; without it, no token is issued or accepted (501 {@code feature_disabled}).
 *
 * <p>The token's Hadoop password (DIGEST-MD5) is {@code HMAC-SHA256(key, "pw|" + token)}.</p>
 */
public final class YarnBridgeTokens {

    public static final String PREFIX = "gyt1.";
    /** Token kinds that a Hadoop client selects for the RM and for the MapReduce history server. */
    public static final String RM_KIND = "RM_DELEGATION_TOKEN";
    public static final String HISTORY_KIND = "MR_DELEGATION_TOKEN";
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final Base64.Encoder B64 = Base64.getUrlEncoder().withoutPadding();

    private final byte[] key;

    public YarnBridgeTokens(byte[] key) {
        if (key == null || key.length < 32) {
            throw new IllegalArgumentException("graal.yarn.token-key must be at least 32 bytes long");
        }
        this.key = key.clone();
    }

    /** The claims of a token: tenant, bridge, project, graal identity, expiry (s). */
    public record Claims(String tenant, String bridge, String project, String identity, long exp, String token) {
        @Override
        public String toString() {
            return "Claims[tenant=" + this.tenant + ", bridge=" + this.bridge + ", identity=" + this.identity + "]";
        }
    }

    /** The registration token of an application's emulated NodeManagers (distributed mode): HMAC(key, "nm|" + id). */
    public String nmRegistrationToken(String applicationId) {
        return graal.systems.system.YarnApplicationKeys.nmRegistrationToken(this.key, applicationId);
    }

    /** The key of an application's NMTokens and container tokens (distributed mode): HMAC(key, "nmkey|" + id). */
    public String nmKey(String applicationId) {
        return graal.systems.system.YarnApplicationKeys.nmKey(this.key, applicationId);
    }

    private byte[] hmac(String data) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(this.key, "HmacSHA256"));
            return mac.doFinal(data.getBytes(StandardCharsets.UTF_8));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("HmacSHA256 unavailable", e);
        }
    }

    public String mint(String tenant, String bridge, String project, String identity, long exp, String nonce) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("t", tenant);
        payload.put("b", bridge);
        payload.put("p", project);
        payload.put("i", identity);
        payload.put("exp", exp);
        payload.put("n", nonce);
        String body = PREFIX + B64.encodeToString(JSON.writeValueAsString(payload).getBytes(StandardCharsets.UTF_8));
        return body + "." + B64.encodeToString(hmac(body));
    }

    public Optional<Claims> verify(String token, long nowSeconds) {
        if (token == null || !token.startsWith(PREFIX) || token.length() > 4096) {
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
            String t = n.path("t").asString(""), b = n.path("b").asString(""), p = n.path("p").asString(""),
                    i = n.path("i").asString("");
            if (exp <= nowSeconds || t.isEmpty() || b.isEmpty() || i.isEmpty()) {
                return Optional.empty();
            }
            return Optional.of(new Claims(t, b, p, i, exp, token));
        } catch (RuntimeException e) {
            return Optional.empty();
        }
    }

    public byte[] password(String token) {
        return hmac("pw|" + token);
    }

    /**
     * The Hadoop token file ({@code HADOOP_TOKEN_FILE_LOCATION}), in the WRITABLE format of
     * {@code Credentials#writeTokenStorageToStream}: {@code HDTS}, version 0, then the tokens — the same token
     * twice, for the RM ({@value #RM_KIND}, {@code host:port}) and for the history server ({@value #HISTORY_KIND},
     * history {@code host:port}). Written without depending on hadoop-common.
     */
    public byte[] tokenStorageFile(String token, String rmService, String historyService) {
        try {
            byte[] identifier = text(token);
            byte[] password = password(token);
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            DataOutputStream out = new DataOutputStream(bytes);
            out.write("HDTS".getBytes(StandardCharsets.US_ASCII));
            out.writeByte(0);
            writeVLong(out, 2);
            writeToken(out, "graal-yarn-bridge", identifier, password, RM_KIND, rmService);
            writeToken(out, "graal-yarn-history", identifier, password, HISTORY_KIND, historyService);
            writeVLong(out, 0);
            out.flush();
            return bytes.toByteArray();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private static void writeToken(DataOutputStream out, String alias, byte[] identifier, byte[] password, String kind,
                                   String service) throws IOException {
        out.write(text(alias));
        writeVLong(out, identifier.length);
        out.write(identifier);
        writeVLong(out, password.length);
        out.write(password);
        out.write(text(kind));
        out.write(text(service));
    }

    /** A serialized {@code org.apache.hadoop.io.Text}: length as a vint, then the UTF-8. */
    static byte[] text(String s) throws IOException {
        byte[] b = s.getBytes(StandardCharsets.UTF_8);
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        DataOutputStream out = new DataOutputStream(bytes);
        writeVLong(out, b.length);
        out.write(b);
        out.flush();
        return bytes.toByteArray();
    }

    /** Hadoop's {@code WritableUtils.writeVLong}, copied from its specification (zero-compressed format). */
    static void writeVLong(DataOutputStream out, long i) throws IOException {
        if (i >= -112 && i <= 127) {
            out.writeByte((byte) i);
            return;
        }
        int len = -112;
        if (i < 0) {
            i ^= -1L;
            len = -120;
        }
        long tmp = i;
        while (tmp != 0) {
            tmp = tmp >> 8;
            len--;
        }
        out.writeByte((byte) len);
        len = (len < -120) ? -(len + 120) : -(len + 112);
        for (int idx = len; idx != 0; idx--) {
            int shiftbits = (idx - 1) * 8;
            long mask = 0xFFL << shiftbits;
            out.writeByte((byte) ((i & mask) >> shiftbits));
        }
    }
}
