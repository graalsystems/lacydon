package graal.systems.billing.payment;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.billing.BankTransferCoordinates;
import graal.systems.billing.Constants;
import graal.systems.billing.Invoice;
import graal.systems.billing.MandateEvidence;
import graal.systems.billing.PaymentEvent;
import graal.systems.billing.PaymentProviderConfiguration;
import graal.systems.billing.PaymentSetup;
import graal.systems.billing.StandardErrorCodes;
import graal.systems.billing.Subscription;
import graal.systems.billing.Transaction;
import graal.systems.billing.adapter.PaymentProviderAdapter;
import graal.systems.billing.domain.BillingProperties;
import graal.systems.core.CreditCardDetails;
import graal.systems.core.FeatureDisabledException;
import graal.systems.core.InPersonDetails;
import graal.systems.core.PaymentMethod;
import graal.systems.core.PaypalDetails;
import graal.systems.core.SepaDetails;
import graal.systems.core.Tenant;
import graal.systems.core.TrialDetails;
import graal.systems.core.adapter.TenantSecretStore;
import graal.systems.core.date.InstantFactory;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.core.annotation.Order;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;

import java.security.SecureRandom;
import java.time.Instant;

import static org.springframework.r2dbc.core.Parameter.fromOrEmpty;

/**
 * The MANUAL payment provider (ADR 0036): the one that works without any external service, and the
 * active provider as long as Stripe is not configured.
 *
 * <ul>
 *   <li><b>Declared SEPA direct debit.</b> {@link #createSetup} draws a unique mandate reference
 *       (RUM) and records it as {@code pending} in {@code s_billing.sepa_mandate}; {@link #register}
 *       signs it: account holder, IBAN checked (ISO 13616 key, modulo 97) then SEALED by the tenant's
 *       vault (ADR 0015) — only the masked IBAN goes into the payment method —, timestamp,
 *       {@code X-Real-IP} and browser of the signer. The direct debit is presented by the operator to their
 *       bank: the transaction waits ({@code pending}) for the platform administrator to settle it
 *       ({@code PATCH /transactions/{id}}).</li>
 *   <li><b>Bank transfer.</b> An {@code in_person} payment method: the transaction waits for the transfer,
 *       which carries the invoice number as reference; the invoice PDF prints that number and the
 *       operator's account details.</li>
 *   <li>Card and PayPal require Stripe: 400 {@code PAYMENT_PROVIDER_UNSUPPORTED}.</li>
 * </ul>
 */
@Slf4j
@Service
@Order(2)
public class ManualPaymentProviderAdapterImpl implements PaymentProviderAdapter, graal.systems.billing.adapter.SepaMandateRepositoryAdapter {

    static final String MANDATE_PREFIX = "GRAAL-";
    private static final char[] ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789".toCharArray();

    private final DatabaseClient databaseClient;
    private final TenantSecretStore secrets;
    private final BillingProperties properties;
    private final InstantFactory instantFactory;
    private final SecureRandom random = new SecureRandom();

    public ManualPaymentProviderAdapterImpl(DatabaseClient databaseClient, TenantSecretStore secrets,
                                            BillingProperties properties, InstantFactory instantFactory) {
        this.databaseClient = databaseClient;
        this.secrets = secrets;
        this.properties = properties;
        this.instantFactory = instantFactory;
    }

    @Override
    public String name() {
        return MANUAL;
    }

    @Override
    public Mono<PaymentProviderConfiguration> configuration(Tenant tenant) {
        PaymentProviderConfiguration configuration = new PaymentProviderConfiguration();
        configuration.setProvider(MANUAL);
        BankTransferCoordinates bank = this.properties.toBankTransfer();
        configuration.setBankTransfer(bank.isEmpty() ? null : bank);
        configuration.setSepaCreditorIdentifier(StringUtils.trimToNull(this.properties.getSepaCreditorIdentifier()));
        configuration.setSepaCreditorName(this.properties.creditorName());
        return Mono.just(configuration);
    }

    @Override
    public Mono<PaymentSetup> createSetup(Tenant tenant, Subscription subscription) {
        String reference = newMandateReference();
        Instant now = this.instantFactory.now();
        return this.databaseClient.sql("""
                        insert into s_billing.sepa_mandate (reference, tenant_id, status, created, updated)
                        values (:reference, :tenant_id, 'pending', :now, :now)
                        """)
                .bind("reference", reference)
                .bind("tenant_id", tenant.getId())
                .bind("now", now)
                .fetch().rowsUpdated()
                .map(n -> {
                    PaymentSetup setup = new PaymentSetup();
                    setup.setProvider(MANUAL);
                    setup.setMandateReference(reference);
                    setup.setSepaCreditorIdentifier(StringUtils.trimToNull(this.properties.getSepaCreditorIdentifier()));
                    setup.setSepaCreditorName(this.properties.creditorName());
                    return setup;
                });
    }

