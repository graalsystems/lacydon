package graal.systems.core.extension;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import java.util.Set;

/**
 * Who reads a table of the lake, as the rights of the platform know them.
 *
 * @param tenantId the organization that owns the lake
 * @param type     a person, a service identity, or an unattended job
 * @param id       the identifier an assignment carries for a person or an identity; the job's for a job
 * @param groupIds the groups the person is a member of; empty for the others
 */
public record LakeReader(String tenantId, Type type, String id, Set<String> groupIds) {

    public enum Type {
        USER,
        /** A service identity: an application, or the identity a run was started with. */
        CLIENT,
        /**
         * A SQL job run by the scheduler, a trigger or a backfill: nobody is reading. Its right to read was checked when
         * it was defined.
         */
        JOB
    }

    public LakeReader {
        groupIds = groupIds == null ? Set.of() : Set.copyOf(groupIds);
    }
}
