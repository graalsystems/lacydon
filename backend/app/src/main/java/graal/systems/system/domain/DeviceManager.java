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

import graal.systems.core.Blob;
import graal.systems.core.reactive.Blocking;
import graal.systems.core.InternalException;
import graal.systems.core.KubeconfigPolicy;
import graal.systems.core.KubernetesTarget;
import graal.systems.core.Quotas;
import graal.systems.core.SignatureAuthenticationToken;
import graal.systems.core.Target;
import graal.systems.core.Tenant;
import graal.systems.core.date.InstantFactory;
import graal.systems.security.rbac.CommonActions;
import graal.systems.security.rbac.CommonRoles;
import graal.systems.security.rbac.RbacService;
import graal.systems.system.CryptoUtils;
import graal.systems.system.Device;
import graal.systems.system.Enrollment;
import graal.systems.system.StandardErrorCodes;
import graal.systems.system.adapter.DeviceRepositoryAdapter;
import graal.systems.system.adapter.EnrollmentRepositoryAdapter;
import graal.systems.system.adapter.SearchOperationAdapter;
import graal.systems.system.port.DeviceManagerInputPort;
import graal.systems.system.port.QuotaManagerInputPort;
import graal.systems.system.port.TenantManagerInputPort;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.core.io.buffer.DataBufferUtils;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.Pageable;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import reactor.util.function.Tuples;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.time.Instant;
import java.util.Date;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * Devices (ADR 0027): an appliance that runs its own k3s, tunneled over WireGuard,
 * and that graal drives like an infrastructure.
 *
 * <h2>The cycle</h2>
 * <ol>
 *   <li>a user creates an ENROLLMENT ({@code POST /enrollments}): the platform issues a
 *       certificate, signed by a root key that is thrown away at once, which carries the tenant (2.5.4.97),
 *       the enrollment (2.5.4.45) and the API URL (2.5.4.87);</li>
 *   <li>the device posts this certificate in a PKCS#12 to {@code POST /devices} — a PUBLIC
 *       route, bounded body ({@code DeviceRegistrationBodyLimit}). The certificate is a single-use
 *       permission: the enrollment is deleted when the device is created;</li>
 *   <li>the response carries the device's private key (returned ONCE, never stored); the device
 *       then signs its requests ({@link DeviceRequestVerifier}) and sets its
 *       {@code target.kubeconfig} with {@code PATCH /devices/{id}};</li>
 *   <li>a run with {@code device_id} targets the device's cluster.</li>
 * </ol>
 */