    /** The vault key under which the IBAN of a mandate is sealed. */
    public static String ibanKey(String reference) {
        return "sepa-mandate:" + reference + ":iban";
    }

    String newMandateReference() {
        StringBuilder reference = new StringBuilder(MANDATE_PREFIX);
        for (int i = 0; i < 16; i++) {
            reference.append(ALPHABET[this.random.nextInt(ALPHABET.length)]);
        }
        return reference.toString();
    }

    @Override
    public Mono<PaymentMethod> register(Tenant tenant, PaymentMethod paymentMethod, MandateEvidence evidence) {
        return switch (paymentMethod.getDetails()) {
            case SepaDetails sepa -> signMandate(tenant, paymentMethod, sepa, evidence == null ? MandateEvidence.none() : evidence);
            case InPersonDetails ignored -> Mono.just(paymentMethod);
            case TrialDetails ignored -> Mono.just(paymentMethod);
            case CreditCardDetails ignored -> Mono.error(StandardErrorCodes.PAYMENT_PROVIDER_UNSUPPORTED.wrapAsException("credit_card", MANUAL));
            case PaypalDetails ignored -> Mono.error(StandardErrorCodes.PAYMENT_PROVIDER_UNSUPPORTED.wrapAsException("paypal", MANUAL));
            case null, default -> Mono.error(StandardErrorCodes.INVALID_PAYMENT_METHOD.wrapAsException("unknown"));
        };
    }

    private Mono<PaymentMethod> signMandate(Tenant tenant, PaymentMethod paymentMethod, SepaDetails sepa, MandateEvidence evidence) {
        String reference = StringUtils.trimToNull(paymentMethod.getRemotePaymentMethodId());
        if (reference == null) {
            return Mono.error(StandardErrorCodes.MISSING_PARAMETER.wrapAsException("remote_payment_method_id"));
        }
        String holder = StringUtils.trimToNull(sepa.getHolderName());
        if (holder == null) {
            return Mono.error(StandardErrorCodes.MISSING_PARAMETER.wrapAsException("details.holder_name"));
        }
        String iban = normalizeIban(sepa.getIban());
        if (!isValidIban(iban)) {
            return Mono.error(StandardErrorCodes.MANDATE_INVALID.wrapAsException(reference, "IBAN is not valid"));
        }
        Instant now = this.instantFactory.now();
        String sealed = this.secrets.seal(tenant, ibanKey(reference), iban);
        return this.databaseClient.sql("""
                        update s_billing.sepa_mandate set
                            status = 'active',
                            payment_method_id = :payment_method_id,
                            holder_name = :holder_name,
                            iban = :iban,
                            iban_last4 = :iban_last4,
                            signed_at = :now,
                            signed_ip = :signed_ip,
                            signed_user_agent = :signed_user_agent,
                            updated = :now
                        where reference = :reference and tenant_id = :tenant_id and status = 'pending'
                        """)
                .bind("payment_method_id", paymentMethod.getId())
                .bind("holder_name", holder)
                .bind("iban", sealed)
                .bind("iban_last4", iban.substring(iban.length() - 4))
                .bind("now", now)
                .bind("signed_ip", fromOrEmpty(StringUtils.abbreviate(evidence.ip(), 64), String.class))
                .bind("signed_user_agent", fromOrEmpty(StringUtils.abbreviate(evidence.userAgent(), 512), String.class))
                .bind("reference", reference)
                .bind("tenant_id", tenant.getId())
                .fetch().rowsUpdated()
                .flatMap(rows -> {
                    // A reference that is unknown, already signed, or drawn by ANOTHER tenant: the same refusal.
                    if (rows == 0) {
                        return Mono.error(StandardErrorCodes.MANDATE_INVALID.wrapAsException(reference,
                                "unknown or already signed mandate reference"));
                    }
                    sepa.setIban(maskIban(iban));
                    sepa.setCountry(iban.substring(0, 2));
                    sepa.setHolderName(holder);
                    sepa.setMandateReference(reference);
                    sepa.setMandateSignedAt(now);
                    paymentMethod.setProvider(MANUAL);
                    paymentMethod.setStatus(Constants.SUCCEEDED);
                    return Mono.just(paymentMethod);
                });
    }

