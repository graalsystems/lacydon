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
 * Invoice payments (lot L01, 2026-10-10, ADR 0036).
 *
 * <p>A transaction is born {@code scheduled} at {@code POST /transactions?invoiceId&paymentMethodId}
 * ({@code /tenant/admin} — before this lot, NO check: any token of the tenant, a job identity
 * included, could present the payment of an invoice), then goes to the provider that carries the payment
 * method ({@link PaymentProviders#of}):</p>
 * <ul>
 *   <li>trial: the invoice is covered by the trial credit if it has not expired → {@code succeeded};</li>
 *   <li>bank transfer ({@code in_person}) and declared SEPA direct debit (manual provider) → {@code pending},
 *       with the payment reference (the invoice number), until manual settlement by
 *       the platform administrator ({@link #settleTransaction});</li>
 *   <li>Stripe → {@code succeeded} (card), {@code commited} (direct debit in progress, settled by the
 *       webhook) or {@code failed}.</li>
 * </ul>
 * <p>A {@code succeeded} payment marks the invoice {@code PAID} and sends the invoice email,
 * PDF attached (debt 27).</p>
 */
@Slf4j
@Service("billingTransactionManager")
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class TransactionManager implements TransactionManagerInputPort {

    /** The statuses that a platform administrator can still settle by hand. */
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
     * The PLATFORM administrator (2026-10-03). Before: any token whose {@code iss} ends with
     * {@code realms/admin} — including an Application or a job identity of the {@code graal-admin}
     * tenant, without the {@code platform-admin} role. Guard: {@code PlatformAdministratorOnlyTest}.
     */
    private Mono<Boolean> isAdmin() {
        return this.rbacService.isPlatformAdministrator();
    }

    @Override
    public Mono<Page<Transaction>> findTransactions(Tenant tenant, Pageable pageable, Optional<String> status) {
        // Reading reserved to /tenant/admin (2026-10-05, ReadsRequireAPermissionTest): a member with NO assignment
        // could read the tenant's transactions.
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
                        // The write replays both guards: two concurrent settlements make only one.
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
                                // Without a subscription, no recipient: the invoice is paid, the email does not go out.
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
     * The payment is recorded and the invoice marked paid BEFORE the email: an email that
     * fails (template, SMTP) must not make the update of the transaction status fail —
     * the payment provider would replay its notification. The error therefore stays caught, but
     * at ERROR and naming the invoice (debt 27, 2026-10-06): at WARN, without an id, the
     * missing template went unnoticed since the revival. Guard:
     * {@code TransactionManagerInvoiceMailTest}.
     */
    static Mono<Void> invoiceMailNotSent(Tenant tenant, Invoice invoice, Throwable error) {
        log.error("Invoice mail not sent for invoice {} ({}/{})", invoice.getId(), tenant.getName(), tenant.getId(), error);
        return Mono.empty();
    }

    /**
     * The invoice document, if it exists. An invoice created before PDF generation came back
     * (L01, 2026-10-10) has none: the adapter then returns a blob without metadata or bytes — the
     * same criterion as {@code InvoiceManager}, which answers 501 on download. The email goes out
     * anyway, without an attachment (debt 27, 2026-10-06).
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
        // L01 (2026-10-10): /tenant/admin, like payment methods and invoices. Before, NO
        // check: any token of the tenant could present the payment of an invoice with its payment methods.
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

    /** Presents the payment where it takes place; a provider outage leaves the transaction {@code failed}. */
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
