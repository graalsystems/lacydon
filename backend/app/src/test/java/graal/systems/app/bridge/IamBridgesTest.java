package graal.systems.app.bridge;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Application;
import graal.systems.core.AuthenticationType;
import graal.systems.core.Identity;
import graal.systems.core.InternalAuthentication;
import graal.systems.core.InternalException;
import graal.systems.core.RoleAssignment;
import graal.systems.core.Tenant;
import graal.systems.core.User;
import graal.systems.iam.port.ApplicationManagerInputPort;
import graal.systems.iam.port.IdentityManagerInputPort;
import graal.systems.iam.port.RoleManagerInputPort;
import graal.systems.iam.port.TenantManagerInputPort;
import graal.systems.iam.port.UserManagerInputPort;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;
import java.util.function.Function;

import static graal.systems.app.bridge.InternalCallTest.currentAuthentication;
import static graal.systems.app.bridge.InternalCallTest.tenant;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The iam bridges: one test per bridge (sixteen beans), plus the checks that the HTTP call made —
 * tenant reread, absence returned as an explicit error, identity of the internal token, copy of what is
 * transmitted. Each call starts from a NON-BLOCKING Reactor thread: a {@code block()} slipped into a
 * bridge would throw an {@code IllegalStateException} there.
 */
class IamBridgesTest {

    private final TenantManagerInputPort tenants = mock(TenantManagerInputPort.class);
    private final UserManagerInputPort users = mock(UserManagerInputPort.class);
    private final IdentityManagerInputPort identities = mock(IdentityManagerInputPort.class);
    private final ApplicationManagerInputPort applications = mock(ApplicationManagerInputPort.class);
    private final RoleManagerInputPort roles = mock(RoleManagerInputPort.class);

    private final IamBridges bridges = new IamBridges(new InternalCall("", "graal-internal", "platform-admin"),
            this.tenants, this.users, this.identities, this.applications, this.roles);

    /** The tenant that the caller passes: an object of its own, already resolved on its side. */
    private final Tenant callerTenant = tenant("energie-demo");
    /** The one that iam rereads by its identifier: that is the one the managers receive. */
    private final Tenant iamTenant = tenant("energie-demo");

    /** The authentications under which the target managers were called. */
    private final List<Authentication> seen = new ArrayList<>();

    private final User user = User.builder().id("u1").username("claire").build();
    private final Identity identity = new Identity();
    private final Application application = new Application();

    @BeforeEach
    void before() {
        when(this.tenants.findTenantById("energie-demo")).thenReturn(Mono.just(this.iamTenant).hide());
        when(this.tenants.findTenantById("unknown")).thenReturn(Mono.<Tenant>empty().hide());
        this.identity.setId("i1");
        this.application.setId("a1");

        when(this.users.findUserById(eq(this.iamTenant), eq("u1"))).thenReturn(observed(this.user));
        when(this.users.findUserById(eq(this.iamTenant), eq("absent"))).thenReturn(observed(null));
        when(this.users.findUsers(this.iamTenant)).thenReturn(observed(this.user).flux());
        when(this.users.findUserByRemoteUserId(eq(this.iamTenant), eq("kc-1"))).thenReturn(observed(this.user));
        when(this.users.findUserByRemoteUserId(eq(this.iamTenant), eq("kc-absent"))).thenReturn(observed(null));
        when(this.identities.findIdentityById(eq(this.iamTenant), eq("i1"))).thenReturn(observed(this.identity));
        when(this.identities.findIdentityById(eq(this.iamTenant), eq("absent"))).thenReturn(observed(null));
        when(this.identities.findIdentities(this.iamTenant)).thenReturn(observed(this.identity).flux());
        when(this.applications.findApplicationById(eq(this.iamTenant), eq("a1"))).thenReturn(observed(this.application));
        when(this.applications.findApplicationById(eq(this.iamTenant), eq("absent"))).thenReturn(observed(null));
        when(this.applications.findApplicationByRemoteApplicationId(eq(this.iamTenant), eq("kc-a1"))).thenReturn(observed(this.application));
        when(this.applications.findApplicationByRemoteApplicationId(eq(this.iamTenant), eq("kc-absent"))).thenReturn(observed(null));
    }

