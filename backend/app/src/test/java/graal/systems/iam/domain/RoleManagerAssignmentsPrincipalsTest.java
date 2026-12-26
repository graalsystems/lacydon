// SPDX-License-Identifier: Apache-2.0
package graal.systems.iam.domain;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import graal.systems.core.Application;
import graal.systems.core.AuthenticationType;
import graal.systems.core.Group;
import graal.systems.core.Identity;
import graal.systems.core.InternalAuthentication;
import graal.systems.core.Role;
import graal.systems.core.RoleAndAssignment;
import graal.systems.core.RoleAndPrincipalAndAssignment;
import graal.systems.core.RoleAssignment;
import graal.systems.core.Tenant;
import graal.systems.core.User;
import graal.systems.core.date.DefaultInstantFactory;
import graal.systems.iam.adapter.LocalApplicationRepositoryAdapter;
import graal.systems.iam.adapter.LocalGroupRepositoryAdapter;
import graal.systems.iam.adapter.LocalIdentityRepositoryAdapter;
import graal.systems.iam.adapter.LocalUserRepositoryAdapter;
import graal.systems.iam.adapter.RoleRepositoryAdapter;
import graal.systems.security.rbac.RbacService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** The principal the assignment lists show, case by case. */
class RoleManagerAssignmentsPrincipalsTest {

    private final Tenant tenant = new Tenant();
    private final RoleRepositoryAdapter roles = mock(RoleRepositoryAdapter.class);
    private final RbacService rbac = mock(RbacService.class);
    private final Map<String, User> users = new HashMap<>();
    private final Map<String, Group> groups = new HashMap<>();
    private final Map<String, Identity> identities = new HashMap<>();
    private final Map<String, Application> applications = new HashMap<>();
    private final ListAppender<ILoggingEvent> logs = new ListAppender<>();
    private RoleManager manager;

    @BeforeEach
    void setUp() {
        this.tenant.setId("energie-demo");
        LocalUserRepositoryAdapter userRepository = mock(LocalUserRepositoryAdapter.class);
        when(userRepository.findUsersByIds(any(), anyList())).thenAnswer(call -> found(this.users, call.getArgument(1)));
        LocalGroupRepositoryAdapter groupRepository = mock(LocalGroupRepositoryAdapter.class);
        when(groupRepository.findGroupsByIds(any(), anyList())).thenAnswer(call -> found(this.groups, call.getArgument(1)));
        LocalIdentityRepositoryAdapter identityRepository = mock(LocalIdentityRepositoryAdapter.class);
        when(identityRepository.findIdentitiesByIds(any(), anyList())).thenAnswer(call -> found(this.identities, call.getArgument(1)));
        LocalApplicationRepositoryAdapter applicationRepository = mock(LocalApplicationRepositoryAdapter.class);
        when(applicationRepository.findApplicationsByIds(any(), anyList())).thenAnswer(call -> found(this.applications, call.getArgument(1)));
        when(this.rbac.doIfPermission(any(Tenant.class), anyString(), anyString(), anyString(), org.mockito.ArgumentMatchers.<Flux<Object>>any()))
                .thenAnswer(call -> call.getArgument(4));
        this.manager = new RoleManager(this.roles, new DefaultInstantFactory(), this.rbac, userRepository, groupRepository,
                identityRepository, applicationRepository,
                mock(graal.systems.iam.adapter.ResourceRegistryAdapter.class, org.mockito.Mockito.CALLS_REAL_METHODS));
        this.logs.start();
        ((Logger) LoggerFactory.getLogger(RoleManager.class)).addAppender(this.logs);
    }

    @AfterEach
    void detach() {
        ((Logger) LoggerFactory.getLogger(RoleManager.class)).detachAppender(this.logs);
    }

    private static <T> Flux<T> found(Map<String, T> rows, List<String> ids) {
        return Flux.fromIterable(ids).mapNotNull(rows::get);
    }

    private Identity identity(String id) {
        Identity identity = new Identity();
        identity.setId(id);
        identity.setSecret("xxxxxxxx");
        this.identities.put(id, identity);
        return identity;
    }

    private Application application(String id) {
        Application application = new Application();
        application.setId(id);
        this.applications.put(id, application);
        return application;
    }

    private User user(String id) {
        User user = new User();
        user.setId(id);
        this.users.put(id, user);
        return user;
    }

    private Group group(String id) {
        Group group = new Group();
        group.setId(id);
        this.groups.put(id, group);
        return group;
    }

    private static RoleAndAssignment line(String assignmentId, String type, String principalId) {
        RoleAssignment a = new RoleAssignment();
        a.setId(assignmentId);
        a.setPrincipalType(type);
        a.setPrincipalId(principalId);
        return new RoleAndAssignment(new Role(), a);
    }

