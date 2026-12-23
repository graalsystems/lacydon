package graal.systems.app.testing;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.math.BigInteger;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.PublicKey;
import java.security.cert.X509Certificate;
import java.util.Date;
import org.bouncycastle.asn1.x500.X500Name;
import org.bouncycastle.asn1.x509.BasicConstraints;
import org.bouncycastle.asn1.x509.ExtendedKeyUsage;
import org.bouncycastle.asn1.x509.Extension;
import org.bouncycastle.asn1.x509.GeneralName;
import org.bouncycastle.asn1.x509.GeneralNames;
import org.bouncycastle.asn1.x509.KeyPurposeId;
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter;
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder;
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder;
import java.security.Signature;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * A fake OAuth 2.0 provider over HTTPS on the loopback (ADR 0112), with the API it protects: JDK
 * {@code HttpsServer}, self-signed certificate for {@code localhost}.
 *
 * <ul>
 *   <li>{@code POST /tenant-x/oauth2/v2.0/token}: {@code client_credentials} (expected client, secret and scope) or
 *       {@code jwt-bearer} — the assertion is VERIFIED (RS256, service account public key, {@code iss}, {@code aud}
 *       = the token endpoint URL, {@code scope}, {@code sub}, {@code exp - iat} = 3600, not expired). Refusals:
 *       401 {@code invalid_client} or 400 {@code invalid_grant}, with an {@code error_description} that must never
 *       reach a log;</li>
 *   <li>{@code GET /v1.0/me}: 200 with the issued token, 401 otherwise.</li>
 * </ul>
 */
public final class FakeOAuthServer implements AutoCloseable {

    public static final String TOKEN_PATH = "/tenant-x/oauth2/v2.0/token";
    public static final String API_PATH = "/v1.0/me";
    /** The detail of a refusal: if it appears in a log, the probe or the script printed the body. */
    public static final String REFUSAL_DETAIL = "refusal-detail-that-never-leaks";

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final HttpsServer server;
    private final String host;
    private final KeyPair serverKey;
    private final X509Certificate serverCertificate;
    private final String accessToken = "at-" + UUID.randomUUID();
    private final List<Map<String, String>> tokenRequests = Collections.synchronizedList(new ArrayList<>());
    private final List<String> verifiedAssertions = Collections.synchronizedList(new ArrayList<>());
    private final AtomicInteger failuresBeforeSuccess = new AtomicInteger();
    private volatile int failureStatus = 503;

    private volatile String clientId;
    private volatile String clientSecret;
    private volatile String scope;
    private volatile PublicKey serviceAccountKey;
    private volatile String issuer;
    private volatile String subject;

    public FakeOAuthServer() throws Exception {
        this("127.0.0.1");
    }

    /**
     * On {@code host} (an IPv4 address): graal-api's direct probe refuses the loopback even when opened by
     * {@code allowed-cidrs}, so its tests bind the server to an address of the workstation.
     */
    public FakeOAuthServer(String host) throws Exception {
        this.host = host;
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        this.serverKey = generator.generateKeyPair();
        this.serverCertificate = selfSigned(this.serverKey, host);
        this.server = HttpsServer.create(new InetSocketAddress(InetAddress.getByName(host), 0), 0);
        this.server.setHttpsConfigurator(new HttpsConfigurator(serverContext()));
        this.server.createContext(TOKEN_PATH, this::token);
        this.server.createContext(API_PATH, this::api);
        this.server.start();
    }

    /** Expects a {@code client_credentials} from this client, this secret and this scope (or none, {@code null}). */
    public FakeOAuthServer expectClientCredentials(String clientId, String clientSecret, String scope) {
        this.clientId = clientId;
        this.clientSecret = clientSecret;
        this.scope = scope;
        return this;
    }

    /** Expects an assertion signed by this certificate's key, from this issuer, for this subject ({@code null}: none). */
    public FakeOAuthServer expectJwtBearer(String certificatePem, String issuer, String scope, String subject) throws Exception {
        this.serviceAccountKey = CertificateFactory.getInstance("X.509")
                .generateCertificate(new ByteArrayInputStream(certificatePem.getBytes(StandardCharsets.US_ASCII))).getPublicKey();
        this.issuer = issuer;
        this.scope = scope;
        this.subject = subject;
        return this;
    }

