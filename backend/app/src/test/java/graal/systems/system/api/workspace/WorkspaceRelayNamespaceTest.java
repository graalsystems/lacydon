package graal.systems.system.api.workspace;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.WorkspaceKeys;
import graal.systems.k8s.NamespaceUtils;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import reactor.core.publisher.Mono;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Base64;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 2026-10-26: a workspace on a TRUSTED infrastructure with its own namespace is reached in THAT namespace.
 * The namespace is written by graal-api into the signed ticket, then into the session; without it (or invalid),
 * {@code graal.run.namespace}, as before. A session without a namespace keeps the former format, byte for byte.
 */
class WorkspaceRelayNamespaceTest {

    static final WorkspaceKeys KEYS = new WorkspaceKeys("workspaces-test-key");
    static final Instant NOW = Instant.parse("2026-10-26T10:00:00Z");

    private static WorkspaceProxyFilter filter() {
        NamespaceUtils namespaces = new NamespaceUtils();
        namespaces.setRunNamespace("graal-run");
        return new WorkspaceProxyFilter(KEYS, null, null, namespaces, "http://%s.%s.svc:8080", "ws.test",
                (purpose, nonce, expiresAt, now) -> Mono.just(true), Clock.fixed(NOW, ZoneOffset.UTC));
    }

    private static WorkspaceKeys.Session session(String namespace) {
        return new WorkspaceKeys.Session("energie-demo", "ws-1", "jupyter", "claire", NOW.getEpochSecond() + 600).withNamespace(namespace);
    }

    private static String host(WorkspaceKeys.Session session) {
        return filter().upstream(session, MockServerHttpRequest.get("/lab").build(), false).getHost();
    }

    @Test
    @DisplayName("the workspace address: the namespace signed into the session, otherwise graal.run.namespace (empty or invalid)")
    void upstreamFollowsTheSignedNamespace() {
        assertThat(host(session(""))).endsWith(".graal-run.svc");
        assertThat(host(session("graal-demo"))).endsWith(".graal-demo.svc");
        assertThat(host(session("evil.example.com"))).as("not a DNS-1123 label: never in the URL").endsWith(".graal-run.svc");
        assertThat(host(session("a/b"))).endsWith(".graal-run.svc");
    }

    @Test
    @DisplayName("signed session: the namespace makes the round trip; without a namespace, the old 6-field format")
    void namespaceRoundTripsAndOldFormatIsKept() {
        String signed = KEYS.sign(WorkspaceKeys.Purpose.SESSION, session("graal-demo"));
        assertThat(KEYS.verify(WorkspaceKeys.Purpose.SESSION, signed, NOW)).hasValueSatisfying(s -> assertThat(s.namespace()).isEqualTo("graal-demo"));

        String plain = KEYS.sign(WorkspaceKeys.Purpose.SESSION, session(""));
        String payload = new String(Base64.getUrlDecoder().decode(plain.substring(0, plain.indexOf('.'))), StandardCharsets.UTF_8);
        assertThat(payload.split("\\|", -1)).as("a graal.run.namespace session: the one that a not yet updated pod verifies").hasSize(6);
        assertThat(KEYS.verify(WorkspaceKeys.Purpose.SESSION, plain, NOW)).hasValueSatisfying(s -> assertThat(s.namespace()).isEmpty());
    }

    @Test
    @DisplayName("the namespace is covered by the signature: modified, the session is refused")
    void namespaceIsSigned() {
        String signed = KEYS.sign(WorkspaceKeys.Purpose.SESSION, session("graal-demo"));
        int dot = signed.indexOf('.');
        String payload = new String(Base64.getUrlDecoder().decode(signed.substring(0, dot)), StandardCharsets.UTF_8);
        String forged = Base64.getUrlEncoder().withoutPadding().encodeToString(payload.replace("graal-demo", "kube-system").getBytes(StandardCharsets.UTF_8))
                + signed.substring(dot);
        assertThat(KEYS.verify(WorkspaceKeys.Purpose.SESSION, forged, NOW)).isEmpty();
    }

    @Test
    @DisplayName("review of 2026-10-26: a `|` in a field is refused at signing; a 7th field that is not a namespace, at reading")
    void fieldsCannotShift() {
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> KEYS.sign(WorkspaceKeys.Purpose.SESSION,
                new WorkspaceKeys.Session("energie-demo", "ws-1", "jupyter", "a|99999999999", NOW.getEpochSecond() + 600)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(session("Pas.Valid").namespace()).as("withNamespace ignores an invalid name").isEmpty();
        // A value with 7 fields whose last is not a DNS-1123 label, correctly signed: refused all the same.
        String payload = "energie-demo|ws-1|jupyter|claire|" + (NOW.getEpochSecond() + 600) + "||NOT_A_NAMESPACE";
        String forged = signRaw(payload);
        assertThat(KEYS.verify(WorkspaceKeys.Purpose.SESSION, forged, NOW)).isEmpty();
        assertThat(KEYS.verify(WorkspaceKeys.Purpose.SESSION, signRaw(payload.replace("NOT_A_NAMESPACE", "graal-demo")), NOW))
                .as("control: the same construction with a valid namespace is accepted").isPresent();
    }

    /** The signed value of a raw content, as WorkspaceKeys.sign would do (same key, same usage prefix). */
    private static String signRaw(String payload) {
        try {
            javax.crypto.Mac mac = javax.crypto.Mac.getInstance("HmacSHA256");
            mac.init(new javax.crypto.spec.SecretKeySpec("workspaces-test-key".getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            byte[] signature = mac.doFinal(("session:" + payload).getBytes(StandardCharsets.UTF_8));
            Base64.Encoder b64 = Base64.getUrlEncoder().withoutPadding();
            return b64.encodeToString(payload.getBytes(StandardCharsets.UTF_8)) + "." + b64.encodeToString(signature);
        } catch (java.security.GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }
}
