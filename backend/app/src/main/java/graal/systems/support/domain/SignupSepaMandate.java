package graal.systems.support.domain;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Iban;
import graal.systems.core.Metadata;
import graal.systems.core.PaymentMethod;
import graal.systems.core.SepaDetails;
import graal.systems.core.SharedConstants;
import graal.systems.core.Tenant;
import graal.systems.core.adapter.TenantSecretStore;
import graal.systems.support.SignatureEvidence;
import graal.systems.support.StandardErrorCodes;
import org.apache.commons.lang3.StringUtils;

import java.time.Instant;

/**
 * Le mandat SEPA déclaré sur le formulaire d'abonnement (ADR 0036, fournisseur MANUEL).
 *
 * <p>Le locataire n'existe pas encore quand le formulaire est envoyé ({@code POST /tickets}, souvent
 * anonyme) : la référence de mandat (RUM) ne peut pas être tirée, et le coffre du locataire n'existe
 * pas. Le ticket garde donc le mandat jusqu'à la création du locataire ({@link ActionManager}) :</p>
 * <ul>
 *   <li><b>À l'envoi</b> ({@link #declare}) : titulaire exigé, IBAN vérifié (ISO 13616, les mêmes
 *       règles que le fournisseur manuel), puis <b>scellé par le coffre de la plateforme</b>
 *       ({@value SharedConstants#ADMIN_TENANT}, ADR 0015) ; le ticket ne porte que l'IBAN masqué, le
 *       scellé, l'heure, l'adresse et le navigateur du signataire. Toute métadonnée envoyée par
 *       l'appelant est écartée (il ne choisit ni le scellé ni la preuve).</li>
 *   <li><b>À la création du locataire</b> ({@link #open}) : l'IBAN est descellé pour le seul appel
 *       à billing, qui tire la RUM du nouveau locataire, signe le mandat et rescelle l'IBAN sous le
 *       coffre du locataire. Une fois le mandat signé, le scellé est retiré du ticket ({@link #forget})
 *       AVANT que la fermeture du ticket ne l'écrive ({@link ActionManager} assemble la fermeture après) :
 *       le ticket fermé, en base, ne porte plus que l'IBAN masqué et la preuve.</li>
 * </ul>
 * <p>L'API ne rend jamais le scellé ni la preuve ({@code SubscriptionTicketSecrets.forApi}, appliqué par
 * {@code TicketHandler} à toute réponse) : seul l'IBAN masqué sort.</p>
 */
final class SignupSepaMandate {

    static final String SEALED_IBAN = graal.systems.support.SubscriptionTicketSecrets.SEALED_IBAN;
    static final String SIGNED_IP = graal.systems.support.SubscriptionTicketSecrets.SIGNED_IP;
    static final String SIGNED_USER_AGENT = graal.systems.support.SubscriptionTicketSecrets.SIGNED_USER_AGENT;
    /** Clé du scellé : la même à l'envoi et à la création du locataire. */
    static final String SEAL_KEY = "subscription:sepa-mandate:iban";

    private SignupSepaMandate() {
    }

    /** Le coffre de la plateforme, sans métadonnées : toujours le magasin chiffré en base (jamais Vault). */
    static Tenant platform() {
        Tenant tenant = new Tenant();
        tenant.setId(SharedConstants.ADMIN_TENANT);
        return tenant;
    }

    /** Vérifie et scelle le mandat déclaré ; lève une {@code InternalException} (400) nommée. */
    static PaymentMethod declare(TenantSecretStore secrets, PaymentMethod paymentMethod, SepaDetails sepa,
                                 SignatureEvidence evidence, Instant now) {
        String holder = StringUtils.trimToNull(sepa.getHolderName());
        if (holder == null) {
            throw StandardErrorCodes.MISSING_PARAMETER.wrapAsException("payment_method.details.holder_name");
        }
        String iban = Iban.normalize(sepa.getIban());
        if (!Iban.isValid(iban)) {
            throw StandardErrorCodes.MANDATE_INVALID.wrapAsException("IBAN is not valid");
        }
        SignatureEvidence proof = evidence == null ? SignatureEvidence.none() : evidence;

        SepaDetails masked = new SepaDetails();
        masked.setHolderName(holder);
        masked.setIban(Iban.mask(iban));
        masked.setCountry(iban.substring(0, 2));
        masked.setMandateSignedAt(now);

        Metadata metadata = new Metadata();
        metadata.set(SEALED_IBAN, secrets.seal(platform(), SEAL_KEY, iban));
        if (proof.ip() != null) {
            metadata.set(SIGNED_IP, proof.ip());
        }
        if (proof.userAgent() != null) {
            metadata.set(SIGNED_USER_AGENT, StringUtils.abbreviate(proof.userAgent(), 512));
        }

        PaymentMethod declared = new PaymentMethod();
        declared.setDetails(masked);
        declared.setMetadata(metadata);
        // Le reste (id, fournisseur, statut, RUM) est posé par billing à la création du locataire.
        return declared;
    }

    /** Ce qu'il faut à billing pour signer le mandat : IBAN descellé, titulaire ; et la preuve gardée. */
    record Opened(PaymentMethod paymentMethod, SignatureEvidence evidence) {
    }

    static Opened open(TenantSecretStore secrets, PaymentMethod declared) {
        if (!(declared.getDetails() instanceof SepaDetails sepa)) {
            throw StandardErrorCodes.MANDATE_INVALID.wrapAsException("not a SEPA payment method");
        }
        Metadata metadata = declared.getMetadata();
        Object sealed = metadata == null ? null : metadata.any().get(SEALED_IBAN);
        if (!(sealed instanceof String stored) || !secrets.isSealed(stored)) {
            // Un IBAN en clair ou absent dans le ticket n'est pas un mandat déclaré par ce chemin.
            throw StandardErrorCodes.MANDATE_INVALID.wrapAsException("the declared IBAN is missing");
        }
        String iban = secrets.open(platform(), SEAL_KEY, stored);

        SepaDetails clear = new SepaDetails();
        clear.setHolderName(sepa.getHolderName());
        clear.setIban(iban);
        clear.setCountry(sepa.getCountry());
        PaymentMethod paymentMethod = new PaymentMethod();
        paymentMethod.setDetails(clear);

        SignatureEvidence evidence = new SignatureEvidence(text(metadata, SIGNED_IP), text(metadata, SIGNED_USER_AGENT));
        return new Opened(paymentMethod, evidence);
    }

    /** Retire le scellé du ticket une fois le mandat signé (la preuve, elle, reste lisible au ticket). */
    static void forget(PaymentMethod declared) {
        if (declared != null && declared.getMetadata() != null) {
            declared.getMetadata().any().remove(SEALED_IBAN);
        }
    }

    private static String text(Metadata metadata, String key) {
        Object value = metadata.any().get(key);
        return value instanceof String s ? s : null;
    }
}
