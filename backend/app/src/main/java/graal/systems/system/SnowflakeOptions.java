package graal.systems.system;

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

import lombok.Data;
import lombok.EqualsAndHashCode;

/**
 * Un entrepôt Snowflake (ADR 0094, 2026-10-27). Ajouts au contrat, tous {@code NON_EMPTY} :
 * <ul>
 *   <li>{@code account} — l'identifiant du compte ({@code orgname-accountname}, ou le localisateur
 *       {@code xy12345.eu-west-1}) : l'hôte en est déduit ({@code <account>.snowflakecomputing.com}) quand
 *       {@code host} est absent. Un {@code host} explicite doit rester sous {@code snowflakecomputing.com}
 *       ou {@code snowflakecomputing.cn} (PrivateLink compris) ;</li>
 *   <li>{@code warehouse} — l'entrepôt de CALCUL (virtual warehouse) ; {@code role} — le rôle de session ;</li>
 *   <li>{@code authentication} — {@code password} (défaut) ou {@code key_pair} : le secret de l'entrepôt
 *       ({@code password} au contrat) porte alors la clé privée PKCS#8 en PEM, non chiffrée (elle est
 *       scellée dans le coffre du locataire, ADR 0015).</li>
 * </ul>
 */
@Data
@EqualsAndHashCode(callSuper = false)
public class SnowflakeOptions extends ExternalDataWarehouseOptions {

    public static final String AUTH_PASSWORD = "password";
    public static final String AUTH_KEY_PAIR = "key_pair";

    private String account;
    private String warehouse;
    private String role;
    private String authentication;
}
