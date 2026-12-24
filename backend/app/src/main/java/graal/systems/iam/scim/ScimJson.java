package graal.systems.iam.scim;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.iam.ScimException;
import graal.systems.iam.ScimGroup;
import graal.systems.iam.ScimUser;
import tools.jackson.databind.JsonNode;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * The SCIM bodies (RFC 7643, Microsoft Entra profile): reading a user and a group, writing
 * resources, lists and errors. Attribute names are read case-insensitively (RFC 7643 §2.1).
 */
final class ScimJson {

    static final String USER_SCHEMA = "urn:ietf:params:scim:schemas:core:2.0:User";
    static final String GROUP_SCHEMA = "urn:ietf:params:scim:schemas:core:2.0:Group";
    static final String LIST_SCHEMA = "urn:ietf:params:scim:api:messages:2.0:ListResponse";
    static final String ERROR_SCHEMA = "urn:ietf:params:scim:api:messages:2.0:Error";
    static final String PATCH_SCHEMA = "urn:ietf:params:scim:api:messages:2.0:PatchOp";

    private ScimJson() {
    }

    // --- read -----------------------------------------------------------------------------------------------

    /** An attribute, case-insensitive; {@code null} if missing. */
    static JsonNode field(JsonNode node, String name) {
        if (node == null || !node.isObject()) {
            return null;
        }
        JsonNode exact = node.get(name);
        if (exact != null) {
            return exact;
        }
        for (Map.Entry<String, JsonNode> entry : node.properties()) {
            if (entry.getKey().equalsIgnoreCase(name)) {
                return entry.getValue();
            }
        }
        return null;
    }

    /** A string; {@code null} if absent or JSON {@code null}. An object or an array: 400. */
    static String text(JsonNode node, String attribute) {
        if (node == null || node.isNull() || node.isMissingNode()) {
            return null;
        }
        if (node.isObject() || node.isArray()) {
            throw ScimException.invalidValue(attribute + " must be a string");
        }
        return node.asString();
    }

    /** A boolean, as JSON or as a STRING (Entra sends {@code "False"}); {@code null} if absent. */
    static Boolean bool(JsonNode node, String attribute) {
        if (node == null || node.isNull() || node.isMissingNode()) {
            return null;
        }
        if (node.isBoolean()) {
            return node.asBoolean();
        }
        if (node.isString()) {
            String value = node.asString().trim();
            if ("true".equalsIgnoreCase(value)) {
                return true;
            }
            if ("false".equalsIgnoreCase(value)) {
                return false;
            }
        }
        throw ScimException.invalidValue(attribute + " must be a boolean");
    }

    /**
     * The address from an {@code emails} array: the primary one ({@code primary}), otherwise that of type {@code
     * work},
     * otherwise the first. {@code null} if the array is empty.
     */
    static String email(JsonNode emails) {
        if (emails == null || emails.isNull()) {
            return null;
        }
        if (!emails.isArray()) {
            throw ScimException.invalidValue("emails must be an array");
        }
        String primary = null;
        String work = null;
        String first = null;
        for (JsonNode email : emails) {
            String value = text(field(email, "value"), "emails.value");
            if (value == null || value.isBlank()) {
                continue;
            }
            if (first == null) {
                first = value;
            }
            if (Boolean.TRUE.equals(bool(field(email, "primary"), "emails.primary")) && primary == null) {
                primary = value;
            }
            if ("work".equalsIgnoreCase(text(field(email, "type"), "emails.type")) && work == null) {
                work = value;
            }
        }
        return primary != null ? primary : work != null ? work : first;
    }

    /** The body of a {@code POST} or a {@code PUT} on {@code /Users}. */
    static ScimUser user(JsonNode body) {
        requireObject(body);
        JsonNode name = field(body, "name");
        return new ScimUser(null,
                text(field(body, "userName"), "userName"),
                text(field(body, "externalId"), "externalId"),
                bool(field(body, "active"), "active"),
                text(field(body, "displayName"), "displayName"),
                text(field(name, "givenName"), "name.givenName"),
                text(field(name, "familyName"), "name.familyName"),
                email(field(body, "emails")),
                null, null);
    }

