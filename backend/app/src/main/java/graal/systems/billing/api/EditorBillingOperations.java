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
 * Les opérations de facturation de l'ÉDITEUR, coupées en {@code self-hosted} (ADR 0089, décision 3) : une installation
 * chez le client n'émet jamais de facture, ne présente ni ne règle de paiement, et ne parle pas à Stripe au nom de
 * l'éditeur. Elles répondent <strong>501 {@code feature_disabled}</strong> ({@value #FEATURE}), jamais 404 : le routeur
 * existe, la fonction est éteinte par le mode (règle 2 de {@code CLAUDE.md}).
 *
 * <p>Ce qui reste servi en {@code self-hosted}, c'est la refacturation INTERNE : les lectures ({@code /costs},
 * {@code /usages}, {@code /prices}, {@code POST /estimations}, {@code GET /invoices} — vide —, {@code GET /transactions},
 * {@code GET /paymentmethods}, {@code /subscriptions}) et les écritures de la grille de prix ({@code /prices},
 * {@code POST /catalog}) : l'administrateur de la plateforme du client y pose SES prix internes. {@code POST /usages}
 * aussi (le moteur d'usage est le même dans les deux modes).</p>
 *
 * <p>Le filtre s'applique APRÈS la correspondance d'une route du routeur de billing : une requête qui ne correspond à
 * aucune route garde sa réponse (repli du contrat), et la chaîne de sécurité passe avant (un anonyme reste en 401 sur une
 * route protégée). En {@code saas}, le filtre ne fait rien. Garde : {@code BillingSelfHostedContextTest} (chaque ligne
 * ci-dessous en 501, les lectures servies) et {@code EditorBillingOperationsTest} (chaque ligne est une opération du
 * contrat).</p>
 */
public final class EditorBillingOperations {

    /** Le nom de la fonction coupée, rendu dans {@code reason} du 501. */
    public static final String FEATURE = "billing.editor-invoicing";

    /** Une opération coupée : son {@code operationId} au contrat, sa méthode et son chemin (sous {@code /api/v1}). */
    public record Operation(String operationId, HttpMethod method, String path) {
    }

    /** La liste EXHAUSTIVE des opérations coupées en {@code self-hosted}. */
    public static final List<Operation> CUT = List.of(
            // Factures de l'éditeur : émission, modification, suppression, avoir.
            new Operation("createInvoice", HttpMethod.POST, "/invoices"),
            new Operation("updateInvoice", HttpMethod.PATCH, "/invoices/{invoiceId}"),
            new Operation("deleteInvoiceById", HttpMethod.DELETE, "/invoices/{invoiceId}"),
            new Operation("cancelInvoice", HttpMethod.POST, "/invoices/{invoiceId}/credit-notes"),
            // Paiement d'une facture et règlement à la main.
            new Operation("createTransaction", HttpMethod.POST, "/transactions"),
            new Operation("updateTransaction", HttpMethod.PATCH, "/transactions/{transactionId}"),
            // Prélèvements SEPA de l'éditeur (pain.008).
            new Operation("createSepaDirectDebits", HttpMethod.POST, "/sepa/direct-debits"),
            // Les moyens de paiement du locataire envers l'éditeur (mandat SEPA, carte, virement).
            new Operation("createPaymentMethod", HttpMethod.POST, "/paymentmethods"),
            new Operation("updatePaymentMethod", HttpMethod.PATCH, "/paymentmethods/{paymentMethodId}"),
            new Operation("deletePaymentMethodById", HttpMethod.DELETE, "/paymentmethods/{paymentMethodId}"),
            // Tout Stripe : configuration du fournisseur de paiement, mise en place d'un moyen, webhook.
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

    /** L'opération coupée que vise {@code method} {@code path}, ou vide. */
    public static Optional<Operation> find(HttpMethod method, PathContainer path) {
        return COMPILED.stream()
                .filter(c -> c.operation().method().equals(method) && c.pattern().matches(path))
                .map(Compiled::operation)
                .findFirst();
    }

    /** Le filtre du routeur de billing : 501 {@value #FEATURE} sur une opération coupée en {@code self-hosted}. */
    public static HandlerFilterFunction<ServerResponse, ServerResponse> filter(BillingMode mode) {
        return (request, next) -> {
            if (!mode.isSaas() && find(request.method(), request.requestPath().pathWithinApplication()).isPresent()) {
                return Mono.error(new FeatureDisabledException(FEATURE));
            }
            return next.handle(request);
        };
    }
}
