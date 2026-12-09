package graal.systems.system.domain;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.system.*;
import graal.systems.system.adapter.*;
import graal.systems.system.port.QuotaManagerInputPort;
import graal.systems.system.port.SecretManagerInputPort;
import graal.systems.system.port.StreamManagerInputPort;
import graal.systems.security.rbac.CommonActions;
import graal.systems.security.rbac.CommonRoles;
import graal.systems.security.rbac.RbacService;
import graal.systems.common.SharedPublicUrlsUtils;
import graal.systems.core.*;
import graal.systems.core.date.InstantFactory;
import graal.systems.core.net.DestinationPolicy;
import graal.systems.core.reactive.Blocking;
import lombok.RequiredArgsConstructor;
import lombok.Setter;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.RandomStringUtils;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Lazy;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.Pageable;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.stream.Collectors;


import static graal.systems.system.domain.EventManager.computeUsageForDuration;

@Slf4j
@Service
@RequiredArgsConstructor(onConstructor = @__({@Autowired, @Lazy}))
public class StreamManager implements StreamManagerInputPort {

    public static final String MANAGED = "managed";
    public static final String EXTERNAL = "external";
    public static final String UNKNOWN = "unknown";

    private final StreamRepositoryAdapter streamRepositoryAdapter;
    private final InstantFactory instantFactory;
    private final SearchOperationAdapter searchOperationAdapter;
    private final QuotaManagerInputPort quotaManagerInputPort;
    private final StreamSchedulerAdapter streamSchedulerAdapter;
    private final RbacService rbacService;

    /** @see #checkPaymentMethodAndCosts */
    @Setter
    @Value("${graal.billing.payment-method-gate.enabled:false}")
    private boolean paymentMethodGateEnabled;
    private final SharedPublicUrlsUtils sharedPublicUrlsUtils;
    private final UsageRepositoryAdapter usageRepositoryAdapter;
    private final SecretManagerInputPort secretManagerInputPort;
    private final PaymentMethodRepositoryAdapter paymentMethodRepositoryAdapter;
    private final FirewallRegistryAdapter firewallRegistryAdapter;

    @Override
    public Mono<Page<Stream>> findStreams(Tenant tenant, Pageable pageable) {
        return this.streamRepositoryAdapter.findStreams(tenant, pageable)
                .flatMap(i -> Flux.fromIterable(i.getContent())
                        .filterWhen(b -> this.rbacService.hasPermission(tenant, b, CommonActions.STREAM_READ))
                        .collectList()
                        .map(r -> new PageImpl<>(r, i.getPageable(), i.getTotalElements())));
    }

    @Override
    public Mono<Stream> findStreamById(Tenant tenant, String id) {
        return this.rbacService.doIfPermission(tenant, CommonActions.STREAM, id, CommonActions.STREAM_READ,
                this.streamRepositoryAdapter.findStreamById(tenant, id)
                        .flatMap(stream -> {
                            if (MANAGED.equals(stream.getType())) {
                                // L'état est lu sur le cluster de l'infrastructure. Lecture en échec (apiserver qui ne
                                // répond pas dans le délai du client : 500 UNKNOWN mesuré sur dev le 2026-11-05) ou vide
                                // (le flux disparaissait : 404) : `unknown`, le flux reste lisible — comme les entrepôts (#560).
                                return this.streamSchedulerAdapter.findStatus(tenant, stream)
                                        .defaultIfEmpty(UNKNOWN)
                                        .onErrorResume(e -> {
                                            log.warn("Stream {}: status unreadable ({}), reported as unknown", stream.getId(),
                                                    e.getClass().getSimpleName());
                                            return Mono.just(UNKNOWN);
                                        })
                                        .flatMap(s -> {
                                            stream.setStatus(s);
                                            // L'adresse d'amorçage telle qu'un run du locataire la joint (Service
                                            // ClusterIP, dans le namespace de l'infrastructure) : un flux géré n'a plus d'Ingress.
                                            return this.streamSchedulerAdapter.relayAddress(tenant, stream)
                                                    .onErrorResume(e -> Mono.empty())
                                                    .defaultIfEmpty("")
                                                    .map(address -> {
                                                        stream.setPublicUrl(!address.isEmpty() ? address
                                                                : this.sharedPublicUrlsUtils.getUrlFromInfrastructureWithPrefix(tenant.getId(), stream.getInfrastructureId(), stream.getId()));
                                                        return stream;
                                                    });
                                        });
                            }
                            return Mono.just(stream);
                        })
        );
    }