    /** The next {@code count} token requests answer {@code status} (a transient failure). */
    public FakeOAuthServer failNext(int count, int status) {
        this.failuresBeforeSuccess.set(count);
        this.failureStatus = status;
        return this;
    }

    /** The JSON file of a service account key, in the shape of the one Google hands out. */
    public static String serviceAccountJson(String privateKeyPem, String email, String keyId) {
        Map<String, Object> key = new LinkedHashMap<>();
        key.put("type", "service_account");
        key.put("project_id", "project-c360");
        key.put("private_key_id", keyId);
        key.put("private_key", privateKeyPem);
        key.put("client_email", email);
        key.put("token_uri", "https://oauth2.googleapis.com/token");
        return JSON.writeValueAsString(key);
    }

    public int port() {
        return this.server.getAddress().getPort();
    }

    public String tokenUrl() {
        return "https://" + this.host + ":" + port() + TOKEN_PATH;
    }

    public String baseUrl() {
        return "https://" + this.host + ":" + port();
    }

    public String accessToken() {
        return this.accessToken;
    }

    /** The server's TLS certificate (SAN: its address and localhost), in PEM: the tests' {@code CURL_CA_BUNDLE}. */
    public String certificatePem() {
        try {
            return "-----BEGIN CERTIFICATE-----\n"
                    + Base64.getMimeEncoder(64, "\n".getBytes(StandardCharsets.US_ASCII)).encodeToString(this.serverCertificate.getEncoded())
                    + "\n-----END CERTIFICATE-----\n";
        } catch (java.security.cert.CertificateEncodingException e) {
            throw new IllegalStateException(e);
        }
    }

    public List<Map<String, String>> tokenRequests() {
        return List.copyOf(this.tokenRequests);
    }

    public List<String> verifiedAssertions() {
        return List.copyOf(this.verifiedAssertions);
    }

    /** A TLS client context that trusts only this server's certificate. */
    public SSLContext clientContext() throws Exception {
        KeyStore trust = KeyStore.getInstance("PKCS12");
        trust.load(null, null);
        trust.setCertificateEntry("fake-oauth", this.serverCertificate);
        TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        tmf.init(trust);
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(null, tmf.getTrustManagers(), null);
        return context;
    }

    @Override
    public void close() {
        this.server.stop(0);
    }

    // ── The two routes ─────────────────────────────────────────────────────────────────────────

