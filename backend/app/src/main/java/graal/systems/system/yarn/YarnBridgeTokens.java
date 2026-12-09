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
 * Les jetons du pont YARN (ADR 0054) : {@code gyt1.<charge base64url>.<HMAC-SHA256 base64url>}. graal-api
 * les ÉMET (dans le fichier de jetons Hadoop que rend {@code GET /bridges/{id}}) et les VÉRIFIE (routes
 * {@code /yarn/v1/**}) ; le pont ({@code runtime-images/yarn-bridge}, même format, même clé) les vérifie
 * pendant la poignée de main SASL de Hadoop. La clé ({@code graal.yarn.token-key}, ≥ 32 octets) n'est
 * jamais dans git ; sans elle, aucun jeton n'est émis ni accepté (501 {@code feature_disabled}).
 *
 * <p>Le mot de passe Hadoop du jeton (DIGEST-MD5) vaut {@code HMAC-SHA256(clé, "pw|" + jeton)}.</p>
 */
public final class YarnBridgeTokens {

    public static final String PREFIX = "gyt1.";
    /** Sortes de jeton que sélectionne un client Hadoop pour le RM et pour l'historique MapReduce. */
    public static final String RM_KIND = "RM_DELEGATION_TOKEN";
    public static final String HISTORY_KIND = "MR_DELEGATION_TOKEN";
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final Base64.Encoder B64 = Base64.getUrlEncoder().withoutPadding();

    private final byte[] key;

    public YarnBridgeTokens(byte[] key) {
        if (key == null || key.length < 32) {
            throw new IllegalArgumentException("graal.yarn.token-key doit faire au moins 32 octets");
        }
        this.key = key.clone();
    }

    /** Les revendications d'un jeton : locataire, pont, projet, identité graal, expiration (s). */
    public record Claims(String tenant, String bridge, String project, String identity, long exp, String token) {
        @Override
        public String toString() {
            return "Claims[tenant=" + this.tenant + ", bridge=" + this.bridge + ", identity=" + this.identity + "]";
        }
    }

    /** Le jeton d'enregistrement des NodeManagers émulés d'une application (mode réparti) : HMAC(clé, "nm|" + id). */
    public String nmRegistrationToken(String applicationId) {
        return graal.systems.system.YarnApplicationKeys.nmRegistrationToken(this.key, applicationId);
    }

    /** La clé des NMTokens et jetons de conteneur d'une application (mode réparti) : HMAC(clé, "nmkey|" + id). */
    public String nmKey(String applicationId) {
        return graal.systems.system.YarnApplicationKeys.nmKey(this.key, applicationId);
    }

    private byte[] hmac(String data) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(this.key, "HmacSHA256"));
            return mac.doFinal(data.getBytes(StandardCharsets.UTF_8));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("HmacSHA256 indisponible", e);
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
     * Le fichier de jetons Hadoop ({@code HADOOP_TOKEN_FILE_LOCATION}), au format WRITABLE de
     * {@code Credentials#writeTokenStorageToStream} : {@code HDTS}, version 0, puis les jetons — le même jeton
     * deux fois, pour le RM ({@value #RM_KIND}, {@code hôte:port}) et pour l'historique ({@value #HISTORY_KIND},
     * {@code hôte:port d'historique}). Écrit sans dépendre de hadoop-common.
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

    /** Un {@code org.apache.hadoop.io.Text} sérialisé : longueur en vint, puis l'UTF-8. */
    static byte[] text(String s) throws IOException {
        byte[] b = s.getBytes(StandardCharsets.UTF_8);
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        DataOutputStream out = new DataOutputStream(bytes);
        writeVLong(out, b.length);
        out.write(b);
        out.flush();
        return bytes.toByteArray();
    }

    /** {@code WritableUtils.writeVLong} de Hadoop, recopié de sa spécification (format zéro-compressé). */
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
