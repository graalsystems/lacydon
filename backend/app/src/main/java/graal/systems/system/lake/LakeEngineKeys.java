package graal.systems.system.lake;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Tenant;
import graal.systems.system.adapter.EngineDecisionKeysAdapter;
import org.springframework.beans.factory.ObjectProvider;
import reactor.core.publisher.Mono;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.time.InstantSource;
import java.util.List;
import java.util.regex.Pattern;

/** Is the question really from the engine of this warehouse? The accepted keys are kept a short while. */
class LakeEngineKeys {

    static final Duration KEPT = Duration.ofSeconds(30);
    /** A wrong key may be a rotation the cache has not seen: the row is read again, not more often than this. */
    static final Duration REREAD_AFTER = Duration.ofSeconds(2);
    private static final int BOUND = 1_000;
    /** The identifiers come from the path and go into a key derivation that separates them with a NUL byte. */
    private static final Pattern ID = Pattern.compile("[A-Za-z0-9._-]{1,200}");

    private record Kept(List<String> keys, Instant read) {
    }

    private record Engine(String tenantId, String warehouseId) {
    }

    private final ObjectProvider<EngineDecisionKeysAdapter> source;
    private final InstantSource clock;
    private final ExpiringMap<Engine, Kept> accepted;

    LakeEngineKeys(ObjectProvider<EngineDecisionKeysAdapter> source, InstantSource clock) {
        this.source = source;
        this.clock = clock;
        this.accepted = new ExpiringMap<>(clock, KEPT, BOUND);
    }

    Mono<Boolean> accepts(String tenantId, String warehouseId, String presented) {
        return Mono.defer(() -> {
            EngineDecisionKeysAdapter keys = this.source.getIfAvailable();
            if (keys == null || presented == null || !ID.matcher(tenantId).matches() || !ID.matcher(warehouseId).matches()) {
                return Mono.just(false);
            }
            Engine engine = new Engine(tenantId, warehouseId);
            Kept kept = this.accepted.get(engine);
            if (kept != null && (matches(kept.keys(), presented) || this.clock.instant().isBefore(kept.read().plus(REREAD_AFTER)))) {
                return Mono.just(matches(kept.keys(), presented));
            }
            Tenant tenant = new Tenant();
            tenant.setId(tenantId);
            return keys.decisionKeys(tenant, warehouseId)
                    .defaultIfEmpty(List.of())
                    .map(read -> {
                        this.accepted.put(engine, new Kept(read, this.clock.instant()));
                        return matches(read, presented);
                    });
        });
    }

    /** In constant time for each candidate, and all of them are compared. */
    private static boolean matches(List<String> keys, String presented) {
        byte[] given = presented.getBytes(StandardCharsets.UTF_8);
        boolean found = false;
        for (String key : keys) {
            found |= MessageDigest.isEqual(key.getBytes(StandardCharsets.UTF_8), given);
        }
        return found;
    }
}
