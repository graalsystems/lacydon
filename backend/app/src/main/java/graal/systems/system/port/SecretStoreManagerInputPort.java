package graal.systems.system.port;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Tenant;
import reactor.core.publisher.Mono;

import java.util.Map;

/**
 * The external vault of a tenant's secrets (ADR 0095): {@code /secret-store}. Each operation requires
 * {@code /tenant/admin} on the tenant BEFORE reading the body. The responses are the contract objects
 * ({@code SecretStore}, {@code SecretStoreCheck}, {@code SecretStoreMigration}), with {@code snake_case} keys.
 */
public interface SecretStoreManagerInputPort {

    Mono<Map<String, Object>> find(Tenant tenant);

    Mono<Map<String, Object>> update(Tenant tenant, Mono<Map<String, Object>> body);

    /** Empty if the tenant has no external vault (404). */
    Mono<Boolean> delete(Tenant tenant);

    Mono<Map<String, Object>> check(Tenant tenant);

    Mono<Map<String, Object>> migrate(Tenant tenant, Mono<Map<String, Object>> body);
}
