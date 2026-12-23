package graal.systems.system.storage.secret.external;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

/**
 * The marker of the scan of external vaults (ADR 0095): {@code SecretStorageConfig} scans this package. The
 * three providers go there; a fourth one too.
 */
public final class ExternalSecretStoreAdapters {

    private ExternalSecretStoreAdapters() {
    }
}
