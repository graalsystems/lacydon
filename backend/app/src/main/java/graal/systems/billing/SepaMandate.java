package graal.systems.billing;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import java.time.Instant;

/**
 * Un mandat SEPA ACTIF, tel que le fichier de prélèvement en a besoin (ADR 0036, 0038) : l'IBAN y est
 * OUVERT (descellé), il ne sort jamais de graal-api autrement que dans le fichier {@code pain.008}
 * que télécharge l'administrateur de la plateforme.
 */
public record SepaMandate(String reference, String holderName, String iban, Instant signedAt, Instant firstCollectionAt) {

    @Override
    public String toString() {
        // Jamais l'IBAN dans un journal.
        return "SepaMandate[" + this.reference + "]";
    }
}
