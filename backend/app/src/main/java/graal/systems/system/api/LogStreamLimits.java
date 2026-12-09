// SPDX-License-Identifier: Apache-2.0
package graal.systems.system.api;

import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;

/**
 * Plafonds des journaux en direct ouverts sur CETTE réplique : par utilisateur, par locataire, au
 * total. Chaque flux relit le journal du run toutes les secondes (RunLogStream) : sans plafond, un
 * onglet oublié par dizaines suffirait à charger l'apiserver. Au-delà : 429, et la console relit
 * alors le journal par curseur, à 5 s.
 *
 * <p>Un bail jamais rendu (réponse abandonnée avant l'abonnement au corps) expire après
 * {@link #MAX_DURATION} : il ne bloque pas un utilisateur pour toujours.
 *
 * <p>À l'arrêt de la réplique ({@link #close()}), les flux ouverts se terminent sans « end » : le
 * client se reconnecte aussitôt avec Last-Event-ID, sur une réplique vivante. Sinon l'arrêt
 * gracieux attend la fin de chaque run suivi, puis coupe tout à l'échéance.
 */
final class LogStreamLimits {

    /** Durée de vie d'un flux ; le client se reconnecte ensuite avec Last-Event-ID. */
    static final Duration MAX_DURATION = Duration.ofMinutes(30);

    static final int PER_USER = 5;
    static final int PER_TENANT = 50;
    static final int PER_REPLICA = 200;

    final class Lease {
        private final String tenant;
        private final String user;
        private final Instant expires;
        private final AtomicBoolean released = new AtomicBoolean();

        private Lease(String tenant, String user, Instant expires) {
            this.tenant = tenant;
            this.user = user;
            this.expires = expires;
        }

        void release() {
            if (released.compareAndSet(false, true)) {
                leases.remove(this);
            }
        }
    }

    private final Map<Lease, Boolean> leases = new ConcurrentHashMap<>();
    private final Sinks.Empty<Void> closing = Sinks.empty();

    synchronized Optional<Lease> acquire(String tenant, String user) {
        Instant now = Instant.now();
        leases.keySet().removeIf(l -> l.expires.isBefore(now));
        long byUser = leases.keySet().stream().filter(l -> l.tenant.equals(tenant) && l.user.equals(user)).count();
        long byTenant = leases.keySet().stream().filter(l -> l.tenant.equals(tenant)).count();
        if (byUser >= PER_USER || byTenant >= PER_TENANT || leases.size() >= PER_REPLICA) {
            return Optional.empty();
        }
        Lease lease = new Lease(tenant, user, now.plus(MAX_DURATION).plus(Duration.ofMinutes(1)));
        leases.put(lease, Boolean.TRUE);
        return Optional.of(lease);
    }

    /** Termine quand la réplique s'arrête. */
    Mono<Void> closing() {
        return closing.asMono();
    }

    void close() {
        closing.tryEmitEmpty();
    }

    String describe() {
        return PER_USER + " per user, " + PER_TENANT + " per tenant";
    }

    int open() {
        return leases.size();
    }
}
