package graal.systems.system.edge;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.FeatureDisabledException;
import graal.systems.core.InternalException;
import graal.systems.core.Tenant;
import graal.systems.core.date.InstantFactory;
import graal.systems.core.reactive.Blocking;
import graal.systems.system.CryptoUtils;
import graal.systems.system.Device;
import graal.systems.system.Enrollment;
import graal.systems.system.StandardErrorCodes;
import graal.systems.system.adapter.EdgeEnrollmentCodeAdapter;
import graal.systems.system.port.DeviceManagerInputPort;
import graal.systems.system.port.TenantManagerInputPort;
import lombok.extern.slf4j.Slf4j;
import org.bouncycastle.asn1.x9.X9ObjectIdentifiers;
import org.bouncycastle.openssl.PEMParser;
import org.bouncycastle.operator.jcajce.JcaContentVerifierProviderBuilder;
import org.bouncycastle.pkcs.PKCS10CertificationRequest;
import reactor.core.publisher.Mono;
import tools.jackson.databind.JsonNode;

import java.io.StringReader;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * EDGE enrollment (ADR 0085 §7, protocol v1 §7): the short code and the CSR.
 *
 * <h2>The code</h2>
 * <p>{@code POST /enrollments} sets it ({@link #issueCode}): 8 characters of an UNAMBIGUOUS alphabet
 * ({@code [A-Z2-9]} minus {@code I} and {@code O}: 32 symbols, 40 bits), written {@code XXXX-XXXX},
 * valid {@code graal.edge.enrollment.code-ttl} (24 h), single use, stored as an HMAC digest
 * only ({@link EdgeKeys#codeDigest}). Returned ONCE, with the installation command.</p>
 *
 * <h2>Enrollment</h2>
 * <p>{@code POST /api/v1/edge/enroll}, PUBLIC (body and rate bounded like {@code POST /devices}):
 * {@code {code, csr, name?, agent_version}}. The CSR must be a PKCS#10 PEM on P-256 (named curve),
 * signed ECDSA/SHA-256 by ITS key (proof of possession). Then the code is consumed (single use),
 * the enrollment too, and the device is born in {@code agent} mode, untrusted, without an owner
 * ({@link DeviceManagerInputPort#enrollAgent}). Every refusal is the same 400 {@code ENROLLMENT_REFUSED},
 * opaque to the caller, reason in the log.</p>
 */
@Slf4j
public class EdgeEnrollment implements EdgeEnrollmentCodeAdapter {

    /** 32 symbols: A-Z without I or O, then 2-9. */
    static final String ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789";
    static final Pattern CODE = Pattern.compile("[A-HJ-NP-Z2-9]{8}");
    static final int MAX_CSR_CHARS = 16 * 1024;

    private final EdgeSettings settings;
    private final EdgeKeys keys;
    private final EdgeStore store;
    private final DeviceManagerInputPort devices;
    private final TenantManagerInputPort tenants;
    private final InstantFactory clock;
    private final SecureRandom random = new SecureRandom();

    public EdgeEnrollment(EdgeSettings settings, EdgeKeys keys, EdgeStore store, DeviceManagerInputPort devices,
                          TenantManagerInputPort tenants, InstantFactory clock) {
        this.settings = settings;
        this.keys = keys;
        this.store = store;
        this.devices = devices;
        this.tenants = tenants;
        this.clock = clock;
    }

    /** Is agent mode usable? */
    public boolean active() {
        return this.settings.enabled() && this.keys.active();
    }

    // ── the code ─────────────────────────────────────────────────────────────────────────────────

    String newCode() {
        StringBuilder code = new StringBuilder(9);
        for (int i = 0; i < 8; i++) {
            if (i == 4) {
                code.append('-');
            }
            code.append(ALPHABET.charAt(this.random.nextInt(ALPHABET.length())));
        }
        return code.toString();
    }

    /** {@code abcd-efgh} → {@code ABCDEFGH}; empty if it is not a code. */
    static Optional<String> normalize(String code) {
        if (code == null || code.length() > 32) {
            return Optional.empty();
        }
        String value = code.trim().toUpperCase(java.util.Locale.ROOT).replace("-", "").replace(" ", "");
        return CODE.matcher(value).matches() ? Optional.of(value) : Optional.empty();
    }

    /** The installation command (ADR 0085 §7); empty if the API URL is not configured. */
    Optional<String> installCommand(String code) {
        return this.settings.api().map(api -> "curl -fsSL " + api + "/api/v1/edge/install.sh | sudo sh -s -- --code " + code);
    }

    @Override
    public Mono<Enrollment> issueCode(Tenant tenant, Enrollment enrollment) {
        if (!active()) {
            return Mono.just(enrollment);
        }
        String code = newCode();
        Instant now = this.clock.now();
        String digest = this.keys.codeDigest(normalize(code).orElseThrow());
        return this.store.saveCode(digest, tenant.getId(), enrollment.getId(), now.plus(this.settings.codeTtl()), now)
                .then(Mono.fromSupplier(() -> {
                    enrollment.setCode(code);
                    Optional<String> command = installCommand(code);
                    if (command.isEmpty()) {
                        log.warn("Edge: enrollment code issued without an installation command — graal.devices.api-endpoint (GRAAL_DEVICES_API_ENDPOINT) is empty");
                    }
                    enrollment.setInstallCommand(command.orElse(null));
                    return enrollment;
                }));
    }

    // ── enrollment ────────────────────────────────────────────────────────────────────────────

    /** A verified CSR: its public key (P-256, canonical form). */
    static PublicKey verifiedCsr(String pem) {
        if (pem == null || pem.isBlank() || pem.length() > MAX_CSR_CHARS) {
            throw refused("csr is missing or too large");
        }
        PKCS10CertificationRequest csr;
        try (PEMParser parser = new PEMParser(new StringReader(pem))) {
            Object object = parser.readObject();
            if (!(object instanceof PKCS10CertificationRequest request)) {
                throw refused("csr is not a PEM PKCS#10 certification request");
            }
            csr = request;
        } catch (java.io.IOException | RuntimeException e) {
            if (e instanceof InternalException internal) {
                throw internal;
            }
            throw refused("unreadable csr");
        }
        if (!EdgeCrypto.isNamedP256(csr.getSubjectPublicKeyInfo())) {
            throw refused("the csr key is not an EC P-256 key (named curve secp256r1)");
        }
        if (!X9ObjectIdentifiers.ecdsa_with_SHA256.equals(csr.getSignatureAlgorithm().getAlgorithm())) {
            throw refused("the csr must be signed with ecdsa-with-SHA256");
        }
        try {
            if (!csr.isSignatureValid(new JcaContentVerifierProviderBuilder().setProvider(CryptoUtils.BOUNCY_CASTLE)
                    .build(csr.getSubjectPublicKeyInfo()))) {
                throw refused("the csr signature does not match its key (no proof of possession)");
            }
            return EdgeCrypto.publicKey(csr.getSubjectPublicKeyInfo().getEncoded("DER"));
        } catch (InternalException e) {
            throw e;
        } catch (Exception e) {
            throw refused("the csr signature does not match its key (no proof of possession)");
        }
    }

    private static InternalException refused(String why) {
        return StandardErrorCodes.ENROLLMENT_REFUSED.wrapAsException(why);
    }

    /** The 201 response of §7; errors: 400 {@code ENROLLMENT_REFUSED} (opaque), 501 if agent mode is disabled. */
    public Mono<Map<String, Object>> enroll(byte[] body) {
        if (!active()) {
            return Mono.error(new FeatureDisabledException("edge"));
        }
        Optional<String> mqtt = this.settings.mqtt();
        if (mqtt.isEmpty()) {
            return Mono.error(StandardErrorCodes.EDGE_DISABLED.wrapAsException(
                    "no MQTT URL (graal.edge.mqtt.url, or graal.devices.api-endpoint to derive wss://<host>/mqtt)"));
        }
        JsonNode request = body == null || body.length == 0 ? null : EdgeJson.read(body);
        if (request == null || !request.isObject()) {
            return opaque(refused("the body must be a JSON object {code, csr, name?, agent_version}"));
        }
        String codeText = request.path("code").isString() ? request.path("code").asString() : null;
        String csrText = request.path("csr").isString() ? request.path("csr").asString() : null;
        String name = request.path("name").isString() ? request.path("name").asString() : null;
        String agentVersion = request.path("agent_version").isString() ? request.path("agent_version").asString() : null;
        Optional<String> code = normalize(codeText);
        if (code.isEmpty()) {
            return opaque(refused("the code is missing or is not XXXX-XXXX ([A-Z2-9])"));
        }
        String digest = this.keys.codeDigest(code.get());
        return Blocking.call(() -> verifiedCsr(csrText))
                .flatMap(key -> this.store.findCode(digest)
                        .switchIfEmpty(Mono.error(() -> refused("unknown or already used code")))
                        .flatMap(stored -> {
                            Instant now = this.clock.now();
                            if (stored.expiresAt() == null || !stored.expiresAt().isAfter(now)) {
                                return Mono.error(refused("the code is expired"));
                            }
                            return this.tenants.findTenantById(stored.tenantId())
                                    .switchIfEmpty(Mono.error(() -> refused("unknown tenant")))
                                    .flatMap(tenant -> this.devices.enrollAgent(tenant, stored.enrollmentId(), key, name, agentVersion,
                                                    // Consumed BEFORE creation (ADR 0027): of two POSTs of the same code, only one wins.
                                                    this.store.consumeCode(digest, now))
                                            .map(device -> response(tenant, device)));
                        }))
                .onErrorResume(EdgeEnrollment::isRefusal, EdgeEnrollment::opaque);
    }

    private static boolean isRefusal(Throwable e) {
        return e instanceof InternalException internal && internal.getError() != null
                && "ENROLLMENT_REFUSED".equals(internal.getError().getCode());
    }

    private static <T> Mono<T> opaque(Throwable e) {
        log.warn("POST /api/v1/edge/enroll refused: {}", e instanceof InternalException internal && internal.getError() != null
                ? internal.getError().getMessage() : e.toString());
        return Mono.error(StandardErrorCodes.ENROLLMENT_REFUSED_OPAQUE.wrapAsException());
    }

    Map<String, Object> response(Tenant tenant, Device device) {
        Map<String, Object> mqtt = new LinkedHashMap<>();
        mqtt.put("url", this.settings.mqtt().orElseThrow());
        mqtt.put("topic_cmd", EdgeSettings.commandTopic(tenant.getId(), device.getId()));
        mqtt.put("topic_evt", EdgeSettings.eventTopic(tenant.getId(), device.getId()));
        mqtt.put("username", device.getId());
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("device_id", device.getId());
        response.put("tenant", tenant.getId());
        response.put("platform_kid", this.keys.kid());
        response.put("platform_public_key", this.keys.publicKeyPem());
        response.put("mqtt", mqtt);
        return response;
    }
}
