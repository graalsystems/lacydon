package graal.systems.billing.api;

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

import tools.jackson.databind.json.JsonMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.http.codec.CodecCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.boot.context.TypeExcludeFilter;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.context.annotation.FilterType;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.codec.HttpMessageReader;
import org.springframework.http.codec.ServerCodecConfigurer;
import org.springframework.http.codec.json.JacksonJsonDecoder;
import org.springframework.http.codec.json.JacksonJsonEncoder;
import org.springframework.http.codec.multipart.DefaultPartHttpMessageReader;
import org.springframework.http.codec.multipart.MultipartHttpMessageReader;
import org.springframework.http.codec.multipart.Part;
import org.springframework.web.reactive.config.EnableWebFlux;
import org.springframework.web.reactive.config.WebFluxConfigurer;
import org.springframework.web.reactive.function.server.RequestPredicates;
import org.springframework.web.reactive.function.server.RouterFunction;
import org.springframework.web.reactive.function.server.RouterFunctions;
import org.springframework.web.reactive.result.method.annotation.ArgumentResolverConfigurer;
import org.springframework.web.server.adapter.ForwardedHeaderTransformer;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;

@EnableWebFlux
@Configuration
@ComponentScan(basePackageClasses = RestApiConfig.class,
        excludeFilters = @ComponentScan.Filter(type = FilterType.CUSTOM, classes = TypeExcludeFilter.class))
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class RestApiConfig implements WebFluxConfigurer {

    /**
     * S1 : {@code JacksonJsonEncoder}/{@code Decoder} de Spring 7 prennent un {@code JsonMapper}
     * (Jackson 3) et non plus un {@code ObjectMapper} (Jackson 2). Le bean auto-configuré par
     * Boot 4 est bien un {@code JsonMapper}.
     */
    private final JsonMapper jsonMapper;

    @Override
    public void configureHttpMessageCodecs(ServerCodecConfigurer configurer) {
        configurer.defaultCodecs().jacksonJsonEncoder(new JacksonJsonEncoder(this.jsonMapper));
        configurer.defaultCodecs().jacksonJsonDecoder(new JacksonJsonDecoder(this.jsonMapper));
    }

    @Bean
    @ConditionalOnMissingBean
    /**
     * S2 : bean mutualise. La definition canonique est {{@code graal.systems.app.CoreBeans}},
     * importee avant les modules ; celle-ci ne sert plus que lorsque le module est monte seul
     * (ses propres tests). {{@code @ConditionalOnMissingBean}} est deterministe ici parce que
     * {{@code CoreBeans}} est le PREMIER {{@code @Import}} de {{@code GraalApplication}}.
     */
    public CodecCustomizer codecCustomizer() {
        return (codecs) -> codecs.defaultCodecs().configureDefaultCodec((codec) -> {
            if (codec instanceof MultipartHttpMessageReader) {
                HttpMessageReader<Part> partReader = ((MultipartHttpMessageReader) codec).getPartReader();
                if (partReader instanceof DefaultPartHttpMessageReader) {
                    ((DefaultPartHttpMessageReader) partReader).setMaxHeadersSize(10 * 1024);
                }
            }
        });
    }

    @Override
    public void configureArgumentResolvers(ArgumentResolverConfigurer configurer) {
        configurer.addCustomResolver();
    }

    @Bean
    @ConditionalOnMissingBean
    /**
     * S2 : bean mutualise. La definition canonique est {{@code graal.systems.app.CoreBeans}},
     * importee avant les modules ; celle-ci ne sert plus que lorsque le module est monte seul
     * (ses propres tests). {{@code @ConditionalOnMissingBean}} est deterministe ici parce que
     * {{@code CoreBeans}} est le PREMIER {{@code @Import}} de {{@code GraalApplication}}.
     */
    public ForwardedHeaderTransformer forwardedHeaderTransformer() {
        return new ForwardedHeaderTransformer();
    }

    @Bean
    /**
     * S2 (CoreBeans, etape 3 de l'ordre anti-casse) : le bean est nomme <strong>billingApiRouterFunction</strong>
     * et non plus {@code apiRouterFunction}. Les huit modules REST declaraient le meme nom ; une
     * fois reunis dans le contexte unique de {@code app}, sept routeurs sur huit auraient disparu
     * — c'est exactement la panne silencieuse que redoute {@code docs/plan-relance.md}. WebFlux
     * compose TOUS les beans {@code RouterFunction} du contexte, il suffit donc qu'ils aient des
     * noms distincts.
     */
    public RouterFunction<?> billingApiRouterFunction(
            InvoiceHandler invoiceHandler,
            SubscriptionHandler subscriptionHandler,
            PaymentMethodHandler paymentMethodHandler,
            TransactionHandler transactionHandler,
            PriceHandler priceHandler,
            CostHandler costHandler,
            EstimationHandler estimationHandler,
            UsageHandler usageHandler,
            StripeHandler stripeHandler,
            SepaHandler sepaHandler,
            SubscriptionUsageHandler subscriptionUsageHandler,
            graal.systems.billing.BillingMode billingMode
    ) {
        return RouterFunctions.route()
                .path(Constants.V1, v1 ->
                                v1
                                        .path("/subscriptions", api -> api
                                                .GET("", RequestPredicates.accept(Constants.DATA_SUBSCRIPTION), subscriptionHandler::findSubscriptions)
                                                .GET("/{subscription_id}", RequestPredicates.accept(Constants.DATA_SUBSCRIPTION), subscriptionHandler::findSubscriptionBySubscriptionId)
                                                .POST("", RequestPredicates.accept(Constants.DATA_SUBSCRIPTION).and(RequestPredicates.contentType(Constants.DATA_SUBSCRIPTION)), subscriptionHandler::create)
                                                .DELETE("/{subscription_id}", subscriptionHandler::deleteSubscriptionById)
                                                // updateSubscription (2026-10-06) : 501 par le repli du contrat avant
                                                .PATCH("/{subscription_id}", RequestPredicates.accept(Constants.DATA_SUBSCRIPTION).and(RequestPredicates.contentType(Constants.DATA_PATCH)), subscriptionHandler::updateSubscription)
                                        )
                                        .path("/invoices", api -> api
                                                .GET("", RequestPredicates.accept(Constants.DATA_INVOICE), invoiceHandler::findInvoices)
                                                .GET("/{invoice_id}", r -> r.queryParams().containsKey("download"), invoiceHandler::downloadInvoice)
                                                .GET("/{invoice_id}", RequestPredicates.accept(Constants.DATA_INVOICE), invoiceHandler::findInvoiceByInvoiceId)
                                                .POST("", RequestPredicates.accept(Constants.DATA_INVOICE), invoiceHandler::create)
                                                .PATCH("/{invoice_id}", RequestPredicates.accept(Constants.DATA_INVOICE).and(RequestPredicates.contentType(Constants.DATA_PATCH)), invoiceHandler::updateInvoice)
                                                // deleteInvoiceById (2026-10-06) : 501 par le repli du contrat avant ; une facture PAYÉE ne se supprime pas
                                                .DELETE("/{invoice_id}", invoiceHandler::deleteInvoiceById)
                                                // cancelInvoice (L01 vague 2, ADR 0038) : l'avoir qui annule une facture émise
                                                .POST("/{invoice_id}/credit-notes", invoiceHandler::cancelInvoice)
                                        )
                                        .path("/paymentmethods", api -> api
                                                .GET("", RequestPredicates.accept(Constants.DATA_PAYMENT_METHOD).and(r -> r.queryParams().containsKey("favorite|random")), paymentMethodHandler::findFavoriteOrRandomValidPaymentMethod)
                                                .GET("", RequestPredicates.accept(Constants.DATA_PAYMENT_METHOD), paymentMethodHandler::findPaymentMethods)
                                                .POST("", RequestPredicates.accept(Constants.DATA_PAYMENT_METHOD).and(RequestPredicates.contentType(Constants.DATA_PAYMENT_METHOD)), paymentMethodHandler::create)
                                                .GET("/{paymentmethod_id}", RequestPredicates.accept(Constants.DATA_PAYMENT_METHOD), paymentMethodHandler::findPaymentMethodById)
                                                .DELETE("/{paymentmethod_id}", paymentMethodHandler::deletePaymentMethodById)
                                                .PATCH("/{paymentmethod_id}", RequestPredicates.accept(Constants.DATA_PAYMENT_METHOD).and(RequestPredicates.contentType(Constants.DATA_PATCH)), paymentMethodHandler::updatePaymentMethod)
                                        )
                                        .path("/transactions", api -> api
                                                .GET("", RequestPredicates.accept(Constants.DATA_TRANSACTION), transactionHandler::findTransactions)
                                                .GET("/{transaction_id}", RequestPredicates.accept(Constants.DATA_TRANSACTION), transactionHandler::findTransactionByTransactionId)
                                                .POST("", r -> r.queryParams().containsKey("invoiceId") && r.queryParams().containsKey("paymentMethodId"), transactionHandler::createTransaction)
                                                // updateTransaction (L01, 2026-10-10) : le règlement à la main d'un virement ou d'un prélèvement
                                                .PATCH("/{transaction_id}", RequestPredicates.contentType(Constants.DATA_PATCH), transactionHandler::updateTransaction)
                                        )
                                        // stripePublicKey, stripeCreateSetupIntent (501 par le repli jusqu'au 2026-10-10) et
                                        // stripeWebhook : le fournisseur de paiement actif, manuel sans Stripe (ADR 0036)
                                        .path("/stripe", api -> api
                                                .GET("/public-key", stripeHandler::publicKey)
                                                .POST("/create-setup-intent", stripeHandler::createSetupIntent)
                                                .POST("/webhook", stripeHandler::webhook)
                                        )
                                        // createSepaDirectDebits (ADR 0038) : le fichier pain.008 de l'opérateur
                                        .path("/sepa", api -> api
                                                .POST("/direct-debits", sepaHandler::createDirectDebits)
                                        )
                                        .path("/usages", api -> api
                                                .GET("", RequestPredicates.accept(Constants.DATA_USAGE), usageHandler::findUsages)
                                                .POST("", RequestPredicates.accept(Constants.DATA_USAGE).and(RequestPredicates.contentType(Constants.DATA_USAGE)), usageHandler::create)
                                        )
                                        .path("/estimations", api -> api
                                                .POST("", RequestPredicates.accept(Constants.DATA_ESTIMATION).and(RequestPredicates.contentType(Constants.DATA_ESTIMATION)), estimationHandler::create)
                                        )
                                        .path("/prices", api -> api
                                                        .GET("", RequestPredicates.accept(Constants.DATA_PRICE), priceHandler::findPrices)
                                                        // createPrice est au contrat : commentée, la route rendait 404 (règle 2). Réservée à l'admin plateforme (PriceManager).
                                                        .POST("", RequestPredicates.accept(Constants.DATA_PRICE).and(RequestPredicates.contentType(Constants.DATA_PRICE)), priceHandler::create)
                                                        .GET("/{price_id}", RequestPredicates.accept(Constants.DATA_PRICE), priceHandler::findPriceByPriceId)
                                                        // deletePriceById et updatePrice (2026-10-06) : 501 par le repli du contrat avant ;
                                                        // administrateur de la plateforme seul, prix en usage protégé (PriceManager).
                                                        .DELETE("/{price_id}", priceHandler::deletePriceById)
                                                        .PATCH("/{price_id}", RequestPredicates.accept(Constants.DATA_PRICE).and(RequestPredicates.contentType(Constants.DATA_PATCH)), priceHandler::updatePrice)
                                        )
                                        .path("/catalog", api -> api
                                                .POST("", priceHandler::updateAllPrices)
                                        )
                                        .path("/costs", api -> api
                                                .GET("", costHandler::findCosts)
                                                // F8.12 (2026-10-10) : le cout de chaque projet du locataire.
                                                .GET("/projects", costHandler::findCostsByProject)
                                        )
                                        // ADR 0089 (chantier 5) : la page « Abonnement » d'une installation self-hosted —
                                        // 501 feature_disabled en saas (SubscriptionUsageManager), plateforme seule.
                                        .path("/subscription-usage", api -> api
                                                .GET("", subscriptionUsageHandler::findSubscriptionUsage)
                                        )
                )
                // ADR 0089 : en `self-hosted`, les écritures de factures, les paiements et Stripe de l'ÉDITEUR répondent
                // 501 feature_disabled (liste exhaustive : EditorBillingOperations.CUT) ; en `saas`, rien ne change.
                .filter(EditorBillingOperations.filter(billingMode))
                .build();
    }
}
