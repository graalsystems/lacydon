package graal.systems.system.yarn;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.FeatureDisabledException;
import graal.systems.core.Metadata;
import graal.systems.core.Tenant;
import graal.systems.system.Bridge;
import graal.systems.system.adapter.BridgeRepositoryAdapter;
import graal.systems.system.port.TenantManagerInputPort;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.test.web.reactive.server.WebTestClient;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.nio.charset.StandardCharsets;
import java.time.Instant;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;

/**
 * Les gardes de {@code /yarn/v1} (ADR 0054) : sans jeton de pont valide, rien ne passe (401, message
 * nommé) ; un jeton n'est reconnu que pour un pont {@code yarn} qui nomme encore la même identité et le
 * même projet ; sans clé, la fonction est coupée ({@code feature_disabled}), jamais ouverte.
 */
class YarnBridgeRouterTest {

    private static final byte[] KEY = "k".repeat(40).getBytes(StandardCharsets.UTF_8);
    private static final YarnBridgeSettings SETTINGS = new YarnBridgeSettings("graal-yarn-bridge:8032", 10020, 3600,
            "registry.example.com/graal-runtime/yarn-bridge:1.0.0", 600);

    private static Bridge bridge(String type, String identity, String project) {
        Bridge b = new Bridge();
        b.setId("br-1");
        b.setType(type);
        Metadata m = new Metadata();
        m.set(YarnApplications.META_IDENTITY, identity);
        m.set(YarnApplications.META_PROJECT, project);
        b.setMetadata(m);
        return b;
    }

    private static YarnApplications apps(YarnBridgeTokens tokens, Bridge bridge) {
        TenantManagerInputPort tenants = Mockito.mock(TenantManagerInputPort.class);
        Tenant t = new Tenant();
        t.setId("energie-demo");
        Mockito.when(tenants.findTenantById(eq("energie-demo"))).thenReturn(Mono.just(t));
        Mockito.when(tenants.findTenantById(Mockito.argThat(s -> !"energie-demo".equals(s)))).thenReturn(Mono.empty());
        BridgeRepositoryAdapter bridges = Mockito.mock(BridgeRepositoryAdapter.class);
        Mockito.when(bridges.findBridgeById(any(), eq("br-1"))).thenReturn(bridge == null ? Mono.empty() : Mono.just(bridge));
        return new YarnApplications(tokens, SETTINGS, tenants, bridges, null, null, null);
    }

    private static WebTestClient client(YarnApplications apps) {
        return WebTestClient.bindToRouterFunction(new YarnBridgeConfig().yarnBridgeRouterFunction(apps)).build();
    }

    private static long later() {
        return Instant.now().getEpochSecond() + 600;
    }

    @Test
    @DisplayName("sans en-tête, avec un jeton forgé ou expiré : 401 et un message, sur chaque route")
    void refusesWithoutAValidToken() {
        YarnBridgeTokens tokens = new YarnBridgeTokens(KEY);
        WebTestClient c = client(apps(tokens, bridge("yarn", "id-1", "p-1")));
        String forged = new YarnBridgeTokens("z".repeat(40).getBytes(StandardCharsets.UTF_8))
                .mint("energie-demo", "br-1", "p-1", "id-1", later(), "n");
        String expired = tokens.mint("energie-demo", "br-1", "p-1", "id-1", Instant.now().getEpochSecond() - 5, "n");
        for (String auth : new String[]{null, "GraalYarn ", "GraalYarn " + forged, "GraalYarn " + expired, "Bearer x"}) {
            WebTestClient.RequestHeadersSpec<?> list = c.get().uri("/yarn/v1/applications");
            WebTestClient.RequestHeadersSpec<?> report = c.get().uri("/yarn/v1/applications/application_1_0001");
            WebTestClient.RequestHeadersSpec<?> kill = c.post().uri("/yarn/v1/applications/application_1_0001/kill");
            WebTestClient.RequestHeadersSpec<?> submit = c.post().uri("/yarn/v1/applications").bodyValue("{}");
            WebTestClient.RequestHeadersSpec<?> containers = c.post().uri("/yarn/v1/applications/application_1_0001/containers")
                    .bodyValue("{\"containers\":[{\"slot\":\"c1\",\"memory_mb\":1024,\"vcores\":1}]}");
            for (WebTestClient.RequestHeadersSpec<?> r : new WebTestClient.RequestHeadersSpec<?>[]{list, report, kill, submit, containers}) {
                if (auth != null) {
                    r.header("Authorization", auth);
                }
                r.exchange().expectStatus().isUnauthorized().expectBody().jsonPath("$.message").value(
                        m -> org.assertj.core.api.Assertions.assertThat(m.toString()).contains("jeton de pont"));
            }
        }
    }

