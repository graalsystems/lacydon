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
 * Reconciles EXISTING tenant realms: they receive the role and the IdP mapper of
 * {@link PlatformAdminFederation}, and the OIDC configuration of their {@code admin} IdP is put back
 * in order (creating a tenant only sets them up on new ones).
 * Idempotent, leader only, a failing realm does not stop the following ones. Turned off with
 * {@code keycloak.platform-admin-sync.enabled=false}.
 */
@Slf4j
@Component
public class PlatformAdminFederationSync implements SmartLifecycle {

    private final ObjectProvider<Keycloak> keycloak;
    private final LeaderElection leadership;
    private final boolean enabled;
    private final Duration interval;
    private final PlatformAdminFederation.Endpoints endpoints;
    private volatile Disposable loop;

    @Autowired
    public PlatformAdminFederationSync(ObjectProvider<Keycloak> keycloak, ObjectProvider<LeaderElection> leadership,
                                       @Value("${keycloak.platform-admin-sync.enabled:true}") boolean enabled,
                                       @Value("${keycloak.platform-admin-sync.interval:PT10M}") Duration interval,
                                       @Value("${keycloak.auth-endpoint:}") String publicBase,
                                       @Value("${keycloak.backchannel-endpoint:}") String backchannelBase,
                                       @Value("${keycloak.federated-client-id:}") String clientId,
                                       @Value("${keycloak.federated-client-secret:}") String clientSecret) {
        this(keycloak, leadership, enabled, interval,
                new PlatformAdminFederation.Endpoints(publicBase, backchannelBase, clientId, clientSecret));
    }

    PlatformAdminFederationSync(ObjectProvider<Keycloak> keycloak, ObjectProvider<LeaderElection> leadership,
                                boolean enabled, Duration interval, PlatformAdminFederation.Endpoints endpoints) {
        this.keycloak = keycloak;
        this.leadership = leadership.getIfAvailable(() -> LeaderElection.ALWAYS);
        this.enabled = enabled;
        this.interval = interval;
        this.endpoints = endpoints;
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
            try {
                PlatformAdminFederation.ensure(client.realm(name), this.endpoints).forEach(c -> changes.add(name + ": " + c));
            } catch (RuntimeException e) {
                log.warn("realm {}: platform administrator federation not reconciled this round: {}", name, e.toString());
            }
        }
        changes.forEach(c -> log.info("platform administrator federation reconciled: {}", c));
        return changes;
    }

    @Override
    public void start() {
        if (!this.enabled || this.keycloak.getIfAvailable() == null) {
            return;
        }
        this.loop = Flux.interval(Duration.ofSeconds(45), this.interval, Schedulers.boundedElastic())
                .onBackpressureDrop()
                .concatMap(t -> Blocking.call(() -> syncOnce(this.keycloak.getObject()))
                        .onErrorResume(e -> {
                            log.warn("platform administrator federation: pass impossible: {}", e.toString());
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
