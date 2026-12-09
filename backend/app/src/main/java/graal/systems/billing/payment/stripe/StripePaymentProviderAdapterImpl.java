package graal.systems.billing.payment.stripe;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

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
import graal.systems.core.Company;
import graal.systems.core.Contact;
import graal.systems.core.CreditCardDetails;
import graal.systems.core.InPersonDetails;
import graal.systems.core.PaymentMethod;
import graal.systems.core.PaypalDetails;
import graal.systems.core.SepaDetails;
import graal.systems.core.Tenant;
import graal.systems.core.TrialDetails;
import graal.systems.core.date.InstantFactory;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.core.annotation.Order;
import org.springframework.util.MultiValueMap;
import reactor.core.publisher.Mono;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Map;

import static graal.systems.billing.payment.stripe.StripeApi.text;

/**
 * Le fournisseur Stripe (ADR 0036), monté seulement quand {@code GRAAL_STRIPE_SECRET_KEY} est posée.
 * Ce que le legacy faisait avec {@code stripe-java} (dépôt {@code team}, lecture seule :
 * {@code StripePaymentMethodRepositoryAdapterImpl}, {@code StripeRemoteTransactionRepositoryAdapterImpl},
 * {@code StripeWebhookHandler}), sur l'API REST :
 *
 * <ul>
 *   <li>un client Stripe par locataire, retrouvé par la métadonnée {@code tenant_id} et créé au premier
 *       SetupIntent depuis la société et le contact de l'abonnement ;</li>
 *   <li>un moyen de paiement est confirmé par Stripe.js (carte, SEPA) — graal-api ne voit JAMAIS un
 *       numéro de carte ni un IBAN complet — puis enregistré par son identifiant {@code pm_…}, relu chez
 *       Stripe : il doit appartenir au client du locataire (sinon 400), seuls ses quatre derniers
 *       caractères sont gardés ;</li>
 *   <li>un paiement est un PaymentIntent confirmé hors session, clé d'idempotence = la transaction ;
 *       {@code succeeded} tout de suite pour une carte, {@code processing} pour un prélèvement SEPA,
 *       que le webhook {@code payment_intent.succeeded} solde ;</li>
 *   <li>le webhook est signé ({@code Stripe-Signature}, HMAC-SHA256 de {@code t.payload}, tolérance
 *       de 300 s, comparaison à temps constant).</li>
 * </ul>
 */
@Slf4j
@Order(1)
public class StripePaymentProviderAdapterImpl implements PaymentProviderAdapter {

    static final String TENANT_ID = "tenant_id";
    static final String TRANSACTION_ID = "transaction_id";
    static final String INVOICE_ID = "invoice_id";
    static final String PAYMENT_METHOD_ID = "payment_method_id";

    private static final ObjectMapper JSON = JsonMapper.builder().build();

    private final StripeApi api;
    private final StripeProperties properties;
    private final InstantFactory instantFactory;

    public StripePaymentProviderAdapterImpl(StripeApi api, StripeProperties properties, InstantFactory instantFactory) {
        this.api = api;
        this.properties = properties;
        this.instantFactory = instantFactory;
    }

    @Override
    public String name() {
        return STRIPE;
    }

    @Override
    public Mono<PaymentProviderConfiguration> configuration(Tenant tenant) {
        PaymentProviderConfiguration configuration = new PaymentProviderConfiguration();
        configuration.setProvider(STRIPE);
        configuration.setPublicKey(StringUtils.trimToNull(this.properties.getPublicKey()));
        return Mono.just(configuration);
    }

    // ── Client ────────────────────────────────────────────────────────────────────────────────────

    /** Le client Stripe du locataire, ou vide. */
    Mono<String> findCustomer(Tenant tenant) {
        return this.api.get("/v1/customers/search", Map.of(
                        "query", "metadata['" + TENANT_ID + "']:'" + tenant.getId().replace("'", "") + "'",
                        "limit", "1"))
                .flatMap(json -> {
                    JsonNode data = json.path("data");
                    if (data.isArray() && !data.isEmpty()) {
                        return Mono.justOrEmpty(text(data.get(0), "id"));
                    }
                    return Mono.empty();
                });
    }

