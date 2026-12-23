package graal.systems.system.edge;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import lombok.extern.slf4j.Slf4j;
import org.springframework.context.SmartLifecycle;
import org.springframework.http.server.reactive.ReactorHttpHandlerAdapter;
import org.springframework.web.reactive.function.server.RouterFunction;
import org.springframework.web.reactive.function.server.RouterFunctions;
import org.springframework.web.reactive.function.server.ServerResponse;
import reactor.netty.DisposableServer;
import reactor.netty.http.server.HttpServer;

import java.time.Duration;

/**
 * The broker hook ({@code /internal/edge/broker/{user,vhost,resource,topic}}) on a DEDICATED port
 * ({@code graal.edge.broker-hook.port}, security review of 2026-10-19), so that a NetworkPolicy of
 * the infrastructure reserves it for the broker. {@code 0} (default): nothing listens here, the hook stays on
 * the
 * API port (previous behavior). Another port: the hook is ONLY served there — the API port answers 404.
 *
 * <p>A second Reactor Netty server in the same process, which ONLY serves these four routes
 * ({@link RouterFunctions#toHttpHandler}): neither the API's security chain (the route is public there
 * anyway), nor its filters, nor the rest of the contract. The decisions remain those of
 * {@link EdgeHandler#brokerDecision}, forwarding header guard included.</p>
 */
@Slf4j
public class EdgeBrokerHookServer implements SmartLifecycle {

    private final int port;
    private final EdgeHandler handler;
    private volatile DisposableServer server;

    public EdgeBrokerHookServer(int port, EdgeHandler handler) {
        this.port = port;
        this.handler = handler;
    }

    /** Does the hook have its own port? */
    public boolean dedicated() {
        return this.port > 0;
    }

    static RouterFunction<ServerResponse> routes(EdgeHandler handler) {
        return RouterFunctions.route()
                .POST(EdgeHandler.BROKER_PREFIX + "/{kind:user|vhost|resource|topic}", handler::brokerDecision)
                .build();
    }

    @Override
    public synchronized void start() {
        if (!dedicated() || this.server != null) {
            return;
        }
        ReactorHttpHandlerAdapter adapter = new ReactorHttpHandlerAdapter(RouterFunctions.toHttpHandler(routes(this.handler)));
        this.server = HttpServer.create().port(this.port).handle(adapter).bindNow(Duration.ofSeconds(30));
        log.info("Edge: broker hook on the dedicated port {} ({}/*); the API port no longer serves it", this.port, EdgeHandler.BROKER_PREFIX);
    }

    @Override
    public synchronized void stop() {
        if (this.server != null) {
            this.server.disposeNow(Duration.ofSeconds(10));
            this.server = null;
        }
    }

    @Override
    public boolean isRunning() {
        return this.server != null;
    }

    /** The port actually opened (tests). */
    int boundPort() {
        return this.server == null ? -1 : this.server.port();
    }
}
