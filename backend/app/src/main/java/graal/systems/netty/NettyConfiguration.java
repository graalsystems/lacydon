package graal.systems.netty;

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

import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.reactor.netty.NettyServerCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import reactor.netty.http.server.logging.AccessLog;
import reactor.netty.http.server.logging.AccessLogArgProvider;
import reactor.netty.http.server.logging.AccessLogFactory;
import reactor.util.annotation.Nullable;

import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.util.Arrays;
import java.util.function.Predicate;

@Slf4j
@Configuration
public class NettyConfiguration {

    public static final String ACTUATOR_PROMETHEUS = "/actuator/prometheus";
    public static final String ACTUATOR_HEALTH_LIVENESS = "/actuator/health/liveness";
    public static final String ACTUATOR_HEALTH_READINESS = "/actuator/health/readiness";

    /**
     * Le dernier champ, {@code request_id=}, est l'en-tête de réponse {@value #REQUEST_ID_HEADER} : le
     * {@code traceId} de la requête (graal.systems.app.telemetry.RequestIdWebFilter). Une ligne d'accès se
     * relie ainsi à sa trace, aux journaux de la requête et à sa ligne d'audit. Le journal d'accès est
     * écrit par Reactor Netty hors de tout contexte de requête : pas de MDC, d'où le champ dans le texte.
     */
    public static final String DEFAULT_LOG_FORMAT =
            "[{}] > [{}] - {} [{}] \"{} {} {}\" {} {} {} request_id={}";
    public static final String REQUEST_ID_HEADER = "X-Request-Id";
    public static final String MISSING = "-";

    @Bean
    public NettyServerCustomizer accessLogNettyServerCustomizer() {
        log.info("Skipping access log for {}", Arrays.asList(ACTUATOR_PROMETHEUS, ACTUATOR_HEALTH_LIVENESS, ACTUATOR_HEALTH_READINESS));
        return httpServer -> {
            httpServer = httpServer.accessLog(true, AccessLogFactory.createFilter(getPredicate(), accessLogFactory()));
            return httpServer;
        };
    }

    private AccessLogFactory accessLogFactory() {
        return new AccessLogFactory() {
            @Override
            public AccessLog apply(AccessLogArgProvider args) {

                return AccessLog.create(DEFAULT_LOG_FORMAT, remoteClientIp(args), applyAddress(args.remoteAddress()), args.user(),
                        args.zonedDateTime(), args.method(), args.uri(), args.protocol(), args.status(),
                        args.contentLength() > -1 ? args.contentLength() : MISSING, args.duration(), requestId(args));
            }

            private CharSequence requestId(AccessLogArgProvider args) {
                CharSequence id = args.responseHeader(REQUEST_ID_HEADER);
                return id == null ? MISSING : id;
            }

            private CharSequence remoteClientIp(AccessLogArgProvider args) {
                CharSequence xForwardedFor = args.requestHeader("X-Forwarded-For");
                if (xForwardedFor == null) {
                    xForwardedFor = args.requestHeader("x-forwarded-for");
                    if (xForwardedFor == null) {
                        return MISSING;
                    }
                }
                return xForwardedFor;
            }

            static String applyAddress(@Nullable SocketAddress socketAddress) {
                return socketAddress instanceof InetSocketAddress ? ((InetSocketAddress) socketAddress).getHostString() : MISSING;
            }
        };
    }

    protected static Predicate<AccessLogArgProvider> getPredicate() {
        return args -> {
            String uri = String.valueOf(args.uri());
            return !(uri.startsWith(ACTUATOR_PROMETHEUS) || uri.startsWith(ACTUATOR_HEALTH_LIVENESS) || uri.startsWith(ACTUATOR_HEALTH_READINESS));
        };
    }
}
