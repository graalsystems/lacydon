package graal.systems.app.audit;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.app.disabled.ContractOperations;
import graal.systems.app.telemetry.RequestIdWebFilter;
import graal.systems.core.InternalAuthentication;
import graal.systems.core.InternalException;
import graal.systems.core.SignatureAuthenticationToken;
import graal.systems.core.date.InstantFactory;
import graal.systems.iam.AuditAction;
import graal.systems.iam.port.AuditActionManagerInputPort;
import graal.systems.security.audit.AuditTrail;
import graal.systems.security.rbac.AbstractRbacService;
import graal.systems.core.metrics.GraalMeter;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;
import org.reactivestreams.Publisher;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.Ordered;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.http.server.reactive.ServerHttpResponse;
import org.springframework.http.server.reactive.ServerHttpResponseDecorator;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.time.temporal.ChronoUnit;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Pattern;

/**
 * <strong>Le point d'ecriture UNIQUE du journal d'audit des actions</strong> (R2.4, revue du
 * 2026-09-28 §1.10) : une ligne {@code s_iam.audit_action} par operation d'ECRITURE de l'API
 * ({@code POST}, {@code PUT}, {@code PATCH}, {@code DELETE} sous {@code /api/v1}) et par REFUS du
 * RBAC, quelle que soit la methode.
 *
 * <h2>Ou, et pourquoi la</h2>
 * <p>Un {@link WebFilter} d'ordre {@value #ORDER}, donc APRES la chaine de securite
 * ({@code WebFilterChainProxy}, ordre -100) : le contexte de securite est pose, l'appelant est
 * connu. Aucun handler n'a a s'en souvenir. La ligne est ecrite au moment ou la reponse part
 * ({@code beforeCommit}), y compris quand c'est un gestionnaire d'erreurs qui l'ecrit — c'est la
 * seule facon de connaitre le statut d'une requete en erreur, les {@code WebExceptionHandler}
 * s'executant hors de la chaine des filtres.</p>
 *
 * <h2>Ce qui est ecrit, ce qui ne l'est jamais</h2>
 * <ul>
 *   <li>qui : type ({@code USER} = jeton de la console, {@code CLIENT} = tout autre jeton — agent
 *       MCP, Application, identite —, {@code DEVICE}), identifiant sous lequel le RBAC le verifie,
 *       nom d'utilisateur ou client, {@code azp} ;</li>
 *   <li>quoi : operation du contrat, action ({@code /job/create}), ressource, projet, methode,
 *       chemin <strong>sans sa query</strong> ; pour une creation reussie, l'{@code id} lu dans la
 *       reponse (le seul champ lu d'un corps) ;</li>
 *   <li>resultat : {@code ALLOWED} ou {@code DENIED} (refus RBAC), statut HTTP ; identifiant de
 *       requete = le {@code traceId} de la requete, celui de l'en-tete de reponse {@code X-Request-Id}
 *       ({@link RequestIdWebFilter} ; sans trace, l'identifiant de Reactor Netty) — depuis le 2026-10-19,
 *       l'en-tete {@code X-Request-ID} de l'APPELANT n'est plus repris (il le choisissait) ; IP depuis
 *       {@code X-Real-IP} (regle 10 : jamais {@code X-Forwarded-For}).</li>
 *   <li><strong>Jamais</strong> : corps de requete, query, en-tete, jeton, secret.</li>
 * </ul>
 *
 * <h2>Rien ne se perd sous charge (F8.10, 2026-10-10)</h2>
 * <p>La reponse <strong>attend</strong> sa ligne : l'insertion est le {@code beforeCommit} de la
 * reponse, rien ne part vers l'appelant avant que la ligne soit validee en base. Sous charge, la
 * requete attend une connexion du pool R2DBC comme toute autre lecture — elle ralentit, elle ne
 * perd plus sa trace (avant le 2026-10-10 : ecriture lancee sans etre attendue, ABANDONNEE au-dela
 * de 256 en cours). Une erreur transitoire (pool epuise, verrou, coupure) est retentee
 * {@value #RETRIES} fois avec un recul. Une perte reste possible si la base est indisponible au-dela
 * des reprises : elle se voit (log {@code ERROR} qui porte la ligne ENTIERE en JSON, prefixe
 * {@code AUDIT_LOST}, donc dans Loki ; compteur {@code graal.audit.actions{outcome="lost"}}) et la
 * reponse part quand meme — l'effet d'une ecriture a deja eu lieu, la refuser mentirait.
 * Seule exception : un client qui coupe avant la reponse ({@code 499}), dont la ligne est ecrite
 * sans etre attendue (il n'y a plus de reponse a retenir).</p>
 *
 * <h2>Lectures (F8.10, 2026-10-10)</h2>
 * <p>Chaque {@code GET}/{@code HEAD} authentifie sous {@code /api/v1} laisse sa ligne
 * ({@code kind = READ}), autorisee ou non : qui a lu quoi, quand, depuis ou. Coupable par
 * {@code graal.audit.reads.enabled} ({@code GRAAL_AUDIT_READS}, {@code true} par defaut) ; coupe,
 * seules les lectures REFUSEES restent journalisees, comme avant.</p>
 *
 * <h2>Acteur</h2>
 * <p>{@code actor} : {@code HUMAN} (jeton d'utilisateur), {@code AGENT} (jeton de client : serveur
 * MCP, Application, identite de job), {@code DEVICE} (appareil signe) — toujours deduit du JETON
 * verifie, jamais d'un en-tete que l'appelant poserait.</p>
 *
 * <h2>Ce qui n'est pas journalise</h2>
 * <p>Les requetes anonymes (routes publiques {@code POST /devices}, {@code POST /tickets}) : leur
 * locataire n'est qu'un en-tete que n'importe qui pose, les ecrire laisserait un anonyme remplir le
 * journal de n'importe quel locataire. Les 401 de la chaine de securite ne parviennent pas jusqu'ici.
 * {@code POST /client-errors} (2026-10-23) : de la telemetrie de la console, pas une action sur une
 * ressource ; chaque rapport a deja sa ligne de journal, son compteur ({@code graal.client.errors}) et
 * son plafond de debit — l'auditer ajouterait jusqu'a 30 lignes par minute et par replique sans rien
 * dire de qui a fait quoi.</p>
 */
