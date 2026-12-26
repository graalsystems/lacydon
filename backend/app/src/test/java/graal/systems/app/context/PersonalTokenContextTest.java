/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

package graal.systems.app.context;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.ThrowableProxyUtil;
import ch.qos.logback.core.read.ListAppender;
import graal.systems.app.bridge.TenantRowPurge;
import graal.systems.core.ForbiddenException;
import graal.systems.core.Tenant;
import graal.systems.iam.NewPersonalToken;
import graal.systems.iam.PersonalToken;
import graal.systems.iam.adapter.PersonalTokenRepositoryAdapter;
import graal.systems.iam.adapter.RemoteUserRegistryAdapter;
import graal.systems.iam.port.PersonalTokenInputPort;
import graal.systems.security.rbac.CommonActions;
import graal.systems.security.rbac.RbacService;
import graal.systems.system.adapter.SqlEndpointAuthenticator;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.reactive.server.EntityExchangeResult;
import org.springframework.test.web.reactive.server.WebTestClient;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;

/**
 * ADR 0138 on the REAL context (full {@code graal-api}, PostgreSQL Testcontainers): what a personal token opens, and
 * above all what it does not. Keycloak's answer about an account is simulated at the port; the adapter itself is proven
 * against a real Keycloak by {@code KeycloakScimProvisioningLiveTest}. How long that answer is remembered:
 * {@code PersonalTokenManagerTest}.
 */
@TestPropertySource(properties = "graal.personal-tokens.enabled=true")
class PersonalTokenContextTest extends FullContextTest {

    static final String A = FullContext.TENANT_A;
    static final String B = FullContext.TENANT_B;
    static final String ADMIN = FullContext.ADMIN_TENANT;
    static final String SCOPE = "lake:query";
    static final JsonMapper JSON = JsonMapper.builder().build();

    @MockitoBean
    RemoteUserRegistryAdapter keycloak;

    @Autowired
    PersonalTokenInputPort tokens;

    @Autowired
    PersonalTokenRepositoryAdapter repository;

    @Autowired
    SqlEndpointAuthenticator sql;

    @Autowired
    RbacService rbac;

    @Autowired
    TenantRowPurge purge;

    /** The accounts the identity server says are disabled. */
    private final Set<String> disabled = ConcurrentHashMap.newKeySet();

    @BeforeEach
    void seed() {
        FullContext.seedTwoTenants();
        Mockito.when(this.keycloak.isAccountActive(any(), anyString()))
                .thenAnswer(call -> Mono.just(!this.disabled.contains(call.<String>getArgument(1))));
        Mockito.when(this.keycloak.deleteUser(any(), any())).thenReturn(Mono.empty());
    }

    @AfterEach
    void clean() {
        FullContext.sql(
                "delete from s_iam.personal_token",
                "delete from s_iam.group_member where group_id like 'pt-%'",
                "delete from s_iam.\"group\" where id like 'pt-%'",
                "delete from s_iam.role_assignment where id like 'pt-%'",
                "delete from s_iam.\"user\" where id like 'pt-%'");
    }

    // --- helpers ------------------------------------------------------------------------------------------------

    /** A fresh person: its own account, so that nothing remembered about another one answers for it. */
    private record Person(String id, String sub, String tenant, String realm) {
        String bearer() {
            return "Bearer " + FullContext.userToken(this.realm, this.sub);
        }
    }

    private Person person(String tenant) {
        String id = "pt-" + UUID.randomUUID();
        String realm = tenant.equals(A) ? FullContext.REALM_A : tenant.equals(B) ? FullContext.REALM_B : "admin";
        FullContext.sql("insert into s_iam.\"user\"(id, tenant_id, remote_user_id, username, password, email, locked, created, updated) values ('"
                + id + "', '" + tenant + "', 'sub-" + id + "', '" + id + "', '*', '" + id + "@graal.test', false, now(), now())");
        return new Person(id, "sub-" + id, tenant, realm);
    }

    private void assign(Person person, String role) {
        FullContext.sql("insert into s_iam.role_assignment(id, tenant_id, role_id, principal_id, principal_type, resource_id, resource_type, created, updated) values "
                + "('pt-" + UUID.randomUUID() + "', '" + person.tenant() + "', '" + role + "', '" + person.id() + "', 'user', '" + person.tenant() + "', 'tenant', now(), now())");
    }

