package graal.systems.system.edge;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.common.FreemarkerRenderer;
import graal.systems.core.date.InstantFactory;
import graal.systems.system.adapter.DeviceRepositoryAdapter;
import graal.systems.system.adapter.RuntimeImageAdapter;
import graal.systems.system.adapter.TenantRegistryAdapter;
import graal.systems.system.port.DeviceManagerInputPort;
import graal.systems.system.port.EventManagerInputPort;
import graal.systems.system.port.InstanceTypeManagerInputPort;
import graal.systems.system.port.LibraryManagerInputPort;
import graal.systems.system.port.TenantManagerInputPort;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Lazy;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.web.reactive.function.server.RouterFunction;
import org.springframework.web.reactive.function.server.RouterFunctions;
import org.springframework.web.reactive.function.server.ServerResponse;

import java.time.Duration;
import java.util.List;

/**
 * The event-driven edge (ADR 0085, lot E1): {@code agent} target mode, outbox, event
 * consumer, sent logs, enrollment by code and CSR, {@code /api/v1/edge/*} routes and the broker
 * hook. Imported under the flag of the {@code system} domain (like the Iceberg facade and the YARN bridge).
 *
 * <p>{@code graal.edge.enabled} (false by default) does NOT disable these beans — the contract routes are still
 * served and answer 501 {@code feature_disabled}, a run toward an agent device 400 {@code EDGE_DISABLED} —
 * it disables what talks to the broker ({@link EdgeAmqpConfiguration}): the application starts without a
 * broker.</p>
 */
@Slf4j
@Configuration(proxyBeanMethods = false)
@Import(EdgeAmqpConfiguration.class)
public class EdgeConfig {

    @Bean
    public EdgeSettings edgeSettings(@Value("${graal.edge.enabled:false}") boolean enabled,
                                     @Value("${graal.devices.api-endpoint:}") String apiEndpoint,
                                     @Value("${graal.edge.mqtt.url:}") String mqttUrl,
                                     @Value("${graal.edge.broker.vhost:/}") String vhost,
                                     @Value("${graal.edge.run.not-after:PT24H}") Duration notAfter,
                                     @Value("${graal.edge.run.release-hold:PT30S}") Duration releaseHold,
                                     @Value("${graal.edge.run.max-message-bytes:1048576}") int maxMessageBytes,
                                     @Value("${graal.edge.logs.max-lines-per-run:10000}") int maxLogLines,
                                     @Value("${graal.edge.enrollment.code-ttl:PT24H}") Duration codeTtl,
                                     @Value("${graal.edge.publisher.interval:PT2S}") Duration publishInterval,
                                     @Value("${graal.edge.run.expiry-grace:PT1M}") Duration expiryGrace,
                                     @Value("${graal.edge.agent-image:}") String agentImage,
                                     @Value("${graal.edge.logs.max-bytes-per-run:8388608}") long maxLogBytes,
                                     @Value("${graal.edge.logs.late-after-terminal:PT10M}") Duration lateLogs,
                                     @Value("${graal.edge.retention:P30D}") Duration retention) {
        String image = EdgeSettings.validAgentImage(agentImage);
        if (image.isEmpty() && StringUtils.isNotBlank(agentImage)) {
            log.error("Edge: graal.edge.agent-image (GRAAL_EDGE_AGENT_IMAGE) ignored — a digest-pinned image is expected "
                    + "(<registry>/<path>@sha256:<64 hex>); install.sh will require --image");
        }
        return new EdgeSettings(enabled, apiEndpoint, mqttUrl, vhost, notAfter, releaseHold, maxMessageBytes, maxLogLines,
                codeTtl, publishInterval, expiryGrace, image, maxLogBytes, lateLogs, retention);
    }

