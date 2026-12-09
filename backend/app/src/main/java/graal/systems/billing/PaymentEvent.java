package graal.systems.billing;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

/**
 * Un événement d'un fournisseur de paiement (webhook Stripe), traduit dans les termes du domaine.
 *
 * @param type                ce qui est arrivé
 * @param tenantId            le locataire, lu dans les métadonnées que graal-api a posées sur l'objet
 * @param remoteTransactionId l'identifiant de l'objet chez le fournisseur (PaymentIntent)
 * @param detail              un message d'échec du fournisseur, s'il y en a un
 */
public record PaymentEvent(Type type, String tenantId, String remoteTransactionId, String detail) {

    public enum Type {
        PAYMENT_SUCCEEDED,
        PAYMENT_FAILED,
        /** Un événement que graal-api ne traite pas : accusé 200, rien d'écrit. */
        IGNORED
    }

    public static PaymentEvent ignored() {
        return new PaymentEvent(Type.IGNORED, null, null, null);
    }
}
