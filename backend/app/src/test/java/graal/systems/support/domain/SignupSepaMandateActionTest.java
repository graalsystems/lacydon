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
import graal.systems.support.TicketStatus;
import graal.systems.support.adapter.MessageSenderAdapter;
import graal.systems.support.adapter.PaymentMethodAdapter;
import graal.systems.support.adapter.RoleAssignmentRepositoryAdapter;
import graal.systems.support.adapter.TenantBillingAdapter;
import graal.systems.support.adapter.TicketRepositoryAdapter;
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
 * The creation of the tenant of a subscription request paid by SEPA direct debit (2026-10-19): the IBAN sealed
 * in the ticket is opened only for the call to billing ({@code declareSepaMandate}), with the proof kept;
 * the closed ticket no longer keeps the sealed value. A SEPA ticket without a sealed value is not a declared
 * mandate: refused.
 */
class SignupSepaMandateActionTest {

    private final EncryptedMetadataTenantSecretStore secrets = new EncryptedMetadataTenantSecretStore("0123456789abcdef0123456789abcdef");
    private final TenantManagerInputPort tenants = Mockito.mock(TenantManagerInputPort.class);
    private final PaymentMethodAdapter paymentMethods = Mockito.mock(PaymentMethodAdapter.class);
    private final TenantBillingAdapter billing = Mockito.mock(TenantBillingAdapter.class);
    private final TicketManagerInputPort tickets = Mockito.mock(TicketManagerInputPort.class);
    /** The metadata keys of the payment method AT THE MOMENT the closing of the ticket is written. */
    private final java.util.List<java.util.Set<String>> keysWhenClosed = new java.util.ArrayList<>();
    /** The contact's password AT THE MOMENT the closing of the ticket is written. */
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
        TicketRepositoryAdapter repository = Mockito.mock(TicketRepositoryAdapter.class);
        Mockito.when(repository.findAcceptance(ArgumentMatchers.any()))
                .thenReturn(Mono.just(new TicketRepositoryAdapter.Acceptance(null, null)));
        Mockito.when(repository.claimAcceptance(ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any(),
                ArgumentMatchers.any(), ArgumentMatchers.any())).thenReturn(Mono.just(true));
        Mockito.when(repository.releaseAcceptance(ArgumentMatchers.any(), ArgumentMatchers.any())).thenReturn(Mono.empty());
        Mockito.when(this.tenants.createTenant(ArgumentMatchers.any())).thenReturn(Mono.just(this.created));
        Mockito.when(this.tenants.deleteTenant(ArgumentMatchers.any())).thenReturn(Mono.empty());
        Tenant admin = new Tenant();
        admin.setId("graal-admin");
        Mockito.when(this.tenants.findTenantById(ArgumentMatchers.any())).thenReturn(Mono.just(admin));
        Mockito.when(this.tickets.updateTicket(ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any())).thenAnswer(a -> {
            Ticket written = a.getArgument(2);
            PaymentMethod pm = ((SubscriptionDetails) written.getDetails()).getPaymentMethod();
            // Copy at the instant of writing: the object is mutable, a captor alone would see it AFTER the fact.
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
                users, messages, assignments, this.secrets, repository, java.time.Instant::now);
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
        ticket.setTenantId("graal-admin");
        ticket.setStatus(TicketStatus.OPEN);
        ticket.setDetails(details);
        return ticket;
    }

