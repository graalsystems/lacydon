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
                                // The state is read on the infrastructure's cluster. Failed read (apiserver not
                                // answering within the client timeout: 500 UNKNOWN measured on dev on 2026-11-05) or empty
                                // (the stream disappeared: 404): `unknown`, the stream stays readable — like the warehouses (#560).
                                return this.streamSchedulerAdapter.findStatus(tenant, stream)
                                        .defaultIfEmpty(UNKNOWN)
                                        .onErrorResume(e -> {
                                            log.warn("Stream {}: status unreadable ({}), reported as unknown", stream.getId(),
                                                    e.getClass().getSimpleName());
                                            return Mono.just(UNKNOWN);
                                        })
                                        .flatMap(s -> {
                                            stream.setStatus(s);
                                            // The bootstrap address as a tenant run reaches it (ClusterIP
                                            // Service, in the infrastructure's namespace): a managed stream no longer has an Ingress.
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

    // ── Exploring a stream: topics, partitions, latest messages (read only) ──────────────────

    /** The Kafka and Pulsar readers; absent from the tests that build this manager by hand. */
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
        // The permission first; the body is only read after (RightBeforeValidationTest), 404 without oracle.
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

    /** Where to read: the Service of a running managed stream, or the brokers of an external Kafka (destination guard). */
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
                    String host = hostPort.contains(":") ? hostPort.substring(0, hostPort.lastIndexOf(':')) : hostPort;
                    if (kafka) {
                        return Mono.just(new StreamInspectorAdapter.Endpoint(StreamInspectorAdapter.KAFKA, List.of(hostPort), null, Map.of(), only(host)));
                    }
                    return Mono.just(new StreamInspectorAdapter.Endpoint(StreamInspectorAdapter.PULSAR, List.of(), "http://" + host + ":8080", Map.of(), null));
                }).switchIfEmpty(Mono.error(StandardErrorCodes.STREAM_UNAVAILABLE.conflict(stream.getId(), "no address")));
            });
        }
        if (EXTERNAL.equals(stream.getType()) && stream.getOptions() instanceof ExternalKafkaOptions kafka
                && kafka.getBootstrapServers() != null && !kafka.getBootstrapServers().isEmpty()) {
            String protocol = kafka.getSecurityProtocol() == null ? "PLAINTEXT" : kafka.getSecurityProtocol();
            if (protocol.startsWith("SASL")) {
                // The SASL password is a secret of the job that reads this stream, graal-api does not hold it: say it plainly.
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
                // The brokers this cluster announces are not in its options: the same rule, when the reader dials them.
                return new StreamInspectorAdapter.Endpoint(StreamInspectorAdapter.KAFKA, kafka.getBootstrapServers(), null,
                        Map.of("security.protocol", protocol), host -> policy.addresses(host, DestinationPolicy.DNS));
            });
        }
        return Mono.error(new FeatureDisabledException("stream.inspect." + (stream.getType() == null ? UNKNOWN : stream.getType())));
    }

    /** A managed Kafka is one node, which announces its own Service: its reader goes nowhere else. */
    private static DestinationPolicy.Resolver only(String service) {
        return host -> {
            if (!service.equalsIgnoreCase(host)) {
                throw new java.net.UnknownHostException("a managed stream announced another host than its own");
            }
            return DestinationPolicy.DNS.resolve(host);
        };
    }

    /** Outside the constructor (non-final field): used to create a stream's secret as system (ADR 0096). */
    @Setter
    @Value("${keycloak.issuers:}")
    private String issuerOrigin;

    /**
     * The secret of a stream's password, created as SYSTEM (ADR 0096): the permission to create the stream
     * is enough, it does not additionally require {@code /secret/create} on the tenant. Label {@code stream}.
     */
    private Mono<Secret> companionSecret(Tenant tenant, Secret secret) {
        return SystemAuthentications.runAsSystem(this.secretManagerInputPort.createSecret(tenant, secret), tenant.getId(), this.issuerOrigin);
    }

    /** The feature named by the 501 of a multi-node managed stream: only one node is served. */
    public static final String MULTI_NODE_FEATURE = "stream.multi-node";

    @Override
    public Mono<Stream> createStream(Tenant tenant, Stream stream) {
        // `identity_id` is NOT NULL in the database, external streams included: without it, the insert failed with 500.
        // Explicit refusal before anything (review of ADR 0096, 2026-10-28).
        if (StringUtils.isBlank(stream.getIdentityId())) {
            return Mono.error(StandardErrorCodes.MISSING_PARAMETER.wrapAsException("identity_id"));
        }
        // A stream's identity is checked like a job's: /identity/use, or being that identity.
        return IdentityUse.check(this.rbacService, tenant, stream.getIdentityId())
                .then(Mono.defer(() -> createCheckedStream(tenant, stream)));
    }

    private Mono<Stream> createCheckedStream(Tenant tenant, Stream stream) {

        if (MANAGED.equals(stream.getType())) {
            // Managed streams (debts 53 and 57, settled on 2026-10-19): one Kafka KRaft node or a standalone
            // Pulsar on the repository's images (Harbor), deployed by the scheduler. The legacy pulled
            // docker.io/kafka/kafka at the hardcoded "tag" 422, and Pulsar copied Starburst.
            if (!(stream.getOptions() instanceof KafkaOptions) && !(stream.getOptions() instanceof PulsarOptions)) {
                return Mono.error(StandardErrorCodes.STREAM_INVALID.wrapAsException("unsupported type "
                        + (stream.getOptions() == null ? null : stream.getOptions().getClass().getSimpleName())));
            }
            // A single node per stream (no PVC or StatefulSet in graal-run): multiple brokers
            // are not served, 501 before any write rather than a one-node stream billed for N.
            Integer brokers = stream.getOptions() instanceof KafkaOptions k ? k.getNumberBrokers()
                    : ((PulsarOptions) stream.getOptions()).getNumberBrokers();
            if (brokers != null && brokers > 1) {
                return Mono.error(new FeatureDisabledException(MULTI_NODE_FEATURE));
            }
        } else if (EXTERNAL.equals(stream.getType())) {
            // ADR 0105, lot H10: an external stream carries at most external-kafka options (brokers, protocol, SASL).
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
                                // ADR 0096: /stream/create on the tenant for a managed stream (it consumes the
                                // platform's compute); on the tenant or on the attached project for a
                                // declared external stream; /project/edit to attach it.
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

                                                                                    // Everything that may refuse the stream (image, instance type,
                                                                                    // configuration) BEFORE the vault, the database and the cluster.
                                                                                    return this.streamSchedulerAdapter.prepare(tenant, stream)
                                                                                            .then(Mono.defer(() -> companionSecret(tenant, adminPassword)))
                                                                                            .flatMap(s -> {
                                                                                                stream.setPassword(s.getId());
                                                                                                return this.streamRepositoryAdapter.createStream(tenant, stream)
                                                                                                        .onErrorStop()
                                                                                                        .flatMap(stream1 -> this.streamSchedulerAdapter.create(tenant, stream, s, firewallRules)
                                                                                                                // The cluster refused: the row does not stay, with no object behind it.
                                                                                                                .onErrorResume(e -> this.streamRepositoryAdapter.deleteStream(tenant, stream)
                                                                                                                        .onErrorResume(cleanup -> {
                                                                                                                            log.error("Stream {}: row not removed after the deployment failure", stream.getId(), cleanup);
                                                                                                                            return Mono.empty();
                                                                                                                        })
                                                                                                                        .then(Mono.error(e)))
                                                                                                                .flatMap(p -> this.quotaManagerInputPort.incrementOrDecrementValueForQuota(tenant, Quotas.STREAMS_MAX, 1).thenReturn(p))
                                                                                                                .flatMap(p -> this.searchOperationAdapter.save(tenant, p).thenReturn(p))
                                                                                                        );
                                                                                            });
                                                                                } else if (EXTERNAL.equals(stream.getType())) {
                                                                                    // An external stream without a password (Kafka without authentication):
                                                                                    // nothing to seal. Before, `getPassword().getBytes()` came out as an NPE (500).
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
     * Payment method guard — S3, mandatory fix of the plan ({@code docs/relaunch-plan.md}
     * §2: "payment method gate disabled by config in JobManager, around l.308").
     *
     * <p>The legacy required a valid payment method before EVERY run launch, with
     * no switch whatsoever: {@code findFavoriteOrRandomValidPaymentMethod} empty ⇒
     * {@code NO_VALID_PAYMENT_METHOD}. The v1 scope removes Stripe and billing; the
     * only remaining adapter is a Feign client looping back to itself. As it stood, every run
     * failed — the guard was not "disabled by config", it was <strong>armed with no
     * way of disarming it</strong>, on a feature that no longer exists.</p>
     *
     * <p>It therefore becomes an explicit flag, <strong>{@code false} by default</strong>,
     * like the rest of the table of {@code backend/FLAGS.md}. The day billing comes back,
     * one line of configuration rearms it, and the check code has not moved.</p>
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
                // Debt 17: the assignments carried by the resource go with it.
                .flatMap(deleted -> this.rbacService.forgetResource(tenant, CommonActions.STREAM, deleted.getId()).thenReturn(deleted))
                // ADR 0108: its platform connection too.
                .flatMap(deleted -> ManagedConnectionHooks.forget(this.managedConnections, tenant, graal.systems.system.ManagedResource.STREAM, deleted.getId()).thenReturn(deleted));
    }

    /** The platform connection of each managed stream (ADR 0108); absent from the tests that build this manager by hand. */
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

        // The refusal was BUILT then thrown away (`Mono.error(...)` as a statement, without `return`): a PATCH
        // changed the type silently, and absent options came out as an NPE, hence 500 (2026-10-03,
        // NoDiscardedErrorTest).
        // An EXTERNAL stream has no options (no concrete subtype of ExternalStreamOptions): only the
        // options of a stream that had some are required. Before (2026-10-19), any PATCH of an external stream
        // returned 400 MISSING_PARAMETER.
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
        // Changing a stream's identity requires /identity/use on the new one (as for a job).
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

    /**
     * The options of an external stream (ADR 0105, H10): none, or valid external-kafka; an explicit refusal otherwise,
     * {@code null} if all is well.
     */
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

    /** The LAST period of the managed stream, on its deletion (2026-10-26): see {@link UsagePeriods}. */
    private Mono<Void> createUsage(Tenant tenant, Stream stream) {
        if (!MANAGED.equals(stream.getType())) {
            return Mono.empty();
        }
        return UsagePeriods.close(this.usagePeriodRepositoryAdapter, this.usageRepositoryAdapter, tenant,
                UsagePeriods.stream(stream), this.instantFactory.now());
    }

    /** How far each resource has been billed (2026-10-26); absent from the tests that build this manager by hand. */
    private graal.systems.system.adapter.UsagePeriodRepositoryAdapter usagePeriodRepositoryAdapter;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setUsagePeriodRepositoryAdapter(graal.systems.system.adapter.UsagePeriodRepositoryAdapter usagePeriodRepositoryAdapter) {
        this.usagePeriodRepositoryAdapter = usagePeriodRepositoryAdapter;
    }

    public static Map<String, Integer> getInstanceTypesForManagedStream(Stream stream) {
        Map<String, Integer> list = new HashMap<>();
        ManagedStreamOptions options = (ManagedStreamOptions) stream.getOptions();
        // S0: pattern switch (JDK 17 preview) rewritten as instanceof, identical behavior.
        // A single node is deployed (createStream refuses more); the instance type is the broker's, failing
        // that `instance_type` — the same choice as the scheduler.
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
