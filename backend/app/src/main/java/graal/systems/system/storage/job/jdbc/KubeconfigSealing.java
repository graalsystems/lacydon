package graal.systems.system.storage.job.jdbc;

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

import graal.systems.core.Tenant;
import graal.systems.core.adapter.TenantSecretStore;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * Le {@code kubeconfig} d'une cible Kubernetes (infrastructure, device) SCELLÉ en base par le coffre
 * du locataire (ADR 0015), ouvert à la lecture : le domaine ne voit que du clair, la colonne
 * {@code target} ne porte plus le jeton du cluster (dette 39, 2026-10-02). Avant : quiconque lisait
 * {@code s_system.infrastructure} ou {@code s_system.device} obtenait l'accès au cluster.
 *
 * <p>Travaille sur le JSON de {@code target}, jamais sur l'objet du domaine (qui reste en clair
 * pour l'appelant). La clé du scellement ({@code kubeconfig:<type>:<id>}) entre dans la donnée
 * associée d'AES-GCM : une valeur scellée recopiée sur une autre ligne ne s'ouvre pas.</p>
 *
 * <p>Compatibilité : une valeur non scellée (lignes écrites avant) est lue telle quelle
 * ({@link TenantSecretStore#open}) et scellée à la prochaine écriture. Sans locataire (infrastructure
 * globale de la plateforme) ou sans coffre (module coupé), la valeur reste en clair, et on le dit.</p>
 */
@Slf4j
final class KubeconfigSealing {

    static final String FIELD = "kubeconfig";

    private KubeconfigSealing() {
    }

    static String key(String type, String id) {
        return "kubeconfig:" + type + ":" + id;
    }

    static String seal(TenantSecretStore store, ObjectMapper mapper, String tenantId, String type, String id, String targetJson) {
        return transform(mapper, targetJson, value -> {
            if (store == null || StringUtils.isBlank(tenantId) || StringUtils.isBlank(id)) {
                log.warn("kubeconfig de {} {} écrit EN CLAIR : {}", type, id, store == null ? "aucun coffre de locataire" : "pas de locataire");
                return value;
            }
            return store.isSealed(value) ? value : store.seal(tenant(tenantId), key(type, id), value);
        });
    }

    static String open(TenantSecretStore store, ObjectMapper mapper, String tenantId, String type, String id, String targetJson) {
        return transform(mapper, targetJson, value -> {
            if (store == null || !store.isSealed(value)) {
                return value;
            }
            return store.open(tenant(tenantId), key(type, id), value);
        });
    }

    private static String transform(ObjectMapper mapper, String targetJson, java.util.function.UnaryOperator<String> kubeconfig) {
        if (StringUtils.isBlank(targetJson) || !targetJson.contains("\"" + FIELD + "\"")) {
            return targetJson;
        }
        JsonNode node = mapper.readTree(targetJson);
        if (!(node instanceof ObjectNode object) || !object.path(FIELD).isString()) {
            return targetJson;
        }
        String value = object.get(FIELD).asString();
        if (StringUtils.isBlank(value)) {
            return targetJson;
        }
        object.put(FIELD, kubeconfig.apply(value));
        return mapper.writeValueAsString(object);
    }

    private static Tenant tenant(String tenantId) {
        Tenant tenant = new Tenant();
        tenant.setId(tenantId);
        return tenant;
    }
}
