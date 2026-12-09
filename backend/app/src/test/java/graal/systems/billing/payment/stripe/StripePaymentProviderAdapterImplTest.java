package graal.systems.billing.payment.stripe;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import graal.systems.billing.Constants;
import graal.systems.billing.Invoice;
import graal.systems.billing.MandateEvidence;
import graal.systems.billing.PaymentEvent;
import graal.systems.billing.PaymentSetup;
import graal.systems.billing.Subscription;
import graal.systems.billing.Transaction;
import graal.systems.core.Company;
import graal.systems.core.Contact;
import graal.systems.core.CreditCardDetails;
import graal.systems.core.InternalException;
import graal.systems.core.PaymentMethod;
import graal.systems.core.SepaDetails;
import graal.systems.core.Tenant;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import javax.money.Monetary;
import java.io.IOException;
import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * L'adaptateur Stripe (ADR 0036) contre un FAUX serveur de l'API Stripe (serveur HTTP du JDK, comme
 * le JWKS de {@code FullContext}) : les requêtes réellement émises (chemin, formulaire, en-têtes) sont
 * relevées, les réponses sont celles que documente Stripe pour la version d'API épinglée.
 */
class StripePaymentProviderAdapterImplTest {

    record Call(String method, String path, String query, Map<String, List<String>> form, Map<String, String> headers) {
    }

    private HttpServer server;
    private final List<Call> calls = new ArrayList<>();
    private final Map<String, Reply> replies = new ConcurrentHashMap<>();
    private final Instant now = Instant.parse("2026-10-10T12:00:00Z");
    private final Tenant tenant = new Tenant();
    private StripePaymentProviderAdapterImpl adapter;
    private StripeProperties properties;

    record Reply(int status, String body) {
    }

    @BeforeEach
    void start() throws IOException {
        this.server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        this.server.createContext("/", this::handle);
        this.server.start();
        this.properties = new StripeProperties();
        this.properties.setSecretKey("sk_test_faux");
        this.properties.setPublicKey("pk_test_faux");
        this.properties.setWebhookSecret("whsec_faux");
        this.properties.setApiBase("http://127.0.0.1:" + this.server.getAddress().getPort());
        this.adapter = new StripePaymentProviderAdapterImpl(new StripeApi(this.properties), this.properties, () -> this.now);
        this.tenant.setId("energie-demo");
        this.tenant.setName("Energie");
    }

    @AfterEach
    void stop() {
        this.server.stop(0);
    }