    // ── Explorer un flux : sujets, partitions, derniers messages (lecture seule) ──────────────────

    /** Les lecteurs Kafka et Pulsar ; absents des tests qui construisent ce gestionnaire à la main. */
    private List<StreamInspectorAdapter> inspectors = List.of();

    @Autowired(required = false)
    void setStreamInspectors(List<StreamInspectorAdapter> inspectors) {
        this.inspectors = inspectors == null ? List.of() : inspectors;
    }

    @Setter
    @Value("${graal.connections.allowed-cidrs:}")
    private String allowedCidrs;

    @Override
    public Mono<StreamInspection> inspectStream(Tenant tenant, String id, Mono<StreamInspectRequest> body) {
        // Le droit d'abord ; le corps n'est lu qu'après (RightBeforeValidationTest), 404 sans oracle.
        return this.rbacService.doIfPermission(tenant, CommonActions.STREAM, id, CommonActions.STREAM_READ,
                Mono.defer(() -> this.streamRepositoryAdapter.findStreamById(tenant, id)
                        .flatMap(stream -> body.defaultIfEmpty(new StreamInspectRequest()).flatMap(request -> {
                            int limit = request.getLimit() == null ? StreamInspection.DEFAULT_LIMIT : request.getLimit();
                            if (limit < 1 || limit > StreamInspection.MAX_LIMIT) {
                                return Mono.error(StandardErrorCodes.STREAM_INVALID.wrapAsException(
                                        "limit must be between 1 and " + StreamInspection.MAX_LIMIT));
                            }
                            String topic = StringUtils.trimToNull(request.getTopic());
                            if (topic != null && topic.length() > 249) {
                                return Mono.error(StandardErrorCodes.STREAM_INVALID.wrapAsException("topic is too long"));
                            }
                            return endpoint(tenant, stream)
                                    .flatMap(endpoint -> this.inspectors.stream().filter(i -> i.supports(endpoint.engine())).findFirst()
                                            .map(i -> i.inspect(endpoint, topic, limit))
                                            .orElseGet(() -> Mono.error(new FeatureDisabledException("stream.inspect." + endpoint.engine()))));
                        }))));
    }

    /** Où lire : le Service d'un flux géré en marche, ou les brokers d'un Kafka externe (garde de destination). */
    private Mono<StreamInspectorAdapter.Endpoint> endpoint(Tenant tenant, Stream stream) {
        if (MANAGED.equals(stream.getType())) {
            boolean kafka = stream.getOptions() instanceof KafkaOptions;
            if (!kafka && !(stream.getOptions() instanceof PulsarOptions)) {
                return Mono.error(new FeatureDisabledException("stream.inspect." + MANAGED));
            }
            return this.streamSchedulerAdapter.findStatus(tenant, stream).defaultIfEmpty(UNKNOWN).flatMap(status -> {
                if (!"running".equals(status)) {
                    return Mono.error(StandardErrorCodes.STREAM_UNAVAILABLE.conflict(stream.getId(), "stream is " + status + ", start it first"));
                }
                return this.streamSchedulerAdapter.relayAddress(tenant, stream).flatMap(address -> {
                    String hostPort = address.replaceFirst("^[a-z+]+://", "");
                    if (kafka) {
                        return Mono.just(new StreamInspectorAdapter.Endpoint(StreamInspectorAdapter.KAFKA, List.of(hostPort), null, Map.of()));
                    }
                    String host = hostPort.contains(":") ? hostPort.substring(0, hostPort.lastIndexOf(':')) : hostPort;
                    return Mono.just(new StreamInspectorAdapter.Endpoint(StreamInspectorAdapter.PULSAR, List.of(), "http://" + host + ":8080", Map.of()));
                }).switchIfEmpty(Mono.error(StandardErrorCodes.STREAM_UNAVAILABLE.conflict(stream.getId(), "no address")));
            });
        }
        if (EXTERNAL.equals(stream.getType()) && stream.getOptions() instanceof ExternalKafkaOptions kafka
                && kafka.getBootstrapServers() != null && !kafka.getBootstrapServers().isEmpty()) {
            String protocol = kafka.getSecurityProtocol() == null ? "PLAINTEXT" : kafka.getSecurityProtocol();
            if (protocol.startsWith("SASL")) {
                // Le mot de passe SASL est un secret du job qui lit ce flux, graal-api n'en détient pas : dit franchement.
                return Mono.error(new FeatureDisabledException("stream.inspect.external-kafka-sasl"));
            }
            DestinationPolicy policy = DestinationPolicy.of(this.allowedCidrs);
            return Blocking.call(() -> {
                for (String server : kafka.getBootstrapServers()) {
                    int colon = server.lastIndexOf(':');
                    try {
                        policy.check(colon > 0 ? server.substring(0, colon) : server);
                    } catch (DestinationPolicy.RefusedDestinationException e) {
                        throw StandardErrorCodes.STREAM_INVALID.wrapAsException(e.getMessage()
                                + " (graal-api refuses private, loopback and cluster addresses unless the operator opens them: graal.connections.allowed-cidrs)");
                    }
                }
                return new StreamInspectorAdapter.Endpoint(StreamInspectorAdapter.KAFKA, kafka.getBootstrapServers(), null,
                        Map.of("security.protocol", protocol));
            });
        }
        return Mono.error(new FeatureDisabledException("stream.inspect." + (stream.getType() == null ? UNKNOWN : stream.getType())));
    }

