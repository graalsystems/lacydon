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
 * The {@code kubeconfig} of a Kubernetes target (infrastructure, device) SEALED in the database by the
 * tenant's vault (ADR 0015), opened on read: the domain only sees plaintext, the {@code target}
 * column no longer carries the cluster token (debt 39, 2026-10-02). Before: whoever read
 * {@code s_system.infrastructure} or {@code s_system.device} got access to the cluster.
 *
 * <p>Works on the JSON of {@code target}, never on the domain object (which stays in plaintext
 * for the caller). The sealing key ({@code kubeconfig:<type>:<id>}) goes into the AES-GCM
 * associated data: a sealed value copied onto another row does not open.</p>
 *
 * <p>Compatibility: an unsealed value (rows written before) is read as is
 * ({@link TenantSecretStore#open}) and sealed at the next write. Without a tenant (global
 * platform infrastructure) or without a vault (module turned off), the value stays in plaintext, and we say
 * so.</p>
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
                log.warn("kubeconfig of {} {} written IN CLEAR TEXT: {}", type, id, store == null ? "no tenant vault" : "no tenant");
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
