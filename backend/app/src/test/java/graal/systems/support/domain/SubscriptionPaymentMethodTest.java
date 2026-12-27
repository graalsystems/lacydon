package graal.systems.support.domain;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.CreditCardDetails;
import graal.systems.core.InPersonDetails;
import graal.systems.core.InternalException;
import graal.systems.core.Metadata;
import graal.systems.core.PaymentMethod;
import graal.systems.core.PaypalDetails;
import graal.systems.core.SepaDetails;
import graal.systems.core.TrialDetails;
import graal.systems.core.date.DefaultInstantFactory;
import graal.systems.core.secrets.EncryptedMetadataTenantSecretStore;
import graal.systems.security.rbac.RbacService;
import graal.systems.support.SignatureEvidence;
import graal.systems.support.SubscriptionDetails;
import graal.systems.support.Ticket;
import graal.systems.support.adapter.MessageSenderAdapter;
import graal.systems.support.adapter.TicketRepositoryAdapter;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentMatchers;
import org.mockito.Mockito;
import reactor.core.publisher.Mono;

import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The payment method of a subscription request ({@code TicketManager#getOrChangePaymentMethod}).
 * Until 2026-10-19, any method other than the trial answered 501 {@code support-subscription-external-payment};
 * now, with the MANUAL provider (ADR 0036): trial and bank transfer kept, declared SEPA mandate (IBAN
 * checked, sealed, masked, proof kept), card and PayPal refused with an explicit 400; without a payment method,
 * 400 {@code MISSING_PARAMETER} (before 2026-10-06: NPE, 500).
 */
class SubscriptionPaymentMethodTest {

    static final String IBAN = "FR7630006000011234567890189";

    private TicketRepositoryAdapter repository;
    private EncryptedMetadataTenantSecretStore secrets;
    private TicketManager manager;
    /** The contact's password AT THE MOMENT the repository receives the ticket (the object is mutable). */
    private final java.util.List<String> passwordsWritten = new java.util.ArrayList<>();

    @BeforeEach
    void before() {
        this.repository = Mockito.mock(TicketRepositoryAdapter.class);
        MessageSenderAdapter messages = Mockito.mock(MessageSenderAdapter.class);
        RbacService rbac = Mockito.mock(RbacService.class);
        Mockito.when(rbac.isPlatformAdministrator()).thenReturn(Mono.just(false));
        Mockito.when(rbac.doIfPermission(ArgumentMatchers.any(), ArgumentMatchers.anyString(), ArgumentMatchers.anyString(),
                ArgumentMatchers.anyString(), ArgumentMatchers.<Mono<Object>>any())).thenAnswer(a -> a.getArgument(4));
        Mockito.when(this.repository.createTicket(ArgumentMatchers.any(), ArgumentMatchers.any())).thenAnswer(a -> {
            Ticket written = a.getArgument(1);
            if (written.getDetails() instanceof SubscriptionDetails d && d.getContact() != null) {
                this.passwordsWritten.add(d.getContact().getPassword());
            }
            return Mono.just(written);
        });
        Mockito.when(this.repository.updateTicket(ArgumentMatchers.any(), ArgumentMatchers.any())).thenAnswer(a -> {
            Ticket written = a.getArgument(1);
            this.passwordsWritten.add(((SubscriptionDetails) written.getDetails()).getContact().getPassword());
            return Mono.just(written);
        });
        Mockito.when(messages.sendBusinessNotificationMessage(ArgumentMatchers.any())).thenReturn(Mono.empty());
        this.secrets = new EncryptedMetadataTenantSecretStore("0123456789abcdef0123456789abcdef");
        this.manager = new TicketManager(this.repository, messages, new DefaultInstantFactory(), rbac, this.secrets);
    }

    private static Ticket subscription(PaymentMethod paymentMethod) {
        SubscriptionDetails details = new SubscriptionDetails();
        details.setPaymentMethod(paymentMethod);
        Ticket ticket = new Ticket();
        ticket.setDetails(details);
        return ticket;
    }

    private static PaymentMethod paidBy(graal.systems.core.Details details) {
        PaymentMethod pm = new PaymentMethod();
        pm.setDetails(details);
        return pm;
    }

    static SepaDetails sepa(String holder, String iban) {
        SepaDetails sepa = new SepaDetails();
        sepa.setHolderName(holder);
        sepa.setIban(iban);
        return sepa;
    }

    private static PaymentMethod paymentMethodOf(Ticket ticket) {
        return ((SubscriptionDetails) ticket.getDetails()).getPaymentMethod();
    }

    private void assertNothingWritten() {
        Mockito.verify(this.repository, Mockito.never()).createTicket(ArgumentMatchers.any(), ArgumentMatchers.any());
    }

    @Test
    @DisplayName("a trial: the ticket is created")
    void aTrialSubscriptionIsCreated() {
        assertThat(this.manager.createTicket(Optional.empty(), subscription(paidBy(new TrialDetails())), true).block()).isNotNull();
    }

    @Test
    @DisplayName("a bank transfer (in_person): the ticket is created, the payment method kept as is")
    void aBankTransferSubscriptionIsCreated() {
        Ticket created = this.manager.createTicket(Optional.empty(), subscription(paidBy(new InPersonDetails())), true).block();
        assertThat(paymentMethodOf(created).getDetails()).isInstanceOf(InPersonDetails.class);
    }

    @Test
    @DisplayName("a SEPA mandate: IBAN masked and SEALED in the ticket, proof kept, caller metadata discarded")
    void aSepaMandateIsDeclaredSealedAndMasked() {
        PaymentMethod declared = paidBy(sepa("Energie SA", "fr76 3000 6000 0112 3456 7890 189"));
        Metadata forged = new Metadata();
        forged.set(SignupSepaMandate.SEALED_IBAN, "enc:v2:forge");
        forged.set(SignupSepaMandate.SIGNED_IP, "10.0.0.1");
        declared.setMetadata(forged);
        declared.setRemotePaymentMethodId("GRAAL-CHOISIPARLAPPELANT");

        Ticket created = this.manager.createTicket(Optional.empty(), subscription(declared), true,
                new SignatureEvidence("203.0.113.7", "Mozilla/5.0")).block();

        PaymentMethod kept = paymentMethodOf(created);
        SepaDetails details = (SepaDetails) kept.getDetails();
        assertThat(details.getIban()).isEqualTo("FR76" + "*".repeat(IBAN.length() - 8) + "0189");
        assertThat(details.getHolderName()).isEqualTo("Energie SA");
        assertThat(details.getCountry()).isEqualTo("FR");
        assertThat(details.getMandateSignedAt()).isNotNull();
        assertThat(kept.getRemotePaymentMethodId()).as("the UMR is drawn by billing, never by the caller").isNull();

        Object sealed = kept.getMetadata().any().get(SignupSepaMandate.SEALED_IBAN);
        assertThat(sealed).isInstanceOf(String.class).isNotEqualTo("enc:v2:forge");
        assertThat(this.secrets.isSealed((String) sealed)).isTrue();
        assertThat((String) sealed).doesNotContain(IBAN);
        assertThat(this.secrets.open(SignupSepaMandate.platform(), SignupSepaMandate.SEAL_KEY, (String) sealed)).isEqualTo(IBAN);
        assertThat(kept.getMetadata().any()).containsEntry(SignupSepaMandate.SIGNED_IP, "203.0.113.7")
                .containsEntry(SignupSepaMandate.SIGNED_USER_AGENT, "Mozilla/5.0");
        assertThat(created.toString()).doesNotContain(IBAN);
    }

    @Test
    @DisplayName("a SEPA mandate with a wrong IBAN: 400 MANDATE_INVALID, nothing is written")
    void anInvalidIbanIsRefused() {
        assertThatThrownBy(() -> this.manager.createTicket(Optional.empty(), subscription(paidBy(sepa("Energie SA", "FR7630006000011234567890188"))), true).block())
                .isInstanceOf(InternalException.class).hasMessageContaining("IBAN is not valid");
        assertNothingWritten();
    }

    @Test
    @DisplayName("a SEPA mandate without a holder: 400 MISSING_PARAMETER naming the field")
    void aMandateWithoutHolderIsRefused() {
        assertThatThrownBy(() -> this.manager.createTicket(Optional.empty(), subscription(paidBy(sepa(" ", IBAN))), true).block())
                .isInstanceOf(InternalException.class).hasMessageContaining("holder_name");
        assertNothingWritten();
    }

    @Test
    @DisplayName("a card: clean refusal 400 PAYMENT_METHOD_NOT_ACCEPTED (no longer 501), nothing is written")
    void aCardIsRefusedCleanly() {
        assertThatThrownBy(() -> this.manager.createTicket(Optional.empty(), subscription(paidBy(new CreditCardDetails())), true).block())
                .isInstanceOfSatisfying(InternalException.class,
                        e -> assertThat(e.getError().getCode()).isEqualTo("PAYMENT_METHOD_NOT_ACCEPTED"));
        assertNothingWritten();
    }

    @Test
    @DisplayName("PayPal: same clean refusal")
    void paypalIsRefusedCleanly() {
        assertThatThrownBy(() -> this.manager.createTicket(Optional.empty(), subscription(paidBy(new PaypalDetails())), true).block())
                .isInstanceOfSatisfying(InternalException.class,
                        e -> assertThat(e.getError().getCode()).isEqualTo("PAYMENT_METHOD_NOT_ACCEPTED"));
        assertNothingWritten();
    }

    private static Ticket subscriptionWithPassword(String password) {
        Ticket ticket = subscription(paidBy(new TrialDetails()));
        graal.systems.core.Contact contact = new graal.systems.core.Contact();
        contact.setEmail("claire@energie.test");
        contact.setPassword(password);
        ((SubscriptionDetails) ticket.getDetails()).setContact(contact);
        return ticket;
    }

    @Test
    @DisplayName("contact password: SEALED when the repository receives the ticket, never in clear text; it unseals")
    void thePasswordIsSealedBeforeTheTicketIsWritten() {
        this.manager.createTicket(Optional.empty(), subscriptionWithPassword("not-a-real-one"), true).block();

        assertThat(this.passwordsWritten).hasSize(1);
        String stored = this.passwordsWritten.get(0);
        assertThat(stored).isNotEqualTo("not-a-real-one").doesNotContain("not-a-real-one");
        assertThat(this.secrets.isSealed(stored)).isTrue();
        assertThat(graal.systems.support.SubscriptionTicketSecrets.openPassword(this.secrets, stored)).isEqualTo("not-a-real-one");
    }

    @Test
    @DisplayName("PATCH that sets a clear-text password: sealed before the write, too")
    void aPatchedPlaintextPasswordIsSealed() {
        Ticket patched = subscriptionWithPassword("New-clair-2");
        patched.setId("t-1");
        graal.systems.core.Tenant admin = new graal.systems.core.Tenant();
        admin.setId("graal-admin");

        this.manager.updateTicket(admin, patched, patched).block();

        assertThat(this.passwordsWritten).hasSize(1);
        assertThat(this.secrets.isSealed(this.passwordsWritten.get(0))).isTrue();
        assertThat(graal.systems.support.SubscriptionTicketSecrets.openPassword(this.secrets, this.passwordsWritten.get(0))).isEqualTo("New-clair-2");
    }

    @Test
    @DisplayName("a new request: sealed even when what was typed looks like a sealed value; a PATCH keeps the stored seal")
    void whatIsTypedIsNeverTakenForASeal() {
        String sealed = graal.systems.support.SubscriptionTicketSecrets.sealPassword(this.secrets, "deja");
        for (String typed : java.util.List.of(sealed, "enc:v2:typed")) {
            this.passwordsWritten.clear();
            this.manager.createTicket(Optional.empty(), subscriptionWithPassword(typed), true).block();
            assertThat(graal.systems.support.SubscriptionTicketSecrets.openPassword(this.secrets, this.passwordsWritten.get(0))).isEqualTo(typed);
        }
        this.passwordsWritten.clear();
        graal.systems.core.Tenant admin = new graal.systems.core.Tenant();
        admin.setId("graal-admin");
        Ticket stored = subscriptionWithPassword(sealed);
        this.manager.updateTicket(admin, stored, stored).block();
        assertThat(this.passwordsWritten).containsExactly(sealed);
    }

    @Test
    @DisplayName("without a payment method: 400 MISSING_PARAMETER payment_method, no longer an NPE")
    void aMissingPaymentMethodIsNamed() {
        assertThatThrownBy(() -> this.manager.createTicket(Optional.empty(), subscription(null), true).block())
                .isInstanceOf(InternalException.class).hasMessageContaining("payment_method");
    }
}
