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
     * S1: Spring 7's {@code JacksonJsonEncoder}/{@code Decoder} take a {@code JsonMapper}
     * (Jackson 3) and no longer an {@code ObjectMapper} (Jackson 2). The bean auto-configured by
     * Boot 4 is indeed a {@code JsonMapper}.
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
     * S2: shared bean. The canonical definition is {{@code graal.systems.app.CoreBeans}},
     * imported before the modules; this one is only used when the module is mounted alone
     * (its own tests). {{@code @ConditionalOnMissingBean}} is deterministic here because
     * {{@code CoreBeans}} is the FIRST {{@code @Import}} of {{@code GraalApplication}}.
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
     * S2: shared bean. The canonical definition is {{@code graal.systems.app.CoreBeans}},
     * imported before the modules; this one is only used when the module is mounted alone
     * (its own tests). {{@code @ConditionalOnMissingBean}} is deterministic here because
     * {{@code CoreBeans}} is the FIRST {{@code @Import}} of {{@code GraalApplication}}.
     */
    public ForwardedHeaderTransformer forwardedHeaderTransformer() {
        return new ForwardedHeaderTransformer();
    }

    @Bean
    /**
     * S2 (CoreBeans, step 3 of the anti-breakage order): the bean is named <strong>billingApiRouterFunction</strong>
     * and no longer {@code apiRouterFunction}. The eight REST modules declared the same name; once
     * gathered in the single context of {@code app}, seven routers out of eight would have disappeared
     * — this is exactly the silent failure that {@code docs/relaunch-plan.md} dreads. WebFlux
     * composes ALL the {@code RouterFunction} beans of the context, so it is enough for them to have
     * distinct names.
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
                                                // updateSubscription (2026-10-06): 501 through the contract fallback before
                                                .PATCH("/{subscription_id}", RequestPredicates.accept(Constants.DATA_SUBSCRIPTION).and(RequestPredicates.contentType(Constants.DATA_PATCH)), subscriptionHandler::updateSubscription)
                                        )
                                        .path("/invoices", api -> api
                                                .GET("", RequestPredicates.accept(Constants.DATA_INVOICE), invoiceHandler::findInvoices)
                                                .GET("/{invoice_id}", r -> r.queryParams().containsKey("download"), invoiceHandler::downloadInvoice)
                                                .GET("/{invoice_id}", RequestPredicates.accept(Constants.DATA_INVOICE), invoiceHandler::findInvoiceByInvoiceId)
                                                .POST("", RequestPredicates.accept(Constants.DATA_INVOICE), invoiceHandler::create)
                                                .PATCH("/{invoice_id}", RequestPredicates.accept(Constants.DATA_INVOICE).and(RequestPredicates.contentType(Constants.DATA_PATCH)), invoiceHandler::updateInvoice)
                                                // deleteInvoiceById (2026-10-06): 501 through the contract fallback before; a PAID invoice cannot be deleted
                                                .DELETE("/{invoice_id}", invoiceHandler::deleteInvoiceById)
                                                // cancelInvoice (L01 wave 2, ADR 0038): the credit note that cancels an issued invoice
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
                                                // updateTransaction (L01, 2026-10-10): manual settlement of a bank transfer or a direct debit
                                                .PATCH("/{transaction_id}", RequestPredicates.contentType(Constants.DATA_PATCH), transactionHandler::updateTransaction)
                                        )
                                        // stripePublicKey, stripeCreateSetupIntent (501 through the fallback until 2026-10-10) and
                                        // stripeWebhook: the active payment provider, manual without Stripe (ADR 0036)
                                        .path("/stripe", api -> api
                                                .GET("/public-key", stripeHandler::publicKey)
                                                .POST("/create-setup-intent", stripeHandler::createSetupIntent)
                                                .POST("/webhook", stripeHandler::webhook)
                                        )
                                        // createSepaDirectDebits (ADR 0038): the operator's pain.008 file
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
                                                        // createPrice is in the contract: commented out, it returned 404 (rule 2). Platform admin only (PriceManager).
                                                        .POST("", RequestPredicates.accept(Constants.DATA_PRICE).and(RequestPredicates.contentType(Constants.DATA_PRICE)), priceHandler::create)
                                                        .GET("/{price_id}", RequestPredicates.accept(Constants.DATA_PRICE), priceHandler::findPriceByPriceId)
                                                        // deletePriceById and updatePrice (2026-10-06): 501 through the contract fallback before;
                                                        // platform administrator only, price in use protected (PriceManager).
                                                        .DELETE("/{price_id}", priceHandler::deletePriceById)
                                                        .PATCH("/{price_id}", RequestPredicates.accept(Constants.DATA_PRICE).and(RequestPredicates.contentType(Constants.DATA_PATCH)), priceHandler::updatePrice)
                                        )
                                        .path("/catalog", api -> api
                                                .POST("", priceHandler::updateAllPrices)
                                        )
                                        .path("/costs", api -> api
                                                .GET("", costHandler::findCosts)
                                                // F8.12 (2026-10-10): the cost of each of the tenant's projects.
                                                .GET("/projects", costHandler::findCostsByProject)
                                        )
                                        // ADR 0089 (workstream 5): the "Subscription" page of a self-hosted installation —
                                        // 501 feature_disabled in saas (SubscriptionUsageManager), platform only.
                                        .path("/subscription-usage", api -> api
                                                .GET("", subscriptionUsageHandler::findSubscriptionUsage)
                                        )
                )
                // ADR 0089: in `self-hosted`, the VENDOR's invoice writes, payments and Stripe answer
                // 501 feature_disabled (exhaustive list: EditorBillingOperations.CUT); in `saas`, nothing changes.
                .filter(EditorBillingOperations.filter(billingMode))
                .build();
    }
}
