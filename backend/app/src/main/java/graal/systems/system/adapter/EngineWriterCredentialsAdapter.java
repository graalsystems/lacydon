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

import java.util.List;

/**
 * Outbound port (ADR 0104, lot 2, D3): the WRITE account of a dedicated Trino ({@code table} output of SQL
 * jobs), limited by the engine rules to the {@code t_<tenant>} schema of the {@code iceberg} catalog, and
 * the internal READ account of graal-api. Their passwords are derived from graal-api's signing key AND from
 * the generation of the engine secret (ADR 0113, follow-up 2), never stored; implemented by {@code
 * graal.systems.system.iceberg.DedicatedIcebergCatalogs}.
 *
 * <p>Passwords are returned by a FRESH read of the generation, at each connection: after a rotation (resume
 * of a stopped engine, {@code POST …/rotate}), graal-api never connects with a stale generation. Candidates
 * follow the current generation (the previous one, then generation 0): graal-api only tries them on an
 * AUTHENTICATION refusal, for the time it takes an engine that is restarting, or deployed before follow-up
 * 2, to carry the Secret of the current generation. The engine itself only knows the hashes of ITS
 * generation.</p>
 */
public interface EngineWriterCredentialsAdapter {

    /** The lake catalog in the engine. */
    String catalog();

    /** The name of the write account. */
    String writerUser();

    /**
     * The candidate passwords of the write account of THIS warehouse, current generation first (never empty when
     * the REST catalog is served); empty without a REST catalog.
     */
    Mono<List<String>> writerPasswords(Tenant tenant, String dataWarehouseId);

    /** The name of the internal READ account (SELECT only on the tenant's schema). */
    default String readerUser() {
        return "graal_reader";
    }

    /**
     * The candidate passwords of the read account of THIS warehouse, current generation first; empty without a
     * REST catalog. The caller only uses them AFTER having checked the user's {@code /catalog/read} permission.
     */
    default Mono<List<String>> readerPasswords(Tenant tenant, String dataWarehouseId) {
        return Mono.just(List.of());
    }
}