    private EntityExchangeResult<String> call(HttpMethod method, String uri, String authorization, String tenant, String body) {
        WebTestClient.RequestBodySpec spec = this.client.method(method).uri(uri);
        if (authorization != null) {
            spec.header(HttpHeaders.AUTHORIZATION, authorization);
        }
        if (tenant != null) {
            spec.header("X-Tenant", tenant);
        }
        return (body == null ? spec : spec.contentType(MediaType.APPLICATION_JSON).bodyValue(body))
                .exchange().expectBody(String.class).returnResult();
    }

    private EntityExchangeResult<String> call(HttpMethod method, String uri, Person who, String body) {
        return call(method, uri, who.bearer(), who.tenant(), body);
    }

    private static String body(String name) {
        return "{\"name\":\"" + name + "\",\"scopes\":[\"lake:query\"]}";
    }

    private static JsonNode json(EntityExchangeResult<String> result) {
        return JSON.readTree(result.getResponseBody());
    }

    private record Token(String id, String value) {
        String secret() {
            return this.value.substring(this.value.lastIndexOf('.') + 1);
        }
    }

    private Token create(Person who, String name) {
        EntityExchangeResult<String> created = call(HttpMethod.POST, "/api/v1/me/tokens", who, body(name));
        assertThat(created.getStatus().value()).as("%s", created.getResponseBody()).isEqualTo(201);
        assertThat(created.getResponseHeaders().getCacheControl()).contains("no-store");
        return new Token(json(created).get("id").asString(), json(created).get("token").asString());
    }

    private PersonalTokenInputPort.TokenHolder holder(String value) {
        return this.tokens.authenticate(value, SCOPE).block();
    }

    private boolean administers(PersonalTokenInputPort.TokenHolder holder) {
        return Boolean.TRUE.equals(this.rbac.hasPermission(holder.tenant(), CommonActions.TENANT, holder.tenant().getId(), CommonActions.TENANT_ADMIN)
                .contextWrite(ReactiveSecurityContextHolder.withAuthentication(holder.authentication()))
                .block());
    }

    private static <T> Mono<T> as(Mono<T> work, Authentication authentication) {
        return work.contextWrite(ReactiveSecurityContextHolder.withAuthentication(authentication));
    }

    // --- what a token is ----------------------------------------------------------------------------------------

