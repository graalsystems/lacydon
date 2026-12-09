package graal.systems.support.domain;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Contact;
import graal.systems.core.InternalException;
import graal.systems.core.PaymentMethod;
import graal.systems.core.SepaDetails;
import graal.systems.core.Tenant;
import graal.systems.core.User;
import graal.systems.core.secrets.EncryptedMetadataTenantSecretStore;
import graal.systems.support.Action;
import graal.systems.support.SignatureEvidence;
import graal.systems.support.SubscriptionDetails;
import graal.systems.support.Ticket;
import graal.systems.support.adapter.MessageSenderAdapter;
import graal.systems.support.adapter.PaymentMethodAdapter;
import graal.systems.support.adapter.RoleAssignmentRepositoryAdapter;
import graal.systems.support.adapter.TenantBillingAdapter;
import graal.systems.support.adapter.UserRepositoryAdapter;
import graal.systems.support.port.TenantManagerInputPort;
import graal.systems.support.port.TicketManagerInputPort;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.ArgumentMatchers;
import org.mockito.Mockito;
import reactor.core.publisher.Mono;

import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * La création du locataire d'une demande d'abonnement payée par prélèvement SEPA (2026-10-19) : l'IBAN scellé
 * dans le ticket est ouvert pour le seul appel à billing ({@code declareSepaMandate}), avec la preuve gardée ;
 * le ticket fermé ne garde plus le scellé. Un ticket SEPA sans scellé n'est pas un mandat déclaré : refusé.
 */
class SignupSepaMandateActionTest {

    private final EncryptedMetadataTenantSecretStore secrets = new EncryptedMetadataTenantSecretStore("0123456789abcdef0123456789abcdef");
    private final TenantManagerInputPort tenants = Mockito.mock(TenantManagerInputPort.class);
    private final PaymentMethodAdapter paymentMethods = Mockito.mock(PaymentMethodAdapter.class);
    private final TenantBillingAdapter billing = Mockito.mock(TenantBillingAdapter.class);
    private final TicketManagerInputPort tickets = Mockito.mock(TicketManagerInputPort.class);
    /** Les clés de métadonnées du moyen de paiement AU MOMENT où la fermeture du ticket est écrite. */
    private final java.util.List<java.util.Set<String>> keysWhenClosed = new java.util.ArrayList<>();
    /** Le mot de passe du contact AU MOMENT où la fermeture du ticket est écrite. */
    private final java.util.List<String> passwordsWhenClosed = new java.util.ArrayList<>();
    private final UserRepositoryAdapter users = Mockito.mock(UserRepositoryAdapter.class);
    private ActionManager manager;
    private final Tenant created = new Tenant();

    @BeforeEach
    void before() {
        this.created.setId("energie-sa");
        UserRepositoryAdapter users = this.users;
        MessageSenderAdapter messages = Mockito.mock(MessageSenderAdapter.class);
        RoleAssignmentRepositoryAdapter assignments = Mockito.mock(RoleAssignmentRepositoryAdapter.class);
        Mockito.when(this.tenants.createTenant(ArgumentMatchers.any())).thenReturn(Mono.just(this.created));
        Tenant admin = new Tenant();
        admin.setId("graal-admin");
        Mockito.when(this.tenants.findTenantById(ArgumentMatchers.any())).thenReturn(Mono.just(admin));
        Mockito.when(this.tickets.updateTicket(ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any())).thenAnswer(a -> {
            Ticket written = a.getArgument(2);
            PaymentMethod pm = ((SubscriptionDetails) written.getDetails()).getPaymentMethod();
            // Copie à l'instant de l'écriture : l'objet est mutable, un captor seul le verrait APRÈS coup.
            this.keysWhenClosed.add(pm == null || pm.getMetadata() == null ? java.util.Set.of() : java.util.Set.copyOf(pm.getMetadata().any().keySet()));
            Contact contact = ((SubscriptionDetails) written.getDetails()).getContact();
            this.passwordsWhenClosed.add(contact == null ? null : contact.getPassword());
            return Mono.just(written);
        });
        Mockito.when(users.createUser(ArgumentMatchers.any(), ArgumentMatchers.any())).thenReturn(Mono.just(new User()));
        Mockito.when(assignments.createTenantAdminRoleAssignment(ArgumentMatchers.any(), ArgumentMatchers.any())).thenReturn(Mono.empty());
        Mockito.when(this.billing.createSubscription(ArgumentMatchers.any(), ArgumentMatchers.any())).thenReturn(Mono.empty());
        Mockito.when(messages.sendWelcomeMail(ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any())).thenReturn(Mono.empty());
        Mockito.when(this.paymentMethods.declareSepaMandate(ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any())).thenReturn(Mono.empty());
        this.manager = new ActionManager(this.tenants, this.tickets, this.billing, this.paymentMethods,
                users, messages, assignments, this.secrets);
    }