    /** Hors constructeur (champ non final) : sert à créer comme système le secret d'un flux (ADR 0096). */
    @Setter
    @Value("${keycloak.issuers:}")
    private String issuerOrigin;

    /**
     * Le secret du mot de passe d'un flux, créé comme SYSTÈME (ADR 0096) : le droit de créer le flux
     * suffit, il n'exige pas en plus {@code /secret/create} sur le locataire. Label {@code stream}.
     */
    private Mono<Secret> companionSecret(Tenant tenant, Secret secret) {
        return SystemAuthentications.runAsSystem(this.secretManagerInputPort.createSecret(tenant, secret), tenant.getId(), this.issuerOrigin);
    }

    /** La fonction que nomme le 501 d'un flux géré à plusieurs nœuds : un seul nœud est servi. */
    public static final String MULTI_NODE_FEATURE = "stream.multi-node";

    @Override
    public Mono<Stream> createStream(Tenant tenant, Stream stream) {
        // `identity_id` est NOT NULL en base, flux externes compris : sans lui, l'insertion échouait en 500.
        // Refus nommé avant tout (revue de l'ADR 0096, 2026-10-28).
        if (StringUtils.isBlank(stream.getIdentityId())) {
            return Mono.error(StandardErrorCodes.MISSING_PARAMETER.wrapAsException("identity_id"));
        }
        // L'identité d'un flux se contrôle comme celle d'un job : /identity/use, ou être cette identité.
        return IdentityUse.check(this.rbacService, tenant, stream.getIdentityId())
                .then(Mono.defer(() -> createCheckedStream(tenant, stream)));
    }

