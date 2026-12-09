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
 * Le moyen de paiement d'une demande d'abonnement ({@code TicketManager#getOrChangePaymentMethod}).
 * Jusqu'au 2026-10-19, tout moyen autre que l'essai répondait 501 {@code support-subscription-external-payment} ;
 * désormais, avec le fournisseur MANUEL (ADR 0036) : essai et virement gardés, mandat SEPA déclaré (IBAN
 * vérifié, scellé, masqué, preuve gardée), carte et PayPal refusés en 400 nommé ; sans moyen de paiement,
 * 400 {@code MISSING_PARAMETER} (avant le 2026-10-06 : NPE, 500).
 */
class SubscriptionPaymentMethodTest {

    static final String IBAN = "FR7630006000011234567890189";

    private TicketRepositoryAdapter repository;
    private EncryptedMetadataTenantSecretStore secrets;
    private TicketManager manager;
    /** Le mot de passe du contact AU MOMENT où le dépôt reçoit le ticket (l'objet est mutable). */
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
    @DisplayName("un essai : le ticket est créé")
    void aTrialSubscriptionIsCreated() {
        assertThat(this.manager.createTicket(Optional.empty(), subscription(paidBy(new TrialDetails())), true).block()).isNotNull();
    }

    @Test
    @DisplayName("un virement (in_person) : le ticket est créé, le moyen de paiement gardé tel quel")
    void aBankTransferSubscriptionIsCreated() {
        Ticket created = this.manager.createTicket(Optional.empty(), subscription(paidBy(new InPersonDetails())), true).block();
        assertThat(paymentMethodOf(created).getDetails()).isInstanceOf(InPersonDetails.class);
    }

    @Test
    @DisplayName("un mandat SEPA : IBAN masqué et SCELLÉ dans le ticket, preuve gardée, métadonnées de l'appelant écartées")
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
        assertThat(kept.getRemotePaymentMethodId()).as("la RUM est tirée par billing, jamais par l'appelant").isNull();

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
    @DisplayName("un mandat SEPA à l'IBAN faux : 400 MANDATE_INVALID, rien n'est écrit")
    void anInvalidIbanIsRefused() {
        assertThatThrownBy(() -> this.manager.createTicket(Optional.empty(), subscription(paidBy(sepa("Energie SA", "FR7630006000011234567890188"))), true).block())
                .isInstanceOf(InternalException.class).hasMessageContaining("IBAN is not valid");
        assertNothingWritten();
    }

    @Test
    @DisplayName("un mandat SEPA sans titulaire : 400 MISSING_PARAMETER qui nomme le champ")
    void aMandateWithoutHolderIsRefused() {
        assertThatThrownBy(() -> this.manager.createTicket(Optional.empty(), subscription(paidBy(sepa(" ", IBAN))), true).block())
                .isInstanceOf(InternalException.class).hasMessageContaining("holder_name");
        assertNothingWritten();
    }

    @Test
    @DisplayName("une carte : refus propre 400 PAYMENT_METHOD_NOT_ACCEPTED (plus 501), rien n'est écrit")
    void aCardIsRefusedCleanly() {
        assertThatThrownBy(() -> this.manager.createTicket(Optional.empty(), subscription(paidBy(new CreditCardDetails())), true).block())
                .isInstanceOfSatisfying(InternalException.class,
                        e -> assertThat(e.getError().getCode()).isEqualTo("PAYMENT_METHOD_NOT_ACCEPTED"));
        assertNothingWritten();
    }

    @Test
    @DisplayName("PayPal : même refus propre")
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
    @DisplayName("mot de passe du contact : SCELLÉ quand le dépôt reçoit le ticket, jamais en clair ; il se descelle")
    void thePasswordIsSealedBeforeTheTicketIsWritten() {
        this.manager.createTicket(Optional.empty(), subscriptionWithPassword("pas-un-vrai"), true).block();

        assertThat(this.passwordsWritten).hasSize(1);
        String stored = this.passwordsWritten.get(0);
        assertThat(stored).isNotEqualTo("pas-un-vrai").doesNotContain("pas-un-vrai");
        assertThat(this.secrets.isSealed(stored)).isTrue();
        assertThat(graal.systems.support.SubscriptionTicketSecrets.openPassword(this.secrets, stored)).isEqualTo("pas-un-vrai");
    }

    @Test
    @DisplayName("PATCH qui pose un mot de passe en clair : scellé avant l'écriture, lui aussi")
    void aPatchedPlaintextPasswordIsSealed() {
        Ticket patched = subscriptionWithPassword("Nouveau-clair-2");
        patched.setId("t-1");
        graal.systems.core.Tenant admin = new graal.systems.core.Tenant();
        admin.setId("graal-admin");

        this.manager.updateTicket(admin, patched, patched).block();

        assertThat(this.passwordsWritten).hasSize(1);
        assertThat(this.secrets.isSealed(this.passwordsWritten.get(0))).isTrue();
        assertThat(graal.systems.support.SubscriptionTicketSecrets.openPassword(this.secrets, this.passwordsWritten.get(0))).isEqualTo("Nouveau-clair-2");
    }

    @Test
    @DisplayName("un mot de passe déjà scellé n'est pas rescellé")
    void anAlreadySealedPasswordIsKept() {
        String sealed = graal.systems.support.SubscriptionTicketSecrets.sealPassword(this.secrets, "deja");
        this.manager.createTicket(Optional.empty(), subscriptionWithPassword(sealed), true).block();
        assertThat(this.passwordsWritten).containsExactly(sealed);
    }

    @Test
    @DisplayName("sans moyen de paiement : 400 MISSING_PARAMETER payment_method, plus une NPE")
    void aMissingPaymentMethodIsNamed() {
        assertThatThrownBy(() -> this.manager.createTicket(Optional.empty(), subscription(null), true).block())
                .isInstanceOf(InternalException.class).hasMessageContaining("payment_method");
    }
}
