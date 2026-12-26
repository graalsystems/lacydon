package graal.systems.system.adapter;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

/**
 * Where a statement of the SQL endpoint is written down (ADR 0139). Its host is served before the security chain of the
 * API, out of sight of the action log: without this, a query would leave a line there from the console and none from a
 * BI tool. Without an implementation the endpoint does not start.
 */
public interface SqlEndpointJournal {

    /**
     * An engine has taken a statement of this person. The answer waits for the line, which holds neither the text of the
     * statement nor the password; a line that cannot be written never fails the query.
     */
    Mono<Void> taken(ServerWebExchange exchange, SqlEndpointAuthenticator.Caller caller, String dataWarehouseId, String queryId);

    /**
     * The endpoint or its engine has refused this person, which the answer says in a 200. Once for a query, before the
     * answer is complete; {@code dataWarehouseId} is null when none was chosen yet. It never fails the answer either.
     */
    Mono<Void> refused(ServerWebExchange exchange, SqlEndpointAuthenticator.Caller caller, String dataWarehouseId, String queryId);
}