    @Bean
    public EdgeKeys edgeKeys(EdgeSettings settings,
                             @Value("${graal.edge.signing-key:}") String signingKey,
                             @Value("${graal.edge.previous-public-keys:}") List<String> previousPublicKeys,
                             @Value("${graal.edge.endorsing-key:}") String endorsingKey,
                             @Value("${graal.edge.endorsing-key-revoked:false}") boolean endorsingKeyRevoked) {
        EdgeKeys keys = EdgeKeys.load(signingKey, previousPublicKeys, endorsingKey, endorsingKeyRevoked);
        if (!settings.enabled()) {
            log.info("Edge: agent mode DISABLED (graal.edge.enabled=false) — /api/v1/edge routes answer 501, runs to a device agent refused (EDGE_DISABLED)");
        } else if (!keys.active()) {
            log.error("Edge: graal.edge.enabled=true but agent mode is DISABLED — {}", keys.refusal().orElse("?"));
        } else {
            log.info("Edge: agent mode active, platform key {}; key list signed by {}{}", keys.kid(), keys.listSignerKid(),
                    keys.endorsingRevoked() ? " (revoked=true: not in the list)" : "");
        }
        return keys;
    }

    @Bean
    public EdgeStore edgeStore(DatabaseClient databaseClient) {
        return new EdgeStore(databaseClient);
    }

    @Bean
    public EdgeRunSpecBuilder edgeRunSpecBuilder(FreemarkerRenderer renderer,
                                                 ObjectProvider<RuntimeImageAdapter> images,
                                                 @Lazy LibraryManagerInputPort libraries,
                                                 EdgeSettings settings) {
        return new EdgeRunSpecBuilder(renderer, job -> {
            RuntimeImageAdapter resolver = images.getIfAvailable();
            if (resolver == null) {
                // Kubernetes scheduler disabled by its flag: the image table lives with it (rule 2).
                throw new graal.systems.core.FeatureDisabledException("runtime-image");
            }
            return resolver.resolve(job);
        }, libraries, settings);
    }

    @Bean
    public EdgeRunEvents edgeRunEvents(@Lazy EventManagerInputPort events, TenantRegistryAdapter tenants,
                                       @Value("${keycloak.issuers:}") String issuers) {
        return new EdgeRunEvents(events, tenants, issuers);
    }

    @Bean
    public DeviceRunDispatcher deviceRunDispatcher(EdgeSettings settings, EdgeKeys keys, EdgeStore store, EdgeRunSpecBuilder specs,
                                                   @Lazy InstanceTypeManagerInputPort instanceTypes, InstantFactory instantFactory,
                                                   ObjectProvider<EdgePublisher> publisher) {
        return new DeviceRunDispatcher(settings, keys, store, specs, instanceTypes, instantFactory,
                () -> publisher.ifAvailable(EdgePublisher::wake));
    }

    @Bean
    public EdgeDeviceRevocation edgeDeviceRevocation(EdgeStore store, EdgeRunEvents runs, InstantFactory instantFactory,
                                                     ObjectProvider<EdgeBrokerSessions> broker,
                                                     @Value("${graal.edge.broker.auth-cache-ttl-ms:15000}") long authCacheTtlMs) {
        // Replayed after the broker's authentication cache + 2 s (EdgeDeviceRevocation); broker absent
        // (graal.edge.enabled false): only the outbox is emptied.
        return new EdgeDeviceRevocation(store, runs, instantFactory, broker::getIfAvailable,
                java.time.Duration.ofMillis(Math.max(0, authCacheTtlMs) + 2000));
    }

    @Bean
    public EdgeEnrollment edgeEnrollment(EdgeSettings settings, EdgeKeys keys, EdgeStore store,
                                         @Lazy DeviceManagerInputPort devices, @Lazy TenantManagerInputPort tenants,
                                         InstantFactory instantFactory) {
        return new EdgeEnrollment(settings, keys, store, devices, tenants, instantFactory);
    }

    @Bean
    public EdgeBrokerAuth edgeBrokerAuth(EdgeStore store, DeviceRepositoryAdapter devices, EdgeSettings settings, InstantFactory instantFactory) {
        return new EdgeBrokerAuth(store, devices, settings, instantFactory);
    }

    @Bean
    public DeviceShippedLogsAdapter deviceShippedLogsAdapter(EdgeStore store) {
        return new DeviceShippedLogsAdapter(store);
    }

    @Bean
    public EdgeEventConsumer edgeEventConsumer(EdgeStore store, DeviceRepositoryAdapter devices, EdgeRunEvents runs,
                                               EdgeSettings settings, InstantFactory instantFactory,
                                               ObjectProvider<EdgePublisher> publisher) {
        return new EdgeEventConsumer(store, devices, runs, settings, instantFactory, () -> publisher.ifAvailable(EdgePublisher::wake));
    }

