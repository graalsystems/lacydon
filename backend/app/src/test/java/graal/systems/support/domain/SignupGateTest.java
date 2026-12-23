// SPDX-License-Identifier: Apache-2.0
package graal.systems.support.domain;

import graal.systems.core.Contact;
import graal.systems.core.FeatureDisabledException;
import graal.systems.core.InternalException;
import graal.systems.core.date.InstantFactory;
import graal.systems.security.rbac.RbacService;
import graal.systems.support.IssueDetails;
import graal.systems.support.SignupInvitation;
import graal.systems.support.SubscriptionDetails;
import graal.systems.support.Ticket;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** D9 (2026-11-15): signup is closed unless there is a valid invitation; creating the tenant is the vendor's act. */
class SignupGateTest {

    private static final String KEY = "0123456789abcdef0123456789abcdef-test-only";

    private final AtomicReference<Instant> now = new AtomicReference<>(Instant.parse("2026-11-15T10:00:00Z"));
    private final InstantFactory clock = now::get;
    private RbacService rbac;
    private SignupSettings settings;
    private SignupGate gate;

    @BeforeEach
    void setUp() {
        this.rbac = Mockito.mock(RbacService.class);
        Mockito.when(this.rbac.isPlatformAdministrator()).thenReturn(Mono.just(false));
        this.settings = new SignupSettings();
        this.settings.setInvitationSecret(KEY);
        this.gate = new SignupGate(this.settings, this.clock, this.rbac);
    }

    private static Ticket subscription(String email) {
        Contact c = new Contact();
        c.setEmail(email);
        SubscriptionDetails d = new SubscriptionDetails();
        d.setContact(c);
        Ticket t = new Ticket();
        t.setDetails(d);
        return t;
    }

    @Test
    @DisplayName("Without an invitation, a subscription request is refused (UNAUTHORIZED)")
    void noInvitationIsRefused() {
        assertThatThrownBy(() -> this.gate.admit(subscription("a@b.fr"), null).block())
                .isInstanceOf(InternalException.class).hasMessageContaining("signup-invitation");
    }

    @Test
    @DisplayName("Only the platform administrator issues; the invitation binds the address and expires")
    void inviteAdmitAndExpire() {
        Mockito.when(this.rbac.isPlatformAdministrator()).thenReturn(Mono.just(true));
        SignupInvitation i = this.gate.invite("Alice@Example.fr", Duration.ofHours(2)).block();
        Mockito.when(this.rbac.isPlatformAdministrator()).thenReturn(Mono.just(false));

        assertThat(i.email()).isEqualTo("alice@example.fr");
        assertThat(this.gate.admit(subscription("ALICE@example.fr"), i.token()).blockOptional()).isEmpty();
        // another address: refused
        assertThatThrownBy(() -> this.gate.admit(subscription("mallory@example.fr"), i.token()).block())
                .isInstanceOf(InternalException.class);
        // tampered token: refused
        String forged = i.token().substring(0, i.token().length() - 2) + "AA";
        assertThatThrownBy(() -> this.gate.admit(subscription("alice@example.fr"), forged).block())
                .isInstanceOf(InternalException.class);
        // expired: refused
        this.now.set(this.now.get().plus(Duration.ofHours(3)));
        assertThatThrownBy(() -> this.gate.admit(subscription("alice@example.fr"), i.token()).block())
                .isInstanceOf(InternalException.class);
    }

    @Test
    @DisplayName("A token signed by another key is refused")
    void otherKeyIsRefused() {
        Mockito.when(this.rbac.isPlatformAdministrator()).thenReturn(Mono.just(true));
        SignupSettings other = new SignupSettings();
        other.setInvitationSecret("ffffffffffffffffffffffffffffffff-other-key");
        SignupInvitation i = new SignupGate(other, this.clock, this.rbac).invite("a@b.fr", null).block();
        Mockito.when(this.rbac.isPlatformAdministrator()).thenReturn(Mono.just(false));
        assertThatThrownBy(() -> this.gate.admit(subscription("a@b.fr"), i.token()).block()).isInstanceOf(InternalException.class);
    }

    @Test
    @DisplayName("Without a configured key registration is closed, even with a token; issuance answers 501")
    void noKeyMeansClosed() {
        SignupGate closed = new SignupGate(new SignupSettings(), this.clock, this.rbac);
        assertThatThrownBy(() -> closed.admit(subscription("a@b.fr"), "x.y").block()).isInstanceOf(InternalException.class);
        Mockito.when(this.rbac.isPlatformAdministrator()).thenReturn(Mono.just(true));
        assertThatThrownBy(() -> closed.invite("a@b.fr", null).block()).isInstanceOf(FeatureDisabledException.class);
    }

    @Test
    @DisplayName("The platform administrator creates a request without an invitation; a ticket of another type passes")
    void adminAndOtherTicketsPass() {
        Mockito.when(this.rbac.isPlatformAdministrator()).thenReturn(Mono.just(true));
        assertThat(this.gate.admit(subscription("a@b.fr"), null).blockOptional()).isEmpty();
        Mockito.when(this.rbac.isPlatformAdministrator()).thenReturn(Mono.just(false));
        Ticket issue = new Ticket();
        issue.setDetails(new IssueDetails());
        assertThat(this.gate.admit(issue, null).blockOptional()).isEmpty();
    }

    @Test
    @DisplayName("Running an action (creating the tenant): platform administrator only")
    void executeIsOperatorOnly() {
        assertThatThrownBy(() -> this.gate.requireOperator().block()).isInstanceOf(InternalException.class);
        Mockito.when(this.rbac.isPlatformAdministrator()).thenReturn(Mono.just(true));
        assertThat(this.gate.requireOperator().blockOptional()).isEmpty();
    }

    @Test
    @DisplayName("A key of fewer than 32 characters: refusal to start")
    void shortKeyRefusesToStart() {
        SignupSettings s = new SignupSettings();
        s.setInvitationSecret("too-short");
        assertThatThrownBy(() -> new SignupGate(s, this.clock, this.rbac)).isInstanceOf(IllegalStateException.class);
    }
}
