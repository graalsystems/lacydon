package graal.systems.core;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.io.Serializable;

/**
 * Une erreur rattachee a un <strong>champ precis</strong> de la requete.
 *
 * <p>S3 — arbitrage 1 du contrat. Le schema {@code Error} n'avait que {@code code},
 * {@code message}, {@code reason} et {@code hint} : aucune reponse ne pouvait dire QUEL champ
 * d'un formulaire etait fautif. La console avait donc du inventer sa propre convention, un
 * {@code mapServerError} par ecran, qui devine le champ a partir du texte du message.</p>
 *
 * <p>{@link #field} est un JSON Pointer (RFC 6901) relatif au corps de la requete pour un champ
 * de corps ({@code /name}, {@code /options/instanceType}), ou le nom nu du parametre pour un
 * parametre de requete ou de chemin ({@code resource_id}).</p>
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class FieldError implements Serializable {

    private String field;

    private String code;

    private String message;

    public String toString() {
        return getField() + ": [" + getCode() + "] " + getMessage();
    }
}
