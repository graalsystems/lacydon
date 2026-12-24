package graal.systems.system.domain;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.security.rbac.CommonRoles;
import tools.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * The Ranger import (ADR 0105, lot H9), PURE: the JSON export of Apache Ranger policies ({@code {"policies":
 * [...]}},
 * format of {@code /service/plugins/policies/exportJson}) becomes PROPOSALS of graal assignments — never
 * applied automatically: an administrator reviews them and sets them through {@code POST /assignments}.
 *
 * <ul>
 *   <li>HDFS: a path → bucket role ({@code read}/{@code execute}: reader; {@code write}: contributor),
 *       resource = the path, to be reconciled with the bucket where H3 copied it;</li>
 *   <li>Hive, Trino, Presto, Impala: database and table → catalog role ({@code select}/{@code read}: reader;
 *       writes and DDL: contributor; {@code delegateAdmin}: owner);</li>
 *   <li>not translated, with its reason: disabled policy, denies and exceptions (graal has no deny), row filters
 *       and masks (Trino column permissions, F5.12), column permissions, Ranger roles, other services.</li>
 * </ul>
 */
public final class RangerTranslator {

    /** Beyond that, the export is refused (400): a real Ranger instance is split by service. */
    public static final int MAX_POLICIES = 5000;

    private static final Set<String> SQL_SERVICES = Set.of("hive", "trino", "presto", "impala");
    private static final Set<String> SQL_READ = Set.of("select", "read", "use", "show", "refresh", "repladmin_read");
    private static final Set<String> HDFS_READ = Set.of("read", "execute");

    private RangerTranslator() {
    }

    /** The report: {@code policies}, {@code proposals} (without duplicates), {@code untranslated}. */
    public static Map<String, Object> translate(JsonNode export) {
        JsonNode policies = export == null ? null : export.isArray() ? export : export.path("policies");
        if (policies == null || !policies.isArray()) {
            throw new IllegalArgumentException("policies: the Ranger JSON export ({\"policies\": [...]}) is expected");
        }
        if (policies.size() > MAX_POLICIES) {
            throw new IllegalArgumentException("policies: " + policies.size() + " policies, at most " + MAX_POLICIES + " per import");
        }
        Map<String, Map<String, Object>> proposals = new LinkedHashMap<>();
        List<Map<String, Object>> untranslated = new ArrayList<>();
        for (JsonNode policy : policies) {
            String name = text(policy, "name");
            String service = text(policy, "service");
            String type = text(policy, "serviceType").toLowerCase(Locale.ROOT);
            if (policy.has("isEnabled") && !policy.path("isEnabled").asBoolean(true)) {
                untranslated.add(skip(name, service, "policy disabled"));
                continue;
            }
            int policyType = policy.path("policyType").asInt(0);
            if (policyType == 1 || nonEmpty(policy, "dataMaskPolicyItems")) {
                untranslated.add(skip(name, service, "column mask: Trino column-level permissions, to be redone by hand (F5.12)"));
                continue;
            }
            if (policyType == 2 || nonEmpty(policy, "rowFilterPolicyItems")) {
                untranslated.add(skip(name, service, "row filter: to be redone by hand (F5.12)"));
                continue;
            }
            for (String deny : List.of("denyPolicyItems", "allowExceptions", "denyExceptions")) {
                if (nonEmpty(policy, deny)) {
                    untranslated.add(skip(name, service, deny + ": graal has no explicit deny, the other items are proposed"));
                }
            }
            String resourceType;
            String resource;
            JsonNode resources = policy.path("resources");
            if ("hdfs".equals(type)) {
                resourceType = "bucket";
                resource = String.join(",", values(resources, "path"));
            } else if (SQL_SERVICES.contains(type)) {
                List<String> columns = values(resources, "column");
                if (!columns.isEmpty() && !columns.equals(List.of("*"))) {
                    untranslated.add(skip(name, service, "column-level permissions (" + String.join(",", columns)
                            + "): to be redone by hand (F5.12)"));
                    continue;
                }
                resourceType = "catalog";
                resource = String.join(",", values(resources, "database")) + "." + String.join(",", values(resources, "table"));
            } else {
                untranslated.add(skip(name, service, "service '" + type + "' has no graal equivalent (HDFS, Hive, Trino, Presto, Impala are translated)"));
                continue;
            }
            for (JsonNode item : policy.path("policyItems")) {
                Set<String> accesses = new LinkedHashSet<>();
                for (JsonNode access : item.path("accesses")) {
                    if (access.path("isAllowed").asBoolean(true)) {
                        accesses.add(text(access, "type").toLowerCase(Locale.ROOT));
                    }
                }
                if (accesses.isEmpty()) {
                    continue;
                }
                String role = role(resourceType, accesses, item.path("delegateAdmin").asBoolean(false));
                for (String user : strings(item.path("users"))) {
                    add(proposals, name, service, "user", user, role, resourceType, resource, accesses);
                }
                for (String group : strings(item.path("groups"))) {
                    add(proposals, name, service, "group", group, role, resourceType, resource, accesses);
                }
                for (String rangerRole : strings(item.path("roles"))) {
                    untranslated.add(skip(name, service, "Ranger role '" + rangerRole + "': create the equivalent graal group, then import again"));
                }
            }
        }
        Map<String, Object> report = new LinkedHashMap<>();
        report.put("dry_run", true);
        report.put("policies", policies.size());
        report.put("proposals", new ArrayList<>(proposals.values()));
        report.put("untranslated", untranslated);
        return report;
    }