    @Test
    @DisplayName("un jeton valide n'est reconnu que pour un pont yarn qui nomme la même identité et le même projet")
    void tokenMustStillMatchTheBridge() {
        YarnBridgeTokens tokens = new YarnBridgeTokens(KEY);
        String token = "GraalYarn " + tokens.mint("energie-demo", "br-1", "p-1", "id-1", later(), "n");
        for (Bridge b : new Bridge[]{null, bridge("kafka", "id-1", "p-1"), bridge("yarn", "id-2", "p-1"),
                bridge("yarn", "id-1", "p-2")}) {
            client(apps(tokens, b)).get().uri("/yarn/v1/applications").header("Authorization", token)
                    .exchange().expectStatus().isUnauthorized();
        }
        String otherTenant = "GraalYarn " + tokens.mint("autre", "br-1", "p-1", "id-1", later(), "n");
        client(apps(tokens, bridge("yarn", "id-1", "p-1"))).get().uri("/yarn/v1/applications")
                .header("Authorization", otherTenant).exchange().expectStatus().isUnauthorized();
    }

    @Test
    @DisplayName("état et conteneurs au nom d'UNE application : jeton HMAC de cette application seulement")
    void applicationTokenGuardsStateAndContainers() {
        YarnBridgeTokens tokens = new YarnBridgeTokens(KEY);
        WebTestClient c = client(apps(tokens, bridge("yarn", "id-1", "p-1")));
        String other = tokens.nmRegistrationToken("application_1_0002");
        for (String token : new String[]{"", "x", other}) {
            c.get().uri("/yarn/v1/applications/application_1_0001/state").header("X-Graal-NM-Token", token)
                    .exchange().expectStatus().isUnauthorized();
            c.put().uri("/yarn/v1/applications/application_1_0001/state").header("X-Graal-NM-Token", token)
                    .bodyValue("{\"state\":\"{}\"}").exchange().expectStatus().isUnauthorized();
            c.post().uri("/yarn/v1/applications/application_1_0001/containers").header("X-Graal-NM-Token", token)
                    .bodyValue("{\"containers\":[{\"slot\":\"c1\",\"memory_mb\":1024,\"vcores\":1}]}")
                    .exchange().expectStatus().isUnauthorized();
        }
        // le bon jeton, sans magasin d'état (pas de base dans ce test) : 501 nommé, jamais un état servi
        c.get().uri("/yarn/v1/applications/application_1_0001/state")
                .header("X-Graal-NM-Token", tokens.nmRegistrationToken("application_1_0001"))
                .exchange().expectStatus().isEqualTo(501);
    }

    @Test
    @DisplayName("sans clé, chaque appel est coupé par feature_disabled (jamais servi sans authentification)")
    void withoutKeyTheFeatureIsDisabled() {
        YarnApplications apps = apps(null, bridge("yarn", "id-1", "p-1"));
        org.assertj.core.api.Assertions.assertThat(apps.enabled()).isFalse();
        StepVerifier.create(apps.list("GraalYarn x")).expectError(FeatureDisabledException.class).verify();
        StepVerifier.create(apps.report("GraalYarn x", "application_1_0001")).expectError(FeatureDisabledException.class).verify();
        StepVerifier.create(apps.kill("GraalYarn x", "application_1_0001")).expectError(FeatureDisabledException.class).verify();
    }
}
