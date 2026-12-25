package graal.systems.system.lake;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import java.time.Duration;
import java.time.Instant;
import java.time.InstantSource;
import java.util.LinkedHashMap;
import java.util.Map;

/** A small bounded map whose entries are forgotten after a delay. In memory: nothing may depend on finding an entry. */
final class ExpiringMap<K, V> {

    private record Kept<V>(V value, Instant until) {
    }

    private final InstantSource clock;
    private final Duration kept;
    private final Map<K, Kept<V>> entries;

    ExpiringMap(InstantSource clock, Duration kept, int bound) {
        this.clock = clock;
        this.kept = kept;
        this.entries = new LinkedHashMap<>(16, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<K, Kept<V>> eldest) {
                return size() > bound;
            }
        };
    }

    synchronized V get(K key) {
        Kept<V> entry = this.entries.get(key);
        if (entry == null) {
            return null;
        }
        if (!entry.until().isAfter(this.clock.instant())) {
            this.entries.remove(key);
            return null;
        }
        return entry.value();
    }

    synchronized void put(K key, V value) {
        this.entries.put(key, new Kept<>(value, this.clock.instant().plus(this.kept)));
    }
}