@Slf4j
@Component
public class AuditActionWebFilter implements WebFilter, Ordered {

    public static final int ORDER = 0;

    static final String PREFIX = ContractOperations.PREFIX + "/";
    static final Set<HttpMethod> WRITES = Set.of(HttpMethod.POST, HttpMethod.PUT, HttpMethod.PATCH, HttpMethod.DELETE);

    /** Telemetrie de la console, hors du journal d'audit (voir la Javadoc de la classe). */
    static final String CLIENT_ERRORS = PREFIX + "client-errors";

    /** Statut ecrit quand le client coupe avant la reponse (convention NGINX). */
    static final int CLIENT_CLOSED_REQUEST = 499;

    private static final Pattern IP_LITERAL = Pattern.compile("^[0-9A-Fa-f:.]{2,45}$");
    private static final int MAX_PEEK_BYTES = 64 * 1024;
    private static final JsonMapper JSON = JsonMapper.builder().build();
    static final Set<HttpMethod> READS = Set.of(HttpMethod.GET, HttpMethod.HEAD);
    /** Reprises d'une insertion en erreur transitoire, avant de declarer la ligne perdue. */
    static final int RETRIES = 3;

    private final ObjectProvider<AuditActionManagerInputPort> auditActions;
    private final InstantFactory instantFactory;
    private final AuditRoutes routes;
    private final boolean trustRealIp;
    private final boolean journalReads;

    private final AtomicInteger inFlight = new AtomicInteger();
    private final AtomicLong recorded = new AtomicLong();
    private final AtomicLong lost = new AtomicLong();
    private final Counter recordedCounter;
    private final Counter lostCounter;

    public AuditActionWebFilter(ObjectProvider<AuditActionManagerInputPort> auditActions,
                                InstantFactory instantFactory,
                                ObjectProvider<MeterRegistry> meterRegistry,
                                @Value("${graal.audit.trust-x-real-ip:true}") boolean trustRealIp,
                                @Value("${graal.audit.reads.enabled:true}") boolean journalReads) {
        this.auditActions = auditActions;
        this.instantFactory = instantFactory;
        this.routes = AuditRoutes.fromContract();
        this.trustRealIp = trustRealIp;
        this.journalReads = journalReads;
        MeterRegistry registry = meterRegistry.getIfAvailable();
        this.recordedCounter = registry == null ? null : GraalMeter.AUDIT_ACTIONS.counter(registry, "recorded");
        this.lostCounter = registry == null ? null : GraalMeter.AUDIT_ACTIONS.counter(registry, "lost");
    }

