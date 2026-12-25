/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

package graal.systems.system.adapter;

import graal.systems.core.Tenant;
import java.time.Instant;
import org.springframework.security.core.Authentication;
import reactor.core.publisher.Mono;

public interface SqlEndpointAuthenticator {
    Mono<Caller> authenticate(String password);

    /** @param until when this answer is worth nothing any more: whoever remembers it asks again then, or before */
    record Caller(Tenant tenant, String userId, Authentication authentication, Instant until) {}
}
