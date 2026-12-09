package graal.systems.core;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import com.fasterxml.jackson.annotation.JsonInclude;
import lombok.Data;

import java.io.Serializable;
import java.util.List;

@Data
public class Error implements Serializable {

    private String code;

    private String message;

    private String reason;

    private String hint;

    /**
     * Erreurs rattachees a un champ precis de la requete — S3, arbitrage 1 du contrat.
     *
     * <p>{@code NON_EMPTY} : absent du JSON quand il n'y en a pas. C'est ce qui rend l'addition
     * retro-compatible — une erreur globale sort exactement comme avant.</p>
     */
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private List<FieldError> errors;

    /**
     * L'identifiant de la requête en erreur, le même que l'en-tête de réponse {@code X-Request-Id} : le
     * {@code traceId} OpenTelemetry (sans trace, l'identifiant de requête du serveur). Rempli pour les
     * erreurs du SERVEUR — {@code UNKNOWN} (500), {@code DATABASE_BUSY} (503), {@code DATABASE_TIMEOUT}
     * (504) — pour qu'un utilisateur puisse citer une référence et qu'on retrouve la trace et les journaux.
     * {@code NON_EMPTY} : absent ailleurs, une erreur de l'appelant sort exactement comme avant.
     */
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private String traceId;

    /** La même erreur, avec sa référence de requête. */
    public Error withTraceId(String traceId) {
        this.traceId = traceId;
        return this;
    }

    /** Raccourci : une erreur globale qui designe en plus UN champ. */
    public Error withFieldError(String field) {
        if (field != null && !field.isBlank()) {
            this.errors = List.of(new FieldError(field, getCode(), getMessage()));
        }
        return this;
    }

    public String toString() {
        String message = "[" + getCode() + "] " + getMessage();
        if (getReason() != null) {
            message += " - " + getReason();
        }
        if (getHint() != null) {
            message += " -> " + getHint();
        }
        return message;
    }
}
