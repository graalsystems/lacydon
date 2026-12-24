package graal.systems.security.rbac;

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

/**
 * The identifiers of the roles of the seeded catalog ({@code s_iam.role}, changelogs
 * {@code db/changelog/data/<context>/*-data-role.csv}).
 *
 * <p><strong>The format is {@code 0000-0000-0000-} followed by FOUR characters.</strong> Nine
 * constants carried FIVE of them — one zero too many: {@code BUCKET_OWNER}, {@code WORKFLOW_OWNER},
 * {@code STREAM_OWNER}, {@code WORKSPACE_OWNER}, {@code DEVICE_OWNER}, {@code ENROLLMENT_OWNER},
 * {@code DATAWAREHOUSE_OWNER}, {@code ENDPOINT_OWNER}, {@code EXPERIMENT_OWNER}. They are exactly
 * the nine roles assigned to the creator of a resource
 * ({@code RbacService.assignForCurrentUser}), hence the nine that nobody checks afterwards: the
 * row went into the database with a {@code role_id} that does not exist in {@code s_iam.role}, and
 * no foreign key constraint refused it.
 *
 * <p>Consequence measured on 2026-09-26 on the local database: creating an experiment set
 * {@code role_assignment(role_id = "0000-0000-0000-00044")}, then <strong>every</strong> request
 * about this experiment returned an <strong>anonymous 500</strong> — because
 * {@code findPermissionsForPrincipalAndResource} does a {@code left join} on
 * {@code s_iam.permission} and therefore emitted a {@code null} element
 * ({@code NullPointerException: data} in {@code PostgresqlResult.map}). Both defects are
 * fixed: the identifiers here, the {@code null} emission in
 * {@code R2DbcRoleRepositoryAdapterImpl}. {@code CommonRolesTest} now refuses any
 * identifier out of format.
 */
public class CommonRoles {

    public static final String TENANT_ADMINISTRATOR = "0000-0000-0000-0001";
    public static final String TENANT_PRIVILEGED = "0000-0000-0000-0002";
    public static final String TENANT_MEMBER = "0000-0000-0000-0003";
    public static final String TENANT_DEVELOPER = "0000-0000-0000-1003";
    public static final String PROJECT_OWNER = "0000-0000-0000-0004";
    public static final String PROJECT_CONTRIBUTOR = "0000-0000-0000-0005";
    public static final String PROJECT_READER = "0000-0000-0000-0007";
    public static final String JOB_OWNER = "0000-0000-0000-0008";
    public static final String JOB_CONTRIBUTOR = "0000-0000-0000-0009";
    public static final String JOB_READER = "0000-0000-0000-0010";
    public static final String INFRASTRUCTURE_OWNER = "0000-0000-0000-0011";
    public static final String INFRASTRUCTURE_CONTRIBUTOR = "0000-0000-0000-0012";
    public static final String INFRASTRUCTURE_READER = "0000-0000-0000-0013";
    public static final String SECRET_OWNER = "0000-0000-0000-0014";
    public static final String SECRET_CONTRIBUTOR = "0000-0000-0000-0015";
    public static final String SECRET_READER = "0000-0000-0000-0016";
    public static final String BRIDGE_OWNER = "0000-0000-0000-0017";
    public static final String BRIDGE_CONTRIBUTOR = "0000-0000-0000-0018";
    public static final String BRIDGE_READER = "0000-0000-0000-0019";
    public static final String BUCKET_OWNER = "0000-0000-0000-0020";
    public static final String BUCKET_CONTRIBUTOR = "0000-0000-0000-0021";
    public static final String BUCKET_READER = "0000-0000-0000-0022";
    public static final String WORKFLOW_OWNER = "0000-0000-0000-0023";
    public static final String WORKFLOW_CONTRIBUTOR = "0000-0000-0000-0024";
    public static final String WORKFLOW_READER = "0000-0000-0000-0025";
    public static final String STREAM_OWNER = "0000-0000-0000-0026";
    public static final String STREAM_CONTRIBUTOR = "0000-0000-0000-0027";
    public static final String STREAM_READER = "0000-0000-0000-0028";

    public static final String WORKSPACE_OWNER = "0000-0000-0000-0029";
    public static final String WORKSPACE_CONTRIBUTOR = "0000-0000-0000-0030";
    public static final String WORKSPACE_READER = "0000-0000-0000-0031";
    public static final String DEVICE_OWNER = "0000-0000-0000-0032";
    public static final String DEVICE_CONTRIBUTOR = "0000-0000-0000-0033";
    public static final String DEVICE_READER = "0000-0000-0000-0034";
    public static final String ENROLLMENT_OWNER = "0000-0000-0000-0035";
    public static final String ENROLLMENT_CONTRIBUTOR = "0000-0000-0000-0036";
    public static final String ENROLLMENT_READER = "0000-0000-0000-0037";

    public static final String DATAWAREHOUSE_OWNER = "0000-0000-0000-0038";
    public static final String DATAWAREHOUSE_CONTRIBUTOR = "0000-0000-0000-0039";
    public static final String DATAWAREHOUSE_READER = "0000-0000-0000-0040";

    public static final String ENDPOINT_OWNER = "0000-0000-0000-0041";
    public static final String ENDPOINT_CONTRIBUTOR = "0000-0000-0000-0042";
    public static final String ENDPOINT_READER = "0000-0000-0000-0043";

    public static final String EXPERIMENT_OWNER = "0000-0000-0000-0044";
    public static final String EXPERIMENT_CONTRIBUTOR = "0000-0000-0000-0045";
    public static final String EXPERIMENT_READER = "0000-0000-0000-0046";

    /** R2.4 (2026-09-30): reads the action audit log ({@code /audit/read}), on the tenant. */
    public static final String AUDIT_READER = "0000-0000-0000-0050";
    /** {@code /identity/use} only, on ONE identity (iam-updates-1.2). */
    public static final String IDENTITY_USER = "0000-0000-0000-0051";
    /**
     * ADR 0096 (2026-10-27): instantiate and declare the tenant's data resources —
     * {@code /stream/create}, {@code /datawarehouse/create}, {@code /bucket/create}, {@code /catalog/create},
     * on the TENANT. Nothing else: the Data Engineer becomes owner of what they create, they do not read
     * other people's resources (iam-updates-1.9-ressources-donnees).
     */
    public static final String DATA_ENGINEER = "0000-0000-0000-0052";

    /** ADR 0120 (2026-11-14): the roles of a managed store, like those of a warehouse (iam-updates-1.11-magasins). */
    public static final String DATASTORE_OWNER = "0000-0000-0000-0053";
    public static final String DATASTORE_CONTRIBUTOR = "0000-0000-0000-0054";
    public static final String DATASTORE_READER = "0000-0000-0000-0055";

    // Catalog (layers, databases, tables, fields) — catalog RBAC, 2026-09-30. Seeded since
    // update-0.6 but WITHOUT permissions until then: the `/catalog/*` rows pointed to the
    // Experience roles 0044-0046 (iam-updates-0.9 rewires them on an already seeded database).
    public static final String CATALOG_OWNER = "0000-0000-0000-0047";
    public static final String CATALOG_CONTRIBUTOR = "0000-0000-0000-0048";
    public static final String CATALOG_READER = "0000-0000-0000-0049";
}