@Slf4j
@Service
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class DeviceManager implements DeviceManagerInputPort {

    /** Reason for the 403 when a human who is not a platform administrator touches a device's kubeconfig. */
    public static final String KUBECONFIG_PLATFORM_ADMIN_ONLY = InfrastructureManager.KUBECONFIG_PLATFORM_ADMIN_ONLY;

    private final DeviceRepositoryAdapter deviceRepositoryAdapter;
    private final EnrollmentRepositoryAdapter enrollmentRepositoryAdapter;
    private final SearchOperationAdapter searchOperationAdapter;
    private final InstantFactory instantFactory;
    private final QuotaManagerInputPort quotaManagerInputPort;
    private final TenantManagerInputPort tenantManagerInputPort;
    private final RbacService rbacService;
    private final DeviceRequestVerifier deviceRequestVerifier;
    private final DeviceApiserverPolicy deviceApiserverPolicy;

    /**
     * Ceiling on the key derivation iterations of a PKCS#12 read by BouncyCastle (point 4 of the
     * review of 2026-10-01). Without it, a hostile store posted on the PUBLIC route can announce
     * billions of iterations: one core busy per request. BouncyCastle writes its own
     * stores with 51,200 iterations (those returned by {@code POST /enrollments}), OpenSSL with 2,048:
     * 100,000 lets both through. Set only if the operator has set nothing.
     */
    static final String PKCS12_MAX_ITERATIONS_PROPERTY = "org.bouncycastle.pkcs12.max_it_count";
    static final String PKCS12_MAX_ITERATIONS = "100000";

    static {
        if (System.getProperty(PKCS12_MAX_ITERATIONS_PROPERTY) == null) {
            System.setProperty(PKCS12_MAX_ITERATIONS_PROPERTY, PKCS12_MAX_ITERATIONS);
        }
    }

    /** Same duration as {@code EnrollmentManager}: an older enrollment is refused. */
    @Value("${graal.devices.enrollment.ttl:P7D}")
    private Duration enrollmentTtl = Duration.ofDays(7);

    void setEnrollmentTtl(Duration enrollmentTtl) {
        this.enrollmentTtl = enrollmentTtl;
    }

    /**
     * The request signed by a device, if there is one. {@code defaultIfEmpty}: WITHOUT a security
     * context (scheduler, run follow-up), the old code returned an empty {@code Mono} — and
     * {@code findDeviceById} then "found" no device, without any error.
     */
    private Mono<Optional<SignatureAuthenticationToken>> mayFromDevice() {
        return ReactiveSecurityContextHolder.getContext()
                .map(SecurityContext::getAuthentication)
                .map(a -> a instanceof SignatureAuthenticationToken signature
                        ? Optional.of(signature) : Optional.<SignatureAuthenticationToken>empty())
                .defaultIfEmpty(Optional.empty());
    }

    private Mono<Device> verified(Device device, SignatureAuthenticationToken token) {
        return this.deviceRequestVerifier.verify(device, token)
                .flatMap(refusal -> {
                    if (refusal.isPresent()) {
                        log.warn("Signed request refused for device {}: {}", device.getId(), refusal.get());
                        return Mono.error(StandardErrorCodes.SIGNATURE_REJECTED.wrapAsException(refusal.get()));
                    }
                    return Mono.just(device);
                });
    }

    @Override
    public Mono<Device> updateDevice(Tenant tenant, Device oldDevice, Device newDevice) {
        // What a PATCH cannot change: the identity of the row and its public key. The legacy
        // updated `where id = <id of the patched document>`: a device patching `/id`
        // rewrote ANOTHER device of the tenant, with its own signature.
        newDevice.setId(oldDevice.getId());
        newDevice.setPublicKey(oldDevice.getPublicKey());
        newDevice.setPrivateKey(null);
        newDevice.setCreated(oldDevice.getCreated());
        newDevice.setUpdated(this.instantFactory.now());
        // ADR 0085: presence comes from the device's signed events, never from a PATCH.
        newDevice.setOnline(oldDevice.getOnline());
        newDevice.setLastSeen(oldDevice.getLastSeen());
        newDevice.setAgentVersion(oldDevice.getAgentVersion());
        boolean trustChanged = newDevice.isTrusted() != oldDevice.isTrusted();

        boolean kubeconfigChanged = !Objects.equals(kubeconfigOf(oldDevice.getTarget()), kubeconfigOf(newDevice.getTarget()));

        return mayFromDevice()
                .flatMap(signature -> {
                    if (signature.isPresent()) {
                        // The device itself: it is ITS cluster, it has the right to set access to it —
                        // but not to declare itself trusted (point 3 of the review of 2026-10-01). And if it
                        // designates ANOTHER cluster (address or CA), the trust granted to the old one
                        // drops (control review, N3); a simple token renewal keeps it.
                        boolean sameCluster = this.deviceApiserverPolicy.sameClusters(
                                kubeconfigOf(oldDevice.getTarget()), kubeconfigOf(newDevice.getTarget()));
                        newDevice.setTrusted(oldDevice.isTrusted() && sameCluster);
                        // The signature first; the policy (YAML parsing) next, off the loop (N5).
                        return verified(oldDevice, signature.get())
                                .flatMap(d -> checkedTarget(oldDevice, newDevice))
                                .flatMap(d -> this.deviceRepositoryAdapter.updateDevice(tenant, newDevice));
                    }
                    // A HUMAN: the DEVICE_EDIT permission first (N5), then — if they change the kubeconfig
                    // or the trust — being a platform administrator (R0.4), then the target.
                    Mono<Device> adminIfNeeded = !kubeconfigChanged && !trustChanged ? Mono.just(newDevice)
                            : this.rbacService.isPlatformAdministrator()
                            .flatMap(admin -> Boolean.TRUE.equals(admin) ? Mono.just(newDevice)
                                    : Mono.error(new ResponseStatusException(HttpStatus.FORBIDDEN,
                                    KUBECONFIG_PLATFORM_ADMIN_ONLY + ": only the platform administrator can mark a device trusted or set its kubeconfig (the device itself may set its kubeconfig)")));
                    return this.rbacService.doIfPermission(tenant, CommonActions.DEVICE, oldDevice.getId(), CommonActions.DEVICE_EDIT,
                            adminIfNeeded
                                    .flatMap(d -> checkedTarget(oldDevice, newDevice))
                                    .flatMap(d -> this.deviceRepositoryAdapter.updateDevice(tenant, newDevice)));
                });
    }

    /** The requested target, checked off the event loop (YAML parsing), or an explicit 400. */
    private Mono<Device> checkedTarget(Device oldDevice, Device newDevice) {
        return Blocking.call(() -> targetViolation(oldDevice.getTarget(), newDevice.getTarget()))
                .flatMap(violation -> violation.isPresent()
                        ? Mono.<Device>error(StandardErrorCodes.INVALID_DEVICE_TARGET.wrapAsException(violation.get()))
                        : Mono.just(newDevice));
    }

    private static String kubeconfigOf(Target target) {
        return target instanceof KubernetesTarget k ? k.getKubeconfig() : null;
    }

    /**
     * What a device may declare as a target: a Kubernetes cluster reached THROUGH A KUBECONFIG, and
     * nothing else. The {@code in-cluster} mode would run the device's runs on graal-api's own
     * cluster, with the platform's ServiceAccount; {@code frompod} likewise. The
     * kubeconfig follows {@link KubeconfigPolicy} (no exec-plugin, local file, proxy…),
     * checked here on WRITE — the scheduler checks it again on use.
     */
    Optional<String> targetViolation(Target oldTarget, Target newTarget) {
        if (newTarget == null || Objects.equals(oldTarget, newTarget)) {
            return Optional.empty();
        }
        if (!(newTarget instanceof KubernetesTarget kubernetes)) {
            return Optional.of("a device target must be of type kubernetes");
        }
        if (!"kubeconfig".equalsIgnoreCase(kubernetes.getMode())) {
            return Optional.of("a device target must use mode 'kubeconfig' (got '" + kubernetes.getMode() + "')");
        }
        // Point 2 of the review of 2026-10-01: the apiserver ADDRESS too (https, CA, allowlist,
        // no loopback, no link-local, no pod/service CIDR) — DeviceApiserverPolicy.
        return this.deviceApiserverPolicy.violation(kubernetes.getKubeconfig());
    }

    @Override
    public Mono<Page<Device>> findDevices(Tenant tenant, Pageable pageable) {
        return findDevices(tenant, pageable, null);
    }

    @Override
    public Mono<Page<Device>> findDevices(Tenant tenant, Pageable pageable, Boolean online) {
        return this.deviceRepositoryAdapter.findAllDevices(tenant, pageable, online)
                .flatMap(i -> Flux.fromIterable(i.getContent())
                        .filterWhen(b -> this.rbacService.hasPermission(tenant, b, CommonActions.DEVICE_READ))
                        .collectList()
                        .map(r -> new PageImpl<>(r, i.getPageable(), i.getTotalElements())));
    }

    @Override
    public Flux<Device> findAllDevices(Tenant tenant) {
        return this.deviceRepositoryAdapter.findAllDevices(tenant);
    }

    @Override
    public Mono<Device> findDeviceById(Tenant tenant, String id) {
        return mayFromDevice()
                .flatMap(signature -> signature.isPresent()
                        ? this.deviceRepositoryAdapter.findDeviceById(tenant, id).flatMap(device -> verified(device, signature.get()))
                        : this.rbacService.doIfPermission(tenant, CommonActions.DEVICE, id, CommonActions.DEVICE_READ,
                        this.deviceRepositoryAdapter.findDeviceById(tenant, id)));
    }

    /** The enrollment certificate of the posted PKCS#12, or a 400 {@code ENROLLMENT_REFUSED} that says why. */
    static X509Certificate readEnrollmentCertificate(byte[] content) {
        try (InputStream in = new ByteArrayInputStream(content)) {
            KeyStore store = KeyStore.getInstance(CryptoUtils.PKCS_12, CryptoUtils.BOUNCY_CASTLE);
            store.load(in, CryptoUtils.KEYSTORE_PASSWORD);
            if (!(store.getCertificate(CryptoUtils.CERTIFICATE_NAME) instanceof X509Certificate certificate)) {
                throw StandardErrorCodes.ENROLLMENT_REFUSED.wrapAsException(
                        "the PKCS#12 store has no certificate named '" + CryptoUtils.CERTIFICATE_NAME + "'");
            }
            return certificate;
        } catch (IOException | GeneralSecurityException | RuntimeException e) {
            if (e instanceof InternalException internal) {
                throw internal;
            }
            throw StandardErrorCodes.ENROLLMENT_REFUSED.wrapAsException(
                    "unreadable PKCS#12 store (alias '" + CryptoUtils.CERTIFICATE_NAME + "', empty password expected)");
        }
    }

    /** The UTF-8 value of a certificate extension, or {@code null} if it is absent or unreadable. */
    static String extension(X509Certificate certificate, String oid) {
        byte[] value = certificate.getExtensionValue(oid);
        if (value == null) {
            return null;
        }
        try {
            String text = CryptoUtils.toDERObject(value).toString();
            return StringUtils.isBlank(text) ? null : text;
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    /**
     * Is the posted certificate really that of THIS enrollment, still valid? It must be signed
     * by the enrollment's root key (whose private part was thrown away at issuance: only the
     * platform could have produced it), be within its validity period, and the enrollment must be younger
     * than {@code graal.devices.enrollment.ttl}.
     */
    Optional<String> enrollmentViolation(Enrollment enrollment, X509Certificate certificate, Instant now) {
        if (enrollment.getPlatformPublicKey() == null) {
            // key unreadable in the database (R2dbcEnrollmentRepositoryAdapterImpl.readPlatformKey): explicit refusal
            return Optional.of("the certificate was not issued for this enrollment");
        }
        try {
            certificate.verify(enrollment.getPlatformPublicKey(), CryptoUtils.BOUNCY_CASTLE);
        } catch (GeneralSecurityException | RuntimeException e) {
            return Optional.of("the certificate was not issued for this enrollment");
        }
        try {
            certificate.checkValidity(Date.from(now));
        } catch (GeneralSecurityException e) {
            return Optional.of("the enrollment certificate is expired or not yet valid");
        }
        if (enrollment.getCreated() != null && enrollment.getCreated().plus(this.enrollmentTtl).isBefore(now)) {
            return Optional.of("the enrollment is older than " + this.enrollmentTtl);
        }
        return Optional.empty();
    }

    @Override
    public Mono<Device> createDevice(Flux<Blob> data) {
        Mono<byte[]> input = DataBufferUtils.join(data.flatMap(Blob::toDataBuffer))
                .map(buffer -> {
                    byte[] bytes = new byte[buffer.readableByteCount()];
                    buffer.read(bytes);
                    DataBufferUtils.release(buffer);
                    return bytes;
                })
                .switchIfEmpty(Mono.error(() -> StandardErrorCodes.ENROLLMENT_REFUSED.wrapAsException(
                        "no PKCS#12 file part in the multipart body")));

        return input
                // PUBLIC route (point 4 of the review of 2026-10-01): PKCS#12 decryption costs
                // CPU (key derivation, iterations bounded by org.bouncycastle.pkcs12.max_it_count),
                // never on an event loop.
                .publishOn(Schedulers.boundedElastic())
                .map(DeviceManager::readEnrollmentCertificate)
                .flatMap(cert -> {
                    String tenantId = extension(cert, CryptoUtils.TENANT_ID_IDENTIFIER);
                    if (tenantId == null) {
                        return Mono.error(StandardErrorCodes.ENROLLMENT_REFUSED.wrapAsException("the certificate carries no tenant (2.5.4.97)"));
                    }
                    return this.tenantManagerInputPort.findTenantById(tenantId)
                            .switchIfEmpty(Mono.error(() -> StandardErrorCodes.ENROLLMENT_REFUSED.wrapAsException("unknown tenant")))
                            .map(t -> Tuples.of(t, cert));
                })
                .flatMap(t2 -> {
                    Tenant tenant = t2.getT1();
                    X509Certificate certificate = t2.getT2();
                    String enrollmentId = extension(certificate, CryptoUtils.ENROLLMENT_ID_IDENTIFIER);
                    if (enrollmentId == null) {
                        return Mono.error(StandardErrorCodes.ENROLLMENT_REFUSED.wrapAsException("the certificate carries no enrollment (2.5.4.45)"));
                    }
                    Instant now = this.instantFactory.now();
                    // The SIGNATURE first, the quota next (point 4): a third party without a valid certificate
                    // must learn nothing about the tenant, nor make it work beyond one read.
                    return this.enrollmentRepositoryAdapter.findEnrollmentById(tenant, enrollmentId)
                            // A consumed (or deleted) enrollment: the certificate is worth nothing anymore.
                            .switchIfEmpty(Mono.error(() -> StandardErrorCodes.ENROLLMENT_REFUSED.wrapAsException("unknown or already used enrollment")))
                            .flatMap(enrollment -> {
                                Optional<String> refusal = enrollmentViolation(enrollment, certificate, now);
                                if (refusal.isPresent()) {
                                    log.warn("Enrollment {} refused for tenant {}: {}", enrollmentId, tenant.getId(), refusal.get());
                                    return Mono.error(StandardErrorCodes.ENROLLMENT_REFUSED.wrapAsException(refusal.get()));
                                }
                                return this.quotaManagerInputPort.canUpdateQuota(tenant, Quotas.DEVICES_MAX, 1)
                                        .flatMap(b -> b.getT1() ? Mono.just(enrollment)
                                                : Mono.<Enrollment>error(StandardErrorCodes.QUOTA_EXCEEDED.wrapAsException("devices", b.getT2(), b.getT3(), b.getT4())));
                            })
                            .publishOn(Schedulers.boundedElastic())
                            .flatMap(enrollment -> {
                                Device device = new Device();
                                device.setId(UUID.randomUUID().toString());
                                device.setUpdated(now);
                                device.setCreated(now);
                                device.setName(StringUtils.defaultIfBlank(enrollment.getDescription(), "My new device"));
                                device.setTrusted(false);

                                try {
                                    KeyPairGenerator keyPairGenerator = CryptoUtils.getKeyPairGenerator(new SecureRandom());
                                    KeyPair deviceKey = keyPairGenerator.generateKeyPair();
                                    device.setPublicKey(deviceKey.getPublic());
                                    // Returned in THIS response only: the table holds only the public key.
                                    device.setPrivateKey(deviceKey.getPrivate());
                                } catch (GeneralSecurityException e) {
                                    log.error("Error while generating the device key pair", e);
                                    return Mono.error(StandardErrorCodes.UNKNOWN.wrapAsException());
                                }
                                log.info("Device {} enrolled for tenant {} (enrollment {})", device.getId(), tenant.getId(), enrollmentId);
                                return Mono.just(Tuples.of(device, enrollment));
                            })
                            // The enrollment is CONSUMED before creation (DELETE … RETURNING, point 6): of
                            // two simultaneous POSTs of the same certificate, only one creates a device.
                            .flatMap(deviceAndEnrollment -> this.enrollmentRepositoryAdapter.consumeEnrollment(tenant, deviceAndEnrollment.getT2().getId())
                                    .flatMap(consumed -> consumed ? Mono.just(deviceAndEnrollment)
                                            : Mono.error(StandardErrorCodes.ENROLLMENT_REFUSED.wrapAsException("enrollment consumed by a concurrent request")))
                                    .flatMap(d -> this.deviceRepositoryAdapter.createDevice(tenant, d.getT1()))
                                    .flatMap(p -> this.searchOperationAdapter.save(tenant, p).thenReturn(p))
                                    .flatMap(p -> this.quotaManagerInputPort.incrementOrDecrementValueForQuota(tenant, Quotas.ENROLLMENTS_MAX, -1).thenReturn(p))
                                    .flatMap(p -> this.quotaManagerInputPort.incrementOrDecrementValueForQuota(tenant, Quotas.DEVICES_MAX, 1).thenReturn(p)))
                            // Without a token (the nominal case: the device has none), no owner is
                            // set: the device is visible to the tenant's administrators (ADR 0027).
                            .flatMap(p -> this.rbacService.assignForCurrentUser(tenant, CommonRoles.DEVICE_OWNER, CommonActions.DEVICE, p.getId()).thenReturn(p));
                })
                // An opaque refusal for the caller (point 5); the reason stays in the log.
                .onErrorMap(DeviceManager::isEnrollmentRefusal, e -> {
                    log.warn("POST /devices refused: {}", ((InternalException) e).getError().getMessage());
                    return StandardErrorCodes.ENROLLMENT_REFUSED_OPAQUE.wrapAsException();
                });
    }

    @Override
    public Mono<Device> enrollAgent(Tenant tenant, String enrollmentId, java.security.PublicKey publicKey,
                                    String name, String agentVersion, Mono<Boolean> consumeCode) {
        Instant now = this.instantFactory.now();
        return this.enrollmentRepositoryAdapter.findEnrollmentById(tenant, enrollmentId)
                .switchIfEmpty(Mono.error(() -> StandardErrorCodes.ENROLLMENT_REFUSED.wrapAsException("unknown or already used enrollment")))
                .flatMap(enrollment -> {
                    if (enrollment.getCreated() != null && enrollment.getCreated().plus(this.enrollmentTtl).isBefore(now)) {
                        return Mono.error(StandardErrorCodes.ENROLLMENT_REFUSED.wrapAsException("the enrollment is older than " + this.enrollmentTtl));
                    }
                    return this.quotaManagerInputPort.canUpdateQuota(tenant, Quotas.DEVICES_MAX, 1)
                            .flatMap(b -> b.getT1() ? Mono.just(enrollment)
                                    : Mono.<Enrollment>error(StandardErrorCodes.QUOTA_EXCEEDED.wrapAsException("devices", b.getT2(), b.getT3(), b.getT4())));
                })
                // The CODE first (single use, DELETE … RETURNING), then the ENROLLMENT (the same
                // enrollment does not also make a device through its PKCS#12), then the creation (ADR 0027).
                .flatMap(enrollment -> consumeCode
                        .flatMap(consumed -> Boolean.TRUE.equals(consumed) ? Mono.just(enrollment)
                                : Mono.<Enrollment>error(StandardErrorCodes.ENROLLMENT_REFUSED.wrapAsException("code consumed by a concurrent request"))))
                .flatMap(enrollment -> this.enrollmentRepositoryAdapter.consumeEnrollment(tenant, enrollment.getId())
                        .flatMap(consumed -> consumed ? Mono.just(enrollment)
                                : Mono.<Enrollment>error(StandardErrorCodes.ENROLLMENT_REFUSED.wrapAsException("enrollment consumed by a concurrent request"))))
                .flatMap(enrollment -> {
                    Device device = new Device();
                    device.setId(UUID.randomUUID().toString());
                    device.setCreated(now);
                    device.setUpdated(now);
                    device.setType("edge-agent");
                    // Lot E4: what the ADMINISTRATOR entered in POST /enrollments wins (name: metadata.name,
                    // otherwise description; place: metadata.location, country: metadata.country). The name sent by
                    // the agent (its hostname) is only a fallback, and stays readable in properties.hostname.
                    String hostname = StringUtils.abbreviate(StringUtils.trimToNull(name), 255);
                    java.util.Map<String, Object> declared = enrollment.getMetadata() == null || enrollment.getMetadata().any() == null
                            ? java.util.Map.of() : enrollment.getMetadata().any();
                    String adminName = StringUtils.firstNonBlank(text(declared.get("name")), StringUtils.trimToNull(enrollment.getDescription()));
                    device.setName(StringUtils.abbreviate(StringUtils.firstNonBlank(adminName, hostname, "My new edge device"), 255));
                    device.setLocation(StringUtils.abbreviate(text(declared.get("location")), 255));
                    device.setCountry(StringUtils.abbreviate(text(declared.get("country")), 64));
                    if (hostname != null) {
                        device.getProperties().put("hostname", hostname);
                    }
                    device.setTrusted(false);
                    device.setTarget(graal.systems.system.DeviceModes.agentTarget());
                    device.setPublicKey(publicKey);
                    device.setOnline(false);
                    device.setAgentVersion(StringUtils.abbreviate(StringUtils.trimToNull(agentVersion), 64));
                    log.info("Edge device {} enrolled for tenant {} (enrollment {})", device.getId(), tenant.getId(), enrollment.getId());
                    return this.deviceRepositoryAdapter.createDevice(tenant, device);
                })
                .flatMap(p -> this.searchOperationAdapter.save(tenant, p).thenReturn(p))
                .flatMap(p -> this.quotaManagerInputPort.incrementOrDecrementValueForQuota(tenant, Quotas.ENROLLMENTS_MAX, -1).thenReturn(p))
                .flatMap(p -> this.quotaManagerInputPort.incrementOrDecrementValueForQuota(tenant, Quotas.DEVICES_MAX, 1).thenReturn(p))
                // Without a token (the device has none): no owner, visible to the tenant's
                // administrators — the rule of ADR 0027, unchanged.
                .flatMap(p -> this.rbacService.assignForCurrentUser(tenant, CommonRoles.DEVICE_OWNER, CommonActions.DEVICE, p.getId()).thenReturn(p));
    }

    private static String text(Object value) {
        return value instanceof String string ? StringUtils.trimToNull(string) : null;
    }

    private static boolean isEnrollmentRefusal(Throwable e) {
        return e instanceof InternalException internal && internal.getError() != null
                && "ENROLLMENT_REFUSED".equals(internal.getError().getCode());
    }

    /**
     * Edge revocation (ADR 0085, debt 61). Per FIELD and optional, like {@code JobManager#edgeRunDispatcher}:
     * this manager's tests build it with its positional arguments.
     */
    @lombok.Setter
    @Autowired(required = false)
    @org.springframework.context.annotation.Lazy
    private graal.systems.system.adapter.EdgeDeviceRevocationAdapter edgeDeviceRevocation;

    /** After the deletion: a failure on the edge side is reported, it never makes the deletion fail. */
    private Mono<Void> revokeAgent(Tenant tenant, Device device) {
        if (this.edgeDeviceRevocation == null || !graal.systems.system.DeviceModes.isAgent(device)) {
            return Mono.empty();
        }
        // Deferred: an edge bean missing behind the @Lazy proxy would throw at ASSEMBLY, outside onErrorResume.
        return Mono.defer(() -> this.edgeDeviceRevocation.revoke(tenant, device))
                .onErrorResume(e -> {
                    log.warn("Device {} deleted, edge revocation incomplete: {}", device.getId(), e.toString());
                    return Mono.empty();
                });
    }

    @Override
    public Mono<Device> deleteDeviceById(Tenant tenant, String id) {
        return this.rbacService.doIfPermission(tenant, CommonActions.DEVICE, id, CommonActions.DEVICE_DELETE,
                this.deviceRepositoryAdapter.findDeviceById(tenant, id)
                        .flatMap(r -> this.deviceRepositoryAdapter.deleteDevice(tenant, r)
                                .then(revokeAgent(tenant, r))
                                .then(this.searchOperationAdapter.delete(tenant, r))
                                .then(this.quotaManagerInputPort.incrementOrDecrementValueForQuota(tenant, Quotas.DEVICES_MAX, -1))
                                .thenReturn(r)
                        )
        )
                // Debt 17: the assignments carried by the resource go with it.
                .flatMap(deleted -> this.rbacService.forgetResource(tenant, CommonActions.DEVICE, deleted.getId()).thenReturn(deleted));
    }
}
