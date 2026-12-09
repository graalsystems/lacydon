package graal.systems.billing.domain;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.billing.Constants;
import graal.systems.billing.Invoice;
import graal.systems.billing.StandardErrorCodes;
import graal.systems.billing.Subscription;
import graal.systems.billing.Transaction;
import graal.systems.billing.adapter.*;
import graal.systems.billing.port.TransactionManagerInputPort;
import graal.systems.core.*;
import graal.systems.core.date.InstantFactory;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;

import javax.money.MonetaryAmount;
import java.time.Instant;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Les paiements de factures (lot L01, 2026-10-10, ADR 0036).
 *
 * <p>Une transaction naît {@code scheduled} au {@code POST /transactions?invoiceId&paymentMethodId}
 * ({@code /tenant/admin} — avant ce lot, AUCUN contrôle : tout jeton du locataire, l'identité d'un job
 * comprise, présentait le paiement d'une facture), puis passe chez le fournisseur qui porte le moyen de
 * paiement ({@link PaymentProviders#of}) :</p>
 * <ul>
 *   <li>essai : la facture est couverte par le crédit d'essai s'il n'a pas expiré → {@code succeeded} ;</li>
 *   <li>virement ({@code in_person}) et prélèvement SEPA déclaré (fournisseur manuel) → {@code pending},
 *       avec la référence de paiement (le numéro de facture), jusqu'au règlement à la main par
 *       l'administrateur de la plateforme ({@link #settleTransaction}) ;</li>
 *   <li>Stripe → {@code succeeded} (carte), {@code commited} (prélèvement en cours, soldé par le
 *       webhook) ou {@code failed}.</li>
 * </ul>
 * <p>Un paiement {@code succeeded} marque la facture {@code PAID} et envoie le courriel de facture,
 * PDF joint (dette 27).</p>
 */
@Slf4j
@Service("billingTransactionManager")
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class TransactionManager implements TransactionManagerInputPort {

    /** Les statuts qu'un administrateur de la plateforme peut encore solder à la main. */
    static final Set<String> SETTLEABLE = Set.of("scheduled", Constants.PENDING, "commited");

    private final graal.systems.security.rbac.RbacService rbacService;
    private final PaymentProviders paymentProviders;
    private final LocalTransactionRepositoryAdapter localTransactionRepositoryAdapter;
    private final MessageSenderAdapter messageSenderAdapter;
    private final InvoiceRepositoryAdapter invoiceRepositoryAdapter;
    private final SubscriptionRepositoryAdapter subscriptionRepositoryAdapter;
    private final LocalPaymentMethodRepositoryAdapter localPaymentMethodRepositoryAdapter;
    private final InstantFactory instantFactory;

    /**
     * L'administrateur de la PLATEFORME (2026-10-03). Avant : tout jeton dont {@code iss} finit par
     * {@code realms/admin} — une Application ou une identité de job du locataire {@code graal-admin}
     * comprises, sans le rôle {@code platform-admin}. Garde : {@code PlatformAdministratorOnlyTest}.
     */
    private Mono<Boolean> isAdmin() {
        return this.rbacService.isPlatformAdministrator();
    }

    @Override
    public Mono<Page<Transaction>> findTransactions(Tenant tenant, Pageable pageable, Optional<String> status) {
        // Lecture réservée à /tenant/admin (2026-10-05, ReadsRequireAPermissionTest) : un membre SANS affectation
        // lisait les transactions du locataire.
        return isAdmin()
                .flatMap(isAdmin -> isAdmin ?
                        this.localTransactionRepositoryAdapter.findAllTransactions(pageable, status) :
                        asTenantAdministrator(tenant, Mono.defer(() -> this.localTransactionRepositoryAdapter.findTransactions(tenant, pageable, status))));
    }

    @Override
    public Mono<Transaction> findTransactionById(Tenant tenant, String id) {
        return asTenantAdministrator(tenant, Mono.defer(() -> this.localTransactionRepositoryAdapter.findTransactionById(tenant, id)));
    }

    private <T> Mono<T> asTenantAdministrator(Tenant tenant, Mono<T> work) {
        return this.rbacService.doIfPermission(tenant, graal.systems.security.rbac.CommonActions.TENANT, tenant.getId(), graal.systems.security.rbac.CommonActions.TENANT_ADMIN, work);
    }

    @Override
    public Mono<Void> updateTransactionStatusByRemoteTransactionId(Tenant tenant, String remoteTransactionId, String status) {
        return this.localTransactionRepositoryAdapter.updateTransactionStatusByRemoteTransactionId(tenant, remoteTransactionId, status, this.instantFactory.now())
                .flatMap(transaction -> {
                    if (Constants.SUCCEEDED.equals(status) && StringUtils.isNotBlank(transaction.getInvoiceId())) {
                        return updateThenSendInvoice(tenant, transaction);
                    }
                    return Mono.empty();
                });
    }

    @Override
    public Mono<Transaction> settleTransaction(Tenant tenant, String transactionId, String status) {
        return isAdmin().flatMap(isAdmin -> {
            if (!isAdmin) {
                return Mono.<Transaction>error(StandardErrorCodes.UNAUTHORIZED.wrapAsException());
            }
            if (!Constants.SUCCEEDED.equals(status) && !Constants.FAILED.equals(status)) {
                return Mono.<Transaction>error(StandardErrorCodes.TRANSACTION_NOT_SETTLEABLE.wrapAsException(transactionId,
                        "status must be succeeded or failed"));
            }
            return this.localTransactionRepositoryAdapter.findTransactionById(tenant, transactionId)
                    .flatMap(transaction -> {
                        if (PaymentProviderAdapter.STRIPE.equals(transaction.getProvider())) {
                            return Mono.<Transaction>error(StandardErrorCodes.TRANSACTION_NOT_SETTLEABLE.wrapAsException(transactionId,
                                    "Stripe settles it through its webhook"));
                        }
                        if (!SETTLEABLE.contains(transaction.getStatus())) {
                            return Mono.<Transaction>error(StandardErrorCodes.TRANSACTION_NOT_SETTLEABLE.wrapAsException(transactionId,
                                    "already " + transaction.getStatus()));
                        }
                        // L'écriture rejoue les deux gardes : deux règlements concurrents n'en font qu'un.
                        return this.localTransactionRepositoryAdapter.settleTransaction(tenant, transactionId, status, this.instantFactory.now())
                                .switchIfEmpty(Mono.error(StandardErrorCodes.TRANSACTION_NOT_SETTLEABLE.wrapAsException(transactionId, "settled concurrently")))
                                .flatMap(settled -> {
                                    log.info("Transaction {} of tenant {} settled by hand: {}", transactionId, tenant.getId(), status);
                                    if (Constants.SUCCEEDED.equals(status) && StringUtils.isNotBlank(settled.getInvoiceId())) {
                                        return updateThenSendInvoice(tenant, settled).thenReturn(settled);
                                    }
                                    return Mono.just(settled);
                                });
                    });
        });
    }

    private Mono<Void> updateThenSendInvoice(Tenant tenant, Transaction transaction) {
        return
                Mono.zip(
                                this.subscriptionRepositoryAdapter.findSubscriptions(tenant).collectList(),
                                this.invoiceRepositoryAdapter.findInvoiceById(tenant, transaction.getInvoiceId()),
                                this.invoiceRepositoryAdapter.downloadInvoiceById(tenant, transaction.getInvoiceId())
                                        .map(TransactionManager::document)
                                        .defaultIfEmpty(Optional.empty())
                        )
                        .flatMap(zip -> {
                            Invoice invoice = zip.getT2();
                            Optional<Blob> attachment = zip.getT3();
                            Instant now = this.instantFactory.now();
                            invoice.setUpdated(now);
                            invoice.setStatus("PAID");
                            Mono<Invoice> paid = this.invoiceRepositoryAdapter.updateInvoice(tenant, invoice);
                            if (zip.getT1().isEmpty()) {
                                // Sans abonnement, pas de destinataire : la facture est payée, le courriel ne part pas.
                                log.warn("Invoice {} paid for tenant {} without subscription: no invoice mail", invoice.getId(), tenant.getId());
                                return paid.then();
                            }
                            Subscription subscription = zip.getT1().get(0); // TODO Multiple subscriptions
                            return paid.flatMap(invoiceUpdated ->
                                    this.messageSenderAdapter.sendInvoiceMail(tenant, subscription, invoice, attachment)
                                            .onErrorResume(error -> invoiceMailNotSent(tenant, invoice, error)));
                        });
    }

    /**
     * Le paiement est enregistré et la facture marquée payée AVANT le courriel : un courriel qui
     * échoue (gabarit, SMTP) ne doit pas faire échouer la mise à jour du statut de la transaction —
     * le prestataire de paiement rejouerait sa notification. L'erreur reste donc rattrapée, mais
     * en ERROR et en nommant la facture (dette 27, 2026-10-06) : en WARN, sans identifiant, le
     * gabarit manquant est passé inaperçu depuis la reprise. Garde :
     * {@code TransactionManagerInvoiceMailTest}.
     */
    static Mono<Void> invoiceMailNotSent(Tenant tenant, Invoice invoice, Throwable error) {
        log.error("Invoice mail not sent for invoice {} ({}/{})", invoice.getId(), tenant.getName(), tenant.getId(), error);
        return Mono.empty();
    }

    /**
     * Le document de la facture, s'il existe. Une facture créée avant le retour de la génération PDF
     * (L01, 2026-10-10) n'en a pas : l'adaptateur rend alors un blob sans métadonnées ni octets — le
     * même critère qu'{@code InvoiceManager}, qui répond 501 au téléchargement. Le courriel part quand
     * même, sans pièce jointe (dette 27, 2026-10-06).
     */
    static Optional<Blob> document(Blob blob) {
        if (blob == null || blob.getMetadata() == null) {
            return Optional.empty();
        }
        if (blob instanceof BytesBlob bytes && bytes.getData() == null) {
            return Optional.empty();
        }
        return Optional.of(blob);
    }

    @Override
    public Mono<Transaction> createTransactionForInvoicePayment(Tenant tenant, String invoiceId, MonetaryAmount amount, String paymentMethodId) {
        // L01 (2026-10-10) : /tenant/admin, comme les moyens de paiement et les factures. Avant, AUCUN
        // contrôle : tout jeton du locataire présentait le paiement d'une facture avec ses moyens de paiement.
        return isAdmin().flatMap(isAdmin -> {
            Mono<Transaction> work = ReactiveSecurityContextHolder.getContext()
                    .map(SecurityContext::getAuthentication)
                    .flatMap(a -> {
                        String initiator;
                        InternalAuthentication authentication = (InternalAuthentication) a;
                        if (AuthenticationType.USER.equals(authentication.getType())) {
                            initiator = authentication.getUser().getId();
                        } else {
                            initiator = "internal";
                        }
                        return adminCreateTransactionForInvoicePayment(tenant, invoiceId, amount, paymentMethodId, initiator);
                    });
            return isAdmin ? work : asTenantAdministrator(tenant, work);
        });
    }

    public Mono<Transaction> adminCreateTransactionForInvoicePayment(Tenant tenant, String invoiceId, MonetaryAmount amount, String paymentMethodId, String userId) {
        Instant now = this.instantFactory.now();
        Transaction transaction = new Transaction();
        transaction.setId(UUID.randomUUID().toString());
        transaction.setCreated(now);
        transaction.setUpdated(now);
        transaction.setStatus("scheduled");
        transaction.setType("payment");
        transaction.setTotal(amount);
        transaction.setInvoiceId(invoiceId);
        transaction.setPaymentMethodId(paymentMethodId);
        transaction.setInitiator(userId);

        return Mono.zip(
                        this.localPaymentMethodRepositoryAdapter.findPaymentMethodById(tenant, transaction.getPaymentMethodId())
                                .switchIfEmpty(Mono.error(StandardErrorCodes.PAYMENT_METHOD_NOT_FOUND.wrapAsException(transaction.getPaymentMethodId()))),
                        this.invoiceRepositoryAdapter.findInvoiceById(tenant, transaction.getInvoiceId())
                                .switchIfEmpty(Mono.error(StandardErrorCodes.INVOICE_NOT_FOUND.wrapAsException(transaction.getInvoiceId())))
                )
                .flatMap(zip -> {
                    PaymentMethod paymentMethod = zip.getT1();
                    Invoice invoice = zip.getT2();
                    if ("PAID".equalsIgnoreCase(invoice.getStatus())) {
                        return Mono.error(StandardErrorCodes.INVOICE_ALREADY_PAID.wrapAsException(invoice.getId()));
                    }
                    if ("CANCELLED".equalsIgnoreCase(invoice.getStatus())) {
                        return Mono.error(StandardErrorCodes.INVOICE_CANCELLED.wrapAsException(invoice.getId()));
                    }
                    if (invoice.isCreditNote()) {
                        return Mono.error(StandardErrorCodes.INVOICE_NOT_PAYABLE.wrapAsException(invoice.getId(), "a credit note is not paid"));
                    }
                    if (transaction.getTotal() == null) {
                        transaction.setTotal(invoice.getTotal());
                    }
                    return this.localTransactionRepositoryAdapter.createTransaction(tenant, transaction)
                            .flatMap(created -> proceed(tenant, created, invoice, paymentMethod))
                            .flatMap(proceeded -> this.localTransactionRepositoryAdapter.updateTransaction(tenant, proceeded))
                            .flatMap(stored -> Constants.SUCCEEDED.equals(stored.getStatus())
                                    ? updateThenSendInvoice(tenant, stored).thenReturn(stored)
                                    : Mono.just(stored));
                });
    }

    /** Présente le paiement là où il se fait ; une panne du fournisseur laisse la transaction {@code failed}. */
    private Mono<Transaction> proceed(Tenant tenant, Transaction transaction, Invoice invoice, PaymentMethod paymentMethod) {
        if (paymentMethod.getDetails() instanceof TrialDetails trial) {
            transaction.setProvider("platform");
            transaction.setUpdated(this.instantFactory.now());
            if (trial.getExpire() != null && this.instantFactory.now().isAfter(trial.getExpire())) {
                transaction.setStatus(Constants.FAILED);
                transaction.setInfos("Trial expired");
            } else {
                transaction.setStatus(Constants.SUCCEEDED);
                transaction.setInfos("Covered by the trial credit");
            }
            return Mono.just(transaction);
        }
        return Mono.defer(() -> this.paymentProviders.of(paymentMethod).charge(tenant, transaction, invoice, paymentMethod))
                .onErrorResume(error -> {
                    if (error instanceof FeatureDisabledException || error instanceof InternalException) {
                        return Mono.error(error);
                    }
                    log.error("Payment of transaction {} failed at the provider", transaction.getId(), error);
                    transaction.setStatus(Constants.FAILED);
                    transaction.setInfos(StringUtils.abbreviate(String.valueOf(error.getMessage()), 1000));
                    transaction.setUpdated(this.instantFactory.now());
                    return Mono.just(transaction);
                });
    }
}