    @Override
    public int getOrder() {
        return ORDER;
    }

    /** Lignes ecrites depuis le demarrage (pour les tests et le diagnostic). */
    public long recordedCount() {
        return this.recorded.get();
    }

    /** Ecritures en cours (diagnostic : le pool R2DBC les borne, plus aucun abandon). */
    public int inFlight() {
        return this.inFlight.get();
    }

    /** Lignes PERDUES depuis le demarrage : base indisponible au-dela des reprises. */
    public long lostCount() {
        return this.lost.get();
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
        ServerHttpRequest request = exchange.getRequest();
        String path = request.getPath().pathWithinApplication().value();
        if (!path.startsWith(PREFIX)
                || (HttpMethod.POST.equals(request.getMethod()) && CLIENT_ERRORS.equals(path))) {
            return chain.filter(exchange);
        }
        boolean write = WRITES.contains(request.getMethod());
        boolean read = this.journalReads && READS.contains(request.getMethod());
        AuditTrail trail = new AuditTrail();
        AtomicReference<Authentication> caller = new AtomicReference<>();
        AtomicBoolean finished = new AtomicBoolean();
        CreatedIdPeek peek = HttpMethod.POST.equals(request.getMethod()) ? new CreatedIdPeek(exchange.getResponse()) : null;
        ServerWebExchange downstream = peek == null ? exchange : exchange.mutate().response(peek).build();

        // Sur la reponse d'ORIGINE : c'est elle que le gestionnaire d'erreurs ecrit.
        // La reponse ATTEND sa ligne (F8.10) : rien ne part avant qu'elle soit en base.
        exchange.getResponse().beforeCommit(() -> finish(exchange, write || read, trail, caller.get(), peek, finished, null));

        return ReactiveSecurityContextHolder.getContext()
                .map(SecurityContext::getAuthentication)
                .doOnNext(caller::set)
                .then(chain.filter(downstream))
                .doOnError(error -> {
                    if (isRefusal(error)) {
                        // Refus hors RBAC (controle d'administrateur ecrit a la main) : le droit
                        // exact n'est pas connu, l'action deduite du chemin le remplace.
                        trail.deny(null, null, null);
                    }
                })
                // Le client est parti : plus de reponse a retenir, la ligne s'ecrit sans etre attendue.
                .doOnCancel(() -> finish(exchange, write || read, trail, caller.get(), peek, finished, CLIENT_CLOSED_REQUEST).subscribe())
                .contextWrite(context -> context.put(AuditTrail.KEY, trail));
    }

    private static boolean isRefusal(Throwable error) {
        return error instanceof InternalException internal && internal.getError() != null
                && "UNAUTHORIZED".equals(internal.getError().getCode())
                || error instanceof org.springframework.security.access.AccessDeniedException;
    }

    private Mono<Void> finish(ServerWebExchange exchange, boolean journaled, AuditTrail trail, Authentication authentication,
                              CreatedIdPeek peek, AtomicBoolean finished, Integer forcedStatus) {
        if (!finished.compareAndSet(false, true)) {
            return Mono.empty();
        }
        try {
            ServerHttpResponse response = exchange.getResponse();
            HttpStatusCode code = response.getStatusCode();
            int status = forcedStatus != null ? forcedStatus : (code == null ? 200 : code.value());
            AuditTrail.Denial denial = trail.denial();
            boolean denied = denial != null && status >= 400;
            if (!journaled && !denied) {
                return Mono.empty();
            }
            AuditAction action = build(exchange.getRequest(), authentication, status, denied ? denial : null,
                    peek == null ? null : peek.createdId(), RequestIdWebFilter.requestId(exchange), trail.actor(),
                    trail.externalRef());
            if (action == null) {
                return Mono.empty();
            }
            return submit(action);
        } catch (RuntimeException e) {
            // Jamais une panne de la requete : une ligne perdue, comptee et nommee.
            lose(null, exchange.getRequest().getMethod().name(), exchange.getRequest().getPath().value(), e);
            return Mono.empty();
        }
    }

    AuditAction build(ServerHttpRequest request, Authentication authentication, int status,
                      AuditTrail.Denial denial, String createdId, String requestId) {
        return build(request, authentication, status, denial, createdId, requestId, null);
    }