    private void handle(HttpExchange exchange) throws IOException {
        String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        Map<String, List<String>> form = new java.util.LinkedHashMap<>();
        if (!body.isEmpty()) {
            for (String pair : body.split("&")) {
                String[] kv = pair.split("=", 2);
                form.computeIfAbsent(URLDecoder.decode(kv[0], StandardCharsets.UTF_8), k -> new ArrayList<>())
                        .add(kv.length > 1 ? URLDecoder.decode(kv[1], StandardCharsets.UTF_8) : "");
            }
        }
        Map<String, String> headers = new java.util.HashMap<>();
        exchange.getRequestHeaders().forEach((k, v) -> headers.put(k.toLowerCase(), v.get(0)));
        String path = exchange.getRequestURI().getPath();
        String query = exchange.getRequestURI().getQuery();
        synchronized (this.calls) {
            this.calls.add(new Call(exchange.getRequestMethod(), path, query, form, headers));
        }
        Reply reply = this.replies.getOrDefault(exchange.getRequestMethod() + " " + path, new Reply(404,
                "{\"error\":{\"type\":\"invalid_request_error\",\"code\":\"resource_missing\",\"message\":\"No such object\"}}"));
        byte[] bytes = reply.body().getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(reply.status(), bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }

    private void reply(String key, int status, String body) {
        this.replies.put(key, new Reply(status, body));
    }

    private Call call(String method, String path) {
        synchronized (this.calls) {
            return this.calls.stream().filter(c -> c.method().equals(method) && c.path().equals(path)).findFirst()
                    .orElseThrow(() -> new AssertionError("aucun appel " + method + " " + path + " parmi " + this.calls));
        }
    }

    private void customerExists() {
        reply("GET /v1/customers/search", 200, "{\"object\":\"search_result\",\"data\":[{\"id\":\"cus_123\",\"object\":\"customer\"}]}");
    }

    @Test
    @DisplayName("SetupIntent : le client du locataire est créé depuis l'abonnement, puis le SetupIntent rend son client_secret")
    void setupCreatesTheCustomerThenTheSetupIntent() {
        reply("GET /v1/customers/search", 200, "{\"object\":\"search_result\",\"data\":[]}");
        reply("POST /v1/customers", 200, "{\"id\":\"cus_new\",\"object\":\"customer\"}");
        reply("POST /v1/setup_intents", 200, "{\"id\":\"seti_1\",\"client_secret\":\"seti_1_secret_abc\"}");
        Subscription subscription = new Subscription();
        Company company = new Company();
        company.setName("Énergie Démo SA");
        company.setCity("Lyon");
        company.setCountryCode("FR");
        subscription.setCompany(company);
        Contact contact = new Contact();
        contact.setEmail("claire@energie.test");
        subscription.setContact(contact);

        PaymentSetup setup = this.adapter.createSetup(this.tenant, subscription).block();

        assertThat(setup.getProvider()).isEqualTo("stripe");
        assertThat(setup.getClientSecret()).isEqualTo("seti_1_secret_abc");
        Call search = call("GET", "/v1/customers/search");
        assertThat(search.query()).contains("metadata['tenant_id']:'energie-demo'");
        assertThat(search.headers().get("authorization")).isEqualTo("Bearer sk_test_faux");
        assertThat(search.headers().get("stripe-version")).isEqualTo("2024-06-20");
        Call customer = call("POST", "/v1/customers");
        assertThat(customer.form()).containsEntry("metadata[tenant_id]", List.of("energie-demo"))
                .containsEntry("name", List.of("Énergie Démo SA"))
                .containsEntry("email", List.of("claire@energie.test"))
                .containsEntry("address[country]", List.of("FR"));
        assertThat(customer.headers().get("idempotency-key")).isEqualTo("graal-customer-energie-demo");
        Call intent = call("POST", "/v1/setup_intents");
        assertThat(intent.form()).containsEntry("customer", List.of("cus_new"))
                .containsEntry("payment_method_types[]", List.of("card", "sepa_debit"))
                .containsEntry("usage", List.of("off_session"));
    }

    @Test
    @DisplayName("un moyen de paiement du client du locataire : relu chez Stripe, quatre derniers chiffres seulement, statut succeeded")
    void aPaymentMethodOfTheTenantCustomerIsRegisteredMasked() {
        customerExists();
        reply("GET /v1/payment_methods/pm_card", 200, """
                {"id":"pm_card","object":"payment_method","type":"card","customer":"cus_123",
                 "card":{"brand":"visa","last4":"4242","exp_month":12,"exp_year":2030}}""");
        PaymentMethod pm = new PaymentMethod();
        pm.setRemotePaymentMethodId("pm_card");
        pm.setDetails(new CreditCardDetails());

        PaymentMethod registered = this.adapter.register(this.tenant, pm, MandateEvidence.none()).block();

        assertThat(registered.getProvider()).isEqualTo("stripe");
        assertThat(registered.getStatus()).isEqualTo(Constants.SUCCEEDED);
        CreditCardDetails card = (CreditCardDetails) registered.getDetails();
        assertThat(card.getNumber()).isEqualTo("**** **** **** 4242");
        assertThat(card.getExpirationMonth()).isEqualTo("12");
        assertThat(card.getExpirationYear()).isEqualTo("2030");
    }

    @Test
    @DisplayName("SEPA par Stripe : l'IBAN n'est jamais lu en entier, seuls pays et quatre derniers caractères")
    void aSepaPaymentMethodKeepsOnlyItsLastFour() {
        customerExists();
        reply("GET /v1/payment_methods/pm_sepa", 200, """
                {"id":"pm_sepa","type":"sepa_debit","customer":"cus_123","billing_details":{"name":"Claire Martin"},
                 "sepa_debit":{"country":"FR","last4":"0189","bank_code":"30006","branch_code":"00001"}}""");
        PaymentMethod pm = new PaymentMethod();
        pm.setRemotePaymentMethodId("pm_sepa");
        pm.setDetails(new SepaDetails());

        SepaDetails sepa = (SepaDetails) this.adapter.register(this.tenant, pm, MandateEvidence.none()).block().getDetails();

        assertThat(sepa.getIban()).startsWith("FR").endsWith("0189").doesNotContain("3000600001");
        assertThat(sepa.getHolderName()).isEqualTo("Claire Martin");
        assertThat(sepa.getBankCode()).isEqualTo("30006");
    }

    @Test
    @DisplayName("le moyen de paiement d'un AUTRE client Stripe est refusé (400), inconnu aussi")
    void aPaymentMethodOfAnotherCustomerIsRefused() {
        customerExists();
        reply("GET /v1/payment_methods/pm_autre", 200, "{\"id\":\"pm_autre\",\"customer\":\"cus_autre\",\"card\":{\"last4\":\"1111\"}}");
        PaymentMethod pm = new PaymentMethod();
        pm.setRemotePaymentMethodId("pm_autre");
        pm.setDetails(new CreditCardDetails());
        InternalException other = assertThrows(InternalException.class, () -> this.adapter.register(this.tenant, pm, MandateEvidence.none()).block());
        assertThat(other.getError().getCode()).isEqualTo("INVALID_PAYMENT_METHOD");

        pm.setRemotePaymentMethodId("pm_inconnu");
        InternalException unknown = assertThrows(InternalException.class, () -> this.adapter.register(this.tenant, pm, MandateEvidence.none()).block());
        assertThat(unknown.getError().getCode()).isEqualTo("INVALID_PAYMENT_METHOD");
    }

    private Transaction transaction() {
        Transaction transaction = new Transaction();
        transaction.setId("tx-1");
        transaction.setTotal(Monetary.getDefaultAmountFactory().setCurrency("EUR").setNumber(new BigDecimal("145.44"))
                .setContext(Constants.DEFAULT_MONETARY_CONTEXT).create());
        return transaction;
    }

    private PaymentMethod card() {
        PaymentMethod pm = new PaymentMethod();
        pm.setId("pm-graal-1");
        pm.setRemotePaymentMethodId("pm_card");
        pm.setDetails(new CreditCardDetails());
        return pm;
    }

    private Invoice invoice() {
        Invoice invoice = new Invoice();
        invoice.setId("GS42");
        return invoice;
    }

    @Test
    @DisplayName("un paiement par carte : PaymentIntent confirmé hors session, en centimes, idempotent sur la transaction → succeeded")
    void aCardPaymentSucceeds() {
        customerExists();
        reply("POST /v1/payment_intents", 200, "{\"id\":\"pi_1\",\"status\":\"succeeded\"}");

        Transaction charged = this.adapter.charge(this.tenant, transaction(), invoice(), card()).block();

        assertThat(charged.getStatus()).isEqualTo(Constants.SUCCEEDED);
        assertThat(charged.getRemoteTransactionId()).isEqualTo("pi_1");
        assertThat(charged.getProvider()).isEqualTo("stripe");
        Call intent = call("POST", "/v1/payment_intents");
        assertThat(intent.form()).containsEntry("amount", List.of("14544"))
                .containsEntry("currency", List.of("eur"))
                .containsEntry("customer", List.of("cus_123"))
                .containsEntry("payment_method", List.of("pm_card"))
                .containsEntry("confirm", List.of("true"))
                .containsEntry("off_session", List.of("true"))
                .containsEntry("metadata[tenant_id]", List.of("energie-demo"))
                .containsEntry("metadata[transaction_id]", List.of("tx-1"))
                .containsEntry("metadata[invoice_id]", List.of("GS42"));
        assertThat(intent.headers().get("idempotency-key")).isEqualTo("graal-transaction-tx-1");
    }

    @Test
    @DisplayName("un prélèvement SEPA en cours (processing) → commited ; une carte refusée (402) → failed, motif gardé, pas d'erreur")
    void processingAndDeclined() {
        customerExists();
        reply("POST /v1/payment_intents", 200, "{\"id\":\"pi_2\",\"status\":\"processing\"}");
        PaymentMethod sepa = card();
        sepa.setDetails(new SepaDetails());
        Transaction processing = this.adapter.charge(this.tenant, transaction(), invoice(), sepa).block();
        assertThat(processing.getStatus()).isEqualTo("commited");
        assertThat(call("POST", "/v1/payment_intents").form()).containsEntry("payment_method_types[]", List.of("sepa_debit"));

        reply("POST /v1/payment_intents", 402, "{\"error\":{\"type\":\"card_error\",\"code\":\"card_declined\",\"message\":\"Your card was declined.\"}}");
        Transaction declined = this.adapter.charge(this.tenant, transaction(), invoice(), card()).block();
        assertThat(declined.getStatus()).isEqualTo(Constants.FAILED);
        assertThat(declined.getInfos()).contains("card_declined").contains("declined");
    }

    @Test
    @DisplayName("détacher un moyen de paiement supprimé : POST /v1/payment_methods/{id}/detach")
    void detach() {
        reply("POST /v1/payment_methods/pm_card/detach", 200, "{\"id\":\"pm_card\",\"customer\":null}");
        this.adapter.detach(this.tenant, card()).block();
        assertThat(call("POST", "/v1/payment_methods/pm_card/detach")).isNotNull();
    }

    private String signed(String payload, long timestamp, String secret) {
        return "t=" + timestamp + ",v1=" + HexFormat.of().formatHex(StripePaymentProviderAdapterImpl.hmac(secret, timestamp + "." + payload));
    }

    @Test
    @DisplayName("webhook : signature valide → l'événement du PaymentIntent, locataire et identifiant lus dans ses métadonnées")
    void aSignedEventIsRead() {
        String payload = """
                {"id":"evt_1","type":"payment_intent.succeeded","data":{"object":{"id":"pi_1","object":"payment_intent",
                 "metadata":{"tenant_id":"energie-demo","transaction_id":"tx-1"}}}}""";
        PaymentEvent event = this.adapter.parseEvent(payload, signed(payload, this.now.getEpochSecond(), "whsec_faux")).block();
        assertThat(event.type()).isEqualTo(PaymentEvent.Type.PAYMENT_SUCCEEDED);
        assertThat(event.tenantId()).isEqualTo("energie-demo");
        assertThat(event.remoteTransactionId()).isEqualTo("pi_1");

        String failed = "{\"type\":\"payment_intent.payment_failed\",\"data\":{\"object\":{\"id\":\"pi_2\",\"metadata\":{\"tenant_id\":\"t\"},"
                + "\"last_payment_error\":{\"message\":\"insufficient funds\"}}}}";
        PaymentEvent failure = this.adapter.parseEvent(failed, signed(failed, this.now.getEpochSecond() - 10, "whsec_faux")).block();
        assertThat(failure.type()).isEqualTo(PaymentEvent.Type.PAYMENT_FAILED);
        assertThat(failure.detail()).isEqualTo("insufficient funds");

        String other = "{\"type\":\"customer.created\",\"data\":{\"object\":{\"id\":\"cus_1\"}}}";
        assertThat(this.adapter.parseEvent(other, signed(other, this.now.getEpochSecond(), "whsec_faux")).block().type())
                .isEqualTo(PaymentEvent.Type.IGNORED);
    }

    @Test
    @DisplayName("webhook : signature d'un autre secret, corps modifié, horodatage trop vieux, en-tête absent → refusés (400)")
    void forgedEventsAreRefused() {
        String payload = "{\"type\":\"payment_intent.succeeded\",\"data\":{\"object\":{\"id\":\"pi_1\",\"metadata\":{\"tenant_id\":\"t\"}}}}";
        long t = this.now.getEpochSecond();
        for (String signature : new String[]{
                signed(payload, t, "whsec_autre"),
                signed(payload.replace("pi_1", "pi_9"), t, "whsec_faux"),
                signed(payload, t - 301, "whsec_faux"),
                "v1=abc",
                ""}) {
            assertThrows(InternalException.class, () -> this.adapter.parseEvent(payload, signature).block(), signature);
        }
    }

    @Test
    @DisplayName("la configuration rend la clé publique, jamais la clé secrète")
    void configurationExposesOnlyThePublicKey() {
        var configuration = this.adapter.configuration(this.tenant).block();
        assertThat(configuration.getProvider()).isEqualTo("stripe");
        assertThat(configuration.getPublicKey()).isEqualTo("pk_test_faux");
        assertThat(configuration.toString()).doesNotContain("sk_test_faux").doesNotContain("whsec_faux");
    }
}
