/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

package graal.systems.iam.domain;

import com.google.common.base.Ticker;
import graal.systems.core.AuthenticationType;
import graal.systems.core.InternalAuthentication;
import graal.systems.core.SharedConstants;
import graal.systems.core.Tenant;
import graal.systems.core.User;
import graal.systems.core.date.InstantFactory;
import graal.systems.iam.PersonalToken;
import graal.systems.iam.adapter.LocalUserRepositoryAdapter;
import graal.systems.iam.adapter.PersonalTokenRepositoryAdapter;
import graal.systems.iam.adapter.RemoteUserRegistryAdapter;
import graal.systems.iam.adapter.TenantRegistryAdapter;
import graal.systems.security.rbac.RbacService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.security.oauth2.jwt.Jwt;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** ADR 0138: what is remembered of an account and for how long, and what happens when a question has no answer. */
class PersonalTokenManagerTest {

    private final PersonalTokenRepositoryAdapter tokens = mock(PersonalTokenRepositoryAdapter.class);
    private final LocalUserRepositoryAdapter users = mock(LocalUserRepositoryAdapter.class);
    private final RemoteUserRegistryAdapter accounts = mock(RemoteUserRegistryAdapter.class);
    private final TenantRegistryAdapter tenants = mock(TenantRegistryAdapter.class);
    private final AtomicLong nanos = new AtomicLong();
    private final Ticker ticker = new Ticker() {
        @Override
        public long read() {
            return PersonalTokenManagerTest.this.nanos.get();
        }
    };
    private final PersonalTokens.Generated generated = PersonalTokens.generate("t1");
    private Instant now = Instant.parse("2026-12-25T10:00:00Z");
    private PersonalTokenManager manager;

    @BeforeEach
    void wire() {
        Tenant tenant = new Tenant();
        tenant.setId("t1");
        tenant.setRealm("r1");
        User user = new User();
        user.setId("u1");
        user.setRemoteUserId("sub-1");
        PersonalToken token = new PersonalToken("t1", this.generated.tokenId(), "u1", "sub-1", "n", Set.of("lake:query"),
                this.generated.secretHash(), this.generated.lastFour(), this.now, this.now.plusSeconds(3600), null, null, null);
        when(this.tenants.findTenantById("t1")).thenReturn(Mono.just(tenant));
        when(this.tokens.find(any(), any())).thenReturn(Mono.just(token));
        when(this.tokens.touch(any(), any(), any(), any())).thenReturn(Mono.empty());
        when(this.users.findUserById(any(), any())).thenReturn(Mono.just(user));
        this.manager = manager(true, Duration.ofDays(90));
    }

    private PersonalTokenManager manager(boolean enabled, Duration maxLifetime) {
        InstantFactory clock = mock(InstantFactory.class);
        when(clock.now()).thenAnswer(call -> this.now);
        return new PersonalTokenManager(this.tokens, this.users, this.accounts, this.tenants, mock(RbacService.class), clock,
                enabled, maxLifetime, 10, this.ticker);
    }

    private boolean accepted() {
        return this.manager.authenticate(this.generated.value(), "lake:query").blockOptional().isPresent();
    }

    @Test
    @DisplayName("what the identity server said of an account is forgotten within the minute")
    void forgottenWithinTheMinute() {
        when(this.accounts.isAccountActive(any(), any())).thenReturn(Mono.just(true));
        assertThat(accepted()).isTrue();
        when(this.accounts.isAccountActive(any(), any())).thenReturn(Mono.just(false));
        this.nanos.addAndGet(Duration.ofSeconds(40).toNanos());
        assertThat(accepted()).as("still remembered").isTrue();
        this.nanos.addAndGet(Duration.ofSeconds(20).toNanos());
        assertThat(accepted()).as("one minute after the account was disabled").isFalse();
        verify(this.accounts, times(2)).isAccountActive(any(), any());
    }

    @Test
    @DisplayName("whoever remembers an answer asks again within the minute after the account was checked, and when the token expires")
    void howLongAnAnswerHolds() {
        when(this.accounts.isAccountActive(any(), any())).thenReturn(Mono.just(true));
        Instant checked = this.now;
        assertThat(until()).isEqualTo(checked.plus(PersonalTokenManager.ANSWER_HOLDS)).isBefore(checked.plusSeconds(60));
        // The account is not asked about again: the answer holds no longer for being given later.
        this.now = checked.plusSeconds(49);
        this.nanos.addAndGet(Duration.ofSeconds(49).toNanos());
        assertThat(until()).isEqualTo(checked.plus(PersonalTokenManager.ANSWER_HOLDS));
        verify(this.accounts, times(1)).isAccountActive(any(), any());

        this.now = checked.plusSeconds(3590);
        this.nanos.addAndGet(Duration.ofMinutes(10).toNanos());
        assertThat(until()).as("the token expires first").isEqualTo(checked.plusSeconds(3600));
    }

    private Instant until() {
        return this.manager.authenticate(this.generated.value(), "lake:query").block().until();
    }