    AuditAction build(ServerHttpRequest request, Authentication authentication, int status,
                      AuditTrail.Denial denial, String createdId, String requestId, AuditTrail.Actor verified) {
        return build(request, authentication, status, denial, createdId, requestId, verified, null);
    }

    AuditAction build(ServerHttpRequest request, Authentication authentication, int status,
                      AuditTrail.Denial denial, String createdId, String requestId, AuditTrail.Actor verified,
                      String externalRef) {
        String tenantId;
        String principalType;
        String principalId;
        String principalName;
        String azp = null;
        String actor = null;
        if (verified != null && !(authentication instanceof InternalAuthentication)) {
            // Une route publique qui s'authentifie elle-même (ADR 0121, le serveur SCIM) : son handler a noté
            // l'acteur APRÈS vérification du jeton ; la chaîne de sécurité, elle, l'a laissée anonyme.
            tenantId = verified.tenantId();
            principalType = verified.principalType();
            principalId = null;
            principalName = verified.principalName();
            actor = verified.actor();
        } else if (authentication instanceof InternalAuthentication internal) {
            tenantId = internal.getTenantId();
            principalType = internal.getType().name();
            principalId = AbstractRbacService.principalIdOf(internal);
            if (internal.getPrincipal() instanceof Jwt jwt) {
                azp = jwt.getClaimAsString("azp");
            }
            principalName = internal.getUser() != null && internal.getUser().getUsername() != null
                    ? internal.getUser().getUsername() : azp;
        } else if (authentication instanceof SignatureAuthenticationToken) {
            // Un appareil signe (HMAC) : son locataire a ete resolu par la chaine de securite depuis
            // X-Tenant ; son identite est l'appareil de la route. La signature n'est pas ecrite.
            tenantId = request.getHeaders().getFirst("X-Tenant");
            principalType = "DEVICE";
            principalId = null;
            principalName = null;
        } else {
            return null;
        }
        if (tenantId == null || tenantId.isBlank()) {
            return null;
        }
        String path = request.getPath().pathWithinApplication().value();
        AuditRoutes.Route route = this.routes.resolve(request.getMethod(), path, request.getQueryParams());
        String resourceType = route.resourceType();
        String resourceId = route.resourceId() != null ? route.resourceId() : createdId;
        String actionName = route.action();
        if (denial != null) {
            if (denial.permission() != null) {
                actionName = denial.permission();
            }
            if (denial.resourceType() != null) {
                resourceType = denial.resourceType();
                resourceId = denial.resourceId();
            }
        }
        String projectId = route.projectId();
        if (projectId == null && "project".equals(resourceType)) {
            projectId = resourceId;
        }
        return AuditAction.builder()
                .id(UUID.randomUUID().toString())
                .tenantId(cut(tenantId, 255))
                // Precision de PostgreSQL (microseconde) : le curseur compare ce qu'il relit.
                .created(this.instantFactory.now().truncatedTo(ChronoUnit.MICROS))
                .principalType(principalType)
                .principalId(cut(principalId, 255))
                .principalName(cut(principalName, 255))
                .azp(cut(azp, 255))
                .projectId(cut(projectId, 255))
                .resourceType(cut(resourceType, 64))
                .resourceId(cut(resourceId, 255))
                .action(cut(actionName, 255))
                .operationId(cut(route.operationId(), 255))
                .method(request.getMethod().name())
                .path(cut(path, 2048))
                .result(denial != null ? AuditAction.DENIED : AuditAction.ALLOWED)
                .httpStatus(status)
                .requestId(cut(requestId, 255))
                .ip(clientIp(request))
                .actor(actor != null ? actor : AuditAction.actorOf(principalType))
                .kind(AuditAction.kindOf(request.getMethod().name()))
                .externalRef(cut(externalRef, 256))
                .build();
    }

