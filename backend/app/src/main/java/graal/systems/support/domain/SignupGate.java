package graal.systems.support.domain;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2026 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.FeatureDisabledException;
import graal.systems.core.SharedErrorCodes;
import graal.systems.core.date.InstantFactory;
import graal.systems.security.rbac.RbacService;
import graal.systems.support.SignupInvitation;
import graal.systems.support.SubscriptionDetails;
import graal.systems.support.Ticket;
import graal.systems.support.port.SignupGateInputPort;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.Locale;

/**
 * Le portail de l'inscription (D9, 2026-11-15). Jeton sans état : {@code base64url(v1|email|échéance|aléa)} suivi de
 * {@code .base64url(HMAC-SHA256)}. Lié à une adresse (celle du contact de la demande) et à une échéance ; il
 * n'est pas à usage unique, mais ne crée rien seul : le locataire n'apparaît qu'à l'exécution du ticket, réservée à
 * l'administrateur de la plateforme ({@link #requireOperator()}).
 */
@Slf4j
@Service
public class SignupGate implements SignupGateInputPort {

    static final int MIN_KEY_LENGTH = 32;
    private static final int MAX_TOKEN_LENGTH = 512;

    private final SignupSettings settings;
    private final InstantFactory instantFactory;
    private final RbacService rbacService;
    private final SecureRandom random = new SecureRandom();

    @Autowired
    public SignupGate(SignupSettings settings, InstantFactory instantFactory, RbacService rbacService) {
        this.settings = settings;
        this.instantFactory = instantFactory;
        this.rbacService = rbacService;
        String key = settings.getInvitationSecret();
        if (StringUtils.isNotBlank(key) && key.length() < MIN_KEY_LENGTH) {
            throw new IllegalStateException("GRAAL_SIGNUP_INVITATION_SECRET est trop courte (" + key.length()
                    + " caractères, " + MIN_KEY_LENGTH + " au moins) : graal-api refuse de démarrer."
                    + " La générer : openssl rand -hex 32");
        }
        if (StringUtils.isBlank(key)) {
            log.warn("GRAAL_SIGNUP_INVITATION_SECRET absente : l'inscription est FERMÉE (aucune invitation ne peut être émise ni acceptée).");
        }
    }

    private boolean enabled() {
        return StringUtils.isNotBlank(this.settings.getInvitationSecret());
    }

    private static Mono<Void> refuse() {
        return Mono.error(SharedErrorCodes.UNAUTHORIZED.wrapAsException(FEATURE));
    }

    @Override
    public Mono<Void> admit(Ticket ticket, String invitation) {
        if (!(ticket.getDetails() instanceof SubscriptionDetails d)) {
            return Mono.empty();
        }
        return this.rbacService.isPlatformAdministrator().flatMap(admin -> {
            if (admin) {
                return Mono.<Void>empty();
            }
            String email = d.getContact() == null ? null : d.getContact().getEmail();
            if (!enabled() || StringUtils.isBlank(email) || !valid(invitation, email)) {
                log.warn("Demande d'abonnement refusée : invitation absente, invalide ou expirée.");
                return refuse();
            }
            return Mono.<Void>empty();
        });
    }

    @Override
    public Mono<Void> requireOperator() {
        return this.rbacService.isPlatformAdministrator()
                .flatMap(admin -> admin ? Mono.<Void>empty() : refuse());
    }

    @Override
    public Mono<SignupInvitation> invite(String email, Duration validity) {
        return requireOperator().then(Mono.defer(() -> {
            if (!enabled()) {
                return Mono.<SignupInvitation>error(new FeatureDisabledException(FEATURE));
            }
            if (StringUtils.isBlank(email) || !email.contains("@") || email.length() > 254) {
                return Mono.<SignupInvitation>error(SharedErrorCodes.MISSING_PARAMETER.wrapAsException("email"));
            }
            Duration v = validity == null ? this.settings.getInvitationValidity() : validity;
            if (v.isNegative() || v.isZero() || v.compareTo(this.settings.getInvitationMaxValidity()) > 0) {
                v = this.settings.getInvitationMaxValidity();
            }
            Instant expires = this.instantFactory.now().plus(v);
            byte[] nonce = new byte[9];
            this.random.nextBytes(nonce);
            String normalized = email.trim().toLowerCase(Locale.ROOT);
            String payload = "v1|" + normalized + "|" + expires.getEpochSecond() + "|" + Base64.getUrlEncoder().withoutPadding().encodeToString(nonce);
            String p = b64(payload.getBytes(StandardCharsets.UTF_8));
            return Mono.just(new SignupInvitation(p + "." + b64(hmac(p)), normalized, Instant.ofEpochSecond(expires.getEpochSecond())));
        }));
    }

    /** Signature, adresse et échéance ; temps constant sur la signature. Jamais d'exception : faux. */
    boolean valid(String token, String email) {
        if (StringUtils.isBlank(token) || token.length() > MAX_TOKEN_LENGTH || StringUtils.isBlank(email)) {
            return false;
        }
        try {
            int dot = token.indexOf('.');
            if (dot <= 0 || dot == token.length() - 1) {
                return false;
            }
            String p = token.substring(0, dot);
            byte[] given = Base64.getUrlDecoder().decode(token.substring(dot + 1));
            if (!MessageDigest.isEqual(hmac(p), given)) {
                return false;
            }
            String[] parts = new String(Base64.getUrlDecoder().decode(p), StandardCharsets.UTF_8).split("\\|", -1);
            if (parts.length != 4 || !"v1".equals(parts[0])) {
                return false;
            }
            if (!parts[1].equals(email.trim().toLowerCase(Locale.ROOT))) {
                return false;
            }
            return this.instantFactory.now().getEpochSecond() < Long.parseLong(parts[2]);
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    private byte[] hmac(String data) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(this.settings.getInvitationSecret().getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return mac.doFinal(data.getBytes(StandardCharsets.UTF_8));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String b64(byte[] bytes) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }
}