    private static Ticket ticket(PaymentMethod paymentMethod) {
        Contact contact = new Contact();
        contact.setFirstName("Claire");
        contact.setEmail("claire@energie.test");
        SubscriptionDetails details = new SubscriptionDetails();
        details.setContact(contact);
        details.setPaymentMethod(paymentMethod);
        Ticket ticket = new Ticket();
        ticket.setId("t-1");
        ticket.setDetails(details);
        return ticket;
    }

    @Test
    @DisplayName("SEPA déclaré : billing reçoit l'IBAN en clair, le titulaire et la preuve ; le ticket oublie le scellé")
    void theDeclaredMandateIsSignedForTheNewTenant() {
        PaymentMethod declared = SignupSepaMandate.declare(this.secrets, new PaymentMethod(),
                SubscriptionPaymentMethodTest.sepa("Energie SA", SubscriptionPaymentMethodTest.IBAN),
                new SignatureEvidence("203.0.113.7", "Mozilla/5.0"), Instant.parse("2026-10-19T08:00:00Z"));
        Ticket ticket = ticket(declared);

        this.manager.execute(ticket, new Action()).block();

        ArgumentCaptor<PaymentMethod> sent = ArgumentCaptor.forClass(PaymentMethod.class);
        ArgumentCaptor<SignatureEvidence> proof = ArgumentCaptor.forClass(SignatureEvidence.class);
        Mockito.verify(this.paymentMethods).declareSepaMandate(ArgumentMatchers.same(this.created), sent.capture(), proof.capture());
        Mockito.verify(this.paymentMethods, Mockito.never()).createPaymentMethod(ArgumentMatchers.any(), ArgumentMatchers.any());
        SepaDetails clear = (SepaDetails) sent.getValue().getDetails();
        assertThat(clear.getIban()).isEqualTo(SubscriptionPaymentMethodTest.IBAN);
        assertThat(clear.getHolderName()).isEqualTo("Energie SA");
        assertThat(sent.getValue().getMetadata()).as("rien du ticket ne part vers billing hors du mandat").isNull();
        assertThat(proof.getValue()).isEqualTo(new SignatureEvidence("203.0.113.7", "Mozilla/5.0"));

        assertThat(declared.getMetadata().any()).doesNotContainKey(SignupSepaMandate.SEALED_IBAN)
                .containsKey(SignupSepaMandate.SIGNED_IP);
        assertThat(((SepaDetails) declared.getDetails()).getIban()).as("le ticket garde l'IBAN masqué").contains("*");

        // La fermeture ÉCRIT le ticket : à cet instant, le scellé doit déjà en être sorti.
        ArgumentCaptor<Ticket> closed = ArgumentCaptor.forClass(Ticket.class);
        org.mockito.InOrder order = Mockito.inOrder(this.paymentMethods, this.tickets);
        order.verify(this.paymentMethods).declareSepaMandate(ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any());
        order.verify(this.tickets).updateTicket(ArgumentMatchers.any(), ArgumentMatchers.any(), closed.capture());
        assertThat(closed.getValue()).isSameAs(ticket);
        assertThat(closed.getValue().getStatus()).isEqualTo(graal.systems.support.TicketStatus.CLOSED);
        assertThat(this.keysWhenClosed).hasSize(1);
        assertThat(this.keysWhenClosed.get(0)).doesNotContain(SignupSepaMandate.SEALED_IBAN).contains(SignupSepaMandate.SIGNED_IP);
    }

