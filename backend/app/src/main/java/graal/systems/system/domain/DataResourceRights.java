package graal.systems.system.domain;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Tenant;
import graal.systems.security.rbac.CommonActions;
import graal.systems.security.rbac.RbacService;
import graal.systems.security.rbac.Scope;
import graal.systems.system.LowCodeCredentials;
import org.apache.commons.lang3.StringUtils;
import reactor.core.publisher.Mono;

import java.util.List;
import java.util.Map;

/**
 * Le droit de CRÉER une ressource de données du locataire — flux, entrepôt, bucket — et de la
 * RATTACHER à un projet ({@code docs/adr/0096-droits-des-ressources-de-donnees.md}).
 *
 * <ul>
 *   <li><strong>Instancier une ressource gérée</strong> (flux Kafka/Pulsar déployé, schéma du Trino de
 *       la plateforme, bucket créé sur l'infrastructure) consomme le calcul ou le stockage de la
 *       plateforme : {@code /<r>/create} sur le LOCATAIRE, et rien d'autre ne l'ouvre.</li>
 *   <li><strong>Déclarer une ressource externe</strong> (flux existant, base externe, bucket S3
 *       existant) : {@code /<r>/create} sur le locataire, OU sur le projet que nomme le label
 *       {@link LowCodeCredentials#PROJECT_LABEL} — les rôles de projet le portent.</li>
 *   <li><strong>Rattacher</strong> (poser ou changer ce label, à la création comme à la modification)
 *       exige en plus {@code /project/edit} sur le projet visé — la règle que les buckets et les secrets
 *       appliquaient déjà (revue du 2026-09-30, point 2) ; le retirer n'exige rien de plus.</li>
 * </ul>
 *
 * <p>Le créateur devient propriétaire (rôle Owner sur la ressource) ; lire, utiliser, modifier et
 * supprimer se décident ensuite sur la ressource, par affectation.</p>
 */
final class DataResourceRights {

    private DataResourceRights() {
    }

    /** Le projet que nomme le label de rattachement, ou {@code null}. */
    static String project(Map<String, String> labels) {
        String project = labels == null ? null : labels.get(LowCodeCredentials.PROJECT_LABEL);
        return StringUtils.isBlank(project) ? null : project;
    }

    /**
     * {@code action} si l'appelant peut créer la ressource : {@code createPermission} sur le locataire,
     * ou — ressource EXTERNE rattachée à un projet — sur ce projet ; et {@code /project/edit} sur le
     * projet visé quand la ressource y est rattachée. Refus : {@code UNAUTHORIZED} (403), noté au
     * journal d'audit.
     */
    static <T> Mono<T> doIfCanCreate(RbacService rbac, Tenant tenant, String createPermission, boolean managed,
                                     Map<String, String> labels, Mono<T> action) {
        String project = project(labels);
        Scope onTenant = Scope.of(CommonActions.TENANT, tenant.getId(), createPermission);
        List<Scope> create = managed || project == null
                ? List.of(onTenant)
                : List.of(onTenant, Scope.of(CommonActions.PROJECT, project, createPermission));
        Mono<T> attached = project == null ? action
                : rbac.doIfPermission(tenant, CommonActions.PROJECT, project, CommonActions.PROJECT_EDIT, action);
        return rbac.doIfAnyPermissions(tenant, create, attached);
    }

    /**
     * Le rattachement à la modification : poser ou changer le label exige {@code /project/edit} sur le
     * projet VISÉ ; le retirer ou le garder n'exige rien de plus que le droit sur la ressource.
     */
    static <T> Mono<T> doIfCanAttach(RbacService rbac, Tenant tenant, Map<String, String> newLabels,
                                     Map<String, String> oldLabels, Mono<T> action) {
        String wanted = project(newLabels);
        String before = project(oldLabels);
        if (wanted == null || wanted.equals(before)) {
            return action;
        }
        return rbac.doIfPermission(tenant, CommonActions.PROJECT, wanted, CommonActions.PROJECT_EDIT, action);
    }
}
