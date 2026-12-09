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
 * Les appareils (ADR 0027) : une appliance qui fait tourner son propre k3s, tunnelée en WireGuard,
 * et que graal pilote comme une infrastructure.
 *
 * <h2>Le cycle</h2>
 * <ol>
 *   <li>un utilisateur crée un ENRÔLEMENT ({@code POST /enrollments}) : la plateforme émet un
 *       certificat, signé par une clé racine aussitôt jetée, qui porte le locataire (2.5.4.97),
 *       l'enrôlement (2.5.4.45) et l'URL de l'API (2.5.4.87) ;</li>
 *   <li>l'appareil poste ce certificat dans un PKCS#12 sur {@code POST /devices} — route
 *       PUBLIQUE, corps borné ({@code DeviceRegistrationBodyLimit}). Le certificat est un droit à
 *       usage unique : l'enrôlement est supprimé à la création de l'appareil ;</li>
 *   <li>la réponse porte la clé privée de l'appareil (rendue UNE fois, jamais stockée) ; l'appareil
 *       signe ensuite ses requêtes ({@link DeviceRequestVerifier}) et pose son
 *       {@code target.kubeconfig} par {@code PATCH /devices/{id}} ;</li>
 *   <li>un run avec {@code device_id} vise le cluster de l'appareil.</li>
 * </ol>
 */
