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

/** D9 (2026-11-15) : l'inscription est fermée sauf invitation valide ; créer le locataire est un geste de l'éditeur. */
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
    @DisplayName("Sans invitation, une demande d'abonnement est refusée (UNAUTHORIZED)")
    void noInvitationIsRefused() {
        assertThatThrownBy(() -> this.gate.admit(subscription("a@b.fr"), null).block())
                .isInstanceOf(InternalException.class).hasMessageContaining("signup-invitation");
    }

    @Test
    @DisplayName("Seul l'administrateur de la plateforme émet ; l'invitation lie l'adresse et expire")
    void inviteAdmitAndExpire() {
        Mockito.when(this.rbac.isPlatformAdministrator()).thenReturn(Mono.just(true));
        SignupInvitation i = this.gate.invite("Alice@Example.fr", Duration.ofHours(2)).block();
        Mockito.when(this.rbac.isPlatformAdministrator()).thenReturn(Mono.just(false));

        assertThat(i.email()).isEqualTo("alice@example.fr");
        assertThat(this.gate.admit(subscription("ALICE@example.fr"), i.token()).blockOptional()).isEmpty();
        // autre adresse : refusé
        assertThatThrownBy(() -> this.gate.admit(subscription("mallory@example.fr"), i.token()).block())
                .isInstanceOf(InternalException.class);
        // jeton altéré : refusé
        String forged = i.token().substring(0, i.token().length() - 2) + "AA";
        assertThatThrownBy(() -> this.gate.admit(subscription("alice@example.fr"), forged).block())
                .isInstanceOf(InternalException.class);
        // expirée : refusé
        this.now.set(this.now.get().plus(Duration.ofHours(3)));
        assertThatThrownBy(() -> this.gate.admit(subscription("alice@example.fr"), i.token()).block())
                .isInstanceOf(InternalException.class);
    }

    @Test
    @DisplayName("Un jeton signé par une autre clé est refusé")
    void otherKeyIsRefused() {
        Mockito.when(this.rbac.isPlatformAdministrator()).thenReturn(Mono.just(true));
        SignupSettings other = new SignupSettings();
        other.setInvitationSecret("ffffffffffffffffffffffffffffffff-other-key");
        SignupInvitation i = new SignupGate(other, this.clock, this.rbac).invite("a@b.fr", null).block();
        Mockito.when(this.rbac.isPlatformAdministrator()).thenReturn(Mono.just(false));
        assertThatThrownBy(() -> this.gate.admit(subscription("a@b.fr"), i.token()).block()).isInstanceOf(InternalException.class);
    }

    @Test
    @DisplayName("Sans clé configurée l'inscription est fermée, même avec un jeton ; l'émission répond 501")
    void noKeyMeansClosed() {
        SignupGate closed = new SignupGate(new SignupSettings(), this.clock, this.rbac);
        assertThatThrownBy(() -> closed.admit(subscription("a@b.fr"), "x.y").block()).isInstanceOf(InternalException.class);
        Mockito.when(this.rbac.isPlatformAdministrator()).thenReturn(Mono.just(true));
        assertThatThrownBy(() -> closed.invite("a@b.fr", null).block()).isInstanceOf(FeatureDisabledException.class);
    }

    @Test
    @DisplayName("L'administrateur de la plateforme crée une demande sans invitation ; un ticket d'un autre type passe")
    void adminAndOtherTicketsPass() {
        Mockito.when(this.rbac.isPlatformAdministrator()).thenReturn(Mono.just(true));
        assertThat(this.gate.admit(subscription("a@b.fr"), null).blockOptional()).isEmpty();
        Mockito.when(this.rbac.isPlatformAdministrator()).thenReturn(Mono.just(false));
        Ticket issue = new Ticket();
        issue.setDetails(new IssueDetails());
        assertThat(this.gate.admit(issue, null).blockOptional()).isEmpty();
    }

    @Test
    @DisplayName("Exécuter une action (créer le locataire) : administrateur de la plateforme seul")
    void executeIsOperatorOnly() {
        assertThatThrownBy(() -> this.gate.requireOperator().block()).isInstanceOf(InternalException.class);
        Mockito.when(this.rbac.isPlatformAdministrator()).thenReturn(Mono.just(true));
        assertThat(this.gate.requireOperator().blockOptional()).isEmpty();
    }

    @Test
    @DisplayName("Une clé de moins de 32 caractères : refus de démarrer")
    void shortKeyRefusesToStart() {
        SignupSettings s = new SignupSettings();
        s.setInvitationSecret("trop-courte");
        assertThatThrownBy(() -> new SignupGate(s, this.clock, this.rbac)).isInstanceOf(IllegalStateException.class);
    }
}