    private Mono<Stream> createCheckedStream(Tenant tenant, Stream stream) {

        if (MANAGED.equals(stream.getType())) {
            // Flux gérés (dettes 53 et 57, soldées le 2026-10-19) : un nœud Kafka KRaft ou un Pulsar
            // standalone sur les images du dépôt (Harbor), déployés par l'ordonnanceur. Le legacy tirait
            // docker.io/kafka/kafka au « tag » 422 codé en dur, et Pulsar recopiait Starburst.
            if (!(stream.getOptions() instanceof KafkaOptions) && !(stream.getOptions() instanceof PulsarOptions)) {
                return Mono.error(StandardErrorCodes.STREAM_INVALID.wrapAsException("unsupported type "
                        + (stream.getOptions() == null ? null : stream.getOptions().getClass().getSimpleName())));
            }
            // Un seul nœud par flux (pas de PVC ni de StatefulSet dans graal-run) : plusieurs brokers
            // ne sont pas servis, 501 avant toute écriture plutôt qu'un flux à un nœud facturé pour N.
            Integer brokers = stream.getOptions() instanceof KafkaOptions k ? k.getNumberBrokers()
                    : ((PulsarOptions) stream.getOptions()).getNumberBrokers();
            if (brokers != null && brokers > 1) {
                return Mono.error(new FeatureDisabledException(MULTI_NODE_FEATURE));
            }
        } else if (EXTERNAL.equals(stream.getType())) {
            // ADR 0105, lot H10 : un flux externe porte au plus des options external-kafka (brokers, protocole, SASL).
            Mono<Void> refused = externalOptions(stream);
            if (refused != null) {
                return refused.then(Mono.empty());
            }
            stream.setVersion(UNKNOWN);
        } else {
            return Mono.error(StandardErrorCodes.STREAM_INVALID.wrapAsException("unsupported type " + stream.getType()));
        }

        return
                ReactiveSecurityContextHolder.getContext()
                        .map(SecurityContext::getAuthentication)
                        .flatMap(a ->
                                // ADR 0096 : /stream/create sur le locataire pour un flux géré (il consomme le
                                // calcul de la plateforme) ; sur le locataire ou sur le projet rattaché pour un
                                // flux externe déclaré ; /project/edit pour le rattacher.
                                DataResourceRights.doIfCanCreate(this.rbacService, tenant, CommonActions.STREAM_CREATE,
                                                MANAGED.equals(stream.getType()), stream.getLabels(),
                                                Mono.zip(
                                                                checkPaymentMethodAndCosts(tenant, stream),
                                                                fetchFirewallRules(tenant, stream)
                                                        )
                                                        .flatMap(t2 ->
                                                                this.quotaManagerInputPort.canUpdateQuota(tenant, Quotas.STREAMS_MAX, 1)
                                                                        .flatMap(b -> {
                                                                            if (b.getT1()) {
                                                                                Instant now = this.instantFactory.now();
                                                                                stream.setUpdated(now);
                                                                                stream.setCreated(now);
                                                                                if (stream.getMetadata() == null) {
                                                                                    stream.setMetadata(new Metadata());
                                                                                }
                                                                                stream.setId(UUID.randomUUID().toString());

                                                                                InternalAuthentication authentication = (InternalAuthentication) a;
                                                                                if (AuthenticationType.USER.equals(authentication.getType())) {
                                                                                    stream.setOwner(authentication.getUser().getId());
                                                                                } else if (AuthenticationType.CLIENT.equals(authentication.getType()) && StringUtils.isBlank(stream.getOwner())) {
                                                                                    return Mono.error(StandardErrorCodes.MISSING_OWNER.wrapAsException());
                                                                                }

                                                                                if (MANAGED.equals(stream.getType())) {
                                                                                    // Create secret for admin password
                                                                                    Secret adminPassword = new Secret();
                                                                                    adminPassword.setDescription("Admin password for managed stream " + stream.getName());
                                                                                    adminPassword.setName("Admin password for managed stream " + stream.getName());
                                                                                    adminPassword.setLabels(Map.of("stream", stream.getId()));
                                                                                    String rawAdminPassword = RandomStringUtils.randomAlphabetic(60);
                                                                                    String b64AdminPassword = Base64.getEncoder().encodeToString(rawAdminPassword.getBytes(StandardCharsets.UTF_8));
                                                                                    adminPassword.setData(b64AdminPassword);

                                                                                    // Create username for admin
                                                                                    String rawAdminUsername = RandomStringUtils.randomAlphabetic(60);
                                                                                    stream.setUsername(rawAdminUsername);

                                                                                    // Prepare firewall rules
                                                                                    List<FirewallRule> firewallRules = t2.getT2().stream()
                                                                                            .filter(firewallRule -> "egress".equalsIgnoreCase(firewallRule.getType()))
                                                                                            .collect(Collectors.toList());
                                                                                    //firewallRules.addAll(publicIpRanges); // TODO

                                                                                    // Tout ce qui peut refuser le flux (image, type d'instance,
                                                                                    // configuration) AVANT le coffre, la base et le cluster.
                                                                                    return this.streamSchedulerAdapter.prepare(tenant, stream)
                                                                                            .then(Mono.defer(() -> companionSecret(tenant, adminPassword)))
                                                                                            .flatMap(s -> {
                                                                                                stream.setPassword(s.getId());
                                                                                                return this.streamRepositoryAdapter.createStream(tenant, stream)
                                                                                                        .onErrorStop()
                                                                                                        .flatMap(stream1 -> this.streamSchedulerAdapter.create(tenant, stream, s, firewallRules)
                                                                                                                // Le cluster a refusé : la ligne ne reste pas, sans objet derrière elle.
                                                                                                                .onErrorResume(e -> this.streamRepositoryAdapter.deleteStream(tenant, stream)
                                                                                                                        .onErrorResume(cleanup -> {
                                                                                                                            log.error("Flux {} : ligne non retirée après l'échec du déploiement", stream.getId(), cleanup);
                                                                                                                            return Mono.empty();
                                                                                                                        })
                                                                                                                        .then(Mono.error(e)))
                                                                                                                .flatMap(p -> this.quotaManagerInputPort.incrementOrDecrementValueForQuota(tenant, Quotas.STREAMS_MAX, 1).thenReturn(p))
                                                                                                                .flatMap(p -> this.searchOperationAdapter.save(tenant, p).thenReturn(p))
                                                                                                        );
                                                                                            });
                                                                                } else if (EXTERNAL.equals(stream.getType())) {
                                                                                    // Un flux externe sans mot de passe (Kafka sans authentification) :
                                                                                    // rien à sceller. Avant, `getPassword().getBytes()` sortait en NPE (500).
                                                                                    if (StringUtils.isEmpty(stream.getPassword())) {
                                                                                        stream.setPassword(null);
                                                                                        return this.streamRepositoryAdapter.createStream(tenant, stream)
                                                                                                .onErrorStop()
                                                                                                .flatMap(p -> this.searchOperationAdapter.save(tenant, p)
                                                                                                        .then(this.quotaManagerInputPort.incrementOrDecrementValueForQuota(tenant, Quotas.STREAMS_MAX, 1).thenReturn(p)));
                                                                                    }
                                                                                    // Create secret for admin password
                                                                                    Secret adminPassword = new Secret();
                                                                                    adminPassword.setDescription("Admin password for external stream " + stream.getName());
                                                                                    adminPassword.setName("Admin password for external stream " + stream.getName());
                                                                                    adminPassword.setLabels(Map.of("stream", stream.getId()));
                                                                                    String rawAdminPassword = stream.getPassword();
                                                                                    String b64AdminPassword = Base64.getEncoder().encodeToString(rawAdminPassword.getBytes(StandardCharsets.UTF_8));
                                                                                    adminPassword.setData(b64AdminPassword);
                                                                                    return companionSecret(tenant, adminPassword)
                                                                                            .flatMap(s -> {
                                                                                                stream.setPassword(s.getId());
                                                                                                return this.streamRepositoryAdapter.createStream(tenant, stream)
                                                                                                        .onErrorStop()
                                                                                                        .flatMap(p -> this.searchOperationAdapter.save(tenant, p)
                                                                                                                .then(this.quotaManagerInputPort.incrementOrDecrementValueForQuota(tenant, Quotas.STREAMS_MAX, 1).thenReturn(p)));
                                                                                            });
                                                                                } else {
                                                                                    return Mono.error(StandardErrorCodes.STREAM_INVALID.wrapAsException("unsupported type " + stream.getType()));
                                                                                }
                                                                            }
                                                                            return Mono.error(StandardErrorCodes.QUOTA_EXCEEDED.wrapAsException("streams", b.getT2(), b.getT3(), b.getT4()));
                                                                        })))
                                        .flatMap(p -> {
                                            // Assign to a real user, or assign from a client app and use owner
                                            InternalAuthentication authentication = (InternalAuthentication) a;
                                            if (AuthenticationType.USER.equals(authentication.getType())) {
                                                log.debug("Assign for current user {}/{}", authentication.getUser().getId(), authentication.getUser().getFirstname() + " " + authentication.getUser().getLastname());
                                                return this.rbacService.assignForCurrentUser(tenant, CommonRoles.STREAM_OWNER, CommonActions.STREAM, p.getId()).thenReturn(p);
                                            }
                                            log.debug("Assign for owner {}", stream.getOwner());
                                            return this.rbacService.assign(
                                                    tenant,
                                                    CommonRoles.STREAM_OWNER,
                                                    authentication.getType().toString().toLowerCase(Locale.ROOT),
                                                    stream.getOwner(),
                                                    CommonActions.STREAM,
                                                    p.getId()
                                            ).thenReturn(p);
                                        })
                        );
    }