    @Test
    @DisplayName("an identity server that cannot answer refuses, and the failure is not remembered")
    void noAnswerRefuses() {
        when(this.accounts.isAccountActive(any(), any())).thenReturn(Mono.error(new IllegalStateException("down")));
        assertThat(accepted()).isFalse();
        when(this.accounts.isAccountActive(any(), any())).thenReturn(Mono.empty());
        assertThat(accepted()).isFalse();
        when(this.accounts.isAccountActive(any(), any())).thenReturn(Mono.just(true));
        assertThat(accepted()).isTrue();
    }

    @Test
    @DisplayName("an identity server that does not answer in time refuses")
    void noAnswerInTime() {
        when(this.accounts.isAccountActive(any(), any())).thenReturn(Mono.never());
        StepVerifier.withVirtualTime(() -> this.manager.authenticate(this.generated.value(), "lake:query"))
                .thenAwait(Duration.ofSeconds(30))
                .verifyComplete();
    }

    @Test
    @DisplayName("a database that cannot answer refuses; a last use that cannot be written does not")
    void theDatabase() {
        when(this.accounts.isAccountActive(any(), any())).thenReturn(Mono.just(true));
        when(this.tokens.touch(any(), any(), any(), any())).thenReturn(Mono.error(new IllegalStateException("read only")));
        assertThat(accepted()).isTrue();
        when(this.users.findUserById(any(), any())).thenReturn(Mono.error(new IllegalStateException("down")));
        assertThat(accepted()).isFalse();
        when(this.tokens.find(any(), any())).thenReturn(Mono.error(new IllegalStateException("down")));
        assertThat(accepted()).isFalse();
    }

    @Test
    @DisplayName("expired at the instant of its end; off: nothing is even read")
    void expiryAndOff() {
        when(this.accounts.isAccountActive(any(), any())).thenReturn(Mono.just(true));
        this.now = this.now.plusSeconds(3600);
        assertThat(accepted()).isFalse();
        this.now = this.now.minusSeconds(1);
        assertThat(accepted()).isTrue();

        this.manager = manager(false, Duration.ofDays(90));
        assertThat(accepted()).isFalse();
    }

    // The context test cannot tell these refusals apart: a machine or a platform administrator from elsewhere also has
    // no user row where they would create. Each rule is asked here on an authentication that differs by it alone.
    @Test
    @DisplayName("a browser session: a person, of this organization, with a token of their own sign-in")
    void browserSession() {
        Tenant tenant = new Tenant();
        tenant.setId("t1");
        Tenant platform = new Tenant();
        platform.setId(SharedConstants.ADMIN_TENANT);

        assertThat(browser(tenant, "t1", AuthenticationType.USER, "https://id/realms/r1", "value", false)).isTrue();
        assertThat(browser(tenant, "t1", AuthenticationType.CLIENT, "https://id/realms/r1", "value", false))
                .as("a machine, even if a user were attached to it").isFalse();
        assertThat(browser(tenant, "t1", AuthenticationType.USER, PersonalTokenManager.ISSUER, "value", false))
                .as("another personal token").isFalse();
        assertThat(browser(tenant, "t1", AuthenticationType.USER, "https://id/realms/r1", "graal-internal-call", false))
                .as("the platform calling itself for someone").isFalse();
        assertThat(browser(tenant, "t2", AuthenticationType.USER, "https://id/realms/r2", "value", false))
                .as("signed in to another organization").isFalse();
        assertThat(browser(tenant, "t1", AuthenticationType.USER, "https://id/realms/master", "value", true))
                .as("a platform administrator acting in an organization").isFalse();
        assertThat(browser(platform, SharedConstants.ADMIN_TENANT, AuthenticationType.USER, "https://id/realms/master", "value", true))
                .as("a platform administrator in their own").isTrue();
    }

    private static boolean browser(Tenant asked, String signedInTo, AuthenticationType type, String issuer, String value, boolean admin) {
        User user = new User();
        user.setId("u1");
        Jwt jwt = Jwt.withTokenValue(value).header("alg", "none").issuer(issuer).subject("sub-1").build();
        return PersonalTokenManager.isBrowserSession(asked,
                new InternalAuthentication(signedInTo, type, user, jwt, List.of(), admin, null));
    }

    @Test
    @DisplayName("a maximum lifetime under a day does not start")
    void settings() {
        assertThatThrownBy(() -> manager(true, Duration.ofHours(2))).isInstanceOf(IllegalStateException.class);
    }

    @Test
    @DisplayName("format: a fixed prefix, 256 random bits, exact lengths, and no secret in what is printed")
    void format() {
        PersonalTokens.Generated other = PersonalTokens.generate("t1");
        assertThat(other.value()).startsWith("gp1.t1.").isNotEqualTo(this.generated.value());
        String secret = other.value().substring(other.value().lastIndexOf('.') + 1);
        assertThat(java.util.Base64.getUrlDecoder().decode(secret)).hasSize(32);
        assertThat(other.secretHash()).isEqualTo(PersonalTokens.sha256(secret));
        PersonalTokens.Parsed parsed = PersonalTokens.parse(other.value()).orElseThrow();
        assertThat(parsed.secret()).isEqualTo(secret);
        assertThat(other.toString() + parsed).doesNotContain(secret);
        assertThatThrownBy(() -> PersonalTokens.generate("a.b")).isInstanceOf(IllegalStateException.class);
    }
}