    @Override
    public Mono<Void> detach(Tenant tenant, PaymentMethod paymentMethod) {
        if (!(paymentMethod.getDetails() instanceof SepaDetails) || StringUtils.isBlank(paymentMethod.getRemotePaymentMethodId())) {
            return Mono.empty();
        }
        // The mandate is REVOKED, never erased: it is the document that proves past direct debits.
        Instant now = this.instantFactory.now();
        return this.databaseClient.sql("""
                        update s_billing.sepa_mandate set status = 'revoked', revoked_at = :now, updated = :now
                        where reference = :reference and tenant_id = :tenant_id and status = 'active'
                        """)
                .bind("now", now)
                .bind("reference", paymentMethod.getRemotePaymentMethodId())
                .bind("tenant_id", tenant.getId())
                .fetch().rowsUpdated()
                .doOnNext(rows -> log.info("SEPA mandate {} revoked for tenant {} ({} row)", paymentMethod.getRemotePaymentMethodId(), tenant.getId(), rows))
                .then();
    }

    @Override
    public Mono<Transaction> charge(Tenant tenant, Transaction transaction, Invoice invoice, PaymentMethod paymentMethod) {
        transaction.setProvider(MANUAL);
        transaction.setUpdated(this.instantFactory.now());
        if (paymentMethod.getDetails() instanceof SepaDetails) {
            // The direct debit is presented by the operator, under the mandate, with the invoice number.
            transaction.setStatus(Constants.PENDING);
            transaction.setPaymentReference(invoice.getId());
            transaction.setInfos("SEPA direct debit of invoice " + invoice.getId() + " under mandate "
                    + paymentMethod.getRemotePaymentMethodId() + ", to be presented by the operator");
            return Mono.just(transaction);
        }
        if (paymentMethod.getDetails() instanceof InPersonDetails) {
            transaction.setStatus(Constants.PENDING);
            transaction.setPaymentReference(invoice.getId());
            transaction.setInfos("Bank transfer expected, reference " + invoice.getId());
            return Mono.just(transaction);
        }
        return Mono.error(StandardErrorCodes.PAYMENT_PROVIDER_UNSUPPORTED.wrapAsException(paymentMethod.getId(), MANUAL));
    }

    @Override
    public Mono<PaymentEvent> parseEvent(String payload, String signature) {
        return Mono.error(new FeatureDisabledException("billing.stripe"));
    }

    // ── Mandates, for the direct debit file (ADR 0038) ─────────────────────────────────────────

    @Override
    public Mono<graal.systems.billing.SepaMandate> findActiveMandate(Tenant tenant, String reference) {
        return this.databaseClient.sql("""
                        select reference, holder_name, iban, signed_at, first_collection_at from s_billing.sepa_mandate
                        where reference = :reference and tenant_id = :tenant_id and status = 'active'
                        """)
                .bind("reference", reference)
                .bind("tenant_id", tenant.getId())
                .map((row, meta) -> new graal.systems.billing.SepaMandate(
                        row.get("reference", String.class),
                        row.get("holder_name", String.class),
                        this.secrets.open(tenant, ibanKey(reference), row.get("iban", String.class)),
                        row.get("signed_at", Instant.class),
                        row.get("first_collection_at", Instant.class)))
                .one();
    }

    @Override
    public Mono<Void> markCollected(Tenant tenant, String reference, Instant when) {
        return this.databaseClient.sql("""
                        update s_billing.sepa_mandate set first_collection_at = coalesce(first_collection_at, :when),
                            last_collection_at = :when, updated = :when
                        where reference = :reference and tenant_id = :tenant_id
                        """)
                .bind("when", when)
                .bind("reference", reference)
                .bind("tenant_id", tenant.getId())
                .then();
    }

    // ── IBAN ────────────────────────────────────────────────────────────────────────────────────

    static String normalizeIban(String iban) {
        return graal.systems.core.Iban.normalize(iban);
    }

    /** ISO 13616 ({@link graal.systems.core.Iban#isValid}). */
    static boolean isValidIban(String iban) {
        return graal.systems.core.Iban.isValid(iban);
    }

    /** {@code FR76********************0189}: country, check digits, and only the last four. */
    static String maskIban(String iban) {
        return graal.systems.core.Iban.mask(iban);
    }
}
