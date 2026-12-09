package graal.systems.support.domain;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.FeatureDisabledException;
import graal.systems.core.InternalException;
import graal.systems.support.ClientError;
import graal.systems.support.port.ClientErrorInputPort;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import reactor.test.StepVerifier;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@link ClientErrorManager} : ce qui est journalisé d'un rapport de la console, les bornes, le débit et
 * l'interrupteur (chantier P2 « erreurs client », 2026-10-19).
 */
class ClientErrorManagerTest {

    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();

    private ClientErrorManager manager(boolean enabled, int maxPerMinute) {
        return new ClientErrorManager(enabled, maxPerMinute,
                new StaticListableBeanFactory(Map.of("registry", this.registry)).getBeanProvider(MeterRegistry.class));
    }

    private static ClientError error(String kind, String message) {
        return new ClientError(kind, message, null, null, null, null, null);
    }

    @Test
    @DisplayName("un rapport valide est compté sous son kind, et lui seul")
    void aValidReportIsCountedUnderItsKind() {
        ClientErrorManager manager = manager(true, 30);
        StepVerifier.create(manager.report("t", "u", new ClientError("query", "HTTP 500", "Error: boom\n    at f (https://c/assets/i.js:1:2)",
                "/energie-demo/jobs", "Mozilla/5.0", "4bf92f3577b34da6", "0.1.0+abc"))).verifyComplete();
        assertThat(this.registry.get(ClientErrorManager.METRIC).tag("kind", "query").counter().count()).isEqualTo(1.0);
        assertThat(this.registry.find(ClientErrorManager.METRIC).tag("kind", "render").counter()).isNull();
    }

    @Test
    @DisplayName("les query strings et fragments des URL citées sont retirés, la ligne:colonne d'un cadre de pile reste")
    void queryStringsAreStripped() {
        ClientError clean = manager(true, 30).sanitize(new ClientError("other",
                "Failed to fetch /api/v1/search?q=paie-confidentielle&limit=5",
                "at g (https://console.example/assets/index-abc.js?v=42:12:34)\nat h (https://console.example/a.js#frag)",
                "/energie-demo/search?q=salaires#haut", null, null, null));
        assertThat(clean.message()).isEqualTo("Failed to fetch /api/v1/search").doesNotContain("paie");
        assertThat(clean.stack()).isEqualTo("at g (https://console.example/assets/index-abc.js:12:34)\nat h (https://console.example/a.js)");
        assertThat(clean.route()).isEqualTo("/energie-demo/search");
    }

    @Test
    @DisplayName("un point d'interrogation de prose n'est pas une query string")
    void proseIsKept() {
        assertThat(ClientErrorManager.stripQueries("Cannot read properties of undefined? (reading 'id')"))
                .isEqualTo("Cannot read properties of undefined? (reading 'id')");
    }

    @Test
    @DisplayName("message, pile et agent utilisateur sont tronqués, les caractères de contrôle neutralisés")
    void longValuesAreTruncated() {
        ClientError clean = manager(true, 30).sanitize(new ClientError("render", "m".repeat(5000) + "\u0007",
                "s".repeat(20_000), null, "u".repeat(2000), null, null));
        assertThat(clean.message()).hasSize(ClientErrorManager.MAX_MESSAGE + 1).endsWith("…");
        assertThat(clean.stack()).hasSize(ClientErrorManager.MAX_STACK + 1);
        assertThat(clean.userAgent()).hasSize(ClientErrorManager.MAX_USER_AGENT + 1);
    }

    @Test
    @DisplayName("kind hors liste, message absent, route qui n'est pas un chemin, traceId ou release mal formés : 400, refus compté")
    void invalidReportsAreRefused() {
        ClientErrorManager manager = manager(true, 30);
        for (ClientError bad : new ClientError[]{
                error("crash", "x"), error(null, "x"), error("query", " "), error("query", null),
                new ClientError("query", "x", null, "https://ailleurs.example/x", null, null, null),
                new ClientError("query", "x", null, null, null, "pas une ref !", null),
                new ClientError("query", "x", null, null, null, null, "1.0 <script>")}) {
            assertThatThrownBy(() -> manager.sanitize(bad)).isInstanceOf(InternalException.class)
                    .hasMessageContaining("CLIENT_ERROR_INVALID");
        }
        assertThat(this.registry.get(ClientErrorManager.REJECTED_METRIC).tag("reason", "invalid").counter().count()).isEqualTo(7.0);
        StepVerifier.create(manager.report("t", "u", error("crash", "x"))).expectError(InternalException.class).verify();
    }

    @Test
    @DisplayName("au-delà du plafond par minute, l'appelant est refusé ; un autre appelant ne l'est pas")
    void theRateIsLimitedPerCaller() {
        ClientErrorManager manager = manager(true, 3);
        for (int i = 0; i < 3; i++) {
            StepVerifier.create(manager.admit("t", "alice")).expectNext(true).verifyComplete();
        }
        StepVerifier.create(manager.admit("t", "alice")).expectNext(false).verifyComplete();
        StepVerifier.create(manager.admit("t", "bob")).expectNext(true).verifyComplete();
        StepVerifier.create(manager.admit("autre", "alice")).expectNext(true).verifyComplete();
        assertThat(this.registry.get(ClientErrorManager.REJECTED_METRIC).tag("reason", "rate_limited").counter().count()).isEqualTo(1.0);
    }

    @Test
    @DisplayName("coupée par graal.client-errors.enabled=false : feature_disabled (501), rien n'est compté")
    void theSwitchCutsTheFeature() {
        StepVerifier.create(manager(false, 30).admit("t", "u"))
                .expectErrorSatisfies(e -> assertThat(e).isInstanceOf(FeatureDisabledException.class)
                        .extracting(x -> ((FeatureDisabledException) x).getFeature()).isEqualTo("client-errors"))
                .verify();
        assertThat(this.registry.getMeters()).isEmpty();
    }

    @Test
    @DisplayName("une valeur journalisée tient sur une ligne : sauts de ligne et guillemets échappés")
    void loggedValuesStayOnOneLine() {
        assertThat(ClientErrorManager.escape("a\"b\nc\r\td\\")).isEqualTo("a\\\"b\\nc\\r\\td\\\\").doesNotContain("\n");
    }

    @Test
    @DisplayName("les raisons de refus et les kinds sont bornés (cardinalité des étiquettes)")
    void tagsAreBounded() {
        assertThat(ClientError.Kind.values()).extracting(ClientError.Kind::wire).containsExactly("render", "query", "mutation", "other");
        assertThat(ClientErrorInputPort.Rejection.values()).extracting(ClientErrorInputPort.Rejection::wire)
                .containsExactly("rate_limited", "too_large", "invalid");
    }
}