    /**
     * Garde du moyen de paiement — S3, correctif obligatoire du plan ({@code docs/plan-relance.md}
     * §2 : « gate moyen de paiement desactive par config dans JobManager, vers la l.308 »).
     *
     * <p>Le legacy exigeait un moyen de paiement valide avant CHAQUE lancement de run, sans
     * aucun interrupteur : {@code findFavoriteOrRandomValidPaymentMethod} vide ⇒
     * {@code NO_VALID_PAYMENT_METHOD}. Le perimetre v1 supprime Stripe et la facturation ; le
     * seul adaptateur restant est un client Feign en boucle sur soi-meme. En l'etat, tout run
     * echouait — la garde n'etait pas « desactivee par config », elle etait <strong>armee sans
     * moyen de la desarmer</strong>, sur une fonction qui n'existe plus.</p>
     *
     * <p>Elle devient donc un drapeau explicite, <strong>a {@code false} par defaut</strong>,
     * comme le reste du tableau de {@code backend/FLAGS.md}. Le jour ou la facturation revient,
     * une ligne de configuration la rearme, et le code du controle n'a pas bouge.</p>
     */
    protected Mono<Boolean> checkPaymentMethodAndCosts(Tenant tenant, Stream stream) {
        if (!this.paymentMethodGateEnabled) {
            return Mono.just(true);
        }
        if (MANAGED.equals(stream.getType())) {
            return this.paymentMethodRepositoryAdapter.findFavoriteOrRandomValidPaymentMethod(tenant)
                    .map(pm -> {
                        log.debug("Using payment method {}", pm);
                        return Boolean.TRUE;
                    })
                    .switchIfEmpty(Mono.error(StandardErrorCodes.NO_VALID_PAYMENT_METHOD.wrapAsException()));
        }
        return Mono.just(true);
    }