    static String role(String resourceType, Set<String> accesses, boolean delegateAdmin) {
        boolean bucket = "bucket".equals(resourceType);
        if (delegateAdmin) {
            return bucket ? CommonRoles.BUCKET_OWNER : CommonRoles.CATALOG_OWNER;
        }
        boolean readOnly = accesses.stream().allMatch(a -> (bucket ? HDFS_READ : SQL_READ).contains(a));
        if (bucket) {
            return readOnly ? CommonRoles.BUCKET_READER : CommonRoles.BUCKET_CONTRIBUTOR;
        }
        return readOnly ? CommonRoles.CATALOG_READER : CommonRoles.CATALOG_CONTRIBUTOR;
    }

    private static void add(Map<String, Map<String, Object>> proposals, String policy, String service, String principalType,
                            String principal, String role, String resourceType, String resource, Set<String> accesses) {
        String key = principalType + "|" + principal + "|" + role + "|" + resourceType + "|" + resource;
        Map<String, Object> p = proposals.computeIfAbsent(key, k -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("principal_type", principalType);
            m.put("principal", principal);
            m.put("role_id", role);
            m.put("resource_type", resourceType);
            m.put("resource", resource);
            m.put("accesses", new ArrayList<String>());
            m.put("policies", new ArrayList<String>());
            return m;
        });
        @SuppressWarnings("unchecked")
        List<String> a = (List<String>) p.get("accesses");
        accesses.stream().filter(x -> !a.contains(x)).forEach(a::add);
        @SuppressWarnings("unchecked")
        List<String> from = (List<String>) p.get("policies");
        String label = service + "/" + policy;
        if (!from.contains(label)) {
            from.add(label);
        }
    }

    private static Map<String, Object> skip(String policy, String service, String reason) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("policy", service + "/" + policy);
        m.put("reason", reason);
        return m;
    }

    private static boolean nonEmpty(JsonNode node, String field) {
        return node.path(field).isArray() && !node.path(field).isEmpty();
    }

    private static List<String> values(JsonNode resources, String name) {
        return strings(resources.path(name).path("values"));
    }

    private static List<String> strings(JsonNode array) {
        List<String> out = new ArrayList<>();
        for (JsonNode n : array) {
            if (n.isString() && !n.asString().isBlank()) {
                out.add(n.asString().strip());
            }
        }
        return out;
    }

    private static String text(JsonNode node, String field) {
        JsonNode v = node.path(field);
        return v.isString() ? v.asString() : v.isMissingNode() || v.isNull() ? "" : v.toString();
    }
}