    private void token(HttpExchange exchange) throws IOException {
        if (!"POST".equals(exchange.getRequestMethod())) {
            reply(exchange, 405, "{}");
            return;
        }
        Map<String, String> form = form(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
        this.tokenRequests.add(form);
        if (this.failuresBeforeSuccess.getAndUpdate(n -> Math.max(0, n - 1)) > 0) {
            reply(exchange, this.failureStatus, "{\"error\":\"temporarily_unavailable\"}");
            return;
        }
        String grant = form.get("grant_type");
        boolean granted;
        if ("client_credentials".equals(grant)) {
            granted = this.clientId != null && this.clientId.equals(form.get("client_id"))
                    && this.clientSecret != null && this.clientSecret.equals(form.get("client_secret"))
                    && java.util.Objects.equals(this.scope, form.get("scope"));
            if (!granted) {
                reply(exchange, 401, "{\"error\":\"invalid_client\",\"error_description\":\"" + REFUSAL_DETAIL + "\"}");
                return;
            }
        } else if ("urn:ietf:params:oauth:grant-type:jwt-bearer".equals(grant)) {
            granted = verify(form.get("assertion"));
            if (!granted) {
                reply(exchange, 400, "{\"error\":\"invalid_grant\",\"error_description\":\"" + REFUSAL_DETAIL + "\"}");
                return;
            }
            this.verifiedAssertions.add(form.get("assertion"));
        } else {
            reply(exchange, 400, "{\"error\":\"unsupported_grant_type\"}");
            return;
        }
        reply(exchange, 200, "{\"token_type\":\"Bearer\",\"expires_in\":3599,\"ext_expires_in\":3599,\"access_token\":\"" + this.accessToken + "\"}");
    }

    private void api(HttpExchange exchange) throws IOException {
        String authorization = exchange.getRequestHeaders().getFirst("Authorization");
        if (("Bearer " + this.accessToken).equals(authorization)) {
            reply(exchange, 200, "[{\"id\":1}]");
        } else {
            reply(exchange, 401, "{\"error\":\"InvalidAuthenticationToken\"}");
        }
    }

    /** The assertion: RS256 signature by the expected public key, then the claims. */
    private boolean verify(String assertion) {
        if (assertion == null || this.serviceAccountKey == null) {
            return false;
        }
        String[] parts = assertion.split("\\.");
        if (parts.length != 3) {
            return false;
        }
        try {
            Signature signature = Signature.getInstance("SHA256withRSA");
            signature.initVerify(this.serviceAccountKey);
            signature.update((parts[0] + "." + parts[1]).getBytes(StandardCharsets.US_ASCII));
            if (!signature.verify(Base64.getUrlDecoder().decode(parts[2]))) {
                return false;
            }
            JsonNode header = JSON.readTree(Base64.getUrlDecoder().decode(parts[0]));
            JsonNode claims = JSON.readTree(Base64.getUrlDecoder().decode(parts[1]));
            long now = Instant.now().getEpochSecond();
            long iat = claims.get("iat").asLong();
            long exp = claims.get("exp").asLong();
            return "RS256".equals(header.get("alg").asString())
                    && this.issuer.equals(claims.get("iss").asString())
                    && tokenUrl().equals(claims.get("aud").asString())
                    && java.util.Objects.equals(this.scope, claims.has("scope") ? claims.get("scope").asString() : null)
                    && java.util.Objects.equals(this.subject, claims.has("sub") ? claims.get("sub").asString() : null)
                    && exp - iat == 3600 && exp > now && iat <= now + 60;
        } catch (Exception e) {
            return false;
        }
    }

    private static Map<String, String> form(String body) {
        Map<String, String> form = new LinkedHashMap<>();
        for (String pair : body.split("&")) {
            int eq = pair.indexOf('=');
            if (eq > 0) {
                form.put(URLDecoder.decode(pair.substring(0, eq), StandardCharsets.UTF_8), URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8));
            }
        }
        return form;
    }

    private static void reply(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }

    /** A self-signed certificate for the server's address and localhost (BouncyCastle, already in the application). */
    private static X509Certificate selfSigned(KeyPair pair, String host) throws Exception {
        Instant now = Instant.now();
        X500Name subject = new X500Name("CN=localhost,O=graal-test");
        JcaX509v3CertificateBuilder builder = new JcaX509v3CertificateBuilder(subject, BigInteger.valueOf(now.toEpochMilli()),
                Date.from(now.minusSeconds(300)), Date.from(now.plusSeconds(86_400)), subject, pair.getPublic());
        builder.addExtension(Extension.basicConstraints, true, new BasicConstraints(false));
        builder.addExtension(Extension.extendedKeyUsage, false, new ExtendedKeyUsage(KeyPurposeId.id_kp_serverAuth));
        builder.addExtension(Extension.subjectAlternativeName, false, new GeneralNames(new GeneralName[]{
                new GeneralName(GeneralName.iPAddress, host), new GeneralName(GeneralName.dNSName, "localhost")}));
        return new JcaX509CertificateConverter().getCertificate(builder.build(new JcaContentSignerBuilder("SHA256withRSA").build(pair.getPrivate())));
    }

    private SSLContext serverContext() throws Exception {
        KeyStore store = KeyStore.getInstance("PKCS12");
        store.load(null, null);
        store.setKeyEntry("k", this.serverKey.getPrivate(), "x".toCharArray(), new Certificate[]{this.serverCertificate});
        KeyManagerFactory keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        keys.init(store, "x".toCharArray());
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(keys.getKeyManagers(), null, null);
        return context;
    }
}