    private Mono<List<FirewallRule>> fetchFirewallRules(Tenant tenant, Stream stream) {
        if (MANAGED.equals(stream.getType())) {
            return this.firewallRegistryAdapter.findFirewallRules(tenant.getId()).collectList();
        }
        return Mono.just(List.of());
    }

    @Override
    public Mono<Stream> deleteStreamById(Tenant tenant, String id) {
        return this.rbacService.doIfPermission(tenant, CommonActions.STREAM, id, CommonActions.STREAM_DELETE,
                this.streamRepositoryAdapter.findStreamById(tenant, id)
                        .flatMap(stream -> this.streamRepositoryAdapter.deleteStream(tenant, stream)
                                .then(delete(tenant, stream))
                                .then(this.searchOperationAdapter.delete(tenant, stream))
                                .then(this.quotaManagerInputPort.incrementOrDecrementValueForQuota(tenant, Quotas.STREAMS_MAX, -1))
                                .then(createUsage(tenant, stream))
                                .thenReturn(stream)
                        ))
                // Dette 17 : les affectations portées par la ressource partent avec elle.
                .flatMap(deleted -> this.rbacService.forgetResource(tenant, CommonActions.STREAM, deleted.getId()).thenReturn(deleted))
                // ADR 0108 : sa connexion de la plateforme aussi.
                .flatMap(deleted -> ManagedConnectionHooks.forget(this.managedConnections, tenant, graal.systems.system.ManagedResource.STREAM, deleted.getId()).thenReturn(deleted));
    }

    /** La connexion de la plateforme de chaque flux géré (ADR 0108) ; absente des tests qui construisent ce gestionnaire à la main. */
    private org.springframework.beans.factory.ObjectProvider<graal.systems.system.port.ManagedConnectionsInputPort> managedConnections;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setManagedConnections(org.springframework.beans.factory.ObjectProvider<graal.systems.system.port.ManagedConnectionsInputPort> managedConnections) {
        this.managedConnections = managedConnections;
    }

    private Mono<Void> delete(Tenant tenant, Stream stream) {
        if (MANAGED.equals(stream.getType())) {
            return this.streamSchedulerAdapter.delete(tenant, stream);
        } else {
            return Mono.just(stream).then();
        }
    }

