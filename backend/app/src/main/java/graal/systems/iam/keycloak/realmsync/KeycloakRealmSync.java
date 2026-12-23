package graal.systems.iam.keycloak.realmsync;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.reactive.Blocking;
import graal.systems.jdbc.cluster.LeaderElection;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.keycloak.admin.client.Keycloak;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Component;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;

/**
 * Periodic reconciliation of the platform realm from its versioned export (debt 1 of
 * {@code deploy/CLAUDE.md}, ADR 0034).
 *
 * <p>The file is the ConfigMap {@code graal-keycloak-realm-import} of the {@code deploy/keycloak} chart,
 * mounted in graal-api WITHOUT {@code subPath}: the kubelet updates it in place (about a minute)
 * when the chart changes, without restarting any pod. Every {@code interval}, the LEADER replica
 * (same election as run monitoring) re-reads the file and reconciles it with the live realm through
 * {@link RealmReconciler} — idempotent, configuration only, never a user or a secret.
 * Keycloak absent or starting up: a WARN, and the next round retries.</p>
 *
 * <p>Empty {@code graal.keycloak.realm-sync.file}: turned off (local loop, installations without the Keycloak
 * chart).</p>
 */
@Slf4j
@Component
public class KeycloakRealmSync implements SmartLifecycle {

    private final ObjectProvider<Keycloak> keycloak;
    private final LeaderElection leadership;
    private final String file;
    private final Duration interval;
    private final String serverUrl;
    private final String uiClientId;
    private final List<String> extraRedirectUris;
    private final List<String> consoleUrls;
    private final ObjectMapper mapper = JsonMapper.builder().build();
    private volatile Disposable loop;

    public KeycloakRealmSync(ObjectProvider<Keycloak> keycloak, ObjectProvider<LeaderElection> leadership,
                             String file, Duration interval, String serverUrl) {
        this(keycloak, leadership, file, interval, serverUrl, "", "", "");
    }

    /**
     * {@code extraRedirectUris} (CSV of exact URIs): added to the {@code uiClientId} client of ALL the
     * realms (cf. {@link UiClientRedirects}). Empty: nothing more is done.
     * {@code consoleUrls} (CSV, {@code keycloak.ui-redirect-uris}: the application host then its aliases, ADR 0128):
     * redirect, web origin and logout return added to the same client of ALL the realms
     * (cf. {@link UiClientConsoleUrls}) — this is what makes existing realms follow a change of host.
     */
    @Autowired
    public KeycloakRealmSync(ObjectProvider<Keycloak> keycloak, ObjectProvider<LeaderElection> leadership,
                             @Value("${keycloak.realm-sync.file:}") String file,
                             @Value("${keycloak.realm-sync.interval:PT2M}") Duration interval,
                             @Value("${keycloak.backchannel-endpoint:}") String serverUrl,
                             @Value("${keycloak.ui-client-id:}") String uiClientId,
                             @Value("${keycloak.ui-extra-redirect-uris:}") String extraRedirectUris,
                             @Value("${keycloak.ui-redirect-uris:}") String consoleUrls) {
        this.keycloak = keycloak;
        this.leadership = leadership.getIfAvailable(() -> LeaderElection.ALWAYS);
        this.file = file;
        this.interval = interval;
        this.serverUrl = serverUrl;
        this.uiClientId = StringUtils.defaultIfBlank(uiClientId, "graal-ui").trim();
        this.extraRedirectUris = java.util.Arrays.stream(extraRedirectUris == null ? new String[0] : extraRedirectUris.split(","))
                .map(String::trim).filter(u -> !u.isEmpty()).distinct().toList();
        this.consoleUrls = UiClientConsoleUrls.parse(consoleUrls);
    }

    boolean enabled() {
        return StringUtils.isNotBlank(this.file) && StringUtils.isNotBlank(this.serverUrl);
    }

    /** A round: nothing off the leader; otherwise the file re-read and reconciled. Returns the changes made. */
    List<String> syncOnce(RealmAdmin admin) throws Exception {
        if (!this.leadership.isLeader()) {
            return List.of();
        }
        List<String> changes = new java.util.ArrayList<>();
        JsonNode export = null;
        try {
            export = this.mapper.readTree(Files.readString(Path.of(this.file)));
        } catch (NoSuchFileException e) {
            log.warn("realm: export {} missing (ConfigMap graal-keycloak-realm-import not mounted?) — nothing reconciled", this.file);
        }
        if (export != null) {
            changes.addAll(RealmReconciler.reconcile(export, admin, this.uiClientId, this.extraRedirectUris, this.consoleUrls));
        }
        changes.addAll(UiClientRedirects.extend(admin, this.uiClientId, this.extraRedirectUris));
        changes.addAll(UiClientConsoleUrls.converge(admin, this.uiClientId, this.consoleUrls));
        if (export == null) {
            changes.forEach(c -> log.info("realm reconciled: {}", c));
            return changes;
        }
        if (changes.isEmpty()) {
            log.debug("realm {}: matches the export", export.path("realm").asString(""));
        } else {
            changes.forEach(c -> log.info("realm reconciled from the export: {}", c));
        }
        return changes;
    }

    private RealmAdmin admin() {
        Keycloak client = this.keycloak.getObject();
        return new HttpRealmAdmin(this.serverUrl, () -> client.tokenManager().getAccessTokenString(), this.mapper);
    }

    @Override
    public void start() {
        if (!enabled()) {
            log.info("realm: reconciliation from the export disabled (keycloak.realm-sync.file empty)");
            return;
        }
        log.info("realm: reconciliation from {} every {} (leader only); console URLs allowed by {} in every realm: {}",
                this.file, this.interval, this.uiClientId, this.consoleUrls);
        this.loop = Flux.interval(Duration.ofSeconds(20), this.interval, Schedulers.boundedElastic())
                .onBackpressureDrop()
                .concatMap(t -> Blocking.call(() -> syncOnce(admin()))
                        .onErrorResume(e -> {
                            log.warn("realm: reconciliation impossible this round: {}", e.toString());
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
