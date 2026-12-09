package graal.systems.system.domain;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.AuthenticationType;
import graal.systems.core.InternalAuthentication;
import graal.systems.core.Metadata;
import graal.systems.core.Tenant;
import graal.systems.security.rbac.CommonActions;
import graal.systems.security.rbac.RbacService;
import graal.systems.security.rbac.Scope;
import graal.systems.system.Bridge;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.util.List;
import java.util.Map;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;

/**
 * Nommer une identité et un projet dans un pont {@code yarn} (ADR 0054) exige ce que poser cette identité sur
 * un job exige ({@code /identity/use}) et {@code /project/edit} sur le projet : sinon {@code /bridge/create}
 * suffirait pour faire tourner du code sous n'importe quelle identité du locataire.
 */
class BridgeManagerYarnTest {

    private final RbacService rbac = Mockito.mock(RbacService.class);
    private final BridgeManager manager = new BridgeManager(null, null, null, null, this.rbac);
    private final Tenant tenant = tenant();

    private static Tenant tenant() {
        Tenant t = new Tenant();
        t.setId("energie-demo");
        return t;
    }

    private static Bridge yarn(Map<String, String> meta) {
        Bridge b = new Bridge();
        b.setId("br-1");
        b.setType("yarn");
        Metadata m = new Metadata();
        meta.forEach(m::set);
        b.setMetadata(m);
        return b;
    }

    private static Bridge complete() {
        return yarn(Map.of("identity_id", "id-1", "project_id", "p-1", "infrastructure_id", "i-1", "bucket", "b"));
    }

    private <T> Mono<T> asUser(Mono<T> mono) {
        InternalAuthentication user = new InternalAuthentication("energie-demo", AuthenticationType.USER, null, "carole",
                List.of(), false, null);
        return mono.contextWrite(ReactiveSecurityContextHolder.withAuthentication(user));
    }

    @Test
    @DisplayName("un pont d'un autre type n'est pas concerné")
    void otherTypes() {
        Bridge b = new Bridge();
        b.setType("kafka");
        StepVerifier.create(asUser(this.manager.checkYarnBridge(this.tenant, b))).verifyComplete();
        Mockito.verifyNoInteractions(this.rbac);
    }

    @Test
    @DisplayName("un pont yarn sans identité, projet, infrastructure ou bucket est refusé")
    void metadataIsRequired() {
        StepVerifier.create(asUser(this.manager.checkYarnBridge(this.tenant,
                        yarn(Map.of("project_id", "p-1", "infrastructure_id", "i-1", "bucket", "b")))))
                .expectErrorSatisfies(e -> org.assertj.core.api.Assertions.assertThat(e).hasMessageContaining("identity_id"))
                .verify();
    }

    @Test
    @DisplayName("ADR 0105, H12 : une table hdfs_mounts hors forme est refusée et nommée, avant tout contrôle de droit")
    void hdfsMountsAreValidated() {
        StepVerifier.create(asUser(this.manager.checkYarnBridge(this.tenant,
                        yarn(Map.of("identity_id", "id-1", "project_id", "p-1", "infrastructure_id", "i-1", "bucket", "b",
                                "hdfs_mounts", "nn/data=../autre-seau")))))
                .expectErrorSatisfies(e -> org.assertj.core.api.Assertions.assertThat(e).hasMessageContaining("hdfs_mounts"))
                .verify();
        Mockito.verifyNoInteractions(this.rbac);
    }

    @Test
    @DisplayName("sans /identity/use sur l'identité : IDENTITY_NOT_USABLE, et le projet n'est même pas consulté")
    void identityUseIsRequired() {
        Mockito.when(this.rbac.hasPermission(eq(this.tenant), any(Scope.class))).thenReturn(Mono.just(false));
        StepVerifier.create(asUser(this.manager.checkYarnBridge(this.tenant, complete())))
                .expectErrorSatisfies(e -> org.assertj.core.api.Assertions.assertThat(e).hasMessageContaining("id-1"))
                .verify();
        Mockito.verify(this.rbac, Mockito.never()).doIfPermission(any(), any(String.class), any(String.class), any(String.class),
                any(Mono.class));
    }

    @Test
    @DisplayName("avec /identity/use, /project/edit sur le projet est exigé ; avec les deux, le pont passe")
    @SuppressWarnings("unchecked")
    void projectEditIsRequired() {
        Mockito.when(this.rbac.hasPermission(eq(this.tenant), any(Scope.class))).thenReturn(Mono.just(true));
        Mockito.when(this.rbac.doIfPermission(eq(this.tenant), eq(CommonActions.PROJECT), eq("p-1"), eq(CommonActions.PROJECT_EDIT),
                any(Mono.class))).thenReturn(Mono.error(new IllegalStateException("refus /project/edit")));
        StepVerifier.create(asUser(this.manager.checkYarnBridge(this.tenant, complete())))
                .expectErrorMessage("refus /project/edit").verify();

        Mockito.when(this.rbac.doIfPermission(eq(this.tenant), eq(CommonActions.PROJECT), eq("p-1"), eq(CommonActions.PROJECT_EDIT),
                any(Mono.class))).thenAnswer(inv -> inv.getArgument(4));
        StepVerifier.create(asUser(this.manager.checkYarnBridge(this.tenant, complete()))).verifyComplete();
    }

