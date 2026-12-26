package graal.systems.billing.jdbc;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.billing.adapter.SigningKeyRepositoryAdapter;
import graal.systems.core.date.InstantFactory;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;

/** {@code s_billing.signing_key} (changelog {@code billing-updates-0.4}). */
@Service
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class R2DbcSigningKeyRepositoryAdapterImpl implements SigningKeyRepositoryAdapter {

    private final DatabaseClient databaseClient;
    private final InstantFactory instantFactory;

    @Override
    public Mono<StoredSigningKey> find(String id) {
        return this.databaseClient.sql("select id, certificate, private_key from s_billing.signing_key where id = :id")
                .bind("id", id)
                .map((row, meta) -> new StoredSigningKey(row.get("id", String.class), row.get("certificate", String.class),
                        row.get("private_key", String.class)))
                .one();
    }

    @Override
    public Mono<Void> insertIfAbsent(StoredSigningKey key) {
        return this.databaseClient.sql("""
                        insert into s_billing.signing_key (id, certificate, private_key, created)
                        values (:id, :certificate, :private_key, :created) on conflict (id) do nothing
                        """)
                .bind("id", key.id())
                .bind("certificate", key.certificatePem())
                .bind("private_key", key.sealedPrivateKey())
                .bind("created", this.instantFactory.now())
                .then();
    }

    @Override
    public Mono<Void> replacePrivateKey(String id, String former, String next) {
        return this.databaseClient.sql("update s_billing.signing_key set private_key = :next where id = :id and private_key = :former")
                .bind("id", id)
                .bind("former", former)
                .bind("next", next)
                .then();
    }
}