    /** A response of the manager that records the authentication under which it was called. */
    private <T> Mono<T> observed(T value) {
        return currentAuthentication()
                .doOnNext(this.seen::add)
                .flatMap(a -> Mono.justOrEmpty(value));
    }

    /**
     * The bridge is CALLED from a non-blocking Reactor thread, not only subscribed: a
     * {@code block()} at assembly would also throw {@code IllegalStateException}.
     */
    private static <T> T call(Supplier<Mono<T>> mono) {
        return Mono.defer(mono).subscribeOn(Schedulers.parallel()).block();
    }

    private static <T> List<T> callMany(Supplier<Flux<T>> flux) {
        return Flux.defer(flux).collectList().subscribeOn(Schedulers.parallel()).block();
    }

    // ── One test per bridge ─────────────────────────────────────────────────────────────────────

    @Test
    @DisplayName("system: UserRepositoryAdapter (the one of the security chain)")
    void systemUserRepositoryBridge() {
        var bridge = this.bridges.systemUserRepositoryBridge();
        assertUsers(bridge::findUserById, bridge::findUsers, bridge::findUserByRemoteUserId);
    }

    @Test
    @DisplayName("system: IdentityRepositoryAdapter")
    void systemIdentityRepositoryBridge() {
        var bridge = this.bridges.systemIdentityRepositoryBridge();
        assertIdentities(bridge::findIdentityById, bridge::findIdentities);
    }

    @Test
    @DisplayName("system: ApplicationRepositoryAdapter")
    void systemApplicationRepositoryBridge() {
        var bridge = this.bridges.systemApplicationRepositoryBridge();
        assertThat(call(() -> bridge.findApplicationById(this.callerTenant, "a1"))).isSameAs(this.application);
        assertThat(call(() -> bridge.findApplicationByRemoteApplicationId(this.callerTenant, "kc-a1"))).isSameAs(this.application);
        assertNamedError(() -> call(() -> bridge.findApplicationById(this.callerTenant, "absent")), "APPLICATION_NOT_FOUND");
        assertNamedError(() -> call(() -> bridge.findApplicationByRemoteApplicationId(this.callerTenant, "kc-absent")), "APPLICATION_NOT_FOUND");
        assertAllCallsWereInternal(4);
    }

    @Test
    @DisplayName("support: UserRepositoryAdapter, creation comprise")
    void supportUserRepositoryBridge() {
        var bridge = this.bridges.supportUserRepositoryBridge();
        assertUsers(bridge::findUserById, bridge::findUsers, bridge::findUserByRemoteUserId);

        User created = User.builder().id("u2").password("***************").build();
        when(this.users.createUser(eq(this.iamTenant), any())).thenReturn(observed(created));
        User sent = User.builder().username("admin").password("secret").locked(true).build();

        assertThat(call(() -> bridge.createUser(this.callerTenant, sent))).isSameAs(created);

        ArgumentCaptor<User> received = ArgumentCaptor.forClass(User.class);
        verify(this.users).createUser(eq(this.iamTenant), received.capture());
        assertThat(received.getValue()).as("a copy, like the body of a request").isNotSameAs(sent).isEqualTo(sent);
    }

    @Test
    @DisplayName("support: IdentityRepositoryAdapter")
    void supportIdentityRepositoryBridge() {
        var bridge = this.bridges.supportIdentityRepositoryBridge();
        assertIdentities(bridge::findIdentityById, bridge::findIdentities);
    }