    /** The body of a {@code POST} or a {@code PUT} on {@code /Groups}. */
    static ScimGroup group(JsonNode body) {
        requireObject(body);
        return new ScimGroup(null,
                text(field(body, "displayName"), "displayName"),
                text(field(body, "externalId"), "externalId"),
                members(field(body, "members")),
                null, null);
    }

    /** {@code [{"value": "<id>"}…]}; {@code null} if absent. */
    static List<ScimGroup.Member> members(JsonNode members) {
        if (members == null || members.isNull()) {
            return null;
        }
        if (!members.isArray()) {
            throw ScimException.invalidValue("members must be an array");
        }
        List<ScimGroup.Member> list = new ArrayList<>();
        for (JsonNode member : members) {
            String value = text(field(member, "value"), "members.value");
            if (value == null || value.isBlank()) {
                throw ScimException.invalidValue("A member has no value");
            }
            list.add(new ScimGroup.Member(value.trim(), null));
        }
        return list;
    }

    static void requireObject(JsonNode body) {
        if (body == null || !body.isObject()) {
            throw ScimException.invalidSyntax("The body must be a JSON object");
        }
    }

    // --- writing ----------------------------------------------------------------------------------------------

    static Map<String, Object> user(ScimUser user, String location) {
        Map<String, Object> json = new LinkedHashMap<>();
        json.put("schemas", List.of(USER_SCHEMA));
        json.put("id", user.id());
        if (user.externalId() != null && !user.externalId().isEmpty()) {
            json.put("externalId", user.externalId());
        }
        json.put("userName", user.userName());
        Map<String, Object> name = new LinkedHashMap<>();
        if (user.givenName() != null) {
            name.put("givenName", user.givenName());
        }
        if (user.familyName() != null) {
            name.put("familyName", user.familyName());
        }
        if (!name.isEmpty()) {
            json.put("name", name);
        }
        if (user.displayName() != null) {
            json.put("displayName", user.displayName());
        }
        json.put("active", user.active() == null || user.active());
        if (user.email() != null && !user.email().isBlank()) {
            json.put("emails", List.of(Map.of("value", user.email(), "type", "work", "primary", true)));
        }
        json.put("meta", meta("User", user.created(), user.updated(), location));
        return json;
    }

    static Map<String, Object> group(ScimGroup group, String location, String usersLocation) {
        Map<String, Object> json = new LinkedHashMap<>();
        json.put("schemas", List.of(GROUP_SCHEMA));
        json.put("id", group.id());
        if (group.externalId() != null && !group.externalId().isEmpty()) {
            json.put("externalId", group.externalId());
        }
        json.put("displayName", group.displayName());
        if (group.members() != null) {
            List<Map<String, Object>> members = new ArrayList<>();
            for (ScimGroup.Member member : group.members()) {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("value", member.value());
                if (member.display() != null) {
                    m.put("display", member.display());
                }
                m.put("$ref", usersLocation + "/" + member.value());
                members.add(m);
            }
            json.put("members", members);
        }
        json.put("meta", meta("Group", group.created(), group.updated(), location));
        return json;
    }

    private static Map<String, Object> meta(String resourceType, Instant created, Instant updated, String location) {
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("resourceType", resourceType);
        if (created != null) {
            meta.put("created", created.toString());
        }
        if (updated != null) {
            meta.put("lastModified", updated.toString());
        }
        meta.put("location", location);
        return meta;
    }

    static Map<String, Object> list(List<?> resources, int total, int startIndex) {
        Map<String, Object> json = new LinkedHashMap<>();
        json.put("schemas", List.of(LIST_SCHEMA));
        json.put("totalResults", total);
        json.put("itemsPerPage", resources.size());
        json.put("startIndex", startIndex);
        json.put("Resources", resources);
        return json;
    }

    static Map<String, Object> error(ScimException error) {
        Map<String, Object> json = new LinkedHashMap<>();
        json.put("schemas", List.of(ERROR_SCHEMA));
        // RFC 7644 §3.12: the status is a STRING.
        json.put("status", String.valueOf(error.getStatus()));
        if (error.getScimType() != null) {
            json.put("scimType", error.getScimType());
        }
        if (error.getMessage() != null) {
            json.put("detail", error.getMessage());
        }
        return json;
    }

    static String lower(String value) {
        return value == null ? null : value.toLowerCase(Locale.ROOT);
    }
}