    @Override
    public Mono<Stream> updateStream(Tenant tenant, Stream oldStream, Stream newStream) {

        // Le refus était CONSTRUIT puis jeté (`Mono.error(...)` en instruction, sans `return`) : un PATCH
        // changeait le type en silence, et des options absentes sortaient en NPE, donc 500 (2026-10-03,
        // NoDiscardedErrorTest).
        // Un flux EXTERNE n'a pas d'options (aucun sous-type concret d'ExternalStreamOptions) : seules les
        // options d'un flux qui en avait sont exigées. Avant (2026-10-19), tout PATCH d'un flux externe
        // rendait 400 MISSING_PARAMETER.
        if (newStream.getOptions() == null && oldStream.getOptions() != null) {
            return Mono.error(StandardErrorCodes.MISSING_PARAMETER.wrapAsException("options"));
        }
        if (!Objects.equals(oldStream.getType(), newStream.getType())) {
            return Mono.error(StandardErrorCodes.STREAM_INVALID.wrapAsException("type can not be changed"));
        }
        if (oldStream.getOptions() != null && !oldStream.getOptions().getClass().equals(newStream.getOptions().getClass())) {
            return Mono.error(StandardErrorCodes.STREAM_INVALID.wrapAsException("type can not be changed"));
        }
        if (EXTERNAL.equals(newStream.getType())) {
            Mono<Void> refused = externalOptions(newStream);
            if (refused != null) {
                return refused.then(Mono.empty());
            }
        }
        // Changer l'identité d'un flux exige /identity/use sur la nouvelle (comme pour un job).
        Mono<Void> identity = Objects.equals(oldStream.getIdentityId(), newStream.getIdentityId())
                ? Mono.empty() : IdentityUse.check(this.rbacService, tenant, newStream.getIdentityId());
        return identity.then(this.rbacService.doIfPermission(tenant, CommonActions.STREAM, oldStream.getId(), CommonActions.STREAM_EDIT,
                DataResourceRights.doIfCanAttach(this.rbacService, tenant, newStream.getLabels(), oldStream.getLabels(),
                        Mono.defer(() -> this.streamRepositoryAdapter.updateStream(tenant, newStream)))
                        .flatMap(j ->
                                update(tenant, newStream)
                                        .then(this.searchOperationAdapter.update(tenant, j))
                                        .thenReturn(j)
                        )
        ));
    }

    /** Les options d'un flux externe (ADR 0105, H10) : aucune, ou external-kafka valides ; un refus nommé sinon, {@code null} si tout va bien. */
    static Mono<Void> externalOptions(Stream stream) {
        if (stream.getOptions() == null) {
            return null;
        }
        if (!(stream.getOptions() instanceof graal.systems.system.ExternalKafkaOptions kafka)) {
            return Mono.error(StandardErrorCodes.STREAM_INVALID.wrapAsException("an external stream takes external-kafka options or none, not "
                    + stream.getOptions().getClass().getSimpleName()));
        }
        try {
            graal.systems.system.ExternalKafka.normalize(kafka);
            return null;
        } catch (RuntimeException e) {
            return Mono.error(e);
        }
    }

    private Mono<Void> update(Tenant tenant, Stream newStream) {
        if (MANAGED.equals(newStream.getType())) {
            return this.streamSchedulerAdapter.update(tenant, newStream);
        } else {
            return Mono.empty();
        }
    }

    /** La DERNIÈRE période du flux géré, à sa suppression (2026-10-26) : voir {@link UsagePeriods}. */
    private Mono<Void> createUsage(Tenant tenant, Stream stream) {
        if (!MANAGED.equals(stream.getType())) {
            return Mono.empty();
        }
        return UsagePeriods.close(this.usagePeriodRepositoryAdapter, this.usageRepositoryAdapter, tenant,
                UsagePeriods.stream(stream), this.instantFactory.now());
    }

    /** Jusqu'où chaque ressource a été facturée (2026-10-26) ; absent des tests qui construisent ce gestionnaire à la main. */
    private graal.systems.system.adapter.UsagePeriodRepositoryAdapter usagePeriodRepositoryAdapter;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setUsagePeriodRepositoryAdapter(graal.systems.system.adapter.UsagePeriodRepositoryAdapter usagePeriodRepositoryAdapter) {
        this.usagePeriodRepositoryAdapter = usagePeriodRepositoryAdapter;
    }

    public static Map<String, Integer> getInstanceTypesForManagedStream(Stream stream) {
        Map<String, Integer> list = new HashMap<>();
        ManagedStreamOptions options = (ManagedStreamOptions) stream.getOptions();
        // S0 : switch à patrons (avant-première JDK 17) réécrit en instanceof, comportement identique.
        // Un seul nœud est déployé (createStream refuse plus) ; le type d'instance est celui du broker, à
        // défaut `instance_type` — le même choix que l'ordonnanceur.
        String broker = null;
        if (options instanceof KafkaOptions o) {
            broker = o.getBrokerInstanceType();
        } else if (options instanceof PulsarOptions o) {
            broker = o.getBrokerInstanceType();
        }
        String instanceType = StringUtils.isNotBlank(broker) ? broker.trim() : StringUtils.trimToNull(options.getInstanceType());
        if (instanceType != null) {
            list.put(instanceType, 1);
        }
        return list;
    }
}
