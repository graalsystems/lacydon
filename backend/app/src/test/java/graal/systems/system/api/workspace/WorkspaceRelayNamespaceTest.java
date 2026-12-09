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
 * 2026-10-26 : un espace de travail sur une infrastructure FIABLE à namespace propre est joint dans CE namespace.
 * Le namespace est inscrit par graal-api dans le ticket signé, puis dans la session ; sans lui (ou invalide),
 * {@code graal.run.namespace}, comme avant. Une session sans namespace garde l'ancien format, octet pour octet.
 */
class WorkspaceRelayNamespaceTest {

    static final WorkspaceKeys KEYS = new WorkspaceKeys("cle-de-test-des-espaces");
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
    @DisplayName("l'adresse de l'espace : le namespace signé dans la session, sinon graal.run.namespace (vide ou invalide)")
    void upstreamFollowsTheSignedNamespace() {
        assertThat(host(session(""))).endsWith(".graal-run.svc");
        assertThat(host(session("graal-demo"))).endsWith(".graal-demo.svc");
        assertThat(host(session("evil.example.com"))).as("pas un label DNS-1123 : jamais dans l'URL").endsWith(".graal-run.svc");
        assertThat(host(session("a/b"))).endsWith(".graal-run.svc");
    }

    @Test
    @DisplayName("session signée : le namespace fait l'aller-retour ; sans namespace, l'ancien format à 6 champs")
    void namespaceRoundTripsAndOldFormatIsKept() {
        String signed = KEYS.sign(WorkspaceKeys.Purpose.SESSION, session("graal-demo"));
        assertThat(KEYS.verify(WorkspaceKeys.Purpose.SESSION, signed, NOW)).hasValueSatisfying(s -> assertThat(s.namespace()).isEqualTo("graal-demo"));

        String plain = KEYS.sign(WorkspaceKeys.Purpose.SESSION, session(""));
        String payload = new String(Base64.getUrlDecoder().decode(plain.substring(0, plain.indexOf('.'))), StandardCharsets.UTF_8);
        assertThat(payload.split("\\|", -1)).as("une session de graal.run.namespace : celle qu'un pod pas encore mis à jour vérifie").hasSize(6);
        assertThat(KEYS.verify(WorkspaceKeys.Purpose.SESSION, plain, NOW)).hasValueSatisfying(s -> assertThat(s.namespace()).isEmpty());
    }

    @Test
    @DisplayName("le namespace est couvert par la signature : modifié, la session est refusée")
    void namespaceIsSigned() {
        String signed = KEYS.sign(WorkspaceKeys.Purpose.SESSION, session("graal-demo"));
        int dot = signed.indexOf('.');
        String payload = new String(Base64.getUrlDecoder().decode(signed.substring(0, dot)), StandardCharsets.UTF_8);
        String forged = Base64.getUrlEncoder().withoutPadding().encodeToString(payload.replace("graal-demo", "kube-system").getBytes(StandardCharsets.UTF_8))
                + signed.substring(dot);
        assertThat(KEYS.verify(WorkspaceKeys.Purpose.SESSION, forged, NOW)).isEmpty();
    }

    @Test
    @DisplayName("revue du 2026-10-26 : un `|` dans un champ est refusé à la signature ; un 7e champ qui n'est pas un namespace, à la lecture")
    void fieldsCannotShift() {
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> KEYS.sign(WorkspaceKeys.Purpose.SESSION,
                new WorkspaceKeys.Session("energie-demo", "ws-1", "jupyter", "a|99999999999", NOW.getEpochSecond() + 600)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(session("Pas.Valide").namespace()).as("withNamespace ignore un nom invalide").isEmpty();
        // Une valeur à 7 champs dont le dernier n'est pas un label DNS-1123, correctement signée : refusée quand même.
        String payload = "energie-demo|ws-1|jupyter|claire|" + (NOW.getEpochSecond() + 600) + "||PAS_UN_NAMESPACE";
        String forged = signRaw(payload);
        assertThat(KEYS.verify(WorkspaceKeys.Purpose.SESSION, forged, NOW)).isEmpty();
        assertThat(KEYS.verify(WorkspaceKeys.Purpose.SESSION, signRaw(payload.replace("PAS_UN_NAMESPACE", "graal-demo")), NOW))
                .as("témoin : la même construction avec un namespace valide est acceptée").isPresent();
    }

    /** La valeur signée d'un contenu brut, comme le ferait WorkspaceKeys.sign (même clé, même préfixe d'usage). */
    private static String signRaw(String payload) {
        try {
            javax.crypto.Mac mac = javax.crypto.Mac.getInstance("HmacSHA256");
            mac.init(new javax.crypto.spec.SecretKeySpec("cle-de-test-des-espaces".getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            byte[] signature = mac.doFinal(("session:" + payload).getBytes(StandardCharsets.UTF_8));
            Base64.Encoder b64 = Base64.getUrlEncoder().withoutPadding();
            return b64.encodeToString(payload.getBytes(StandardCharsets.UTF_8)) + "." + b64.encodeToString(signature);
        } catch (java.security.GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }
}