@Slf4j
@Service
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class DeviceManager implements DeviceManagerInputPort {

    /** Raison du 403 quand un humain non administrateur de plateforme touche au kubeconfig d'un appareil. */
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
     * Plafond des itérations de dérivation de clé d'un PKCS#12 lu par BouncyCastle (point 4 de la
     * revue du 2026-10-01). Sans lui, un magasin hostile posté sur la route PUBLIQUE peut annoncer
     * des milliards d'itérations : un cœur occupé par requête. BouncyCastle écrit ses propres
     * magasins à 51 200 itérations (ceux que rend {@code POST /enrollments}), OpenSSL à 2 048 :
     * 100 000 laisse passer les deux. Posé seulement si l'exploitant n'a rien fixé.
     */
    static final String PKCS12_MAX_ITERATIONS_PROPERTY = "org.bouncycastle.pkcs12.max_it_count";
    static final String PKCS12_MAX_ITERATIONS = "100000";

    static {
        if (System.getProperty(PKCS12_MAX_ITERATIONS_PROPERTY) == null) {
            System.setProperty(PKCS12_MAX_ITERATIONS_PROPERTY, PKCS12_MAX_ITERATIONS);
        }
    }

    /** Même durée que {@code EnrollmentManager} : un enrôlement plus ancien est refusé. */
    @Value("${graal.devices.enrollment.ttl:P7D}")
    private Duration enrollmentTtl = Duration.ofDays(7);

    void setEnrollmentTtl(Duration enrollmentTtl) {
        this.enrollmentTtl = enrollmentTtl;
    }

    /**
     * La requête signée par un appareil, s'il y en a une. {@code defaultIfEmpty} : SANS contexte
     * de sécurité (ordonnanceur, suivi des runs), l'ancien code rendait un {@code Mono} vide — et
     * {@code findDeviceById} « ne trouvait » alors aucun appareil, sans erreur.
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
                        log.warn("Requête signée refusée pour l'appareil {} : {}", device.getId(), refusal.get());
                        return Mono.error(StandardErrorCodes.SIGNATURE_REJECTED.wrapAsException(refusal.get()));
                    }
                    return Mono.just(device);
                });
    }

    @Override
    public Mono<Device> updateDevice(Tenant tenant, Device oldDevice, Device newDevice) {
        // Ce qu'un PATCH ne peut pas changer : l'identité de la ligne et sa clé publique. Le legacy
        // mettait à jour `where id = <id du document patché>` : un appareil qui patchait `/id`
        // réécrivait un AUTRE appareil du locataire, avec sa propre signature.
        newDevice.setId(oldDevice.getId());
        newDevice.setPublicKey(oldDevice.getPublicKey());
        newDevice.setPrivateKey(null);
        newDevice.setCreated(oldDevice.getCreated());
        newDevice.setUpdated(this.instantFactory.now());
        // ADR 0085 : la présence vient des événements signés du device, jamais d'un PATCH.
        newDevice.setOnline(oldDevice.getOnline());
        newDevice.setLastSeen(oldDevice.getLastSeen());
        newDevice.setAgentVersion(oldDevice.getAgentVersion());
        boolean trustChanged = newDevice.isTrusted() != oldDevice.isTrusted();

        boolean kubeconfigChanged = !Objects.equals(kubeconfigOf(oldDevice.getTarget()), kubeconfigOf(newDevice.getTarget()));

        return mayFromDevice()
                .flatMap(signature -> {
                    if (signature.isPresent()) {
                        // L'appareil lui-même : c'est SON cluster, il a le droit d'en poser l'accès —
                        // mais pas de se déclarer fiable (point 3 de la revue du 2026-10-01). Et s'il
                        // désigne un AUTRE cluster (adresse ou CA), la confiance accordée à l'ancien
                        // tombe (revue de contrôle, N3) ; un simple renouvellement de jeton la garde.
                        boolean sameCluster = this.deviceApiserverPolicy.sameClusters(
                                kubeconfigOf(oldDevice.getTarget()), kubeconfigOf(newDevice.getTarget()));
                        newDevice.setTrusted(oldDevice.isTrusted() && sameCluster);
                        // La signature d'abord ; la politique (parse YAML) ensuite, hors boucle (N5).
                        return verified(oldDevice, signature.get())
                                .flatMap(d -> checkedTarget(oldDevice, newDevice))
                                .flatMap(d -> this.deviceRepositoryAdapter.updateDevice(tenant, newDevice));
                    }
                    // Un HUMAIN : le droit DEVICE_EDIT d'abord (N5), puis — s'il change le kubeconfig
                    // ou la confiance — être administrateur de la plateforme (R0.4), puis la cible.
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

    /** La cible demandée, contrôlée hors boucle d'événements (parse YAML), ou un 400 nommé. */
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
     * Ce qu'un appareil peut déclarer comme cible : un cluster Kubernetes joint PAR KUBECONFIG, et
     * rien d'autre. Le mode {@code in-cluster} ferait tourner les runs de l'appareil sur le cluster
     * de graal-api lui-même, avec le ServiceAccount de la plateforme ; {@code frompod} de même. Le
     * kubeconfig suit {@link KubeconfigPolicy} (pas d'exec-plugin, de fichier local, de proxy…),
     * vérifié ici à l'ÉCRITURE — l'ordonnanceur le revérifie à l'usage.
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
        // Point 2 de la revue du 2026-10-01 : l'ADRESSE de l'apiserver aussi (https, CA, liste
        // blanche, ni bouclage, ni link-local, ni CIDR pods/services) — DeviceApiserverPolicy.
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

    /** Le certificat d'enrôlement du PKCS#12 posté, ou un 400 {@code ENROLLMENT_REFUSED} qui dit pourquoi. */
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

    /** La valeur UTF-8 d'une extension du certificat, ou {@code null} si elle est absente ou illisible. */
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
     * Le certificat posté est-il bien celui de CET enrôlement, encore valable ? Il doit être signé
     * par la clé racine de l'enrôlement (dont la partie privée a été jetée à l'émission : seule la
     * plateforme a pu le produire), dans sa période de validité, et l'enrôlement doit avoir moins
     * de {@code graal.devices.enrollment.ttl}.
     */
    Optional<String> enrollmentViolation(Enrollment enrollment, X509Certificate certificate, Instant now) {
        if (enrollment.getPlatformPublicKey() == null) {
            // clé illisible en base (R2dbcEnrollmentRepositoryAdapterImpl.readPlatformKey) : refus explicite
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
                // Route PUBLIQUE (point 4 de la revue du 2026-10-01) : le déchiffrement PKCS#12 coûte du
                // CPU (dérivation de clé, itérations bornées par org.bouncycastle.pkcs12.max_it_count),
                // jamais sur une boucle d'événements.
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
                    // La SIGNATURE d'abord, le quota ensuite (point 4) : un tiers sans certificat valable
                    // ne doit rien apprendre du locataire, ni le faire travailler au-delà d'une lecture.
                    return this.enrollmentRepositoryAdapter.findEnrollmentById(tenant, enrollmentId)
                            // Un enrôlement consommé (ou supprimé) : le certificat ne vaut plus rien.
                            .switchIfEmpty(Mono.error(() -> StandardErrorCodes.ENROLLMENT_REFUSED.wrapAsException("unknown or already used enrollment")))
                            .flatMap(enrollment -> {
                                Optional<String> refusal = enrollmentViolation(enrollment, certificate, now);
                                if (refusal.isPresent()) {
                                    log.warn("Enrôlement {} refusé pour le locataire {} : {}", enrollmentId, tenant.getId(), refusal.get());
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
                                    // Rendue dans CETTE réponse seulement : la table ne porte que la clé publique.
                                    device.setPrivateKey(deviceKey.getPrivate());
                                } catch (GeneralSecurityException e) {
                                    log.error("Error while generating the device key pair", e);
                                    return Mono.error(StandardErrorCodes.UNKNOWN.wrapAsException());
                                }
                                log.info("Appareil {} enrôlé pour le locataire {} (enrôlement {})", device.getId(), tenant.getId(), enrollmentId);
                                return Mono.just(Tuples.of(device, enrollment));
                            })
                            // L'enrôlement est CONSOMMÉ avant la création (DELETE … RETURNING, point 6) : de
                            // deux POST simultanés du même certificat, un seul crée un appareil.
                            .flatMap(deviceAndEnrollment -> this.enrollmentRepositoryAdapter.consumeEnrollment(tenant, deviceAndEnrollment.getT2().getId())
                                    .flatMap(consumed -> consumed ? Mono.just(deviceAndEnrollment)
                                            : Mono.error(StandardErrorCodes.ENROLLMENT_REFUSED.wrapAsException("enrollment consumed by a concurrent request")))
                                    .flatMap(d -> this.deviceRepositoryAdapter.createDevice(tenant, d.getT1()))
                                    .flatMap(p -> this.searchOperationAdapter.save(tenant, p).thenReturn(p))
                                    .flatMap(p -> this.quotaManagerInputPort.incrementOrDecrementValueForQuota(tenant, Quotas.ENROLLMENTS_MAX, -1).thenReturn(p))
                                    .flatMap(p -> this.quotaManagerInputPort.incrementOrDecrementValueForQuota(tenant, Quotas.DEVICES_MAX, 1).thenReturn(p)))
                            // Sans jeton (le cas nominal : l'appareil n'en a pas), aucun propriétaire n'est
                            // posé : l'appareil est visible des administrateurs du locataire (ADR 0027).
                            .flatMap(p -> this.rbacService.assignForCurrentUser(tenant, CommonRoles.DEVICE_OWNER, CommonActions.DEVICE, p.getId()).thenReturn(p));
                })
                // Un refus opaque pour l'appelant (point 5) ; la raison reste dans le journal.
                .onErrorMap(DeviceManager::isEnrollmentRefusal, e -> {
                    log.warn("POST /devices refusé : {}", ((InternalException) e).getError().getMessage());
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
                // Le CODE d'abord (usage unique, DELETE … RETURNING), puis l'ENRÔLEMENT (le même
                // enrôlement ne fait pas aussi un device par son PKCS#12), puis la création (ADR 0027).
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
                    // Lot E4 : ce que l'ADMINISTRATEUR a saisi dans POST /enrollments l'emporte (nom : metadata.name,
                    // sinon description ; lieu : metadata.location, pays : metadata.country). Le nom envoyé par
                    // l'agent (son nom d'hôte) n'est qu'un repli, et reste lisible dans properties.hostname.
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
                    log.info("Appareil edge {} enrôlé pour le locataire {} (enrôlement {})", device.getId(), tenant.getId(), enrollment.getId());
                    return this.deviceRepositoryAdapter.createDevice(tenant, device);
                })
                .flatMap(p -> this.searchOperationAdapter.save(tenant, p).thenReturn(p))
                .flatMap(p -> this.quotaManagerInputPort.incrementOrDecrementValueForQuota(tenant, Quotas.ENROLLMENTS_MAX, -1).thenReturn(p))
                .flatMap(p -> this.quotaManagerInputPort.incrementOrDecrementValueForQuota(tenant, Quotas.DEVICES_MAX, 1).thenReturn(p))
                // Sans jeton (l'appareil n'en a pas) : aucun propriétaire, visible des administrateurs du
                // locataire — la règle de l'ADR 0027, inchangée.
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
     * La révocation edge (ADR 0085, dette 61). Par CHAMP et facultative, comme {@code JobManager#edgeRunDispatcher} :
     * les tests de ce gestionnaire le construisent avec ses arguments positionnels.
     */
    @lombok.Setter
    @Autowired(required = false)
    @org.springframework.context.annotation.Lazy
    private graal.systems.system.adapter.EdgeDeviceRevocationAdapter edgeDeviceRevocation;

    /** Après la suppression : un échec côté edge est dit, il ne fait jamais échouer la suppression. */
    private Mono<Void> revokeAgent(Tenant tenant, Device device) {
        if (this.edgeDeviceRevocation == null || !graal.systems.system.DeviceModes.isAgent(device)) {
            return Mono.empty();
        }
        // Différé : un bean edge absent derrière le proxy @Lazy lèverait à l'ASSEMBLAGE, hors de onErrorResume.
        return Mono.defer(() -> this.edgeDeviceRevocation.revoke(tenant, device))
                .onErrorResume(e -> {
                    log.warn("Device {} supprimé, révocation edge incomplète : {}", device.getId(), e.toString());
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
                // Dette 17 : les affectations portées par la ressource partent avec elle.
                .flatMap(deleted -> this.rbacService.forgetResource(tenant, CommonActions.DEVICE, deleted.getId()).thenReturn(deleted));
    }
}
