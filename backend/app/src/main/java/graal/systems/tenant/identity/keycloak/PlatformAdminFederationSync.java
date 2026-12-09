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
 * Rapproche les realms de locataires EXISTANTS : ils recoivent le role et le mappeur d'IdP de
 * {@link PlatformAdminFederation}, et la configuration OIDC de leur IdP {@code admin} est remise
 * d'aplomb (la creation d'un locataire ne les pose que sur les nouveaux).
 * Idempotent, leader seulement, un realm en defaut n'arrete pas les suivants. Coupe avec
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

    /** Un tour. Rend les changements faits (« realm : ... »). */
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
                PlatformAdminFederation.ensure(client.realm(name), this.endpoints).forEach(c -> changes.add(name + " : " + c));
            } catch (RuntimeException e) {
                log.warn("realm {} : federation administrateur plateforme non rapprochee ce tour-ci : {}", name, e.toString());
            }
        }
        changes.forEach(c -> log.info("federation administrateur plateforme rapprochee : {}", c));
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
                            log.warn("federation administrateur plateforme : tour impossible : {}", e.toString());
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