    private List<RoleAndPrincipalAndAssignment> list(RoleAndAssignment... lines) {
        when(this.roles.findRolesAssignment(this.tenant)).thenReturn(Flux.just(lines));
        return this.manager.findRolesAssignment(this.tenant).collectList().block();
    }

    private Object principal(String type, String id) {
        List<RoleAndPrincipalAndAssignment> out = list(line("a", type, id));
        assertThat(out).hasSize(1);
        return out.getFirst().getPrincipal();
    }

    @Test
    @DisplayName("a user and a group, whatever the case of the type")
    void usersAndGroups() {
        User user = user("x");
        Group group = group("x");
        assertThat(principal("user", "x")).isSameAs(user);
        assertThat(principal("USER", "x")).isSameAs(user);
        assertThat(principal("group", "x")).isSameAs(group);
        assertThat(principal("Group", "x")).isSameAs(group);
    }

    @Test
    @DisplayName("an identity goes out without its secret")
    void anIdentityWithoutItsSecret() {
        Identity identity = identity("i");
        assertThat(principal("identity", "i")).isSameAs(identity);
        assertThat(identity.getSecret()).isNull();
    }

    @Test
    @DisplayName("a client that is an identity, even if an application has the same id")
    void aClientThatIsAnIdentity() {
        Identity identity = identity("c");
        application("c");
        assertThat(principal("client", "c")).isSameAs(identity);
        assertThat(identity.getSecret()).isNull();
    }

    @Test
    @DisplayName("a client that is an application")
    void aClientThatIsAnApplication() {
        Application application = application("c");
        assertThat(principal("Client", "c")).isSameAs(application);
    }

    @Test
    @DisplayName("a client that is neither: its id and type, without a warning")
    void aClientSetUpByHand() {
        user("c");
        assertThat(principal("CLIENT", "c")).isEqualTo(Map.of("id", "c", "type", "client"));
        assertThat(warnings()).isEmpty();
    }

    @Test
    @DisplayName("an unknown type: its id and type as written, with one warning")
    void anUnknownType() {
        assertThat(principal("Device", "d")).isEqualTo(Map.of("id", "d", "type", "Device"));
        assertThat(warnings()).singleElement().asString().contains("Unknown principal type Device");
    }

    @Test
    @DisplayName("a user, a group, an identity or an application that no longer exists leaves its line out")
    void aVanishedPrincipalLeavesTheList() {
        user("here");
        application("app");
        // an application is only looked for under a `client`
        assertThat(list(line("a-1", "user", "gone"), line("a-2", "group", "gone"), line("a-3", "identity", "gone"),
                line("a-4", "identity", "app"), line("a-5", "user", null), line("a-6", "user", "here")))
                .extracting(r -> r.getAssignment().getId()).containsExactly("a-6");
    }

    @Test
    @DisplayName("several assignments of one principal all show it, in the order of the list")
    void onePrincipalManyAssignments() {
        Identity identity = identity("i");
        User user = user("u");
        List<RoleAndPrincipalAndAssignment> out = list(line("a-1", "identity", "i"), line("a-2", "user", "u"),
                line("a-3", "client", "i"), line("a-4", "identity", "i"), line("a-5", "user", "u"));
        assertThat(out).extracting(r -> r.getAssignment().getId()).containsExactly("a-1", "a-2", "a-3", "a-4", "a-5");
        assertThat(out).extracting(r -> (Object) r.getPrincipal()).containsExactly(identity, user, identity, identity, user);
        assertThat(identity.getSecret()).isNull();
    }

    @Test
    @DisplayName("the list of a resource reads only the principals the caller is shown")
    void theListOfAResource() {
        User mine = user("me");
        user("other");
        when(this.rbac.hasAnyPermissions(any(), anyList())).thenReturn(Mono.just(false));
        // nor does the caller hold /project/grant
        when(this.roles.findPermissionsHeldByUser(any(), anyString(), anyString(), anyList())).thenReturn(Flux.empty());
        when(this.roles.findRolesAssignedForResource(this.tenant, "project", "p"))
                .thenReturn(Flux.just(line("a-1", "user", "other"), line("a-2", "user", "me")));
        InternalAuthentication authentication = mock(InternalAuthentication.class);
        when(authentication.getType()).thenReturn(AuthenticationType.USER);
        when(authentication.getUser()).thenReturn(mine);
        // the line of the other user must not even be read
        this.users.remove("other");

        List<RoleAndPrincipalAndAssignment> out = this.manager.findRolesAssignedForResource(this.tenant, "project", "p")
                .contextWrite(ReactiveSecurityContextHolder.withAuthentication(authentication))
                .collectList().block();

        assertThat(out).extracting(r -> (Object) r.getPrincipal()).containsExactly(mine);
    }

    private List<String> warnings() {
        return this.logs.list.stream().filter(e -> e.getLevel() == Level.WARN).map(ILoggingEvent::getFormattedMessage)
                .filter(Objects::nonNull).toList();
    }
}
