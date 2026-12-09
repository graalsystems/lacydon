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
 * L'edge événementiel (ADR 0085, lot E1) : mode de cible {@code agent}, boîte d'envoi, consommateur des
 * événements, journaux envoyés, enrôlement par code et CSR, routes {@code /api/v1/edge/*} et le hook du
 * broker. Importée sous le drapeau du domaine {@code system} (comme la façade Iceberg et le pont YARN).
 *
 * <p>{@code graal.edge.enabled} (faux par défaut) ne coupe PAS ces beans — les routes du contrat restent
 * servies et répondent 501 {@code feature_disabled}, un run vers un device agent 400 {@code EDGE_DISABLED} —
 * il coupe ce qui parle au broker ({@link EdgeAmqpConfiguration}) : l'application démarre sans broker.</p>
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
            log.error("Edge : graal.edge.agent-image (GRAAL_EDGE_AGENT_IMAGE) ignorée — une image épinglée par digest est attendue "
                    + "(<registre>/<chemin>@sha256:<64 hex>) ; install.sh exigera --image");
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
            log.info("Edge : mode agent COUPÉ (graal.edge.enabled=false) — routes /api/v1/edge en 501, runs vers un device agent refusés (EDGE_DISABLED)");
        } else if (!keys.active()) {
            log.error("Edge : graal.edge.enabled=true mais le mode agent est COUPÉ — {}", keys.refusal().orElse("?"));
        } else {
            log.info("Edge : mode agent actif, clé de plateforme {} ; liste des clés signée par {}{}", keys.kid(), keys.listSignerKid(),
                    keys.endorsingRevoked() ? " (révoquée=true : hors de la liste)" : "");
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
                // Ordonnanceur Kubernetes coupé par son drapeau : la table des images vit avec lui (règle 2).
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
        // Rejouée après le cache d'authentification du broker + 2 s (EdgeDeviceRevocation) ; broker absent
        // (graal.edge.enabled faux) : seule la boîte d'envoi est vidée.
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
        // Le port de gestion de l'actuator (8081 en cluster) et celui du hook ne se partagent pas : dit au
        // démarrage, avec le nom des deux réglages, plutôt qu'un « Address already in use » sans contexte.
        if (port > 0 && (port == serverPort || String.valueOf(port).equals(managementPort.trim()))) {
            throw new IllegalStateException("graal.edge.broker-hook.port=" + port + " est déjà le port de l'API (server.port) "
                    + "ou de gestion (management.server.port) : choisir un autre port (8082 par défaut dans la doc du chart)");
        }
        return new EdgeBrokerHookServer(port, handler);
    }

    /**
     * Port dédié du hook actif : le port de l'API rend 404 sur TOUT {@code /internal/**}, avant la chaîne de
     * sécurité. Un pod de {@code graal-run} (code utilisateur) joint graal-api sur son port principal sans en-tête
     * de relais : la garde X-Real-IP ne l'arrête pas, seul le port le peut (NetworkPolicy de l'infra sur le
     * port dédié). Port 0 : sans effet.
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

        /** Le chemin DÉCODÉ ({@code %69nternal} compris), sans égard à la casse ni aux « // » en tête. */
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
                // Port dédié (graal.edge.broker-hook.port) : le port de l'API ne sert plus le hook (404).
                .POST(EdgeHandler.BROKER_PREFIX + "/{kind:user|vhost|resource|topic}",
                        request -> hook.dedicated() ? ServerResponse.notFound().build() : handler.brokerDecision(request))
                .build();
    }
}