    @Test
    @DisplayName("shown once; only the digest is kept; the secret is in no answer, no row and no log")
    void theSecretIsShownOnceAndKeptNowhere() {
        Logger root = (Logger) LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME);
        Logger graal = (Logger) LoggerFactory.getLogger("graal.systems");
        Level before = graal.getLevel();
        ListAppender<ILoggingEvent> logs = new ListAppender<>();
        logs.start();
        root.addAppender(logs);
        graal.setLevel(Level.TRACE);
        try {
            Person alice = person(A);
            assign(alice, "0000-0000-0000-0001");
            Token token = create(alice, "my-bi-tool");

            assertThat(token.value()).matches("gp1\\." + A + "\\.[A-Za-z0-9_-]{16}\\.[A-Za-z0-9_-]{43}");
            assertThat(holder(token.value()).userId()).isEqualTo(alice.id());
            // presented to the API, then altered: the refusals are logged too
            call(HttpMethod.GET, "/api/v1/me", "Bearer " + token.value(), A, null);
            assertThat(holder(token.value() + "x")).isNull();
            holder(token.value()).authentication().toString();

            EntityExchangeResult<String> mine = call(HttpMethod.GET, "/api/v1/me/tokens", alice, null);
            assertThat(json(mine).get(0).get("last_four").asString()).isEqualTo(token.secret().substring(39));
            EntityExchangeResult<String> theirs = call(HttpMethod.GET, "/api/v1/users/" + alice.id() + "/tokens", alice, null);
            assertThat(json(theirs).get(0).propertyNames()).as("an administrator: names and dates")
                    .containsExactlyInAnyOrder("id", "name", "created", "expires", "last_used");
            assertThat(mine.getResponseBody() + theirs.getResponseBody()).doesNotContain(token.secret());

            assertThat(FullContext.queryString("select t::text from s_iam.personal_token t where id = '" + token.id() + "'"))
                    .doesNotContain(token.secret()).contains(sha256(token.secret()));
            assertThat(FullContext.queryString("select coalesce(string_agg(a::text, ' '), '') from s_iam.audit_action a"))
                    .doesNotContain(token.secret());
            assertThat(logs.list).isNotEmpty().noneSatisfy(event -> assertThat(
                    event.getFormattedMessage() + (event.getThrowableProxy() == null ? "" : ThrowableProxyUtil.asString(event.getThrowableProxy()))
                            + event.getMDCPropertyMap()).contains(token.secret()));
        } finally {
            graal.setLevel(before);
            root.detachAppender(logs);
        }
    }

    private static String sha256(String text) {
        try {
            return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
                    .digest(text.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    @DisplayName("creation and revocation are in the action log, with the name of the token")
    void theActionLogNamesTheToken() {
        Person alice = person(A);
        Token token = create(alice, "nightly report");
        assertThat(call(HttpMethod.DELETE, "/api/v1/me/tokens/" + token.id(), alice, null).getStatus().value()).isEqualTo(204);

        assertThat(FullContext.queryString("select string_agg(action || ':' || external_ref, ' ' order by action) from s_iam.audit_action "
                + "where principal_id = '" + alice.id() + "' and resource_id = '" + token.id() + "'"))
                .isEqualTo("/token/create:nightly report /token/delete:nightly report");
    }

    // --- a token is not a way to call the API -----------------------------------------------------------------

    @Test
    @DisplayName("presented to any route of the API, a valid token is a 401, with or without X-Tenant")
    void aTokenDoesNotOpenTheApi() {
        Person alice = person(A);
        assign(alice, "0000-0000-0000-0001");
        Token token = create(alice, "t");

        record Route(HttpMethod method, String uri) {
        }
        List<Route> routes = List.of(new Route(HttpMethod.GET, "/api/v1/me"), new Route(HttpMethod.GET, "/api/v1/projects"),
                new Route(HttpMethod.GET, "/api/v1/me/tokens"), new Route(HttpMethod.POST, "/api/v1/me/tokens"),
                new Route(HttpMethod.GET, "/api/v1/users/" + alice.id() + "/tokens"),
                new Route(HttpMethod.GET, "/api/v1/llm/v1/models"), new Route(HttpMethod.GET, "/iceberg/" + A + "/v1/config"),
                new Route(HttpMethod.POST, "/api/v1/tickets"), new Route(HttpMethod.GET, "/api/v1/tenants/" + A));
        for (Route route : routes) {
            for (String scheme : new String[]{"Bearer ", "bearer "}) {
                // POST /tickets is public, and its chain reads "Bearer " only: in another spelling the header is ignored
                // there and the call is anonymous, as with any token. It is never read as its holder.
                if (scheme.startsWith("b") && route.uri().equals("/api/v1/tickets")) {
                    continue;
                }
                for (String tenant : new String[]{A, null}) {
                    EntityExchangeResult<String> refused = call(route.method(), route.uri(), scheme + token.value(), tenant,
                            route.method() == HttpMethod.POST ? body("another") : null);
                    assertThat(refused.getStatus().value()).as("%s %s %s %s: %s", route.method(), route.uri(), scheme, tenant,
                            refused.getResponseBody()).isEqualTo(401);
                }
            }
        }
        assertThat(FullContext.queryString("select count(*) from s_iam.personal_token where user_id = '" + alice.id() + "'")).isEqualTo("1");
    }

    @Test
    @DisplayName("only a person signed in through the browser creates one: not a machine, not a personal token, not a platform administrator from elsewhere")
    void whoCreates() {
        // a machine token, even one that administers the tenant, and with a body that would not validate
        FullContext.sql("insert into s_iam.role_assignment(id, tenant_id, role_id, principal_id, principal_type, resource_id, resource_type, created, updated) values "
                + "('pt-ra-app', '" + A + "', '0000-0000-0000-0001', 'pt-app', 'client', '" + A + "', 'tenant', now(), now())");
        String machine = "Bearer " + FullContext.clientToken(FullContext.REALM_A, "pt-app");
        for (HttpMethod method : List.of(HttpMethod.POST, HttpMethod.GET)) {
            EntityExchangeResult<String> refused = call(method, "/api/v1/me/tokens", machine, A,
                    method == HttpMethod.POST ? "{\"name\":\"\"}" : null);
            assertThat(refused.getStatus().value()).as("%s", refused.getResponseBody()).isEqualTo(403);
        }

        // what a token stands for is not a browser session
        Person alice = person(A);
        PersonalTokenInputPort.TokenHolder holder = holder(create(alice, "t").value());
        assertThatThrownBy(() -> as(this.tokens.create(holder.tenant(), Mono.just(new NewPersonalToken("n", List.of(SCOPE), 1))),
                holder.authentication()).block()).isInstanceOf(ForbiddenException.class);
        assertThatThrownBy(() -> as(this.tokens.findOwn(holder.tenant()).collectList(), holder.authentication()).block())
                .isInstanceOf(ForbiddenException.class);
        assertThatThrownBy(() -> as(this.tokens.revokeOwn(holder.tenant(), holder.tokenId()), holder.authentication()).block())
                .isInstanceOf(ForbiddenException.class);

        // a platform administrator acting in an organization that is not theirs
        Person root = person(ADMIN);
        for (String uri : new String[]{"/api/v1/me/tokens"}) {
            EntityExchangeResult<String> refused = call(HttpMethod.POST, uri, root.bearer(), A, body("t"));
            assertThat(refused.getStatus().value()).as("%s", refused.getResponseBody()).isEqualTo(403);
        }
        assertThat(FullContext.queryString("select count(*) from s_iam.personal_token where user_id = '" + root.id() + "'")).isEqualTo("0");
    }

    @Test
    @DisplayName("the token of a platform administrator has their assignments, never the rights of the platform")
    void aPlatformAdministratorGetsNoPlatformRight() {
        Person root = person(ADMIN);
        Token token = create(root, "t");
        PersonalTokenInputPort.TokenHolder holder = holder(token.value());

        assertThat(holder.userId()).isEqualTo(root.id());
        assertThat(administers(holder)).isFalse();
        assertThat(as(this.rbac.isPlatformAdministrator(), holder.authentication()).block()).isFalse();
        // through the browser, the same person lists anyone's tokens without any assignment
        assertThat(call(HttpMethod.GET, "/api/v1/users/whoever/tokens", root, null).getStatus().value()).isEqualTo(200);
    }

    // --- each use ---------------------------------------------------------------------------------------------

    @Test
    @DisplayName("another organization, altered, truncated, unknown, revoked, expired, another scope: nothing, and no way to tell which")
    void whatIsNotTheTokenIsNothing() {
        Person alice = person(A);
        Token token = create(alice, "t");
        String value = token.value();
        String[] parts = value.split("\\.");
        char last = value.charAt(value.length() - 1);

        assertThat(holder(value)).isNotNull();
        for (String wrong : new String[]{
                value.replace("." + A + ".", "." + B + "."),
                value.substring(0, value.length() - 1) + (last == 'A' ? 'B' : 'A'),
                value.substring(0, value.length() - 1),
                value.substring(0, value.lastIndexOf('.')),
                value + "A",
                " " + value,
                value.replace("gp1.", "gk1."),
                "gp1." + A + "." + "A".repeat(16) + "." + parts[3],
                "gp1.no-such-tenant." + parts[2] + "." + parts[3],
                "", "gp1.", null}) {
            assertThat(this.tokens.authenticate(wrong, SCOPE).blockOptional()).as("%s", wrong).isEmpty();
            assertThat(this.sql.authenticate(wrong).blockOptional()).isEmpty();
        }
        for (String scope : new String[]{"lake:write", "", null}) {
            assertThat(this.tokens.authenticate(value, scope).blockOptional()).isEmpty();
        }
        assertThat(this.sql.authenticate(value).block()).satisfies(caller -> {
            assertThat(caller.userId()).isEqualTo(alice.id());
            assertThat(caller.tenant().getId()).isEqualTo(A);
            // What the action log copies: from a line of it to the token to revoke.
            assertThat(((org.springframework.security.oauth2.jwt.Jwt) ((org.springframework.security.core.Authentication)
                    caller.authentication()).getPrincipal()).getClaimAsString("azp")).isEqualTo("personal-token:" + token.id());
        });

        // created for something else
        FullContext.sql("update s_iam.personal_token set scopes = 'other' where id = '" + token.id() + "'");
        assertThat(holder(value)).isNull();
        FullContext.sql("update s_iam.personal_token set scopes = 'lake:query', expires = now() - interval '1 second' where id = '" + token.id() + "'");
        assertThat(holder(value)).isNull();
        FullContext.sql("update s_iam.personal_token set expires = now() + interval '1 day' where id = '" + token.id() + "'");
        assertThat(holder(value)).isNotNull();

        // revoked: at once
        assertThat(call(HttpMethod.DELETE, "/api/v1/me/tokens/" + token.id(), alice, null).getStatus().value()).isEqualTo(204);
        assertThat(holder(value)).isNull();
        assertThat(call(HttpMethod.DELETE, "/api/v1/me/tokens/" + token.id(), alice, null).getStatus().value()).as("again").isEqualTo(204);
        assertThat(call(HttpMethod.DELETE, "/api/v1/me/tokens/unknown", alice, null).getStatus().value()).isEqualTo(404);
    }

    @Test
    @DisplayName("a person disabled, deactivated by the directory, whose account changed, or deleted: refused")
    void theOwnerIsCheckedAtEachUse() {
        Person gone = person(A);
        Token disabledAccount = create(gone, "t");
        this.disabled.add(gone.sub());
        assertThat(holder(disabledAccount.value())).isNull();

        Person scim = person(A);
        Token deactivated = create(scim, "t");
        assertThat(holder(deactivated.value())).isNotNull();
        FullContext.sql("update s_iam.\"user\" set metadata = '{\"scim_active\":false}' where id = '" + scim.id() + "'");
        assertThat(holder(deactivated.value())).isNull();
        assertThat(call(HttpMethod.POST, "/api/v1/me/tokens", scim, body("t")).getStatus().value()).isEqualTo(403);

        // the row was taken over by another account of the identity server: the token was the other person's
        Person taken = person(A);
        Token former = create(taken, "t");
        FullContext.sql("update s_iam.\"user\" set remote_user_id = 'sub-new-" + taken.id() + "' where id = '" + taken.id() + "'");
        assertThat(holder(former.value())).isNull();

        Person admin = person(A);
        assign(admin, "0000-0000-0000-0001");
        Person leaving = person(A);
        Token erased = create(leaving, "t");
        assertThat(holder(erased.value())).isNotNull();
        assertThat(call(HttpMethod.DELETE, "/api/v1/users/" + leaving.id(), admin, null).getStatus().value()).isEqualTo(202);
        assertThat(FullContext.queryString("select count(*) from s_iam.personal_token where user_id = '" + leaving.id() + "'"))
                .as("erased with the person").isEqualTo("0");
        assertThat(holder(erased.value())).isNull();
    }

    @Test
    @DisplayName("the rights are those of the moment: removed from the group, the right is gone")
    void theRightsAreThoseOfTheMoment() {
        Person alice = person(A);
        Token token = create(alice, "t");
        assertThat(administers(holder(token.value()))).isFalse();

        FullContext.sql(
                "insert into s_iam.\"group\"(id, tenant_id, name, locked, created, updated) values ('pt-group', '" + A + "', 'pt-group', false, now(), now())",
                "insert into s_iam.group_member(tenant_id, group_id, user_id, created) values ('" + A + "', 'pt-group', '" + alice.id() + "', now())",
                "insert into s_iam.role_assignment(id, tenant_id, role_id, principal_id, principal_type, resource_id, resource_type, created, updated) values "
                        + "('pt-ra-group', '" + A + "', '0000-0000-0000-0001', 'pt-group', 'group', '" + A + "', 'tenant', now(), now())");
        assertThat(administers(holder(token.value()))).isTrue();

        FullContext.sql("delete from s_iam.group_member where group_id = 'pt-group'");
        assertThat(administers(holder(token.value()))).isFalse();
    }

    @Test
    @DisplayName("the last use is written, at most once a minute")
    void lastUse() {
        Person alice = person(A);
        Token token = create(alice, "t");
        String lastUsed = "select last_used from s_iam.personal_token where id = '" + token.id() + "'";
        assertThat(FullContext.queryString(lastUsed)).isNull();

        holder(token.value());
        String first = FullContext.queryString(lastUsed);
        assertThat(first).isNotNull();
        holder(token.value());
        assertThat(FullContext.queryString(lastUsed)).isEqualTo(first);
        // the database holds it too, whatever a replica read a moment before
        this.repository.touch(holder(token.value()).tenant(), token.id(), Instant.now(), Instant.now().minusSeconds(60)).block();
        assertThat(FullContext.queryString(lastUsed)).isEqualTo(first);

        FullContext.sql("update s_iam.personal_token set last_used = now() - interval '2 minutes' where id = '" + token.id() + "'");
        String old = FullContext.queryString(lastUsed);
        holder(token.value());
        assertThat(FullContext.queryString(lastUsed)).isNotEqualTo(old);
    }

    // --- creation ---------------------------------------------------------------------------------------------

    @Test
    @DisplayName("an unknown scope, no scope, a name or a lifetime out of bounds: 400; 30 days by default, 90 at most")
    void validation() {
        Person alice = person(A);
        for (String wrong : new String[]{
                "{\"name\":\"t\",\"scopes\":[\"api\"]}", "{\"name\":\"t\",\"scopes\":[\"lake:query\",\"api\"]}",
                "{\"name\":\"t\",\"scopes\":[]}", "{\"name\":\"t\"}", "{\"name\":\"  \",\"scopes\":[\"lake:query\"]}",
                "{\"scopes\":[\"lake:query\"]}", "{\"name\":\"" + "n".repeat(101) + "\",\"scopes\":[\"lake:query\"]}",
                "{\"name\":\"a\\nb\",\"scopes\":[\"lake:query\"]}",
                "{\"name\":\"t\",\"scopes\":[\"lake:query\"],\"days\":91}", "{\"name\":\"t\",\"scopes\":[\"lake:query\"],\"days\":0}",
                "{\"name\":\"t\",\"scopes\":[\"lake:query\"],\"days\":-1}"}) {
            EntityExchangeResult<String> refused = call(HttpMethod.POST, "/api/v1/me/tokens", alice, wrong);
            assertThat(refused.getStatus().value()).as("%s: %s", wrong, refused.getResponseBody()).isEqualTo(400);
        }
        assertThat(lifetime(call(HttpMethod.POST, "/api/v1/me/tokens", alice, body("t")))).isEqualTo(30);
        assertThat(lifetime(call(HttpMethod.POST, "/api/v1/me/tokens", alice,
                "{\"name\":\"t\",\"scopes\":[\"lake:query\"],\"days\":90}"))).isEqualTo(90);
    }

    private static long lifetime(EntityExchangeResult<String> created) {
        return ChronoUnit.DAYS.between(Instant.parse(json(created).get("created").asString()),
                Instant.parse(json(created).get("expires").asString()));
    }

    @Test
    @DisplayName("ten usable tokens, then an eleventh is refused; a revoked or expired one leaves its place")
    void tenAtMost() {
        Person alice = person(A);
        List<Token> mine = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            mine.add(create(alice, "t" + i));
        }
        EntityExchangeResult<String> eleventh = call(HttpMethod.POST, "/api/v1/me/tokens", alice, body("t10"));
        assertThat(eleventh.getStatus().value()).as("%s", eleventh.getResponseBody()).isEqualTo(409);

        call(HttpMethod.DELETE, "/api/v1/me/tokens/" + mine.get(0).id(), alice, null);
        create(alice, "in the place of the revoked one");
        FullContext.sql("update s_iam.personal_token set expires = now() - interval '1 second' where id = '" + mine.get(1).id() + "'");
        create(alice, "in the place of the expired one");
        assertThat(call(HttpMethod.POST, "/api/v1/me/tokens", alice, body("t")).getStatus().value()).isEqualTo(409);
    }

    @Test
    @DisplayName("concurrent creations cannot both take the last place")
    void theLastPlaceIsTakenOnce() {
        for (int round = 0; round < 3; round++) {
            Person alice = person(A);
            Instant now = Instant.now().truncatedTo(ChronoUnit.MICROS);
            List<Boolean> written = Flux.range(0, 12)
                    .flatMap(i -> this.repository.createIfFewer(new PersonalToken(A, "pt-" + UUID.randomUUID(), alice.id(), alice.sub(),
                            "t", Set.of(SCOPE), "0".repeat(64), "0000", now, now.plusSeconds(60), null, null, null), 2), 12)
                    .collectList().block();
            assertThat(written).filteredOn(Boolean.TRUE::equals).hasSize(2);
        }
        Tenant tenant = new Tenant();
        tenant.setId(A);
        // and none for somebody who is not there
        Instant now = Instant.now();
        assertThat(this.repository.createIfFewer(new PersonalToken(A, "pt-orphan", "pt-nobody", "s", "t", Set.of(SCOPE), "0".repeat(64),
                "0000", now, now.plusSeconds(60), null, null, null), 10).block()).isFalse();
    }

    // --- administration ---------------------------------------------------------------------------------------

    @Test
    @DisplayName("the administrator of the organization sees and revokes; anyone else, and another organization, do not")
    void administration() {
        Person alice = person(A);
        Token token = create(alice, "t");
        String theirs = "/api/v1/users/" + alice.id() + "/tokens";
        Person member = person(A);
        Person adminB = person(B);
        assign(adminB, "0000-0000-0000-0001");
        Person admin = person(A);
        assign(admin, "0000-0000-0000-0001");

        assertThat(call(HttpMethod.GET, theirs, member, null).getStatus().value()).isEqualTo(403);
        assertThat(call(HttpMethod.DELETE, theirs + "/" + token.id(), member, null).getStatus().value()).isEqualTo(403);
        assertThat(call(HttpMethod.DELETE, "/api/v1/me/tokens/" + token.id(), member, null).getStatus().value()).isEqualTo(404);
        assertThat(call(HttpMethod.GET, "/api/v1/me/tokens", member, null).getResponseBody()).isEqualTo("[]");

        // the administrator of B: in their own organization there is no such token; in A they are nobody
        assertThat(json(call(HttpMethod.GET, theirs, adminB, null))).isEmpty();
        assertThat(call(HttpMethod.DELETE, theirs + "/" + token.id(), adminB, null).getStatus().value()).isEqualTo(404);
        assertThat(call(HttpMethod.DELETE, theirs + "/" + token.id(), adminB.bearer(), A, null).getStatus().value()).isEqualTo(401);
        assertThat(holder(token.value())).isNotNull();

        // the id of the token under another user: not found
        assertThat(call(HttpMethod.DELETE, "/api/v1/users/" + member.id() + "/tokens/" + token.id(), admin, null).getStatus().value())
                .isEqualTo(404);
        assertThat(json(call(HttpMethod.GET, theirs, admin, null))).hasSize(1);
        assertThat(call(HttpMethod.DELETE, theirs + "/" + token.id(), admin, null).getStatus().value()).isEqualTo(204);
        assertThat(holder(token.value())).isNull();
        assertThat(FullContext.queryString("select revoked_by from s_iam.personal_token where id = '" + token.id() + "'"))
                .isEqualTo(admin.id());
    }

    @Test
    @DisplayName("erased with the organization; a token of an organization that is gone is nothing")
    void erasedWithTheOrganization() {
        FullContext.sql("insert into s_tenant.tenant(id, type, name, realm, sku, email, description, metadata, created, updated) values "
                + "('pt-tenant', 'standard', 'Gone', 'pt-realm', 'free', 'g@graal.test', 'g', '{}', now(), now())");
        try {
            FullContext.sql("insert into s_iam.\"user\"(id, tenant_id, remote_user_id, username, password, email, locked, created, updated) values "
                    + "('pt-gone', 'pt-tenant', 'sub-pt-gone', 'pt-gone', '*', 'gone@graal.test', false, now(), now())");
            Instant now = Instant.now();
            Tenant tenant = new Tenant();
            tenant.setId("pt-tenant");
            String secret = "s".repeat(43);
            String value = "gp1.pt-tenant." + "i".repeat(16) + "." + secret;
            this.repository.createIfFewer(new PersonalToken("pt-tenant", "i".repeat(16), "pt-gone", "sub-pt-gone", "t", Set.of(SCOPE),
                    sha256(secret), "ssss", now, now.plusSeconds(600), null, null, null), 10).block();
            assertThat(holder(value)).isNotNull();

            this.purge.purge(tenant).block();
            assertThat(FullContext.queryString("select count(*) from s_iam.personal_token where tenant_id = 'pt-tenant'")).isEqualTo("0");

            // were a row left behind, the organization that is gone still refuses it
            FullContext.sql("insert into s_iam.\"user\"(id, tenant_id, remote_user_id, username, password, email, locked, created, updated) values "
                    + "('pt-gone', 'pt-tenant', 'sub-pt-gone', 'pt-gone', '*', 'gone@graal.test', false, now(), now())");
            this.repository.createIfFewer(new PersonalToken("pt-tenant", "i".repeat(16), "pt-gone", "sub-pt-gone", "t", Set.of(SCOPE),
                    sha256(secret), "ssss", now, now.plusSeconds(600), null, null, null), 10).block();
            FullContext.sql("delete from s_tenant.tenant where id = 'pt-tenant'");
            assertThat(holder(value)).isNull();
        } finally {
            FullContext.sql("delete from s_tenant.tenant where id = 'pt-tenant'");
        }
    }
}
