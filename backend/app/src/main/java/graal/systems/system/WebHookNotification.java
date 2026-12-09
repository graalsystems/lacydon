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

import java.util.Map;

/**
 * Une alerte par webhook. Depuis le 2026-10-19 (chantier P2 « alertes produit ») :
 * <ul>
 *   <li>{@code id} est posé par le SERVEUR à la première écriture de la notification ; il désigne le
 *   secret de signature et les envois de l'historique ;</li>
 *   <li>{@code secret} (HMAC-SHA256 de {@code X-Graal-Signature}) n'est rendu qu'UNE fois, dans la
 *   réponse de l'écriture qui l'a créé ; il est scellé par le coffre du locataire
 *   ({@code s_system.notification_secret}) et n'est jamais écrit dans le JSON du job ;</li>
 *   <li>{@code includeLogTail} : la fin du journal du run part dans l'alerte d'échec (faux par défaut :
 *   un journal peut contenir des données).</li>
 * </ul>
 */
@Data
public class WebHookNotification implements Notification {
    private String id;
    private String url;
    private String method;
    /** Souvent un jeton du destinataire : jamais dans un journal (toString). */
    @lombok.ToString.Exclude
    private Map<String, String> headers;
    /** Rendu une seule fois ; jamais persisté en clair, jamais dans un journal. */
    @lombok.ToString.Exclude
    @lombok.EqualsAndHashCode.Exclude
    private String secret;
    private Boolean includeLogTail;
}
