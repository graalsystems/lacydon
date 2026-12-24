package graal.systems.security.rbac;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import java.util.Collection;
import java.util.Set;

/**
 * What a principal holds for ONE permission on ONE resource type ({@link RbacService#grantedResources}): either
 * everything ({@code all}: a tenant-level right, or the platform administrator), or the listed resource ids.
 * Rights only add up: there is no "deny".
 */
public record GrantedResources(boolean all, Set<String> ids) {

    public static final GrantedResources ALL = new GrantedResources(true, Set.of());

    public static final GrantedResources NONE = new GrantedResources(false, Set.of());

    public static GrantedResources of(Collection<String> ids) {
        return new GrantedResources(false, Set.copyOf(ids));
    }

    /** True if one of these resources (a resource and its ancestors) is granted. */
    public boolean covers(String... resourceIds) {
        if (this.all) {
            return true;
        }
        for (String id : resourceIds) {
            if (id != null && this.ids.contains(id)) {
                return true;
            }
        }
        return false;
    }

    /** True if nothing at all is granted. */
    public boolean isEmpty() {
        return !this.all && this.ids.isEmpty();
    }
}