    @Test
    @DisplayName("mot de passe scellé : descellé pour createUser seulement ; la fermeture écrit le ticket SANS mot de passe")
    void thePasswordIsOpenedForTheUserAndGoneWhenClosed() {
        PaymentMethod trial = new PaymentMethod();
        trial.setDetails(new graal.systems.core.TrialDetails());
        Mockito.when(this.paymentMethods.createPaymentMethod(ArgumentMatchers.any(), ArgumentMatchers.any())).thenReturn(Mono.empty());
        Ticket ticket = ticket(trial);
        String sealed = graal.systems.support.SubscriptionTicketSecrets.sealPassword(this.secrets, "pas-un-vrai");
        ((SubscriptionDetails) ticket.getDetails()).getContact().setPassword(sealed);

        this.manager.execute(ticket, new Action()).block();

        ArgumentCaptor<User> user = ArgumentCaptor.forClass(User.class);
        Mockito.verify(this.users).createUser(ArgumentMatchers.same(this.created), user.capture());
        assertThat(user.getValue().getPassword()).as("Keycloak reçoit le clair").isEqualTo("pas-un-vrai");
        org.mockito.InOrder order = Mockito.inOrder(this.users, this.tickets);
        order.verify(this.users).createUser(ArgumentMatchers.any(), ArgumentMatchers.any());
        order.verify(this.tickets).updateTicket(ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any());
        assertThat(this.passwordsWhenClosed).as("ni clair ni scellé dans le ticket fermé").containsExactly((String) null);
    }

    @Test
    @DisplayName("ticket d'avant le scellement (mot de passe en clair) : createUser le reçoit tel quel, le ticket fermé ne le garde pas")
    void aLegacyPlaintextPasswordStillWorks() {
        PaymentMethod trial = new PaymentMethod();
        trial.setDetails(new graal.systems.core.TrialDetails());
        Mockito.when(this.paymentMethods.createPaymentMethod(ArgumentMatchers.any(), ArgumentMatchers.any())).thenReturn(Mono.empty());
        Ticket ticket = ticket(trial);
        ((SubscriptionDetails) ticket.getDetails()).getContact().setPassword("ancien-clair");

        this.manager.execute(ticket, new Action()).block();

        ArgumentCaptor<User> user = ArgumentCaptor.forClass(User.class);
        Mockito.verify(this.users).createUser(ArgumentMatchers.any(), user.capture());
        assertThat(user.getValue().getPassword()).isEqualTo("ancien-clair");
        assertThat(this.passwordsWhenClosed).containsExactly((String) null);
    }

    @Test
    @DisplayName("SEPA sans scellé (IBAN en clair dans le ticket) : 400 MANDATE_INVALID, billing n'est pas appelé")
    void aSepaTicketWithoutSealIsRefused() {
        PaymentMethod raw = new PaymentMethod();
        raw.setDetails(SubscriptionPaymentMethodTest.sepa("Energie SA", SubscriptionPaymentMethodTest.IBAN));

        assertThatThrownBy(() -> this.manager.execute(ticket(raw), new Action()).block())
                .isInstanceOfSatisfying(InternalException.class, e -> assertThat(e.getError().getCode()).isEqualTo("MANDATE_INVALID"));
        Mockito.verify(this.paymentMethods, Mockito.never()).declareSepaMandate(ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any());
        Mockito.verify(this.paymentMethods, Mockito.never()).createPaymentMethod(ArgumentMatchers.any(), ArgumentMatchers.any());
    }

    @Test
    @DisplayName("billing refuse le mandat : l'erreur remonte et le scellé reste au ticket (rejouable)")
    void aRefusalKeepsTheSeal() {
        PaymentMethod declared = SignupSepaMandate.declare(this.secrets, new PaymentMethod(),
                SubscriptionPaymentMethodTest.sepa("Energie SA", SubscriptionPaymentMethodTest.IBAN), SignatureEvidence.none(), Instant.now());
        Mockito.when(this.paymentMethods.declareSepaMandate(ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any()))
                .thenReturn(Mono.error(new IllegalStateException("refus")));

        assertThatThrownBy(() -> this.manager.execute(ticket(declared), new Action()).block()).hasMessageContaining("refus");
        assertThat(declared.getMetadata().any()).containsKey(SignupSepaMandate.SEALED_IBAN);
        Mockito.verify(this.tickets, Mockito.never()).updateTicket(ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any());
    }
}
