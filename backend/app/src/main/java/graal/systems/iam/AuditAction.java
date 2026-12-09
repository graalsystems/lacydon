package graal.systems.iam;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import lombok.Builder;

import java.time.Instant;

/**
 * Une ligne du journal d'audit des ACTIONS (R2.4, revue du 2026-09-28 §1.10) : qui (humain ou
 * agent), quand, sur quoi, avec quel resultat. Table {@code s_iam.audit_action}, en ajout seul.
 *
 * <p><strong>Aucune donnee sensible</strong> : ni corps de requete, ni chaine de requete, ni
 * en-tete, ni jeton, ni secret. Le chemin est celui de la requete SANS sa query ; les identifiants
 * sont ceux des ressources, jamais leurs valeurs.</p>
 *
 * @param principalType {@code USER} (un humain, par la console), {@code CLIENT} (un jeton machine :
 *                      agent MCP, Application, identite) ou {@code DEVICE}
 * @param principalId   l'identifiant sous lequel le RBAC verifie l'appelant (utilisateur interne, ou
 *                      {@code azp} d'un jeton machine)
 * @param result        {@code ALLOWED} ou {@code DENIED} (refus RBAC) ; le statut HTTP dit le reste
 */
@Builder(toBuilder = true)
@JsonInclude(JsonInclude.Include.NON_NULL)
public record AuditAction(
        String id,
        @JsonProperty("tenant_id") String tenantId,
        Instant created,
        @JsonProperty("principal_type") String principalType,
        @JsonProperty("principal_id") String principalId,
        @JsonProperty("principal_name") String principalName,
        String azp,
        @JsonProperty("project_id") String projectId,
        @JsonProperty("resource_type") String resourceType,
        @JsonProperty("resource_id") String resourceId,
        String action,
        @JsonProperty("operation_id") String operationId,
        String method,
        String path,
        String result,
        @JsonProperty("http_status") Integer httpStatus,
        @JsonProperty("request_id") String requestId,
        String ip,
        /* F8.10 (2026-10-10) : HUMAN, AGENT ou DEVICE — qui a agi, deduit du jeton (jamais d'un en-tete). */
        String actor,
        /* F8.10 (2026-10-10) : READ (GET, HEAD) ou WRITE. */
        String kind,
        /* 2026-12-05 : la référence externe posée au lancement d'un run (POST /jobs/{id}/runs), sinon absente. */
        @JsonProperty("external_ref") String externalRef) {

    public static final String ALLOWED = "ALLOWED";
    public static final String DENIED = "DENIED";

    public static final String HUMAN = "HUMAN";
    public static final String AGENT = "AGENT";
    public static final String DEVICE = "DEVICE";
    /** ADR 0121 §7 : l'annuaire du locataire, par son serveur SCIM (type de principal ET acteur). */
    public static final String SCIM = "SCIM";
    public static final String READ = "READ";
    public static final String WRITE = "WRITE";

    /**
     * L'acteur d'un type de principal : un jeton d'UTILISATEUR est un humain (console, ou un outil
     * qui lui presente son propre jeton) ; un jeton de CLIENT est un agent (serveur MCP en
     * {@code client_credentials}, Application graal, identite d'un job) ; un appareil signe est un
     * appareil. Sert aussi a relire les lignes d'avant la colonne {@code actor}.
     */
    public static String actorOf(String principalType) {
        if (principalType == null) {
            return null;
        }
        return switch (principalType) {
            case "USER" -> HUMAN;
            case "DEVICE" -> DEVICE;
            case "SCIM" -> SCIM;
            default -> AGENT;
        };
    }

    /** La nature d'une methode HTTP : {@code GET} et {@code HEAD} lisent, le reste ecrit. */
    public static String kindOf(String method) {
        return method == null ? null : ("GET".equals(method) || "HEAD".equals(method) ? READ : WRITE);
    }
}
