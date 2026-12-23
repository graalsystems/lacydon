package graal.systems.system.adapter;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.system.SecretStoreConnection;
import reactor.core.publisher.Mono;

import java.util.List;

/**
 * An external vault provider (ADR 0095): Azure Key Vault, HashiCorp Vault KV v2, AWS Secrets Manager. A
 * fourth one is plugged in by implementing this port, nothing else.
 *
 * <p>Failures are EXPLICIT: 400 {@code SECRET_STORE_INVALID} at validation, 502 {@code
 * SECRET_STORE_UNAVAILABLE} (network, timeout, 5xx, throttling), {@code SECRET_STORE_DENIED} (401/403) or
 * {@code SECRET_STORE_VALUE_MISSING} (404) on the call. Never a credential in a message.</p>
 */
public interface ExternalSecretStoreAdapter {

    /** {@code azure-key-vault}, {@code hashicorp-vault}, {@code aws-secrets-manager}. */
    String provider();

    /** Checks the parameters and credentials WITHOUT network; 400 {@code SECRET_STORE_INVALID} otherwise. */
    void validate(SecretStoreConnection connection);

    /** The parameters that designate THE vault: changing them while values live there would make them unreadable. */
    List<String> storeIdentity();

    /** True if the connection borrows the identity of the graal-api pod (managed identity, default chain). */
    boolean usesAmbientIdentity(SecretStoreConnection connection);

    /** Writes (creates or replaces) the value of secret {@code secretId}, returns its reference in the vault. */
    Mono<String> write(SecretStoreConnection connection, String secretId, String value);

    Mono<String> read(SecretStoreConnection connection, String reference);

    /** Deletes the value; an already absent value is not an error. */
    Mono<Void> delete(SecretStoreConnection connection, String reference);

    /**
     * The probe: writes then reads back a sample value ({@code <prefix>-check}). Vault then deletes it; Azure
     * and AWS keep it (their deletion is soft: recreating it under the same name would fail during the
     * retention).
     */
    Mono<Void> check(SecretStoreConnection connection);
}
