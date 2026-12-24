package graal.systems.tenant.identity.keycloak;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.SharedConstants;
import graal.systems.core.reactive.Blocking;
import graal.systems.jdbc.cluster.LeaderElection;
import lombok.extern.slf4j.Slf4j;
import org.keycloak.admin.client.Keycloak;
import org.keycloak.representations.idm.RealmRepresentation;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Component;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

/**
 * Sets up the {@code graal-cli} client ({@link CliClient}, lot KG2b) in EXISTING tenant realms — creating a
 * tenant only sets it up on new ones. Same pattern as {@link PlatformAdminFederationSync}: leader only, first
 * round one minute after start-up then every {@code interval}, idempotent (nothing is written on a compliant
 * realm), a failing realm does not stop the following ones, neither {@code master} nor the platform's {@code
 * admin} realm. Turned off with {@code keycloak.cli-client-sync.enabled=false} or an empty {@code
 * keycloak.cli-client-id}. Second review of DK1 (2026-12-07): the same round reserves the editing of account
 * names to {@code admin} ({@link UsernameNotEditable}) — even with an empty {@code keycloak.cli-client-id} (a
 * Kerberos principal also comes from an account created in advance, DK1).
 */
@Slf4j
@Component
public class CliClientSync implements SmartLifecycle {

    private final ObjectProvider<Keycloak> keycloak;
    private final LeaderElection leadership;
    private final boolean enabled;
    private final Duration interval;
    private final String clientId;
    private volatile Disposable loop;

    @Autowired
    public CliClientSync(ObjectProvider<Keycloak> keycloak, ObjectProvider<LeaderElection> leadership,
                         @Value("${keycloak.cli-client-sync.enabled:true}") boolean enabled,
                         @Value("${keycloak.cli-client-sync.interval:PT10M}") Duration interval,
                         @Value("${keycloak.cli-client-id:graal-cli}") String clientId) {
        this.keycloak = keycloak;
        this.leadership = leadership.getIfAvailable(() -> LeaderElection.ALWAYS);
        this.enabled = enabled;
        this.interval = interval;
        this.clientId = clientId == null ? "" : clientId.trim();
    }

    /** One round. Returns the changes made ("realm: ..."). */
    List<String> syncOnce(Keycloak client) {
        List<String> changes = new ArrayList<>();
        if (!this.leadership.isLeader()) {
            return changes;
        }
        for (RealmRepresentation realm : client.realms().findAll()) {
            String name = realm.getRealm();
            if ("master".equals(name) || SharedConstants.ADMIN_REALM.equals(name)) {
                continue;
            }
            if (!this.clientId.isEmpty()) {
                try {
                    CliClient.ensure(client.realm(name), this.clientId).forEach(c -> changes.add(name + ": " + c));
                } catch (RuntimeException e) {
                    log.warn("realm {}: client {} not reconciled this round: {}", name, this.clientId, e.toString());
                }
            }
            try {
                UsernameNotEditable.ensure(client.realm(name)).forEach(c -> changes.add(name + ": " + c));
            } catch (RuntimeException e) {
                log.warn("realm {}: account names not reconciled this round: {}", name, e.toString());
            }
        }
        changes.forEach(c -> log.info("CLI client reconciled: {}", c));
        return changes;
    }

    @Override
    public void start() {
        if (!this.enabled || this.keycloak.getIfAvailable() == null) {
            return;
        }
        this.loop = Flux.interval(Duration.ofSeconds(60), this.interval, Schedulers.boundedElastic())
                .onBackpressureDrop()
                .concatMap(t -> Blocking.call(() -> syncOnce(this.keycloak.getObject()))
                        .onErrorResume(e -> {
                            log.warn("CLI client: round impossible: {}", e.toString());
                            return Mono.empty();
                        }), 1)
                .subscribe();
    }

    @Override
    public void stop() {
        Disposable current = this.loop;
        if (current != null) {
            current.dispose();
            this.loop = null;
        }
    }

    @Override
    public boolean isRunning() {
        return this.loop != null && !this.loop.isDisposed();
    }
}
