package graal.systems.system.domain;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.SignatureAuthenticationToken;
import graal.systems.core.date.InstantFactory;
import graal.systems.system.CryptoUtils;
import graal.systems.system.Device;
import graal.systems.system.adapter.DeviceNonceRepositoryAdapter;
import lombok.extern.slf4j.Slf4j;
import org.bouncycastle.util.encoders.Base64;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.Signature;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * Vérifie la requête SIGNÉE d'un appareil (ADR 0027) : signature ECDSA de la requête entière,
 * fenêtre de validité de la date, nonce à usage unique.
 *
 * <h2>Pourquoi</h2>
 * <p>Le legacy vérifiait une signature de {@code "<deviceId>\n"} : la même pour toutes les requêtes
 * de l'appareil, pour toujours, quel que soit le corps. Capturée une fois, elle permettait de
 * réécrire le {@code target.kubeconfig} de l'appareil — donc d'envoyer ses runs, avec le Secret de
 * chaque run (ADR 0025), vers un cluster choisi par l'attaquant.</p>
 *
 * <h2>Ce qui est refusé</h2>
 * <ul>
 *   <li>la forme du legacy (sans {@code X-Graal-Date} ni {@code X-Graal-Nonce}) ;</li>
 *   <li>une date hors de {@code now ± graal.devices.signature.max-skew} (défaut 5 min) ;</li>
 *   <li>un nonce déjà vu pour cet appareil pendant la fenêtre (il est retenu deux fois la
 *       fenêtre : au-delà, la date seule le refuse) ;</li>
 *   <li>un chemin qui ne désigne pas CET appareil ;</li>
 *   <li>une signature qui ne couvre pas exactement {@link SignatureAuthenticationToken#canonicalPayload()}.</li>
 * </ul>
 *
 * <h2>Le registre des nonces est PARTAGÉ (audit R3.6, dette 38 fermée)</h2>
 * <p>Il était EN MÉMOIRE (cache Guava), local au processus : à deux répliques, une requête rejouée
 * dans la fenêtre vers l'AUTRE réplique passait. Il est en base ({@link DeviceNonceRepositoryAdapter},
 * {@code s_system.device_nonce}, clé unique {@code (device_id, nonce)}, insertion conditionnelle) :
 * le refus vaut pour toute la flotte.</p>
 */
@Slf4j
@Component
public class DeviceRequestVerifier {

    static final Pattern NONCE = Pattern.compile("[A-Za-z0-9_-]{16,128}");

    private final InstantFactory instantFactory;
    private final Duration maxSkew;
    private final DeviceNonceRepositoryAdapter nonces;

    public DeviceRequestVerifier(InstantFactory instantFactory,
                                 @Value("${graal.devices.signature.max-skew:PT5M}") Duration maxSkew,
                                 DeviceNonceRepositoryAdapter nonces) {
        this.instantFactory = instantFactory;
        this.maxSkew = maxSkew;
        this.nonces = nonces;
    }

    /**
     * @return la raison du refus, ou vide si la requête est bien celle de l'appareil, fraîche et
     * jamais vue. Une requête acceptée est marquée ({@link SignatureAuthenticationToken#markVerifiedFor}) :
     * la relire dans la MÊME requête ne la fait pas passer pour un rejeu.
     */
    public Mono<Optional<String>> verify(Device device, SignatureAuthenticationToken token) {
        if (device != null && device.getId() != null && token.isVerifiedFor(device.getId())) {
            return Mono.just(Optional.empty());
        }
        Optional<String> refusal = check(device, token);
        if (refusal.isPresent()) {
            return Mono.just(refusal);
        }
        // Le nonce n'est consommé qu'APRÈS une signature valide : un tiers sans la clé ne peut ni
        // remplir le registre ni « brûler » les nonces de l'appareil.
        Instant now = this.instantFactory.now();
        return this.nonces.claim(device.getId(), token.getNonce(), now, now.minus(this.maxSkew.multipliedBy(2)))
                .map(fresh -> {
                    if (!fresh) {
                        log.warn("Rejeu refusé : nonce déjà présenté pour l'appareil {}", device.getId());
                        return Optional.of("replayed request: nonce already used");
                    }
                    token.markVerifiedFor(device.getId());
                    return Optional.<String>empty();
                });
    }

    /** Tout ce qui se vérifie sans le registre : forme, chemin, fenêtre, forme du nonce, signature. */
    private Optional<String> check(Device device, SignatureAuthenticationToken token) {
        if (device == null || device.getId() == null) {
            return Optional.of("unknown device");
        }
        if (!token.isComplete()) {
            return Optional.of("legacy signature refused: headers " + SignatureAuthenticationToken.DATE_HEADER
                    + " and " + SignatureAuthenticationToken.NONCE_HEADER + " are required (ADR 0027)");
        }
        if (device.getPublicKey() == null) {
            return Optional.of("device has no public key");
        }
        String expectedPath = "/api/v1/devices/" + device.getId();
        if (!expectedPath.equals(token.getPath())) {
            return Optional.of("signed path does not designate this device");
        }
        Instant signedAt;
        try {
            signedAt = Instant.ofEpochSecond(Long.parseLong(token.getDate().trim()));
        } catch (RuntimeException e) {
            return Optional.of(SignatureAuthenticationToken.DATE_HEADER + " must be a number of seconds since the Unix epoch");
        }
        Instant now = this.instantFactory.now();
        if (Duration.between(signedAt, now).abs().compareTo(this.maxSkew) > 0) {
            return Optional.of("signature outside the validity window (" + this.maxSkew + ")");
        }
        if (!NONCE.matcher(token.getNonce()).matches()) {
            return Optional.of(SignatureAuthenticationToken.NONCE_HEADER + " must be 16 to 128 characters [A-Za-z0-9_-]");
        }
        try {
            Signature verifier = Signature.getInstance(CryptoUtils.SIGNATURE_ALGORITHM, CryptoUtils.BOUNCY_CASTLE);
            verifier.initVerify(device.getPublicKey());
            verifier.update(token.canonicalPayload().getBytes(StandardCharsets.UTF_8));
            if (!verifier.verify(Base64.decode(token.getSignature()))) {
                return Optional.of("signature does not match the request");
            }
        } catch (GeneralSecurityException | RuntimeException e) {
            // Base64 illisible, DER mal formé : un refus, pas un 500.
            log.debug("Signature d'appareil illisible pour {} : {}", device.getId(), e.getMessage());
            return Optional.of("signature does not match the request");
        }
        return Optional.empty();
    }
}