    Mono<String> findOrCreateCustomer(Tenant tenant, Subscription subscription) {
        return findCustomer(tenant).switchIfEmpty(Mono.defer(() -> {
            MultiValueMap<String, String> form = StripeApi.form();
            form.add("metadata[" + TENANT_ID + "]", tenant.getId());
            Company company = subscription == null ? null : subscription.getCompany();
            Contact contact = subscription == null ? null : subscription.getContact();
            String name = company != null && StringUtils.isNotBlank(company.getName()) ? company.getName()
                    : contact != null ? StringUtils.trimToEmpty(StringUtils.trimToEmpty(contact.getFirstName()) + " " + StringUtils.trimToEmpty(contact.getLastName()))
                    : tenant.getName();
            addIfPresent(form, "name", StringUtils.trimToNull(name));
            if (contact != null) {
                addIfPresent(form, "email", contact.getEmail());
                addIfPresent(form, "phone", contact.getPhone());
            }
            if (company != null) {
                addIfPresent(form, "address[line1]", company.getAddress());
                addIfPresent(form, "address[city]", company.getCity());
                addIfPresent(form, "address[postal_code]", company.getPostalCode());
                addIfPresent(form, "address[country]", StringUtils.defaultIfBlank(company.getCountryCode(), company.getCountry()));
            }
            return this.api.post("/v1/customers", form, "graal-customer-" + tenant.getId())
                    .map(json -> text(json, "id"))
                    .doOnNext(id -> log.info("Stripe customer {} created for tenant {}", id, tenant.getId()));
        }));
    }

    private static void addIfPresent(MultiValueMap<String, String> form, String key, String value) {
        if (StringUtils.isNotBlank(value)) {
            form.add(key, value.trim());
        }
    }

    @Override
    public Mono<PaymentSetup> createSetup(Tenant tenant, Subscription subscription) {
        return findOrCreateCustomer(tenant, subscription)
                .flatMap(customer -> {
                    MultiValueMap<String, String> form = StripeApi.form();
                    form.add("customer", customer);
                    form.add("usage", "off_session");
                    form.add("payment_method_types[]", "card");
                    form.add("payment_method_types[]", "sepa_debit");
                    form.add("metadata[" + TENANT_ID + "]", tenant.getId());
                    return this.api.post("/v1/setup_intents", form, null);
                })
                .map(json -> {
                    PaymentSetup setup = new PaymentSetup();
                    setup.setProvider(STRIPE);
                    setup.setClientSecret(text(json, "client_secret"));
                    return setup;
                })
                .onErrorMap(StripeApi.StripeException.class, StripePaymentProviderAdapterImpl::refused);
    }

    // ── Moyens de paiement ──────────────────────────────────────────────────────────────────────

    @Override
    public Mono<PaymentMethod> register(Tenant tenant, PaymentMethod paymentMethod, MandateEvidence evidence) {
        if (paymentMethod.getDetails() instanceof TrialDetails || paymentMethod.getDetails() instanceof InPersonDetails) {
            return Mono.just(paymentMethod);
        }
        String remoteId = StringUtils.trimToNull(paymentMethod.getRemotePaymentMethodId());
        if (remoteId == null) {
            return Mono.error(StandardErrorCodes.MISSING_PARAMETER.wrapAsException("remote_payment_method_id"));
        }
        return Mono.zip(
                        this.api.get("/v1/payment_methods/" + encode(remoteId), Map.of()),
                        findCustomer(tenant).defaultIfEmpty(""))
                .flatMap(zip -> {
                    JsonNode remote = zip.getT1();
                    String customer = zip.getT2();
                    // Le moyen de paiement doit être celui du client DE CE locataire : sinon un locataire
                    // enregistrerait (et débiterait) le moyen de paiement d'un autre.
                    if (customer.isEmpty() || !customer.equals(text(remote, "customer"))) {
                        return Mono.error(StandardErrorCodes.INVALID_PAYMENT_METHOD.wrapAsException(remoteId));
                    }
                    fill(paymentMethod, remote);
                    paymentMethod.setProvider(STRIPE);
                    paymentMethod.setStatus(Constants.SUCCEEDED);
                    return Mono.just(paymentMethod);
                })
                .onErrorMap(StripeApi.StripeException.class, e -> e.status() == 404
                        ? StandardErrorCodes.INVALID_PAYMENT_METHOD.wrapAsException(remoteId)
                        : refused(e));
    }

