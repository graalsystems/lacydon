package graal.systems.app.context;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.app.GraalApplication;
import graal.systems.system.edge.EdgeCrypto;
import graal.systems.system.edge.EdgeEnvelope;
import graal.systems.system.edge.EdgeEventConsumer;
import graal.systems.app.Guard;
import org.bouncycastle.asn1.x500.X500Name;
import org.bouncycastle.openssl.jcajce.JcaPEMWriter;
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder;
import org.bouncycastle.pkcs.jcajce.JcaPKCS10CertificationRequestBuilder;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webtestclient.autoconfigure.AutoConfigureWebTestClient;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.reactive.server.EntityExchangeResult;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.springframework.web.reactive.function.BodyInserters;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.spec.ECGenParameterSpec;
import java.time.Instant;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The edge (ADR 0085, lot E1) in the REAL {@code graal-api}, agent mode ACTIVE ({@code graal.edge.enabled},
 * a platform key generated for the test), WITHOUT a broker: the consumer and the publisher do not start
 * ({@code graal.edge.broker.auto-startup=false}), the device events are handed to the consumer by
 * hand, the outbox is read in the database. A context SEPARATE from {@link FullContextTest} (different
 * properties), on the same database.
 *
 * <p>The journey: {@code POST /enrollments} returns the code → {@code POST /edge/enroll} (code + CSR) creates the
 * agent device → the broker hook authenticates it → a run goes into the outbox (not through Kubernetes) → a
 * kill withdraws it → the signed events set the status (and the transition guard holds) → the logs
 * sent are read back through {@code GET …/logs}.</p>
 */
@SpringBootTest(classes = GraalApplication.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        useMainMethod = SpringBootTest.UseMainMethod.ALWAYS,
        properties = {
                "graal.edge.enabled=true",
                "graal.edge.broker.auto-startup=false",
                "graal.edge.broker.host=127.0.0.1",
                "graal.edge.broker.port=1",
                "graal.devices.api-endpoint=https://api.graal.test",
                "graal.edge.agent-image=" + EdgeContextTest.AGENT_IMAGE
        })
@AutoConfigureWebTestClient(timeout = "PT30S")
@Guard
class EdgeContextTest {

    /** An agent image pinned by digest (graal.edge.agent-image), as the chart will set it. */
    static final String AGENT_IMAGE = "registry.example.com/graal/edge-agent@sha256:abababababababababababababababababababababababababababababababab";

