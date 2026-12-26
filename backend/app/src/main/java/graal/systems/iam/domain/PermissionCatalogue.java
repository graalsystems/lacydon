package graal.systems.iam.domain;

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
import java.util.stream.Stream;

/**
 * The permissions a custom role may carry: the ones the platform checks against role assignments, one by one.
 * A closed list, so that a role can never hold something nobody reads.
 *
 * <p>Deliberately absent:</p>
 * <ul>
 *   <li>wildcards ({@code /*}, {@code /job/*}): a custom role names what it opens;</li>
 *   <li>the administration of the organisation ({@code /tenant/admin}, {@code /tenant/grant}, writing roles):
 *       that is the built-in Tenant Administrator role, which the two-factor policy for administrators targets;</li>
 *   <li>writing groups: {@code /group/grant} adds members, so its holder could join an administrators' group;</li>
 *   <li>writing identity providers: whoever writes them decides who signs in as whom;</li>
 *   <li>deleting roles: creating and changing one need {@code /tenant/admin}, deleting is the same job;</li>
 *   <li>what only the platform administrator may do ({@code /tenant/create}, {@code /usage/create}…);</li>
 *   <li>what built-in roles carry and nothing checks ({@code /job/inspect}, {@code /bucket/admin}…).</li>
 * </ul>
 */
public final class PermissionCatalogue {

    private static final List<String> PERMISSIONS = build();

    private PermissionCatalogue() {
    }

    /** Every permission a custom role may carry, grouped by resource. */
    public static List<String> permissions() {
        return PERMISSIONS;
    }

    private static List<String> build() {
        Map<String, String> actions = new LinkedHashMap<>();
        actions.put("project", "create read edit delete grant");
        actions.put("job", "read edit delete grant");
        actions.put("run", "create read cancel delete");
        actions.put("workflow", "create read edit delete grant");
        actions.put("workspace", "create read edit delete grant");
        actions.put("experiment", "create read edit delete grant");
        actions.put("endpoint", "create read edit delete grant");
        actions.put("secret", "create read edit delete grant");
        actions.put("identity", "create read edit delete use grant");
        actions.put("infrastructure", "read edit delete grant");
        actions.put("bucket", "create read edit delete grant");
        actions.put("datawarehouse", "create read edit delete grant");
        actions.put("datastore", "create read edit delete grant");
        actions.put("stream", "create read edit delete grant");
        actions.put("catalog", "create read edit delete grant");
        actions.put("bridge", "create read edit delete grant");
        actions.put("device", "read edit delete grant");
        actions.put("enrollment", "read delete grant");
        actions.put("llm", "read use admin");
        actions.put("rag", "read write admin");
        actions.put("agent", "read admin");
        actions.put("approval", "read decide");
        actions.put("lowcode", "read execute");
        actions.put("user", "create read edit delete grant");
        actions.put("group", "read");
        actions.put("application", "delete grant");
        actions.put("identity-provider", "read");
        actions.put("audit", "read");
        return actions.entrySet().stream()
                .flatMap(e -> Stream.of(e.getValue().split(" ")).map(action -> "/" + e.getKey() + "/" + action))
                .toList();
    }
}
