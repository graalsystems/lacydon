package graal.systems.system.adapter;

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
import java.util.Optional;
import java.util.Set;

/**
 * Outbound port (ADR 0104, lot 2, D2): the {@code iceberg} catalog of a DEDICATED Trino, which the engine
 * reads and writes through graal-api's relay to Polaris, under a principal OWNED by the warehouse.
 * Implemented by {@code graal.systems.system.iceberg.DedicatedIcebergCatalogs}.
 */
public interface DedicatedEngineCatalogAdapter {

    /** The key of the engine Secret that carries {@code client_id:client_secret} (base64). */
    String CREDENTIAL_KEY = "iceberg-credential";
    /** The WRITE account of the engine ({@code table} output of SQL jobs), limited to {@code t_<tenant>}. */
    String WRITER_USER = "graal_writer";
    /** The internal READ account of graal-api (SELECT only on {@code t_<tenant>}), never handed to a user. */
    String READER_USER = "graal_reader";

    /** The key of the engine Secret that carries the {@code opa.context-file} (base64), ADR 0133. */
    String DECISIONS_KEY = "opa-context.properties";

    /**
     * Where an engine asks before each read, and the key that proves it is the one asking (ADR 0133). {@code metadata}:
     * the sessions of the lake may also read the lists a SQL driver reads, {@code system.jdbc} (ADR 0139).
     */
    record Decisions(String url, String key, boolean metadata) {
        public Decisions(String url, String key) {
            this(url, key, false);
        }

        @Override
        public String toString() {
            return "Decisions[url=" + this.url + "]";
        }
    }

    /**
     * What the engine receives: the template model, {@code client_id:client_secret}, the password of the write
     * account and the {@code host:port} destinations (the RGW; the relay is opened per pod). {@code decisions}:
     * {@code null} when the engine is not to ask graal-api before reading.
     */
    record Resolved(Map<String, Object> model, String credential, String writerPassword, String readerPassword,
                    Set<String> destinations, Decisions decisions) {

        public Resolved(Map<String, Object> model, String credential, String writerPassword, String readerPassword,
                        Set<String> destinations) {
            this(model, credential, writerPassword, readerPassword, destinations, null);
        }

        public Resolved withoutDecisions() {
            return new Resolved(this.model, this.credential, this.writerPassword, this.readerPassword, this.destinations, null);
        }

        @Override
        public String toString() {
            return "Resolved[model=" + this.model + ", destinations=" + this.destinations + "]";
        }
    }

    /** The resolved catalog, or empty when the platform does not serve the lake through Polaris. */
    Mono<Optional<Resolved>> resolve(Tenant tenant, String dwhId);

    /**
     * Like {@link #resolve}, after having RAISED the generation of the engine secret (ADR 0113 review, item 4):
     * the old secret is refused as soon as this returns. Called when a stopped engine is resumed. By default,
     * without rotation.
     */
    default Mono<Optional<Resolved>> rotate(Tenant tenant, String dwhId) {
        return resolve(tenant, dwhId);
    }

    /** The current generation of the engine secret (read back from the database); 0 by default. */
    default Mono<Integer> generation(Tenant tenant, String dwhId) {
        return Mono.just(0);
    }

    /**
     * Like {@link #rotate(Tenant, String)}, but ONLY if the generation still equals {@code expected} (rotation
     * of a RUNNING engine, review of 2026-11-11); otherwise 409 {@code DATAWAREHOUSE_ROTATION_IN_PROGRESS}: two
     * simultaneous rotations do not raise the generation twice.
     */
    default Mono<Optional<Resolved>> rotate(Tenant tenant, String dwhId, int expected) {
        return rotate(tenant, dwhId);
    }

    /** Puts generation {@code from} back to {@code to} (Secret not rewritten after the raise); no effect by default. */
    default Mono<Void> restoreGeneration(Tenant tenant, String dwhId, int from, int to) {
        return Mono.empty();
    }

    /** Creates (or repairs) the principal owned by the warehouse; without a REST catalog, no effect. */
    Mono<Void> ensurePrincipal(Tenant tenant, String dwhId);

    /** Deletes the principal with the warehouse; a failure is logged, it does not prevent the deletion. */
    Mono<Void> dropPrincipal(Tenant tenant, String dwhId);
}