    @Test
    @DisplayName("GET d'un pont yarn sur un locataire sans métadonnées : configuration du port, pas l'ancien rendu (NPE)")
    @SuppressWarnings("unchecked")
    void readingAYarnBridgeUsesTheBridgeClientPort() throws Exception {
        graal.systems.system.adapter.BridgeRepositoryAdapter repo = Mockito.mock(graal.systems.system.adapter.BridgeRepositoryAdapter.class);
        graal.systems.core.date.InstantFactory clock = Mockito.mock(graal.systems.core.date.InstantFactory.class);
        BridgeManager manager = new BridgeManager(repo, null, clock, null, this.rbac);
        graal.systems.system.port.YarnBridgeClientPort port = (t, b, withToken, withKeys) -> Mono.just(Map.of("yarn-site.xml", "<x/>", "jeton", String.valueOf(withToken)));
        java.lang.reflect.Field f = BridgeManager.class.getDeclaredField("yarnBridgeClient");
        f.setAccessible(true);
        f.set(manager, port);
        Bridge bridge = complete();
        Mockito.when(repo.findBridgeById(eq(this.tenant), eq("br-1"))).thenReturn(Mono.just(bridge));
        Mockito.when(this.rbac.doIfPermission(eq(this.tenant), eq(CommonActions.BRIDGE), eq("br-1"), eq(CommonActions.BRIDGE_READ),
                any(Mono.class))).thenAnswer(inv -> inv.getArgument(4));
        Mockito.when(this.rbac.hasPermission(eq(this.tenant), eq(CommonActions.BRIDGE), eq("br-1"), eq(CommonActions.BRIDGE_EDIT)))
                .thenReturn(Mono.just(false));
        StepVerifier.create(asUser(manager.findBridgeById(this.tenant, "br-1")))
                .assertNext(b -> org.assertj.core.api.Assertions.assertThat(b.getConfiguration())
                        .containsEntry("yarn-site.xml", "<x/>").containsEntry("jeton", "false"))
                .verifyComplete();
    }

    @Test
    @DisplayName("PATCH qui change le type d'un pont : refusé avant tout droit ni écriture (l'UPDATE ne l'écrirait pas)")
    void typeCannotChange() {
        graal.systems.system.adapter.BridgeRepositoryAdapter repo = Mockito.mock(graal.systems.system.adapter.BridgeRepositoryAdapter.class);
        BridgeManager manager = new BridgeManager(repo, null, null, null, this.rbac);
        Bridge patched = complete();
        patched.setType("kafka");
        patched.getMetadata().set("project_id", "projet-sans-droit");
        patched.setConfiguration(new java.util.HashMap<>(Map.of("graal-s3.env", "AWS_ACCESS_KEY_ID=FACTICE\n")));
        StepVerifier.create(asUser(manager.updateBridge(this.tenant, complete(), patched)))
                .expectErrorSatisfies(e -> org.assertj.core.api.Assertions.assertThat(e).hasMessageContaining("type"))
                .verify();
        Mockito.verifyNoInteractions(repo, this.rbac);
    }

    @Test
    @DisplayName("GET d'un pont yarn sans le pont de graal (domaine coupé) : 501 yarn-bridge, plus d'ancien rendu *-site.xml")
    @SuppressWarnings("unchecked")
    void yarnBridgeWithoutGraalBridgeIsDisabled() {
        graal.systems.system.adapter.BridgeRepositoryAdapter repo = Mockito.mock(graal.systems.system.adapter.BridgeRepositoryAdapter.class);
        BridgeManager manager = new BridgeManager(repo, null, null, null, this.rbac);
        Mockito.when(repo.findBridgeById(eq(this.tenant), eq("br-1"))).thenAnswer(inv -> Mono.just(complete()));
        Mockito.when(this.rbac.doIfPermission(eq(this.tenant), eq(CommonActions.BRIDGE), eq("br-1"), eq(CommonActions.BRIDGE_READ),
                any(Mono.class))).thenAnswer(inv -> inv.getArgument(4));
        StepVerifier.create(asUser(manager.findBridgeById(this.tenant, "br-1")))
                .expectErrorSatisfies(e -> org.assertj.core.api.Assertions.assertThat(e)
                        .isInstanceOf(graal.systems.core.FeatureDisabledException.class)
                        .hasMessageContaining("yarn-bridge"))
                .verify();
    }

