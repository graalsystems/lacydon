package graal.systems.billing;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import com.fasterxml.jackson.annotation.JsonInclude;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/** Les coordonnées bancaires de l'opérateur, où virer le montant d'une facture (fournisseur manuel). */
@Data
@NoArgsConstructor
@AllArgsConstructor
@JsonInclude(JsonInclude.Include.NON_EMPTY)
public class BankTransferCoordinates {
    private String beneficiary;
    private String iban;
    private String bic;

    @com.fasterxml.jackson.annotation.JsonIgnore
    public boolean isEmpty() {
        return (this.iban == null || this.iban.isBlank()) && (this.bic == null || this.bic.isBlank());
    }
}
