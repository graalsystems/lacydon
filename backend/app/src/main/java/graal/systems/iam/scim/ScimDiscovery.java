package graal.systems.iam.scim;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Les points de découverte SCIM (RFC 7644 §4, RFC 7643 §5-7), minimaux mais valides : ce que le serveur sait faire
 * (PATCH oui, bulk non, filtre {@code eq} jusqu'à 100 résultats, ni tri ni ETag, jeton porteur), ses deux types de
 * ressource et leurs schémas réduits aux attributs que graal garde.
 */
final class ScimDiscovery {

    static final String SPC_SCHEMA = "urn:ietf:params:scim:schemas:core:2.0:ServiceProviderConfig";
    static final String RESOURCE_TYPE_SCHEMA = "urn:ietf:params:scim:schemas:core:2.0:ResourceType";
    static final String SCHEMA_SCHEMA = "urn:ietf:params:scim:schemas:core:2.0:Schema";

    private ScimDiscovery() {
    }

    static Map<String, Object> serviceProviderConfig(String base) {
        Map<String, Object> json = new LinkedHashMap<>();
        json.put("schemas", List.of(SPC_SCHEMA));
        json.put("patch", Map.of("supported", true));
        json.put("bulk", Map.of("supported", false, "maxOperations", 0, "maxPayloadSize", 0));
        json.put("filter", Map.of("supported", true, "maxResults", ScimHandler.MAX_COUNT));
        json.put("changePassword", Map.of("supported", false));
        json.put("sort", Map.of("supported", false));
        json.put("etag", Map.of("supported", false));
        json.put("authenticationSchemes", List.of(Map.of(
                "type", "oauthbearertoken",
                "name", "OAuth Bearer Token",
                "description", "The SCIM token of the tenant, created by its Tenant Administrator in the console",
                "primary", true)));
        json.put("meta", Map.of("resourceType", "ServiceProviderConfig", "location", base + "/ServiceProviderConfig"));
        return json;
    }

    static Map<String, Object> resourceTypes(String base) {
        List<Map<String, Object>> types = List.of(
                resourceType(base, "User", "/Users", ScimJson.USER_SCHEMA),
                resourceType(base, "Group", "/Groups", ScimJson.GROUP_SCHEMA));
        return ScimJson.list(types, types.size(), 1);
    }

    private static Map<String, Object> resourceType(String base, String name, String endpoint, String schema) {
        Map<String, Object> json = new LinkedHashMap<>();
        json.put("schemas", List.of(RESOURCE_TYPE_SCHEMA));
        json.put("id", name);
        json.put("name", name);
        json.put("endpoint", endpoint);
        json.put("schema", schema);
        json.put("meta", Map.of("resourceType", "ResourceType", "location", base + "/ResourceTypes/" + name));
        return json;
    }

    static Map<String, Object> schemas(String base) {
        List<Map<String, Object>> schemas = List.of(
                schema(base, ScimJson.USER_SCHEMA, "User", List.of(
                        attribute("userName", "string", false, true, "server"),
                        attribute("externalId", "string", false, false, "none"),
                        attribute("displayName", "string", false, false, "none"),
                        attribute("active", "boolean", false, false, "none"),
                        complex("name", false, List.of(
                                attribute("givenName", "string", false, false, "none"),
                                attribute("familyName", "string", false, false, "none"))),
                        complex("emails", true, List.of(
                                attribute("value", "string", false, false, "none"),
                                attribute("type", "string", false, false, "none"),
                                attribute("primary", "boolean", false, false, "none"))))),
                schema(base, ScimJson.GROUP_SCHEMA, "Group", List.of(
                        attribute("displayName", "string", false, true, "server"),
                        attribute("externalId", "string", false, false, "none"),
                        complex("members", true, List.of(
                                attribute("value", "string", false, false, "none"),
                                attribute("display", "string", false, false, "none"))))));
        return ScimJson.list(schemas, schemas.size(), 1);
    }

    private static Map<String, Object> schema(String base, String id, String name, List<Map<String, Object>> attributes) {
        Map<String, Object> json = new LinkedHashMap<>();
        json.put("schemas", List.of(SCHEMA_SCHEMA));
        json.put("id", id);
        json.put("name", name);
        json.put("attributes", attributes);
        json.put("meta", Map.of("resourceType", "Schema", "location", base + "/Schemas/" + id));
        return json;
    }

    private static Map<String, Object> attribute(String name, String type, boolean multiValued, boolean required, String uniqueness) {
        Map<String, Object> json = new LinkedHashMap<>();
        json.put("name", name);
        json.put("type", type);
        json.put("multiValued", multiValued);
        json.put("required", required);
        json.put("caseExact", false);
        json.put("mutability", "readWrite");
        json.put("returned", "default");
        json.put("uniqueness", uniqueness);
        return json;
    }

    private static Map<String, Object> complex(String name, boolean multiValued, List<Map<String, Object>> subAttributes) {
        Map<String, Object> json = attribute(name, "complex", multiValued, false, "none");
        json.put("subAttributes", subAttributes);
        return json;
    }
}
