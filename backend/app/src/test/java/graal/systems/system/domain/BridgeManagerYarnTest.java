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
 * Naming an identity and a project in a {@code yarn} bridge (ADR 0054) requires what setting that identity on
 * a job requires ({@code /identity/use}) and {@code /project/edit} on the project: otherwise
 * {@code /bridge/create} would be enough to run code under any identity of the tenant.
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

    @org.junit.jupiter.api.BeforeEach
    void theIdentityAdministersNothing() {
        Mockito.when(this.rbac.hasPermission(eq(this.tenant), any(Scope.class), eq("client"), eq("id-1"))).thenReturn(Mono.just(false));
    }

    @Test
    @DisplayName("a bridge of another type is not concerned")
    void otherTypes() {
        Bridge b = new Bridge();
        b.setType("kafka");
        StepVerifier.create(asUser(this.manager.checkYarnBridge(this.tenant, b, null))).verifyComplete();
        Mockito.verifyNoInteractions(this.rbac);
    }

    @Test
    @DisplayName("a yarn bridge without identity, project, infrastructure or bucket is refused")
    void metadataIsRequired() {
        StepVerifier.create(asUser(this.manager.checkYarnBridge(this.tenant,
                        yarn(Map.of("project_id", "p-1", "infrastructure_id", "i-1", "bucket", "b")), null)))
                .expectErrorSatisfies(e -> org.assertj.core.api.Assertions.assertThat(e).hasMessageContaining("identity_id"))
                .verify();
    }

    @Test
    @DisplayName("ADR 0105, H12: a malformed hdfs_mounts table is refused and named, before any permission check")
    void hdfsMountsAreValidated() {
        StepVerifier.create(asUser(this.manager.checkYarnBridge(this.tenant,
                        yarn(Map.of("identity_id", "id-1", "project_id", "p-1", "infrastructure_id", "i-1", "bucket", "b",
                                "hdfs_mounts", "nn/data=../other-seau")), null)))
                .expectErrorSatisfies(e -> org.assertj.core.api.Assertions.assertThat(e).hasMessageContaining("hdfs_mounts"))
                .verify();
        Mockito.verifyNoInteractions(this.rbac);
    }

    @Test
    @DisplayName("without /identity/use on the identity: IDENTITY_NOT_USABLE, and the project is not even consulted")
    void identityUseIsRequired() {
        Mockito.when(this.rbac.hasPermission(eq(this.tenant), any(Scope.class))).thenReturn(Mono.just(false));
        StepVerifier.create(asUser(this.manager.checkYarnBridge(this.tenant, complete(), null)))
                .expectErrorSatisfies(e -> org.assertj.core.api.Assertions.assertThat(e).hasMessageContaining("id-1"))
                .verify();
        Mockito.verify(this.rbac, Mockito.never()).doIfPermission(any(), any(String.class), any(String.class), any(String.class),
                any(Mono.class));
    }

    @Test
    @DisplayName("with /identity/use, /project/edit on the project is required; with both, the bridge passes")
    @SuppressWarnings("unchecked")
    void projectEditIsRequired() {
        Mockito.when(this.rbac.hasPermission(eq(this.tenant), any(Scope.class))).thenReturn(Mono.just(true));
        Mockito.when(this.rbac.doIfPermission(eq(this.tenant), eq(CommonActions.PROJECT), eq("p-1"), eq(CommonActions.PROJECT_EDIT),
                any(Mono.class))).thenReturn(Mono.error(new IllegalStateException("refusal /project/edit")));
        StepVerifier.create(asUser(this.manager.checkYarnBridge(this.tenant, complete(), null)))
                .expectErrorMessage("refusal /project/edit").verify();

        Mockito.when(this.rbac.doIfPermission(eq(this.tenant), eq(CommonActions.PROJECT), eq("p-1"), eq(CommonActions.PROJECT_EDIT),
                any(Mono.class))).thenAnswer(inv -> inv.getArgument(4));
        StepVerifier.create(asUser(this.manager.checkYarnBridge(this.tenant, complete(), null))).verifyComplete();
    }

    @Test
    @DisplayName("GET of a yarn bridge on a tenant without metadata: port configuration, not the old rendering (NPE)")
    @SuppressWarnings("unchecked")
    void readingAYarnBridgeUsesTheBridgeClientPort() throws Exception {
        graal.systems.system.adapter.BridgeRepositoryAdapter repo = Mockito.mock(graal.systems.system.adapter.BridgeRepositoryAdapter.class);
        graal.systems.core.date.InstantFactory clock = Mockito.mock(graal.systems.core.date.InstantFactory.class);
        BridgeManager manager = new BridgeManager(repo, null, clock, null, this.rbac);
        graal.systems.system.port.YarnBridgeClientPort port = (t, b, withToken, withKeys) -> Mono.just(Map.of("yarn-site.xml", "<x/>", "token", String.valueOf(withToken)));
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
                        .containsEntry("yarn-site.xml", "<x/>").containsEntry("token", "false"))
                .verifyComplete();
    }

    @Test
    @DisplayName("PATCH that changes the type of a bridge: refused before any permission or write (the UPDATE would not write it)")
    void typeCannotChange() {
        graal.systems.system.adapter.BridgeRepositoryAdapter repo = Mockito.mock(graal.systems.system.adapter.BridgeRepositoryAdapter.class);
        BridgeManager manager = new BridgeManager(repo, null, null, null, this.rbac);
        Bridge patched = complete();
        patched.setType("kafka");
        patched.getMetadata().set("project_id", "project-without-rights");
        patched.setConfiguration(new java.util.HashMap<>(Map.of("graal-s3.env", "AWS_ACCESS_KEY_ID=DUMMY\n")));
        StepVerifier.create(asUser(manager.updateBridge(this.tenant, complete(), patched)))
                .expectErrorSatisfies(e -> org.assertj.core.api.Assertions.assertThat(e).hasMessageContaining("type"))
                .verify();
        Mockito.verifyNoInteractions(repo, this.rbac);
    }

    @Test
    @DisplayName("GET of a yarn bridge without graal's bridge (domain off): 501 yarn-bridge, no more old *-site.xml rendering")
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
    @DisplayName("GET of a yarn bridge: the S3 keys with the token for a USER, never for a CLIENT token (agent, application)")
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
    @DisplayName("PATCH of a yarn bridge: the rendered configuration (token included) is never saved, nor read back by the list")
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
        Mockito.when(repo.findAllBridges(eq(this.tenant), any(), eq(graal.systems.security.rbac.ReadableRows.ALL))).thenReturn(Mono.just(
                new org.springframework.data.domain.PageImpl<>(List.of(stored))));
        Mockito.when(this.rbac.grantedResources(this.tenant, CommonActions.BRIDGE, CommonActions.BRIDGE_READ))
                .thenReturn(Mono.just(graal.systems.security.rbac.GrantedResources.ALL));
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