    @Test
    @DisplayName("support: RoleAssignmentRepositoryAdapter, the administrator of the new tenant")
    void supportRoleAssignmentRepositoryBridge() {
        when(this.roles.createRoleAssignment(eq(this.iamTenant), any())).thenAnswer(i -> observed(i.getArgument(1)));

        call(() -> this.bridges.supportRoleAssignmentRepositoryBridge().createTenantAdminRoleAssignment(this.callerTenant, this.user));

        ArgumentCaptor<RoleAssignment> assignment = ArgumentCaptor.forClass(RoleAssignment.class);
        verify(this.roles).createRoleAssignment(eq(this.iamTenant), assignment.capture());
        assertThat(assignment.getValue().getRoleId()).isEqualTo("0000-0000-0000-0001");
        assertThat(assignment.getValue().getPrincipalType()).isEqualTo("user");
        assertThat(assignment.getValue().getPrincipalId()).isEqualTo("u1");
        assertThat(assignment.getValue().getResourceType()).isEqualTo("tenant");
        assertThat(assignment.getValue().getResourceId()).isEqualTo("energie-demo");
        assertAllCallsWereInternal(1);
    }

    @Test
    @DisplayName("billing: UserRepositoryAdapter")
    void billingUserRepositoryBridge() {
        var bridge = this.bridges.billingUserRepositoryBridge();
        assertUsers(bridge::findUserById, bridge::findUsers, bridge::findUserByRemoteUserId);
    }

    @Test
    @DisplayName("billing: IdentityRepositoryAdapter")
    void billingIdentityRepositoryBridge() {
        var bridge = this.bridges.billingIdentityRepositoryBridge();
        assertIdentities(bridge::findIdentityById, bridge::findIdentities);
    }

    @Test
    @DisplayName("code: UserRepositoryAdapter")
    void codeUserRepositoryBridge() {
        var bridge = this.bridges.codeUserRepositoryBridge();
        assertUsers(bridge::findUserById, bridge::findUsers, bridge::findUserByRemoteUserId);
    }

    @Test
    @DisplayName("code: IdentityRepositoryAdapter")
    void codeIdentityRepositoryBridge() {
        var bridge = this.bridges.codeIdentityRepositoryBridge();
        assertIdentities(bridge::findIdentityById, bridge::findIdentities);
    }

    @Test
    @DisplayName("firewall: UserRepositoryAdapter")
    void firewallUserRepositoryBridge() {
        var bridge = this.bridges.firewallUserRepositoryBridge();
        assertUsers(bridge::findUserById, bridge::findUsers, bridge::findUserByRemoteUserId);
    }

    @Test
    @DisplayName("firewall: IdentityRepositoryAdapter")
    void firewallIdentityRepositoryBridge() {
        var bridge = this.bridges.firewallIdentityRepositoryBridge();
        assertIdentities(bridge::findIdentityById, bridge::findIdentities);
    }

    @Test
    @DisplayName("meta: UserRepositoryAdapter")
    void metaUserRepositoryBridge() {
        var bridge = this.bridges.metaUserRepositoryBridge();
        assertUsers(bridge::findUserById, bridge::findUsers, bridge::findUserByRemoteUserId);
    }

    @Test
    @DisplayName("meta: IdentityRepositoryAdapter")
    void metaIdentityRepositoryBridge() {
        var bridge = this.bridges.metaIdentityRepositoryBridge();
        assertIdentities(bridge::findIdentityById, bridge::findIdentities);
    }

    @Test
    @DisplayName("notification: UserRepositoryAdapter")
    void notificationUserRepositoryBridge() {
        var bridge = this.bridges.notificationUserRepositoryBridge();
        assertUsers(bridge::findUserById, bridge::findUsers, bridge::findUserByRemoteUserId);
    }

    @Test
    @DisplayName("notification: IdentityRepositoryAdapter")
    void notificationIdentityRepositoryBridge() {
        var bridge = this.bridges.notificationIdentityRepositoryBridge();
        assertIdentities(bridge::findIdentityById, bridge::findIdentities);
    }

    // ── The checks of the HTTP boundary ──────────────────────────────────────────────────────

