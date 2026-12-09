package graal.systems.system;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.Instant;

/**
 * A person of the tenant the managed KDC does NOT publish (lot DK1, ADR 0125): its principal could not be created in
 * advance. Written by the synchronisation of the users on the leader ({@code ManagedKdcManager#syncDirectoryUsers}), one
 * per person, replaced at each round; read by the administrator ({@code GET /kerberos/kdc}, {@code user_sync.issues}).
 * The person keeps the path of KG2b: its {@code graal kinit} gives it the same refusal, named.
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class ManagedKdcUserIssue {

    /** Its name is taken: frozen to another {@code sub}, or held by a run or service principal. The first one keeps it. */
    public static final String NAME_TAKEN = "name_taken";
    /** Its user name gives no principal name ({@code KerberosUserSso#normalise}: a second {@code @}, a space…). */
    public static final String NAME_INVALID = "name_invalid";
    /** The KDC already serves its cap of user principals (500). */
    public static final String LIMIT = "limit";

    /** The id of the user in graal ({@code s_iam.user.id}). */
    private String userId;
    /** Its {@code sub} (never returned: the key of the row). */
    private String userSubject;
    /** The principal name it would have had, without realm; null for {@value #NAME_INVALID}. */
    private String name;
    private String reason;
    /** Since when (the first round that saw it). */
    private Instant since;
}