    /** Les détails tels que Stripe les décrit — les quatre derniers caractères seulement. */
    static void fill(PaymentMethod paymentMethod, JsonNode remote) {
        JsonNode card = remote.get("card");
        JsonNode sepa = remote.get("sepa_debit");
        JsonNode paypal = remote.get("paypal");
        if (card != null && !card.isNull()) {
            CreditCardDetails details = paymentMethod.getDetails() instanceof CreditCardDetails c ? c : new CreditCardDetails();
            details.setNumber("**** **** **** " + text(card, "last4"));
            details.setExpirationMonth(text(card, "exp_month"));
            details.setExpirationYear(text(card, "exp_year"));
            paymentMethod.setDetails(details);
        } else if (sepa != null && !sepa.isNull()) {
            SepaDetails details = paymentMethod.getDetails() instanceof SepaDetails s ? s : new SepaDetails();
            String country = StringUtils.defaultString(text(sepa, "country"));
            details.setIban(country + "**" + "*".repeat(16) + StringUtils.defaultString(text(sepa, "last4")));
            details.setCountry(text(sepa, "country"));
            details.setBankCode(text(sepa, "bank_code"));
            details.setBranchCode(text(sepa, "branch_code"));
            JsonNode billing = remote.path("billing_details");
            if (details.getHolderName() == null) {
                details.setHolderName(text(billing, "name"));
            }
            paymentMethod.setDetails(details);
        } else if (paypal != null && !paypal.isNull()) {
            PaypalDetails details = paymentMethod.getDetails() instanceof PaypalDetails p ? p : new PaypalDetails();
            details.setPayerEmail(text(paypal, "payer_email"));
            details.setPayerId(text(paypal, "payer_id"));
            paymentMethod.setDetails(details);
        } else {
            throw StandardErrorCodes.INVALID_PAYMENT_METHOD.wrapAsException(text(remote, "type"));
        }
    }

    @Override
    public Mono<Void> detach(Tenant tenant, PaymentMethod paymentMethod) {
        String remoteId = StringUtils.trimToNull(paymentMethod.getRemotePaymentMethodId());
        if (remoteId == null) {
            return Mono.empty();
        }
        return this.api.post("/v1/payment_methods/" + encode(remoteId) + "/detach", StripeApi.form(), null).then();
    }

    // ── Paiements ───────────────────────────────────────────────────────────────────────────────

    @Override
    public Mono<Transaction> charge(Tenant tenant, Transaction transaction, Invoice invoice, PaymentMethod paymentMethod) {
        transaction.setProvider(STRIPE);
        long minor = transaction.getTotal().getNumber().numberValueExact(BigDecimal.class)
                .movePointRight(transaction.getTotal().getCurrency().getDefaultFractionDigits())
                .setScale(0, java.math.RoundingMode.HALF_UP).longValueExact();
        String type = paymentMethod.getDetails() instanceof SepaDetails ? "sepa_debit" : "card";
        return findCustomer(tenant)
                .switchIfEmpty(Mono.error(StandardErrorCodes.CUSTOMER_NOT_FOUND.wrapAsException(tenant.getId())))
                .flatMap(customer -> {
                    MultiValueMap<String, String> form = StripeApi.form();
                    form.add("amount", Long.toString(minor));
                    form.add("currency", transaction.getTotal().getCurrency().getCurrencyCode().toLowerCase(Locale.ROOT));
                    form.add("customer", customer);
                    form.add("payment_method", paymentMethod.getRemotePaymentMethodId());
                    form.add("payment_method_types[]", type);
                    form.add("confirm", "true");
                    form.add("off_session", "true");
                    form.add("description", "Invoice " + invoice.getId());
                    form.add("metadata[" + TENANT_ID + "]", tenant.getId());
                    form.add("metadata[" + TRANSACTION_ID + "]", transaction.getId());
                    form.add("metadata[" + INVOICE_ID + "]", invoice.getId());
                    form.add("metadata[" + PAYMENT_METHOD_ID + "]", paymentMethod.getId());
                    return this.api.post("/v1/payment_intents", form, "graal-transaction-" + transaction.getId());
                })
                .map(json -> {
                    transaction.setRemoteTransactionId(text(json, "id"));
                    transaction.setStatus(status(text(json, "status")));
                    transaction.setUpdated(this.instantFactory.now());
                    return transaction;
                })
                .onErrorResume(StripeApi.StripeException.class, e -> {
                    // Un refus de la banque (402 card_declined…) est un paiement ÉCHOUÉ, pas une panne.
                    log.warn("Stripe payment of transaction {} refused: {} {}", transaction.getId(), e.status(), e.code());
                    transaction.setStatus(Constants.FAILED);
                    transaction.setInfos(StringUtils.abbreviate((e.code() == null ? "" : e.code() + ": ") + e.getMessage(), 1000));
                    transaction.setUpdated(this.instantFactory.now());
                    return Mono.just(transaction);
                });
    }

