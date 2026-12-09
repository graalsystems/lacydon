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
 * Les identifiants des roles du catalogue seede ({@code s_iam.role}, changelogs
 * {@code db/changelog/data/<contexte>/*-data-role.csv}).
 *
 * <p><strong>Le format est {@code 0000-0000-0000-} suivi de QUATRE caracteres.</strong> Neuf
 * constantes en portaient CINQ — un zero de trop : {@code BUCKET_OWNER}, {@code WORKFLOW_OWNER},
 * {@code STREAM_OWNER}, {@code WORKSPACE_OWNER}, {@code DEVICE_OWNER}, {@code ENROLLMENT_OWNER},
 * {@code DATAWAREHOUSE_OWNER}, {@code ENDPOINT_OWNER}, {@code EXPERIMENT_OWNER}. Ce sont exactement
 * les neuf roles qu'on attribue au createur d'une ressource
 * ({@code RbacService.assignForCurrentUser}), donc les neuf que personne ne verifie ensuite : la
 * ligne partait en base avec un {@code role_id} qui n'existe pas dans {@code s_iam.role}, et
 * aucune contrainte de cle etrangere ne la refusait.
 *
 * <p>Consequence mesuree le 2026-09-26 sur la base locale : creer une experience posait
 * {@code role_assignment(role_id = "0000-0000-0000-00044")}, puis <strong>toute</strong> requete
 * portant sur cette experience rendait un <strong>500 anonyme</strong> — parce que
 * {@code findPermissionsForPrincipalAndResource} fait un {@code left join} sur
 * {@code s_iam.permission} et emettait donc un element {@code null}
 * ({@code NullPointerException: data} dans {@code PostgresqlResult.map}). Les deux defauts sont
 * corriges : les identifiants ici, l'emission de {@code null} dans
 * {@code R2DbcRoleRepositoryAdapterImpl}. {@code CommonRolesTest} refuse desormais tout
 * identifiant hors format.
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

    /** R2.4 (2026-09-30) : lit le journal d'audit des actions ({@code /audit/read}), sur le locataire. */
    public static final String AUDIT_READER = "0000-0000-0000-0050";
    /** {@code /identity/use} seulement, sur UNE identité (iam-updates-1.2). */
    public static final String IDENTITY_USER = "0000-0000-0000-0051";
    /**
     * ADR 0096 (2026-10-27) : instancier et déclarer les ressources de données du locataire —
     * {@code /stream/create}, {@code /datawarehouse/create}, {@code /bucket/create}, {@code /catalog/create},
     * sur le LOCATAIRE. Rien d'autre : le Data Engineer devient propriétaire de ce qu'il crée, il ne lit
     * pas les ressources des autres (iam-updates-1.9-ressources-donnees).
     */
    public static final String DATA_ENGINEER = "0000-0000-0000-0052";

    /** ADR 0120 (2026-11-14) : les rôles d'un magasin géré, comme ceux d'un entrepôt (iam-updates-1.11-magasins). */
    public static final String DATASTORE_OWNER = "0000-0000-0000-0053";
    public static final String DATASTORE_CONTRIBUTOR = "0000-0000-0000-0054";
    public static final String DATASTORE_READER = "0000-0000-0000-0055";

    // Catalogue (couches, bases, tables, champs) — RBAC du catalogue, 2026-09-30. Seedés depuis
    // update-0.6 mais SANS permission jusque-là : les lignes `/catalog/*` pointaient sur les rôles
    // Experience 0044-0046 (iam-updates-0.9 les rebranche sur une base déjà seedée).
    public static final String CATALOG_OWNER = "0000-0000-0000-0047";
    public static final String CATALOG_CONTRIBUTOR = "0000-0000-0000-0048";
    public static final String CATALOG_READER = "0000-0000-0000-0049";
}
