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
 * Réconciliation périodique du realm de la plateforme depuis son export versionné (dette 1 de
 * {@code deploy/CLAUDE.md}, ADR 0034).
 *
 * <p>Le fichier est le ConfigMap {@code graal-keycloak-realm-import} du chart {@code deploy/keycloak},
 * monté dans graal-api SANS {@code subPath} : le kubelet le met à jour sur place (une minute environ)
 * quand le chart change, sans redémarrer aucun pod. Toutes les {@code interval}, la réplique LEADER
 * (même élection que le suivi des runs) relit le fichier et le rapproche du realm vivant par
 * {@link RealmReconciler} — idempotent, configuration seulement, jamais d'utilisateur ni de secret.
 * Keycloak absent ou en démarrage : un WARN, et le tour suivant réessaie.</p>
 *
 * <p>{@code graal.keycloak.realm-sync.file} vide : coupé (boucle locale, installations sans le chart
 * Keycloak).</p>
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
     * {@code extraRedirectUris} (CSV d'URI exactes) : ajoutées au client {@code uiClientId} de TOUS les
     * realms (cf. {@link UiClientRedirects}). Vide : rien n'est fait de plus.
     * {@code consoleUrls} (CSV, {@code keycloak.ui-redirect-uris} : l'hôte applicatif puis ses alias, ADR 0128) :
     * redirection, origine web et retour de déconnexion ajoutés au même client de TOUS les realms
     * (cf. {@link UiClientConsoleUrls}) — c'est ce qui fait suivre un changement d'hôte aux realms existants.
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

    /** Un tour : rien hors du leader ; sinon le fichier relu et rapproché. Rend les changements faits. */
    List<String> syncOnce(RealmAdmin admin) throws Exception {
        if (!this.leadership.isLeader()) {
            return List.of();
        }
        List<String> changes = new java.util.ArrayList<>();
        JsonNode export = null;
        try {
            export = this.mapper.readTree(Files.readString(Path.of(this.file)));
        } catch (NoSuchFileException e) {
            log.warn("realm : export {} absent (ConfigMap graal-keycloak-realm-import non monté ?) — rien rapproché", this.file);
        }
        if (export != null) {
            changes.addAll(RealmReconciler.reconcile(export, admin, this.uiClientId, this.extraRedirectUris, this.consoleUrls));
        }
        changes.addAll(UiClientRedirects.extend(admin, this.uiClientId, this.extraRedirectUris));
        changes.addAll(UiClientConsoleUrls.converge(admin, this.uiClientId, this.consoleUrls));
        if (export == null) {
            changes.forEach(c -> log.info("realm rapproché : {}", c));
            return changes;
        }
        if (changes.isEmpty()) {
            log.debug("realm {} : conforme à l'export", export.path("realm").asString(""));
        } else {
            changes.forEach(c -> log.info("realm rapproché de l'export : {}", c));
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
            log.info("realm : réconciliation depuis l'export coupée (keycloak.realm-sync.file vide)");
            return;
        }
        log.info("realm : réconciliation depuis {} toutes les {} (leader seulement) ; URL de console admises par {} dans chaque realm : {}",
                this.file, this.interval, this.uiClientId, this.consoleUrls);
        this.loop = Flux.interval(Duration.ofSeconds(20), this.interval, Schedulers.boundedElastic())
                .onBackpressureDrop()
                .concatMap(t -> Blocking.call(() -> syncOnce(admin()))
                        .onErrorResume(e -> {
                            log.warn("realm : réconciliation impossible ce tour-ci : {}", e.toString());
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