    /** Le statut graal d'un PaymentIntent. */
    static String status(String paymentIntentStatus) {
        if ("succeeded".equals(paymentIntentStatus)) {
            return Constants.SUCCEEDED;
        }
        if ("processing".equals(paymentIntentStatus) || "requires_capture".equals(paymentIntentStatus)) {
            return "commited";
        }
        return Constants.FAILED;
    }

    // ── Webhook ─────────────────────────────────────────────────────────────────────────────────

    @Override
    public Mono<PaymentEvent> parseEvent(String payload, String signature) {
        // Mono.defer, pas fromCallable : un HMAC et une lecture JSON ne bloquent rien.
        return Mono.defer(() -> {
            verifySignature(payload, signature, this.properties.getWebhookSecret(), this.instantFactory.now(),
                    this.properties.getWebhookTolerance());
            JsonNode event = JSON.readTree(payload);
            String type = text(event, "type");
            JsonNode object = event.path("data").path("object");
            String tenantId = text(object.path("metadata"), TENANT_ID);
            String id = text(object, "id");
            if ("payment_intent.succeeded".equals(type)) {
                return Mono.just(new PaymentEvent(PaymentEvent.Type.PAYMENT_SUCCEEDED, tenantId, id, null));
            }
            if ("payment_intent.payment_failed".equals(type)) {
                return Mono.just(new PaymentEvent(PaymentEvent.Type.PAYMENT_FAILED, tenantId, id,
                        text(object.path("last_payment_error"), "message")));
            }
            return Mono.just(PaymentEvent.ignored());
        });
    }

    /**
     * La vérification documentée par Stripe : {@code Stripe-Signature: t=<horodatage>,v1=<signature>…},
     * signature = HMAC-SHA256 du secret sur {@code <t>.<corps brut>}, en hexadécimal ; une au moins des
     * {@code v1} doit correspondre, et l'horodatage être à moins de {@code tolerance} secondes.
     */
    static void verifySignature(String payload, String header, String secret, Instant now, long tolerance) {
        if (StringUtils.isBlank(secret)) {
            throw StandardErrorCodes.INVALID_PAYMENT_METHOD.wrapAsException("webhook signing secret not configured");
        }
        if (StringUtils.isBlank(header)) {
            throw StandardErrorCodes.MISSING_PARAMETER.wrapAsException("Stripe-Signature");
        }
        Long timestamp = null;
        java.util.List<String> signatures = new java.util.ArrayList<>();
        for (String part : header.split(",")) {
            String[] kv = part.trim().split("=", 2);
            if (kv.length != 2) {
                continue;
            }
            if ("t".equals(kv[0])) {
                try {
                    timestamp = Long.parseLong(kv[1]);
                } catch (NumberFormatException e) {
                    timestamp = null;
                }
            } else if ("v1".equals(kv[0])) {
                signatures.add(kv[1]);
            }
        }
        if (timestamp == null || signatures.isEmpty()) {
            throw StandardErrorCodes.INVALID_PAYMENT_METHOD.wrapAsException("malformed Stripe-Signature");
        }
        if (Math.abs(now.getEpochSecond() - timestamp) > tolerance) {
            throw StandardErrorCodes.INVALID_PAYMENT_METHOD.wrapAsException("Stripe-Signature timestamp outside tolerance");
        }
        byte[] expected = HexFormat.of().formatHex(hmac(secret, timestamp + "." + payload)).getBytes(StandardCharsets.US_ASCII);
        for (String candidate : signatures) {
            if (MessageDigest.isEqual(expected, candidate.getBytes(StandardCharsets.US_ASCII))) {
                return;
            }
        }
        throw StandardErrorCodes.INVALID_PAYMENT_METHOD.wrapAsException("invalid Stripe-Signature");
    }

    static byte[] hmac(String secret, String content) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return mac.doFinal(content.getBytes(StandardCharsets.UTF_8));
        } catch (java.security.GeneralSecurityException e) {
            throw new IllegalStateException("HmacSHA256 unavailable", e);
        }
    }

    private static String encode(String id) {
        return java.net.URLEncoder.encode(id, StandardCharsets.UTF_8);
    }

    private static RuntimeException refused(StripeApi.StripeException e) {
        return StandardErrorCodes.INVALID_PAYMENT_METHOD.wrapAsException("stripe: " + e.getMessage());
    }
}