    @Test
    @DisplayName("tenant unknown to iam: TENANT_NOT_FOUND, and the manager is not called")
    void anUnknownTenantIsRefusedBeforeTheManager() {
        var bridge = this.bridges.systemUserRepositoryBridge();
        assertNamedError(() -> call(() -> bridge.findUserById(tenant("unknown"), "u1")), "TENANT_NOT_FOUND");
        assertNamedError(() -> callMany(() -> bridge.findUsers(tenant("unknown"))), "TENANT_NOT_FOUND");
        verify(this.users, never()).findUserById(any(), any());
        verify(this.users, never()).findUsers(any());
    }

    @Test
    @DisplayName("the managers receive the tenant REREAD by iam, not the caller's object")
    void theManagersReceiveTheTenantReadByIam() {
        call(() -> this.bridges.systemUserRepositoryBridge().findUserById(this.callerTenant, "u1"));
        verify(this.users).findUserById(org.mockito.ArgumentMatchers.same(this.iamTenant), eq("u1"));
    }

    @Test
    @DisplayName("the calling user does not cross the bridge: the manager sees the internal token")
    void theCallerIdentityDoesNotCrossTheBridge() {
        InternalAuthentication claire = new InternalAuthentication("energie-demo", AuthenticationType.USER,
                User.builder().id("claire").build(), null, List.of(), false, null);

        this.bridges.systemUserRepositoryBridge().findUserById(this.callerTenant, "u1")
                .contextWrite(ReactiveSecurityContextHolder.withAuthentication(claire))
                .subscribeOn(Schedulers.parallel())
                .block();

        assertAllCallsWereInternal(1);
    }

    // ── Aides ───────────────────────────────────────────────────────────────────────────────────

    private void assertUsers(BiCall<User> byId, Function<Tenant, Flux<User>> all, BiCall<User> byRemoteId) {
        assertThat(call(() -> byId.apply(this.callerTenant, "u1"))).isSameAs(this.user);
        assertThat(callMany(() -> all.apply(this.callerTenant))).containsExactly(this.user);
        assertThat(call(() -> byRemoteId.apply(this.callerTenant, "kc-1"))).isSameAs(this.user);
        // 404 USER_NOT_FOUND, raised by FeignExceptionUtils.wrap as an InternalException with the same code.
        assertNamedError(() -> call(() -> byId.apply(this.callerTenant, "absent")), "USER_NOT_FOUND");
        assertNamedError(() -> call(() -> byRemoteId.apply(this.callerTenant, "kc-absent")), "USER_NOT_FOUND");
        assertAllCallsWereInternal(5);
    }

    private void assertIdentities(BiCall<Identity> byId, Function<Tenant, Flux<Identity>> all) {
        assertThat(call(() -> byId.apply(this.callerTenant, "i1"))).isSameAs(this.identity);
        assertThat(callMany(() -> all.apply(this.callerTenant))).containsExactly(this.identity);
        assertNamedError(() -> call(() -> byId.apply(this.callerTenant, "absent")), "IDENTITY_NOT_FOUND");
        assertAllCallsWereInternal(3);
    }

    private void assertAllCallsWereInternal(int calls) {
        assertThat(this.seen).hasSize(calls).allSatisfy(a -> {
            InternalAuthentication internal = (InternalAuthentication) a;
            assertThat(internal.getType()).isEqualTo(AuthenticationType.CLIENT);
            assertThat(internal.getUser()).isNull();
            assertThat(internal.isAdmin()).isFalse();
            assertThat(internal.getTenantId()).isEqualTo("energie-demo");
        });
    }

    static void assertNamedError(Runnable call, String code) {
        assertThatThrownBy(call::run)
                .isInstanceOf(InternalException.class)
                .satisfies(e -> assertThat(((InternalException) e).getError().getCode()).isEqualTo(code));
    }

    @FunctionalInterface
    interface BiCall<T> {
        Mono<T> apply(Tenant tenant, String id);
    }
}
