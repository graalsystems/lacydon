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
 * Pose le client {@code graal-cli} ({@link CliClient}, lot KG2b) dans les realms de locataires EXISTANTS — la création d'un
 * locataire ne le pose que sur les nouveaux. Même patron que {@link PlatformAdminFederationSync} : leader seulement, premier
 * tour une minute après le démarrage puis toutes les {@code interval}, idempotent (rien n'est écrit sur un realm conforme),
 * un realm en défaut n'arrête pas les suivants, ni {@code master} ni le realm {@code admin} de la plateforme. Coupé avec
 * {@code keycloak.cli-client-sync.enabled=false} ou {@code keycloak.cli-client-id} vide. Seconde revue de DK1 (2026-12-07) :
 * le même tour réserve à {@code admin} l'édition du nom des comptes ({@link UsernameNotEditable}) — même avec
 * {@code keycloak.cli-client-id} vide (un principal Kerberos naît aussi d'un compte créé d'avance, DK1).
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
            if (!this.clientId.isEmpty()) {
                try {
                    CliClient.ensure(client.realm(name), this.clientId).forEach(c -> changes.add(name + " : " + c));
                } catch (RuntimeException e) {
                    log.warn("realm {} : client {} non rapproché ce tour-ci : {}", name, this.clientId, e.toString());
                }
            }
            try {
                UsernameNotEditable.ensure(client.realm(name)).forEach(c -> changes.add(name + " : " + c));
            } catch (RuntimeException e) {
                log.warn("realm {} : nom des comptes non rapproché ce tour-ci : {}", name, e.toString());
            }
        }
        changes.forEach(c -> log.info("client de la CLI rapproché : {}", c));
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
                            log.warn("client de la CLI : tour impossible : {}", e.toString());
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
