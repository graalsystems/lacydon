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
 * L'enrôlement EDGE (ADR 0085 §7, protocole v1 §7) : le code court et la CSR.
 *
 * <h2>Le code</h2>
 * <p>{@code POST /enrollments} le pose ({@link #issueCode}) : 8 caractères d'un alphabet SANS ambiguïté
 * ({@code [A-Z2-9]} moins {@code I} et {@code O} : 32 symboles, 40 bits), écrit {@code XXXX-XXXX},
 * valable {@code graal.edge.enrollment.code-ttl} (24 h), usage unique, stocké en empreinte HMAC
 * seulement ({@link EdgeKeys#codeDigest}). Rendu UNE fois, avec la commande d'installation.</p>
 *
 * <h2>L'enrôlement</h2>
 * <p>{@code POST /api/v1/edge/enroll}, PUBLIC (corps et débit bornés comme {@code POST /devices}) :
 * {@code {code, csr, name?, agent_version}}. La CSR doit être une PKCS#10 PEM sur P-256 (courbe nommée),
 * signée ECDSA/SHA-256 par SA clé (preuve de possession). Puis le code est consommé (usage unique),
 * l'enrôlement aussi, et le device naît en mode {@code agent}, non fiable, sans propriétaire
 * ({@link DeviceManagerInputPort#enrollAgent}). Tout refus est le même 400 {@code ENROLLMENT_REFUSED},
 * opaque pour l'appelant, raison au journal.</p>
 */
@Slf4j
public class EdgeEnrollment implements EdgeEnrollmentCodeAdapter {

    /** 32 symboles : A-Z sans I ni O, puis 2-9. */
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

    /** Le mode agent est-il utilisable ? */
    public boolean active() {
        return this.settings.enabled() && this.keys.active();
    }

    // ── le code ─────────────────────────────────────────────────────────────────────────────────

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

    /** {@code abcd-efgh} → {@code ABCDEFGH} ; vide si ce n'est pas un code. */
    static Optional<String> normalize(String code) {
        if (code == null || code.length() > 32) {
            return Optional.empty();
        }
        String value = code.trim().toUpperCase(java.util.Locale.ROOT).replace("-", "").replace(" ", "");
        return CODE.matcher(value).matches() ? Optional.of(value) : Optional.empty();
    }

    /** La commande d'installation (ADR 0085 §7) ; vide si l'URL de l'API n'est pas configurée. */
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
                        log.warn("Edge : code d'enrôlement émis sans commande d'installation — graal.devices.api-endpoint (GRAAL_DEVICES_API_ENDPOINT) est vide");
                    }
                    enrollment.setInstallCommand(command.orElse(null));
                    return enrollment;
                }));
    }

    // ── l'enrôlement ────────────────────────────────────────────────────────────────────────────

    /** Une CSR vérifiée : sa clé publique (P-256, forme canonique). */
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

    /** La réponse 201 du §7 ; erreurs : 400 {@code ENROLLMENT_REFUSED} (opaque), 501 si le mode agent est coupé. */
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
                                                    // Consommé AVANT la création (ADR 0027) : de deux POST du même code, un seul gagne.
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
        log.warn("POST /api/v1/edge/enroll refusé : {}", e instanceof InternalException internal && internal.getError() != null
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