    /**
     * L'insertion, ATTENDUE par la reponse. Les erreurs transitoires sont retentees ; au-dela, la
     * ligne est perdue (comptee, journalisee en entier) et la reponse part quand meme : le
     * {@code Mono} rendu ne porte jamais d'erreur.
     */
    private Mono<Void> submit(AuditAction action) {
        AuditActionManagerInputPort port = this.auditActions.getIfAvailable();
        if (port == null) {
            lose(action, action.method(), action.path(), new IllegalStateException("aucun AuditActionManagerInputPort dans le contexte"));
            return Mono.empty();
        }
        return Mono.defer(() -> {
                    this.inFlight.incrementAndGet();
                    return port.record(action).doFinally(signal -> this.inFlight.decrementAndGet());
                })
                .retryWhen(reactor.util.retry.Retry.backoff(RETRIES, java.time.Duration.ofMillis(50))
                        .maxBackoff(java.time.Duration.ofSeconds(1)))
                .then(Mono.<Void>fromRunnable(() -> {
                    this.recorded.incrementAndGet();
                    if (this.recordedCounter != null) {
                        this.recordedCounter.increment();
                    }
                }))
                .onErrorResume(error -> {
                    lose(action, action.method(), action.path(), reactor.core.Exceptions.unwrap(error));
                    return Mono.empty();
                });
    }

    private void lose(AuditAction action, String method, String path, Throwable error) {
        this.lost.incrementAndGet();
        if (this.lostCounter != null) {
            this.lostCounter.increment();
        }
        log.error("Journal d'audit : ligne PERDUE ({} {} — locataire {}, principal {}/{}, action {}, statut {}) : {}",
                method, path,
                action == null ? null : action.tenantId(),
                action == null ? null : action.principalType(),
                action == null ? null : action.principalId(),
                action == null ? null : action.action(),
                action == null ? null : action.httpStatus(),
                error.toString());
        if (action != null) {
            // La ligne ENTIERE, pour qu'une perte se rattrape depuis les journaux (Loki) : elle ne
            // porte ni corps, ni query, ni jeton.
            try {
                log.error("AUDIT_LOST {}", JSON.writeValueAsString(action));
            } catch (RuntimeException e) {
                log.error("AUDIT_LOST (ligne illisible : {})", e.toString());
            }
        }
    }

    private String clientIp(ServerHttpRequest request) {
        if (!this.trustRealIp) {
            return null;
        }
        // X-Real-IP, ecrase par l'ingress NGINX de la plateforme.
        // Jamais getRemoteAddress() : le ForwardedHeaderTransformer de CoreBeans le reecrit depuis
        // l'entree la plus A GAUCHE de X-Forwarded-For, celle que fournit l'appelant.
        String value = request.getHeaders().getFirst("X-Real-IP");
        if (value == null) {
            return null;
        }
        String ip = value.trim();
        return IP_LITERAL.matcher(ip).matches() ? ip : null;
    }

    private static String cut(String value, int max) {
        return value == null || value.length() <= max ? value : value.substring(0, max);
    }

    /**
     * Lit l'{@code id} de premier niveau d'une reponse de creation reussie, et rien d'autre. Le
     * tampon n'est pas consomme ({@code toString} a une position donnee) ; au-dela de
     * {@value #MAX_PEEK_BYTES} octets, ou si le JSON arrive en plusieurs tampons, on renonce :
     * la ligne n'aura pas d'identifiant de ressource, elle ne sera pas perdue.
     */
    static final class CreatedIdPeek extends ServerHttpResponseDecorator {

        private volatile String createdId;
        private final AtomicBoolean looked = new AtomicBoolean();

        CreatedIdPeek(ServerHttpResponse delegate) {
            super(delegate);
        }

        String createdId() {
            return this.createdId;
        }

        @Override
        public Mono<Void> writeWith(Publisher<? extends DataBuffer> body) {
            if (body instanceof Mono<? extends DataBuffer> mono) {
                return super.writeWith(mono.doOnNext(this::peek));
            }
            return super.writeWith(Flux.from(body).doOnNext(this::peek));
        }

        private void peek(DataBuffer buffer) {
            if (!this.looked.compareAndSet(false, true)) {
                return;
            }
            HttpStatusCode status = getStatusCode();
            MediaType type = getHeaders().getContentType();
            if (status == null || !status.is2xxSuccessful() || type == null || !type.getSubtype().endsWith("json")
                    || buffer.readableByteCount() > MAX_PEEK_BYTES) {
                return;
            }
            try {
                String json = buffer.toString(buffer.readPosition(), buffer.readableByteCount(), StandardCharsets.UTF_8);
                JsonNode id = JSON.readTree(json).path("id");
                if (id.isString() && !id.asString().isBlank()) {
                    this.createdId = cut(id.asString(), 255);
                }
            } catch (RuntimeException e) {
                // JSON tronque ou autre forme : pas d'identifiant, rien d'autre.
                log.debug("Journal d'audit : id de creation illisible ({})", e.toString());
            }
        }
    }
}
