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
 * The SEPA mandate declared on the subscription form (ADR 0036, MANUAL provider).
 *
 * <p>The tenant does not exist yet when the form is sent ({@code POST /tickets}, often
 * anonymous): the mandate reference (RUM) cannot be drawn, and the tenant's vault does not
 * exist. The ticket therefore keeps the mandate until the tenant is created ({@link ActionManager}):</p>
 * <ul>
 *   <li><b>On submission</b> ({@link #declare}): holder required, IBAN checked (ISO 13616, the same
 *       rules as the manual provider), then <b>sealed by the platform vault</b>
 *       ({@value SharedConstants#ADMIN_TENANT}, ADR 0015); the ticket only carries the masked IBAN, the
 *       seal, the time, the address and the browser of the signatory. Any metadata sent by the
 *       caller is discarded (they choose neither the seal nor the proof).</li>
 *   <li><b>At tenant creation</b> ({@link #open}): the IBAN is unsealed for the single call
 *       to billing, which draws the RUM of the new tenant, signs the mandate and reseals the IBAN under the
 *       tenant's vault. Once the mandate is signed, the seal is removed from the ticket ({@link #forget})
 *       BEFORE the ticket closure writes it ({@link ActionManager} assembles the closure afterwards):
 *       the closed ticket, in the database, only carries the masked IBAN and the proof.</li>
 * </ul>
 * <p>The API never returns the seal or the proof ({@code SubscriptionTicketSecrets.forApi}, applied by
 * {@code TicketHandler} to every response): only the masked IBAN goes out.</p>
 */
final class SignupSepaMandate {

    static final String SEALED_IBAN = graal.systems.support.SubscriptionTicketSecrets.SEALED_IBAN;
    static final String SIGNED_IP = graal.systems.support.SubscriptionTicketSecrets.SIGNED_IP;
    static final String SIGNED_USER_AGENT = graal.systems.support.SubscriptionTicketSecrets.SIGNED_USER_AGENT;
    /** Key of the seal: the same at submission and at tenant creation. */
    static final String SEAL_KEY = graal.systems.support.SubscriptionTicketSecrets.IBAN_SEAL_KEY;

    private SignupSepaMandate() {
    }

    /** The platform vault, without metadata: always the encrypted store in the database (never Vault). */
    static Tenant platform() {
        Tenant tenant = new Tenant();
        tenant.setId(SharedConstants.ADMIN_TENANT);
        return tenant;
    }

    /** Checks and seals the declared mandate; raises an explicit {@code InternalException} (400). */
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
        // The rest (id, provider, status, RUM) is set by billing at tenant creation.
        return declared;
    }

    /** What billing needs to sign the mandate: unsealed IBAN, holder; and the proof kept. */
    record Opened(PaymentMethod paymentMethod, SignatureEvidence evidence) {
    }

    static Opened open(TenantSecretStore secrets, PaymentMethod declared) {
        if (!(declared.getDetails() instanceof SepaDetails sepa)) {
            throw StandardErrorCodes.MANDATE_INVALID.wrapAsException("not a SEPA payment method");
        }
        Metadata metadata = declared.getMetadata();
        Object sealed = metadata == null ? null : metadata.any().get(SEALED_IBAN);
        if (!(sealed instanceof String stored) || !secrets.isSealed(stored)) {
            // A clear or missing IBAN in the ticket is not a mandate declared through this path.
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

    /** Removes the seal from the ticket once the mandate is signed (the proof remains readable on the ticket). */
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
