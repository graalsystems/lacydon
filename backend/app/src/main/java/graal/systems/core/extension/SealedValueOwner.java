package graal.systems.core.extension;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/**
 * The values an add-on module sealed with {@link graal.systems.core.adapter.TenantSecretStore} and keeps in its own
 * tables (ADR 0130). Zero or more beans.
 *
 * <p>The rotation of the root key (ADR 0039) walks through the tables of the platform by name and cannot know those of a
 * module. Without this bean, a value of the module stays under the old root, the rotation says it is complete, and the
 * value is lost the day the operator removes that root.</p>
 */
public interface SealedValueOwner {

    /**
     * A sealed value as it is stored.
     *
     * @param tenantId the tenant it was sealed for
     * @param key      the key it was sealed with
     * @param place    the table and the row, for the log: never the value
     * @param sealed   what the table holds
     */
    record SealedValue(String tenantId, String key, String place, String sealed) {

        /** The value stays out of anything that prints this record. */
        @Override
        public String toString() {
            return "SealedValue[" + this.place + "]";
        }
    }

    /** Every sealed value of the module, for all tenants. An error counts as a value that could not be taken over. */
    Flux<SealedValue> sealedValues();

    /**
     * Writes {@code resealed} in place of {@code value.sealed()}, on the condition that the table still holds it: a
     * concurrent write wins, and the next pass takes it over. Answers whether the row was written.
     */
    Mono<Boolean> replace(SealedValue value, String resealed);
}
