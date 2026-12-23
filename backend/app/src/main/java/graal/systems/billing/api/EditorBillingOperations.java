package graal.systems.billing.api;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.billing.BillingMode;
import graal.systems.core.FeatureDisabledException;
import org.springframework.http.HttpMethod;
import org.springframework.http.server.PathContainer;
import org.springframework.web.reactive.function.server.HandlerFilterFunction;
import org.springframework.web.reactive.function.server.ServerResponse;
import org.springframework.web.util.pattern.PathPattern;
import org.springframework.web.util.pattern.PathPatternParser;
import reactor.core.publisher.Mono;

import java.util.List;
import java.util.Optional;

/**
 * The VENDOR's billing operations, turned off in {@code self-hosted} (ADR 0089, decision 3): an installation
 * at a customer's site never issues an invoice, never presents or settles a payment, and does not talk to Stripe
 * on
 * behalf of the vendor. They answer <strong>501 {@code feature_disabled}</strong> ({@value #FEATURE}), never
 * 404: the
 * router exists, the feature is switched off by the mode (rule 2 of {@code CLAUDE.md}).
 *
 * <p>What is still served in {@code self-hosted} is INTERNAL chargeback: the reads ({@code /costs},
 * {@code /usages}, {@code /prices}, {@code POST /estimations}, {@code GET /invoices} — empty —, {@code GET
 * /transactions},
 * {@code GET /paymentmethods}, {@code /subscriptions}) and the writes to the price grid ({@code /prices},
 * {@code POST /catalog}): the customer's platform administrator sets THEIR internal prices there. {@code POST
 * /usages}
 * too (the usage engine is the same in both modes).</p>
 *
 * <p>The filter applies AFTER a route of the billing router has matched: a request that matches
 * no route keeps its response (contract fallback), and the security chain runs first (an anonymous caller still
 * gets
 * 401 on a protected route). In {@code saas}, the filter does nothing. Guard: {@code
 * BillingSelfHostedContextTest}
 * (each line below answers 501, the reads are served) and {@code EditorBillingOperationsTest} (each line is an
 * operation
 * of the contract).</p>
 */
public final class EditorBillingOperations {

    /** The name of the turned-off feature, returned in the {@code reason} of the 501. */
    public static final String FEATURE = "billing.editor-invoicing";

    /** A turned-off operation: its {@code operationId} in the contract, its method and path (under {@code /api/v1}). */
    public record Operation(String operationId, HttpMethod method, String path) {
    }

    /** The EXHAUSTIVE list of the operations turned off in {@code self-hosted}. */
    public static final List<Operation> CUT = List.of(
            // Vendor invoices: issue, update, deletion, credit note.
            new Operation("createInvoice", HttpMethod.POST, "/invoices"),
            new Operation("updateInvoice", HttpMethod.PATCH, "/invoices/{invoiceId}"),
            new Operation("deleteInvoiceById", HttpMethod.DELETE, "/invoices/{invoiceId}"),
            new Operation("cancelInvoice", HttpMethod.POST, "/invoices/{invoiceId}/credit-notes"),
            // Payment of an invoice and manual settlement.
            new Operation("createTransaction", HttpMethod.POST, "/transactions"),
            new Operation("updateTransaction", HttpMethod.PATCH, "/transactions/{transactionId}"),
            // Vendor SEPA direct debits (pain.008).
            new Operation("createSepaDirectDebits", HttpMethod.POST, "/sepa/direct-debits"),
            // The tenant's payment methods towards the vendor (SEPA mandate, card, bank transfer).
            new Operation("createPaymentMethod", HttpMethod.POST, "/paymentmethods"),
            new Operation("updatePaymentMethod", HttpMethod.PATCH, "/paymentmethods/{paymentMethodId}"),
            new Operation("deletePaymentMethodById", HttpMethod.DELETE, "/paymentmethods/{paymentMethodId}"),
            // All of Stripe: payment provider configuration, setting up a method, webhook.
            new Operation("stripePublicKey", HttpMethod.GET, "/stripe/public-key"),
            new Operation("stripeCreateSetupIntent", HttpMethod.POST, "/stripe/create-setup-intent"),
            new Operation("stripeWebhook", HttpMethod.POST, "/stripe/webhook"));

    private record Compiled(Operation operation, PathPattern pattern) {
    }

    private static final List<Compiled> COMPILED = CUT.stream()
            .map(o -> new Compiled(o, PathPatternParser.defaultInstance.parse(Constants.V1 + o.path())))
            .toList();

    private EditorBillingOperations() {
    }

    /** The turned-off operation targeted by {@code method} {@code path}, or empty. */
    public static Optional<Operation> find(HttpMethod method, PathContainer path) {
        return COMPILED.stream()
                .filter(c -> c.operation().method().equals(method) && c.pattern().matches(path))
                .map(Compiled::operation)
                .findFirst();
    }

    /** The billing router filter: 501 {@value #FEATURE} on an operation turned off in {@code self-hosted}. */
    public static HandlerFilterFunction<ServerResponse, ServerResponse> filter(BillingMode mode) {
        return (request, next) -> {
            if (!mode.isSaas() && find(request.method(), request.requestPath().pathWithinApplication()).isPresent()) {
                return Mono.error(new FeatureDisabledException(FEATURE));
            }
            return next.handle(request);
        };
    }
}