    static final String TENANT_A = FullContext.TENANT_A;
    static final MediaType ENROLLMENT = MediaType.parseMediaType("application/vnd.graal.systems.v1.enrollment+json");
    static final MediaType DEVICE = MediaType.parseMediaType("application/vnd.graal.systems.v1.device+json");
    static final MediaType RUN = MediaType.parseMediaType("application/vnd.graal.systems.v1.jobrun+json");
    static final MediaType PATCH = MediaType.parseMediaType("application/json-patch+json");
    static final JsonMapper JSON = JsonMapper.builder().build();
    static final KeyPair PLATFORM = p256();

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        FullContext.register(registry);
        registry.add("graal.edge.signing-key", () -> pem(PLATFORM.getPrivate()));
    }

    @Autowired
    WebTestClient client;

    @Autowired
    ConfigurableApplicationContext context;

    String admin;

    @BeforeEach
    void seed() {
        FullContext.seedTwoTenants();
        this.admin = FullContext.userToken(FullContext.REALM_A, "sub-a");
    }

    // ── tooling ───────────────────────────────────────────────────────────────────────────────

    static KeyPair p256() {
        try {
            KeyPairGenerator generator = KeyPairGenerator.getInstance("EC");
            generator.initialize(new ECGenParameterSpec("secp256r1"));
            return generator.generateKeyPair();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    static String pem(PrivateKey key) {
        try (StringWriter out = new StringWriter(); JcaPEMWriter writer = new JcaPEMWriter(out)) {
            writer.writeObject(new org.bouncycastle.util.io.pem.PemObject("PRIVATE KEY", key.getEncoded()));
            writer.flush();
            return out.toString();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    static String csr(KeyPair keys) {
        try (StringWriter out = new StringWriter(); JcaPEMWriter writer = new JcaPEMWriter(out)) {
            writer.writeObject(new JcaPKCS10CertificationRequestBuilder(new X500Name("CN=site"), keys.getPublic())
                    .build(new JcaContentSignerBuilder("SHA256withECDSA").build(keys.getPrivate())));
            writer.flush();
            return out.toString();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private String newCode() {
        EntityExchangeResult<String> created = this.client.post().uri("/api/v1/enrollments")
                .header("Authorization", "Bearer " + this.admin).header("X-Tenant", TENANT_A)
                .contentType(ENROLLMENT).accept(ENROLLMENT)
                .bodyValue(Map.of("description", "Usine de Lyon"))
                .exchange().expectBody(String.class).returnResult();
        assertThat(created.getStatus().value()).as("reponse: %s", created.getResponseBody()).isIn(200, 201);
        JsonNode body = JSON.readTree(created.getResponseBody());
        String code = body.path("code").asString();
        assertThat(code).matches("[A-HJ-NP-Z2-9]{4}-[A-HJ-NP-Z2-9]{4}");
        assertThat(body.path("install_command").asString())
                .isEqualTo("curl -fsSL https://api.graal.test/api/v1/edge/install.sh | sudo sh -s -- --code " + code);
        // Never stored in plain text: the database only has the digest.
        assertThat(FullContext.queryString("select count(*) from s_system.enrollment_code where digest like '%" + code.replace("-", "") + "%'")).isEqualTo("0");
        return code;
    }

    private EntityExchangeResult<String> enroll(String code, KeyPair keys) {
        return this.client.post().uri("/api/v1/edge/enroll")
                .contentType(MediaType.APPLICATION_JSON).accept(MediaType.ALL)
                .bodyValue(Map.of("code", code, "csr", csr(keys), "name", "site-lyon", "agent_version", "0.1.0"))
                .exchange().expectBody(String.class).returnResult();
    }

    private String enrolledDevice(KeyPair keys) {
        EntityExchangeResult<String> result = enroll(newCode(), keys);
        assertThat(result.getStatus().value()).as("reponse: %s", result.getResponseBody()).isEqualTo(201);
        return JSON.readTree(result.getResponseBody()).path("device_id").asString();
    }

    private String broker(String path, Map<String, String> form, boolean relayed) {
        var form2 = new org.springframework.util.LinkedMultiValueMap<String, String>();
        form.forEach(form2::add);
        WebTestClient.RequestBodySpec request = this.client.post().uri("/internal/edge/broker/" + path)
                .contentType(MediaType.APPLICATION_FORM_URLENCODED);
        if (relayed) {
            request = request.header("X-Real-IP", "203.0.113.9");
        }
        EntityExchangeResult<String> result = request.body(BodyInserters.fromFormData(form2)).exchange().expectBody(String.class).returnResult();
        return result.getStatus().value() + " " + result.getResponseBody();
    }

    private void event(KeyPair keys, String deviceId, String kind, Map<String, Object> body) {
        assertThat(send(keys, deviceId, kind, body)).isEqualTo(EdgeEventConsumer.Outcome.PROCESSED);
    }

    private EdgeEventConsumer.Outcome send(KeyPair keys, String deviceId, String kind, Map<String, Object> body) {
        Map<String, Object> message = new LinkedHashMap<>();
        message.put("v", 1);
        message.put("id", UUID.randomUUID().toString());
        message.put("kind", kind);
        message.put("tenant", TENANT_A);
        message.put("device", deviceId);
        message.put("at", Instant.now().toEpochMilli());
        message.put("body", body);
        byte[] payload = JSON.writeValueAsBytes(message);
        byte[] envelope = new EdgeEnvelope(payload, EdgeCrypto.sign(keys.getPrivate(), payload), EdgeCrypto.kid(keys.getPublic())).toJson();
        return this.context.getBean(EdgeEventConsumer.class)
                .handle("graal.v1." + TENANT_A + "." + deviceId + ".evt", envelope).block();
    }

    private String job() {
        String id = "edge-ctx-job-" + UUID.randomUUID();
        FullContext.sql("insert into s_system.job(id, identity_id, scope, tenant_id, project_id, created, description, max_retries, metadata, labels, "
                + "name, notifications, libraries, secrets, options, parameters, schedule, timeout_seconds, updated, owner, is_continuous) values "
                + "('" + id + "', null, 'user', '" + TENANT_A + "', 'c7-project-a', now(), 'edge', 0, '{}', '{}', "
                + "'" + id + "', '{}', '[]', '[]', '{\"type\":\"bash\",\"lines\":[\"echo bonjour\"]}', '[]', null, 0, now(), 'c7-user-a', false)");
        return id;
    }

    /**
     * A docker service (continuous job): on an agent device, it goes through the desired state ({@code
     *     s_system.device_service}).
     */
    private String serviceJob() {
        String id = "edge-ctx-svc-" + UUID.randomUUID();
        FullContext.sql("insert into s_system.job(id, identity_id, scope, tenant_id, project_id, created, description, max_retries, metadata, labels, "
                + "name, notifications, libraries, secrets, options, parameters, schedule, timeout_seconds, updated, owner, is_continuous) values "
                + "('" + id + "', null, 'user', '" + TENANT_A + "', 'c7-project-a', now(), 'edge', 0, '{}', '{}', "
                + "'" + id + "', '{}', '[]', '[]', '{\"type\":\"docker\",\"image\":\"registry.example.com/graal-runtime/python:3.12\","
                + "\"command\":\"sleep infinity\"}', '[]', null, 0, now(), 'c7-user-a', true)");
        return id;
    }

    private JsonNode launch(String jobId, String deviceId) {
        EntityExchangeResult<String> result = this.client.post().uri("/api/v1/jobs/" + jobId + "/runs")
                .header("Authorization", "Bearer " + this.admin).header("X-Tenant", TENANT_A)
                .contentType(RUN).accept(MediaType.ALL)
                .bodyValue(Map.of("device_id", deviceId))
                .exchange().expectBody(String.class).returnResult();
        assertThat(result.getStatus().value()).as("reponse: %s", result.getResponseBody()).isIn(200, 201);
        return JSON.readTree(result.getResponseBody());
    }

    private String runStatus(String jobId, String runId) {
        return FullContext.queryString("select status from s_system.run where id = '" + runId + "'");
    }

    // ── the tests ───────────────────────────────────────────────────────────────────────────────

    @Test
    @DisplayName("code + CSR → device in agent mode, without an owner, offline; the same code a second time → 400 ENROLLMENT_REFUSED")
    void enrollByCode() {
        KeyPair keys = p256();
        String code = newCode();
        EntityExchangeResult<String> first = enroll(code, keys);
        assertThat(first.getStatus().value()).as("reponse: %s", first.getResponseBody()).isEqualTo(201);
        JsonNode body = JSON.readTree(first.getResponseBody());
        String deviceId = body.path("device_id").asString();
        assertThat(first.getResponseHeaders().getLocation()).hasToString("/api/v1/devices/" + deviceId);
        assertThat(body.path("tenant").asString()).isEqualTo(TENANT_A);
        assertThat(body.path("platform_kid").asString()).isEqualTo(EdgeCrypto.kid(PLATFORM.getPublic()));
        assertThat(body.path("mqtt").path("url").asString()).isEqualTo("wss://api.graal.test/mqtt");
        assertThat(body.path("mqtt").path("topic_cmd").asString()).isEqualTo("graal/v1/" + TENANT_A + "/" + deviceId + "/cmd");
        assertThat(body.path("mqtt").path("username").asString()).isEqualTo(deviceId);

        EntityExchangeResult<String> again = enroll(code, p256());
        assertThat(again.getStatus().value()).isEqualTo(400);
        assertThat(again.getResponseBody()).contains("ENROLLMENT_REFUSED");

        assertThat(FullContext.queryString("select target from s_system.device where id = '" + deviceId + "'")).contains("\"mode\":\"agent\"");
        assertThat(FullContext.queryString("select count(*) from s_iam.role_assignment where resource_id = '" + deviceId + "'"))
                .as("no owner set without a token (ADR 0027)").isEqualTo("0");
        EntityExchangeResult<String> read = this.client.get().uri("/api/v1/devices/" + deviceId)
                .header("Authorization", "Bearer " + this.admin).header("X-Tenant", TENANT_A).accept(DEVICE)
                .exchange().expectBody(String.class).returnResult();
        assertThat(read.getStatus().value()).as("reponse: %s", read.getResponseBody()).isEqualTo(200);
        assertThat(read.getResponseBody()).contains("\"online\":false").contains("\"agent_version\":\"0.1.0\"");
    }

    @Test
    @DisplayName("GET /edge/keys and /edge/install.sh: public, without a secret")
    void publicRoutes() {
        EntityExchangeResult<String> keys = this.client.get().uri("/api/v1/edge/keys").exchange().expectBody(String.class).returnResult();
        assertThat(keys.getStatus().value()).isEqualTo(200);
        JsonNode listing = JSON.readTree(keys.getResponseBody());
        assertThat(listing.path("keys").get(0).path("kid").asString()).isEqualTo(EdgeCrypto.kid(PLATFORM.getPublic()));
        assertThat(keys.getResponseBody()).doesNotContain("PRIVATE");
        // §3.1: a signed envelope {payload, sig, kid} of kind "keys", signed by the current key (no endorsement here).
        byte[] payload = Base64.getDecoder().decode(listing.path("payload").asString());
        assertThat(listing.path("kid").asString()).isEqualTo(EdgeCrypto.kid(PLATFORM.getPublic()));
        assertThat(EdgeCrypto.verify(PLATFORM.getPublic(), payload, Base64.getDecoder().decode(listing.path("sig").asString()))).isTrue();
        JsonNode message = JSON.readTree(payload);
        assertThat(message.path("kind").asString()).isEqualTo("keys");
        assertThat(message.path("body").path("keys").get(0).path("kid").asString()).isEqualTo(EdgeCrypto.kid(PLATFORM.getPublic()));

        EntityExchangeResult<String> script = this.client.get().uri("/api/v1/edge/install.sh").exchange().expectBody(String.class).returnResult();
        assertThat(script.getStatus().value()).isEqualTo(200);
        assertThat(script.getResponseBody()).startsWith("#!/bin/sh").contains("GRAAL_API='https://api.graal.test'")
                .contains("graal-edge-agent status").doesNotContain("pip install").doesNotContain("pipx").doesNotContain("PRIVATE")
                .contains("GRAAL_EDGE_IMAGE_DEFAULT='" + AGENT_IMAGE + "'").contains("@sha256:")
                .contains("GRAAL_MQTT_URL='wss://api.graal.test/mqtt'");
    }

    @Test
    @DisplayName("broker hook: the device's token → allow; another's subject → deny; arrived through the Ingress (X-Real-IP) → 404")
    void brokerHook() {
        KeyPair keys = p256();
        String deviceId = enrolledDevice(keys);
        long exp = Instant.now().getEpochSecond() + 240;
        String nonce = "context-nonce-0123456789";
        String signed = EdgeCrypto.TOKEN_SIGNED_PREFIX + "\n" + TENANT_A + "\n" + deviceId + "\n" + exp + "\n" + nonce;
        String token = "GRAAL-EDGE-V1." + TENANT_A + "." + deviceId + "." + exp + "." + nonce + "."
                + Base64.getUrlEncoder().withoutPadding().encodeToString(EdgeCrypto.sign(keys.getPrivate(), signed.getBytes(StandardCharsets.UTF_8)));

        assertThat(broker("user", Map.of("username", deviceId, "password", token, "client_id", "graal-" + deviceId), true)).as("par l'Ingress").startsWith("404");
        assertThat(broker("user", Map.of("username", deviceId, "password", token, "client_id", "graal-" + deviceId), false)).isEqualTo("200 allow");
        assertThat(broker("user", Map.of("username", deviceId, "password", token, "client_id", "graal-" + deviceId), false))
                .as("second call of the same CONNECT (authorization)").isEqualTo("200 allow");
        assertThat(broker("user", Map.of("username", deviceId, "password", token, "client_id", "graal-" + deviceId), false))
                .as("the same token replayed (nonce in the database, s_system.edge_broker_nonce)").isEqualTo("200 deny");
        assertThat(broker("vhost", Map.of("username", deviceId, "vhost", "/", "client_id", "graal-" + deviceId), false)).isEqualTo("200 allow");
        assertThat(broker("resource", Map.of("username", deviceId, "vhost", "/", "resource", "queue", "name", "mqtt-subscription-graal-" + deviceId + "qos1",
                "permission", "configure", "client_id", "graal-" + deviceId), false)).isEqualTo("200 allow");
        assertThat(broker("topic", Map.of("username", deviceId, "vhost", "/", "resource", "topic", "name", "amq.topic",
                "permission", "read", "routing_key", "graal.v1." + TENANT_A + "." + deviceId + ".cmd", "variable_map.client_id", "graal-" + deviceId), false)).isEqualTo("200 allow");
        assertThat(broker("topic", Map.of("username", deviceId, "vhost", "/", "resource", "topic", "name", "amq.topic",
                "permission", "read", "routing_key", "graal.v1." + TENANT_A + ".#", "variable_map.client_id", "graal-" + deviceId), false)).isEqualTo("200 deny");
    }

    @Test
    @DisplayName("a run on a device agent goes to the outbox (not through Kubernetes); kill before publication → command removed, run killed")
    void runAndKill() {
        String deviceId = enrolledDevice(p256());
        String jobId = job();

        JsonNode run = launch(jobId, deviceId);
        String runId = run.path("id").asString();
        assertThat(run.path("status").asString()).isEqualTo("pending");
        assertThat(FullContext.queryString("select state || ' ' || kind from s_system.device_message where run_id = '" + runId + "'")).isEqualTo("queued run");
        assertThat(FullContext.queryString("select count(*) from s_system.device_message where run_id = '" + runId + "' and available_at <= now()"))
                .as("released once the run is written").isEqualTo("1");

        EntityExchangeResult<String> killed = this.client.patch().uri("/api/v1/jobs/" + jobId + "/runs/" + runId)
                .header("Authorization", "Bearer " + this.admin).header("X-Tenant", TENANT_A)
                .contentType(PATCH).accept(RUN)
                .bodyValue(List.of(Map.of("op", "replace", "path", "/status", "value", "killed")))
                .exchange().expectBody(String.class).returnResult();
        assertThat(killed.getStatus().value()).as("reponse: %s", killed.getResponseBody()).isEqualTo(200);
        assertThat(runStatus(jobId, runId)).isEqualTo("killed");
        assertThat(FullContext.queryString("select state from s_system.device_message where run_id = '" + runId + "' and kind = 'run'")).isEqualTo("withdrawn");

        // Lot E4: the delivery, read-only, in GET /jobs/{id}/runs/{id}; and the device mode in GET /devices.
        EntityExchangeResult<String> read = this.client.get().uri("/api/v1/jobs/" + jobId + "/runs/" + runId)
                .header("Authorization", "Bearer " + this.admin).header("X-Tenant", TENANT_A).accept(RUN)
                .exchange().expectBody(String.class).returnResult();
        assertThat(read.getStatus().value()).as("reponse: %s", read.getResponseBody()).isEqualTo(200);
        JsonNode delivery = JSON.readTree(read.getResponseBody()).path("delivery");
        assertThat(delivery.path("state").asString()).isEqualTo("withdrawn");
        assertThat(delivery.path("reason").asString()).isEqualTo("RUN_KILLED");
        EntityExchangeResult<String> devices = this.client.get().uri("/api/v1/devices?online=false")
                .header("Authorization", "Bearer " + this.admin).header("X-Tenant", TENANT_A).accept(MediaType.ALL)
                .exchange().expectBody(String.class).returnResult();
        assertThat(devices.getStatus().value()).as("reponse: %s", devices.getResponseBody()).isEqualTo(200);
        JsonNode listed = null;
        for (JsonNode d : JSON.readTree(devices.getResponseBody()).path("content")) {
            if (deviceId.equals(d.path("id").asString())) {
                listed = d;
            }
        }
        assertThat(listed).as("enrolled device, never online: offline").isNotNull();
        assertThat(listed.path("mode").asString()).isEqualTo("agent");
        assertThat(listed.has("target")).as("the target stays internal").isFalse();
    }

    @Test
    @DisplayName("revocation (debt 61): DELETE /devices/{id} → commands removed, service emptied, open runs failed DEVICE_REVOKED, hook topic refuses")
    void deletingADeviceRevokesIt() {
        String deviceId = enrolledDevice(p256());
        String jobId = job();
        String runId = launch(jobId, deviceId).path("id").asString();
        launch(serviceJob(), deviceId);
        Map<String, String> publish = Map.of("username", deviceId, "vhost", "/", "resource", "topic", "name", "amq.topic",
                "permission", "write", "routing_key", "graal.v1." + TENANT_A + "." + deviceId + ".evt", "variable_map.client_id", "graal-" + deviceId);
        assertThat(broker("topic", publish, false)).as("before: the device publishes its events").isEqualTo("200 allow");

        EntityExchangeResult<String> deleted = this.client.delete().uri("/api/v1/devices/" + deviceId)
                .header("Authorization", "Bearer " + this.admin).header("X-Tenant", TENANT_A).accept(MediaType.ALL)
                .exchange().expectBody(String.class).returnResult();
        assertThat(deleted.getStatus().value()).as("reponse: %s", deleted.getResponseBody()).isIn(200, 202, 204);

        assertThat(runStatus(jobId, runId)).isEqualTo("failed");
        assertThat(FullContext.queryString("select count(*) from s_system.event where object_id = '" + runId
                + "' and metadata::text like '%DEVICE_REVOKED%'")).isEqualTo("1");
        assertThat(FullContext.queryString("select count(*) from s_system.device_message where device_id = '" + deviceId + "' and state = 'queued'"))
                .as("nothing is sent to it anymore").isEqualTo("0");
        assertThat(FullContext.queryString("select count(*) from s_system.device_service where device_id = '" + deviceId + "'")).isEqualTo("0");
        // Its connection open: its next publication is refused, and RabbitMQ then cuts the client (protocol §5).
        assertThat(broker("topic", publish, false)).isEqualTo("200 deny");
    }

    @Test
    @DisplayName("service on a device agent: GET and kill of the run answer 200 (no NullPointerException); deleting the job removes it from the desired state")
    void serviceStopAndDelete() {
        String deviceId = enrolledDevice(p256());
        String services = "select count(*) from s_system.device_service where device_id = '" + deviceId + "'";

        // kill: GET then PATCH of the run answered 500 (null metadata of a continuous job run on a device).
        String jobId = serviceJob();
        String runId = launch(jobId, deviceId).path("id").asString();
        assertThat(FullContext.queryString(services)).as("the service enters the desired state").isEqualTo("1");
        EntityExchangeResult<String> read = this.client.get().uri("/api/v1/jobs/" + jobId + "/runs/" + runId)
                .header("Authorization", "Bearer " + this.admin).header("X-Tenant", TENANT_A).accept(RUN)
                .exchange().expectBody(String.class).returnResult();
        assertThat(read.getStatus().value()).as("reponse: %s", read.getResponseBody()).isEqualTo(200);
        EntityExchangeResult<String> killed = this.client.patch().uri("/api/v1/jobs/" + jobId + "/runs/" + runId)
                .header("Authorization", "Bearer " + this.admin).header("X-Tenant", TENANT_A)
                .contentType(PATCH).accept(RUN)
                .bodyValue(List.of(Map.of("op", "replace", "path", "/status", "value", "killed")))
                .exchange().expectBody(String.class).returnResult();
        assertThat(killed.getStatus().value()).as("reponse: %s", killed.getResponseBody()).isEqualTo(200);
        assertThat(FullContext.queryString(services)).as("kill → removed from the desired state").isEqualTo("0");

        // DELETE of the job of a running service: the row remained, the service ran endlessly on site.
        String other = serviceJob();
        launch(other, deviceId);
        assertThat(FullContext.queryString(services)).isEqualTo("1");
        EntityExchangeResult<String> deleted = this.client.delete().uri("/api/v1/jobs/" + other)
                .header("Authorization", "Bearer " + this.admin).header("X-Tenant", TENANT_A).accept(MediaType.ALL)
                .exchange().expectBody(String.class).returnResult();
        assertThat(deleted.getStatus().value()).as("reponse: %s", deleted.getResponseBody()).isIn(200, 202, 204);
        assertThat(FullContext.queryString(services)).as("job deleted → service removed from the desired state").isEqualTo("0");
    }

    @Test
    @DisplayName("signed events: presence → online; run → statuses through EventManager; a terminal one is not rewritten; logs read back")
    void eventsDriveTheRun() {
        KeyPair keys = p256();
        String deviceId = enrolledDevice(keys);
        String jobId = job();
        String runId = launch(jobId, deviceId).path("id").asString();

        event(keys, deviceId, "presence", Map.of("online", true, "agent_version", "0.1.1", "generation_applied", 0));
        assertThat(FullContext.queryString("select online || ' ' || agent_version from s_system.device where id = '" + deviceId + "'")).isEqualTo("true 0.1.1");

        event(keys, deviceId, "run", Map.of("run_id", runId, "status", "running"));
        assertThat(runStatus(jobId, runId)).isEqualTo("running");
        event(keys, deviceId, "run", Map.of("run_id", runId, "status", "complete", "exit_code", 0, "results", Map.of("rows", 3)));
        assertThat(runStatus(jobId, runId)).isEqualTo("complete");
        assertThat(send(keys, deviceId, "run", Map.of("run_id", runId, "status", "running"))).isEqualTo(EdgeEventConsumer.Outcome.IGNORED);
        assertThat(runStatus(jobId, runId)).as("a finished run is not rewritten").isEqualTo("complete");
        String results = FullContext.queryString("select metadata from s_system.run where id = '" + runId + "'");
        assertThat(send(keys, deviceId, "run", Map.of("run_id", runId, "status", "complete", "exit_code", 0, "results", Map.of("rows", 99))))
                .isEqualTo(EdgeEventConsumer.Outcome.IGNORED);
        assertThat(FullContext.queryString("select metadata from s_system.run where id = '" + runId + "'"))
                .as("“complete” replayed with a new id: results NOT rewritten").isEqualTo(results).doesNotContain("99");
        assertThat(FullContext.queryString("select count(*) from s_system.run where id = '" + runId + "' and finished_at is not null")).isEqualTo("1");

        event(keys, deviceId, "log", Map.of("run_id", runId, "seq", 1, "lines", List.of(
                Map.of("t", Instant.now().toEpochMilli(), "s", "stdout", "l", "hello from the site"))));
        EntityExchangeResult<String> logs = this.client.get().uri("/api/v1/jobs/" + jobId + "/runs/" + runId + "/logs")
                .header("Authorization", "Bearer " + this.admin).header("X-Tenant", TENANT_A).accept(MediaType.ALL)
                .exchange().expectBody(String.class).returnResult();
        assertThat(logs.getStatus().value()).as("reponse: %s", logs.getResponseBody()).isEqualTo(200);
        assertThat(logs.getResponseBody()).contains("hello from the site");
        assertThat(logs.getResponseHeaders().getFirst("X-Cursor")).isNotBlank();
    }
}
