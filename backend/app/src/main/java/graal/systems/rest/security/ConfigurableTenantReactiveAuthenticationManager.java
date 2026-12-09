package graal.systems.rest.security;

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

import graal.systems.core.Tenant;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import org.springframework.security.authentication.ReactiveAuthenticationManager;
import org.springframework.security.core.Authentication;
import reactor.core.publisher.Mono;

import java.util.function.Function;

@RequiredArgsConstructor
public class ConfigurableTenantReactiveAuthenticationManager implements ReactiveAuthenticationManager {

    @Getter
    private final Tenant tenant;
    private final Function<Authentication, Mono<Authentication>> authenticationProvider;

    @Override
    public Mono<Authentication> authenticate(Authentication authentication) {
        return this.authenticationProvider.apply(authentication);
    }
}
