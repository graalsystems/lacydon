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
 * Le hook du broker ({@code /internal/edge/broker/{user,vhost,resource,topic}}) sur un port DÉDIÉ
 * ({@code graal.edge.broker-hook.port}, revue sécurité du 2026-10-19), pour qu'une NetworkPolicy de
 * l'infra le réserve au broker. {@code 0} (défaut) : rien n'écoute ici, le hook reste sur le port de
 * l'API (comportement d'avant). Un autre port : le hook n'est servi QUE là — le port de l'API répond 404.
 *
 * <p>Un second serveur Reactor Netty dans le même processus, qui ne sert QUE ces quatre routes
 * ({@link RouterFunctions#toHttpHandler}) : ni la chaîne de sécurité de l'API (la route y est publique de
 * toute façon), ni ses filtres, ni le reste du contrat. Les décisions restent celles de
 * {@link EdgeHandler#brokerDecision}, garde des en-têtes de relais comprise.</p>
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

    /** Le hook a-t-il son propre port ? */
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
        log.info("Edge : hook du broker sur le port dédié {} ({}/*) ; le port de l'API ne le sert plus", this.port, EdgeHandler.BROKER_PREFIX);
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

    /** Le port effectivement ouvert (tests). */
    int boundPort() {
        return this.server == null ? -1 : this.server.port();
    }
}
