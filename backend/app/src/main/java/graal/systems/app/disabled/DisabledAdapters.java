package graal.systems.app.disabled;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import org.springframework.context.annotation.Configuration;

/**
 * Stubs for <strong>ports without an adapter</strong>: 501 {@code feature_disabled}, never 404.
 * <strong>Empty since 2026-10-10</strong>: every port it covered has found an adapter again.
 *
 * <h2>The problem it solved</h2>
 * <p>Four domain ports had no implementation left since the allow-list import of
 * S0 ({@code backend/IMPORT.md} §2.2): the modules that carried them (VictoriaMetrics for
 * metrics, Elasticsearch for search, Stripe for payment methods and
 * transactions) were out of v1 scope. But the domain managers receive them through
 * <em>mandatory</em> injection in their constructor: without a bean, the context does not start
 * at all. {@code EndpointSchedulerAdapter} had joined them in workstream C3 (2026-09-27).</p>
 *
 * <p>All of them left it on 2026-10-10:</p>
 * <ul>
 *   <li>search, on PostgreSQL ({@code R2dbcSearchOperationAdapterImpl}, ADR 0043);</li>
 *   <li>metrics, readings from {@code metrics.k8s.io} ({@code R2dbcMetricRepositoryAdapterImpl}, ADR 0053);</li>
 *   <li>the two payment ports, replaced by the {@code PaymentProviderAdapter} port, whose
 *   manual provider (without an external service) is always mounted, and Stripe when its key is set
 *   (lot L01, ADR 0036);</li>
 *   <li>serving, through Deployment and Service ({@code KubernetesEndpointSchedulerAdapter}, ADR 0063):
 *   switched off with the scheduler, {@code DisabledModulePorts} returns the 501.</li>
 * </ul>
 *
 * <h2>Why 501 and not an empty return</h2>
 * <p>Returning {@code Flux.empty()} would be the lazy solution: the API would answer 200 with an
 * empty list, and the front end would display "no metrics" instead of "feature not enabled".
 * A future port without an adapter is stubbed here, each method throwing
 * {@code FeatureDisabledException}, translated into 501 by {@link FeatureDisabledWebExceptionHandler},
 * under {@code @ConditionalOnMissingBean} so that a real adapter takes its place without touching anything
 * here.</p>
 */
@Configuration(proxyBeanMethods = false)
public class DisabledAdapters {
}