    @Test
    @DisplayName("declared SEPA: billing receives the clear-text IBAN, the holder and the proof; the ticket forgets the sealed value")
    void theDeclaredMandateIsSignedForTheNewTenant() {
        PaymentMethod declared = SignupSepaMandate.declare(this.secrets, new PaymentMethod(),
                SubscriptionPaymentMethodTest.sepa("Energie SA", SubscriptionPaymentMethodTest.IBAN),
                new SignatureEvidence("203.0.113.7", "Mozilla/5.0"), Instant.parse("2026-10-19T08:00:00Z"));
        Ticket ticket = ticket(declared);

        this.manager.execute(ticket, accept()).block();

        ArgumentCaptor<PaymentMethod> sent = ArgumentCaptor.forClass(PaymentMethod.class);
        ArgumentCaptor<SignatureEvidence> proof = ArgumentCaptor.forClass(SignatureEvidence.class);
        Mockito.verify(this.paymentMethods).declareSepaMandate(ArgumentMatchers.same(this.created), sent.capture(), proof.capture());
        Mockito.verify(this.paymentMethods, Mockito.never()).createPaymentMethod(ArgumentMatchers.any(), ArgumentMatchers.any());
        SepaDetails clear = (SepaDetails) sent.getValue().getDetails();
        assertThat(clear.getIban()).isEqualTo(SubscriptionPaymentMethodTest.IBAN);
        assertThat(clear.getHolderName()).isEqualTo("Energie SA");
        assertThat(sent.getValue().getMetadata()).as("nothing of the ticket goes to billing apart from the mandate").isNull();
        assertThat(proof.getValue()).isEqualTo(new SignatureEvidence("203.0.113.7", "Mozilla/5.0"));

        assertThat(declared.getMetadata().any()).doesNotContainKey(SignupSepaMandate.SEALED_IBAN)
                .containsKey(SignupSepaMandate.SIGNED_IP);
        assertThat(((SepaDetails) declared.getDetails()).getIban()).as("the ticket keeps the masked IBAN").contains("*");

        // Closing WRITES the ticket: at that instant, the sealed value must already be out of it.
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
    @DisplayName("sealed password: unsealed for createUser only; closing writes the ticket WITHOUT a password")
    void thePasswordIsOpenedForTheUserAndGoneWhenClosed() {
        PaymentMethod trial = new PaymentMethod();
        trial.setDetails(new graal.systems.core.TrialDetails());
        Mockito.when(this.paymentMethods.createPaymentMethod(ArgumentMatchers.any(), ArgumentMatchers.any())).thenReturn(Mono.empty());
        Ticket ticket = ticket(trial);
        String sealed = graal.systems.support.SubscriptionTicketSecrets.sealPassword(this.secrets, "not-a-real-one");
        ((SubscriptionDetails) ticket.getDetails()).getContact().setPassword(sealed);

        this.manager.execute(ticket, accept()).block();

        ArgumentCaptor<User> user = ArgumentCaptor.forClass(User.class);
        Mockito.verify(this.users).createUser(ArgumentMatchers.same(this.created), user.capture());
        assertThat(user.getValue().getPassword()).as("Keycloak receives the clear text").isEqualTo("not-a-real-one");
        org.mockito.InOrder order = Mockito.inOrder(this.users, this.tickets);
        order.verify(this.users).createUser(ArgumentMatchers.any(), ArgumentMatchers.any());
        order.verify(this.tickets).updateTicket(ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any());
        assertThat(this.passwordsWhenClosed).as("neither clear nor sealed in the closed ticket").containsExactly((String) null);
    }

    @Test
    @DisplayName("ticket from before sealing (clear-text password): createUser receives it as is, the closed ticket does not keep it")
    void aLegacyPlaintextPasswordStillWorks() {
        PaymentMethod trial = new PaymentMethod();
        trial.setDetails(new graal.systems.core.TrialDetails());
        Mockito.when(this.paymentMethods.createPaymentMethod(ArgumentMatchers.any(), ArgumentMatchers.any())).thenReturn(Mono.empty());
        Ticket ticket = ticket(trial);
        ((SubscriptionDetails) ticket.getDetails()).getContact().setPassword("old-clair");

        this.manager.execute(ticket, accept()).block();

        ArgumentCaptor<User> user = ArgumentCaptor.forClass(User.class);
        Mockito.verify(this.users).createUser(ArgumentMatchers.any(), user.capture());
        assertThat(user.getValue().getPassword()).isEqualTo("old-clair");
        assertThat(this.passwordsWhenClosed).containsExactly((String) null);
    }

    @Test
    @DisplayName("SEPA without a sealed value (clear-text IBAN in the ticket): 400 MANDATE_INVALID, billing is not called")
    void aSepaTicketWithoutSealIsRefused() {
        PaymentMethod raw = new PaymentMethod();
        raw.setDetails(SubscriptionPaymentMethodTest.sepa("Energie SA", SubscriptionPaymentMethodTest.IBAN));

        assertThatThrownBy(() -> this.manager.execute(ticket(raw), accept()).block())
                .isInstanceOfSatisfying(InternalException.class, e -> assertThat(e.getError().getCode()).isEqualTo("MANDATE_INVALID"));
        Mockito.verify(this.paymentMethods, Mockito.never()).declareSepaMandate(ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any());
        Mockito.verify(this.paymentMethods, Mockito.never()).createPaymentMethod(ArgumentMatchers.any(), ArgumentMatchers.any());
    }

    @Test
    @DisplayName("billing refuses the mandate: the error propagates and the sealed value stays on the ticket (replayable)")
    void aRefusalKeepsTheSeal() {
        PaymentMethod declared = SignupSepaMandate.declare(this.secrets, new PaymentMethod(),
                SubscriptionPaymentMethodTest.sepa("Energie SA", SubscriptionPaymentMethodTest.IBAN), SignatureEvidence.none(), Instant.now());
        Mockito.when(this.paymentMethods.declareSepaMandate(ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any()))
                .thenReturn(Mono.error(new IllegalStateException("refusal")));

        assertThatThrownBy(() -> this.manager.execute(ticket(declared), accept()).block()).hasMessageContaining("refusal");
        assertThat(declared.getMetadata().any()).containsKey(SignupSepaMandate.SEALED_IBAN);
        Mockito.verify(this.tickets, Mockito.never()).updateTicket(ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any());
        Mockito.verify(this.tenants).deleteTenant(ArgumentMatchers.any());
    }

    private static Action accept() {
        Action action = new Action();
        action.setType("accept");
        return action;
    }
}