    @Bean
    public EdgeHandler edgeHandler(EdgeEnrollment enrollment, EdgeKeys keys, EdgeSettings settings, EdgeBrokerAuth broker,
                                   FreemarkerRenderer renderer, InstantFactory instantFactory,
                                   @org.springframework.beans.factory.annotation.Value("${" + graal.systems.system.TenantImages.PUBLIC_PROPERTY + ":}")
                                   String publicImagePrefix) {
        EdgeHandler handler = new EdgeHandler(enrollment, keys, settings, broker, renderer, instantFactory);
        handler.setPublicImagePrefix(publicImagePrefix);
        return handler;
    }

    @Bean
    public EdgeBrokerHookServer edgeBrokerHookServer(@Value("${graal.edge.broker-hook.port:0}") int port,
                                                     @Value("${server.port:8080}") int serverPort,
                                                     @Value("${management.server.port:}") String managementPort,
                                                     EdgeHandler handler) {
        // The actuator management port (8081 in a cluster) and that of the hook are not shared: said at
        // startup, with the names of the two settings, rather than an "Address already in use" without context.
        if (port > 0 && (port == serverPort || String.valueOf(port).equals(managementPort.trim()))) {
            throw new IllegalStateException("graal.edge.broker-hook.port=" + port + " is already the API port (server.port) "
                    + "or the management port (management.server.port): choose another port (8082 by default in the chart documentation)");
        }
        return new EdgeBrokerHookServer(port, handler);
    }

    /**
     * Dedicated hook port active: the API port returns 404 on ALL of {@code /internal/**}, before the security
     * chain. A {@code graal-run} pod (user code) reaches graal-api on its main port without a forwarding
     * header: the X-Real-IP guard does not stop it, only the port can (infrastructure NetworkPolicy on the
     * dedicated port). Port 0: no effect.
     */
    @Bean
    public org.springframework.web.server.WebFilter edgeInternalPathsOnApiPort(EdgeBrokerHookServer hook) {
        return new InternalPathsFilter(hook);
    }

    @org.springframework.core.annotation.Order(org.springframework.core.Ordered.HIGHEST_PRECEDENCE)
    static final class InternalPathsFilter implements org.springframework.web.server.WebFilter, org.springframework.core.Ordered {
        private final EdgeBrokerHookServer hook;

        InternalPathsFilter(EdgeBrokerHookServer hook) {
            this.hook = hook;
        }

        @Override
        public reactor.core.publisher.Mono<Void> filter(org.springframework.web.server.ServerWebExchange exchange,
                                                        org.springframework.web.server.WebFilterChain chain) {
            if (this.hook.dedicated() && internal(exchange.getRequest().getURI().getPath())) {
                exchange.getResponse().setStatusCode(org.springframework.http.HttpStatus.NOT_FOUND);
                return exchange.getResponse().setComplete();
            }
            return chain.filter(exchange);
        }

        @Override
        public int getOrder() {
            return org.springframework.core.Ordered.HIGHEST_PRECEDENCE;
        }

        /** The DECODED path ({@code %69nternal} included), regardless of case or leading "//". */
        static boolean internal(String decodedPath) {
            if (decodedPath == null) {
                return false;
            }
            String path = decodedPath.toLowerCase(java.util.Locale.ROOT).replaceAll("^/+", "/");
            return path.equals("/internal") || path.startsWith("/internal/");
        }
    }

    @Bean
    public RouterFunction<ServerResponse> edgeRouterFunction(EdgeHandler handler, EdgeBrokerHookServer hook) {
        return RouterFunctions.route()
                .POST(EdgeHandler.PREFIX + "/enroll", handler::enroll)
                .GET(EdgeHandler.PREFIX + "/keys", handler::keys)
                .GET(EdgeHandler.PREFIX + "/install.sh", handler::installScript)
                // Dedicated port (graal.edge.broker-hook.port): the API port no longer serves the hook (404).
                .POST(EdgeHandler.BROKER_PREFIX + "/{kind:user|vhost|resource|topic}",
                        request -> hook.dedicated() ? ServerResponse.notFound().build() : handler.brokerDecision(request))
                .build();
    }
}