    @Test
    @DisplayName("GET d'un pont yarn : les clés S3 avec le jeton pour un UTILISATEUR, jamais pour un jeton CLIENT (agent, application)")
    @SuppressWarnings("unchecked")
    void s3KeysOnlyForUsers() throws Exception {
        graal.systems.system.adapter.BridgeRepositoryAdapter repo = Mockito.mock(graal.systems.system.adapter.BridgeRepositoryAdapter.class);
        BridgeManager manager = new BridgeManager(repo, null, null, null, this.rbac);
        graal.systems.system.port.YarnBridgeClientPort port = (t, b, withToken, withKeys) -> Mono.just(withKeys
                ? Map.of("graal-yarn.tokens", "x", graal.systems.system.port.YarnBridgeClientPort.S3_FILE, "k")
                : Map.of("graal-yarn.tokens", String.valueOf(withToken)));
        java.lang.reflect.Field f = BridgeManager.class.getDeclaredField("yarnBridgeClient");
        f.setAccessible(true);
        f.set(manager, port);
        Mockito.when(repo.findBridgeById(eq(this.tenant), eq("br-1"))).thenAnswer(inv -> Mono.just(complete()));
        Mockito.when(this.rbac.doIfPermission(eq(this.tenant), eq(CommonActions.BRIDGE), eq("br-1"), eq(CommonActions.BRIDGE_READ),
                any(Mono.class))).thenAnswer(inv -> inv.getArgument(4));
        Mockito.when(this.rbac.hasPermission(eq(this.tenant), eq(CommonActions.BRIDGE), eq("br-1"), eq(CommonActions.BRIDGE_EDIT)))
                .thenReturn(Mono.just(true));
        Mockito.when(this.rbac.hasPermission(eq(this.tenant), any(Scope.class))).thenReturn(Mono.just(true));

        StepVerifier.create(asUser(manager.findBridgeById(this.tenant, "br-1")))
                .assertNext(b -> org.assertj.core.api.Assertions.assertThat(b.getConfiguration())
                        .containsKey(graal.systems.system.port.YarnBridgeClientPort.S3_FILE))
                .verifyComplete();

        InternalAuthentication client = new InternalAuthentication("energie-demo", AuthenticationType.CLIENT, null, "agent-1",
                List.of(), false, null);
        StepVerifier.create(manager.findBridgeById(this.tenant, "br-1")
                        .contextWrite(ReactiveSecurityContextHolder.withAuthentication(client)))
                .assertNext(b -> org.assertj.core.api.Assertions.assertThat(b.getConfiguration())
                        .containsEntry("graal-yarn.tokens", "true")
                        .doesNotContainKey(graal.systems.system.port.YarnBridgeClientPort.S3_FILE))
                .verifyComplete();
    }

    @Test
    @DisplayName("PATCH d'un pont yarn : la configuration rendue (jeton compris) n'est jamais enregistrée, ni relue par la liste")
    @SuppressWarnings("unchecked")
    void renderedConfigurationIsNeverPersisted() {
        graal.systems.system.adapter.BridgeRepositoryAdapter repo = Mockito.mock(graal.systems.system.adapter.BridgeRepositoryAdapter.class);
        BridgeManager manager = new BridgeManager(repo, null, null, null, this.rbac);
        Mockito.when(this.rbac.hasPermission(eq(this.tenant), any(Scope.class))).thenReturn(Mono.just(true));
        Mockito.when(this.rbac.doIfPermission(eq(this.tenant), any(String.class), any(String.class), any(String.class), any(Mono.class)))
                .thenAnswer(inv -> inv.getArgument(4));
        Mockito.when(repo.updateBridge(eq(this.tenant), any(Bridge.class))).thenAnswer(inv -> Mono.just(inv.getArgument(1)));
        Bridge patched = complete();
        patched.setConfiguration(new java.util.HashMap<>(Map.of("core-site.xml", "<x/>", "graal-yarn.tokens", "SkVUT04=")));

        StepVerifier.create(asUser(manager.updateBridge(this.tenant, complete(), patched)))
                .assertNext(b -> org.assertj.core.api.Assertions.assertThat(b.getConfiguration()).isEmpty())
                .verifyComplete();
        Mockito.verify(repo).updateBridge(eq(this.tenant), Mockito.argThat(b -> b.getConfiguration().isEmpty()));

        Bridge stored = complete();
        stored.setConfiguration(new java.util.HashMap<>(Map.of("graal-yarn.tokens", "SkVUT04=")));
        Mockito.when(repo.findAllBridges(eq(this.tenant), any())).thenReturn(Mono.just(
                new org.springframework.data.domain.PageImpl<>(List.of(stored))));
        Mockito.when(this.rbac.hasPermission(eq(this.tenant), any(Bridge.class), eq(CommonActions.BRIDGE_READ))).thenReturn(Mono.just(true));
        java.lang.reflect.Field f;
        try {
            f = BridgeManager.class.getDeclaredField("yarnBridgeClient");
            f.setAccessible(true);
            f.set(manager, (graal.systems.system.port.YarnBridgeClientPort) (t, b, withToken, withKeys) -> Mono.just(Map.of()));
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
        StepVerifier.create(asUser(manager.findBridges(this.tenant, org.springframework.data.domain.PageRequest.of(0, 10))))
                .assertNext(page -> org.assertj.core.api.Assertions.assertThat(page.getContent().getFirst().getConfiguration()).isEmpty())
                .verifyComplete();
    }
}
