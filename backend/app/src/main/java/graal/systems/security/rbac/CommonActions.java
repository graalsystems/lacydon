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

public class CommonActions {

    public static final String S = "/";
    public static final String CREATE = S + "create";
    public static final String READ = S + "read";
    public static final String DELETE = S + "delete";
    public static final String EDIT = S + "edit";
    public static final String ADMIN = S + "admin";
    public static final String GRANT = S + "grant";
    public static final String EXECUTE = S + "execute";
    public static final String INSPECT = S + "inspect";

    public static final String TENANT = "tenant";
    public static final String TENANT_ADMIN = S + TENANT + ADMIN;
    public static final String TENANT_READ = S + TENANT + READ;
    public static final String TENANT_DELETE = S + TENANT + DELETE;
    public static final String TENANT_GRANT = S + TENANT + GRANT;
    public static final String TENANT_WRITE = S + TENANT + EDIT;

    /**
     * Le journal d'audit des actions (R2.4, 2026-09-30) : {@code /audit/read} le lit, en plus de
     * {@link #TENANT_ADMIN}. Aucun role seede ne le porte encore : il s'accorde par un role du
     * locataire ({@code POST /roles}).
     */
    public static final String AUDIT = "audit";
    public static final String AUDIT_READ = S + AUDIT + READ;

    public static final String BRIDGE = "bridge";
    public static final String BRIDGE_READ = S + BRIDGE + READ;
    public static final String BRIDGE_DELETE = S + BRIDGE + DELETE;
    public static final String BRIDGE_GRANT = S + BRIDGE + GRANT;
    public static final String BRIDGE_CREATE = S + BRIDGE + CREATE;
    public static final String BRIDGE_EDIT = S + BRIDGE + EDIT;

    public static final String DEVICE = "device";
    public static final String DEVICE_READ = S + DEVICE + READ;
    public static final String DEVICE_DELETE = S + DEVICE + DELETE;
    public static final String DEVICE_GRANT = S + DEVICE + GRANT;
    public static final String DEVICE_EDIT = S + DEVICE + EDIT;

    public static final String ENROLLMENT = "enrollment";
    public static final String ENROLLMENT_READ = S + ENROLLMENT + READ;
    public static final String ENROLLMENT_DELETE = S + ENROLLMENT + DELETE;
    public static final String ENROLLMENT_GRANT = S + ENROLLMENT + GRANT;
    public static final String ENROLLMENT_EDIT = S + ENROLLMENT + EDIT;
    public static final String ROLE = "role";
    public static final String ROLE_CREATE = S + ROLE + CREATE;
    public static final String ROLE_DELETE = S + ROLE + DELETE;
    public static final String ROLE_WRITE = S + ROLE + EDIT;

    public static final String SECRET = "secret";
    public static final String SECRET_READ = S + SECRET + READ;
    public static final String SECRET_EDIT = S + SECRET + EDIT;
    public static final String SECRET_CREATE = S + SECRET + CREATE;
    public static final String SECRET_DELETE = S + SECRET + DELETE;
    public static final String SECRET_GRANT = S + SECRET + GRANT;
    public static final String SECRET_WRITE = S + SECRET + EDIT;

    public static final String ENDPOINT = "endpoint";
    public static final String ENDPOINT_READ = S + ENDPOINT + READ;
    public static final String ENDPOINT_EDIT = S + ENDPOINT + EDIT;
    public static final String ENDPOINT_CREATE = S + ENDPOINT + CREATE;
    public static final String ENDPOINT_DELETE = S + ENDPOINT + DELETE;
    public static final String ENDPOINT_GRANT = S + ENDPOINT + GRANT;
    public static final String ENDPOINT_WRITE = S + ENDPOINT + EDIT;

    public static final String EXPERIMENT = "experiment";
    public static final String EXPERIMENT_READ = S + EXPERIMENT + READ;
    public static final String EXPERIMENT_EDIT = S + EXPERIMENT + EDIT;
    public static final String EXPERIMENT_CREATE = S + EXPERIMENT + CREATE;
    public static final String EXPERIMENT_DELETE = S + EXPERIMENT + DELETE;
    public static final String EXPERIMENT_GRANT = S + EXPERIMENT + GRANT;
    public static final String EXPERIMENT_WRITE = S + EXPERIMENT + EDIT;

    public static final String WORKSPACE = "workspace";
    public static final String WORKSPACE_READ = S + WORKSPACE + READ;
    public static final String WORKSPACE_EDIT = S + WORKSPACE + EDIT;
    public static final String WORKSPACE_CREATE = S + WORKSPACE + CREATE;
    public static final String WORKSPACE_DELETE = S + WORKSPACE + DELETE;
    public static final String WORKSPACE_GRANT = S + WORKSPACE + GRANT;
    public static final String WORKSPACE_WRITE = S + WORKSPACE + EDIT;

    public static final String DATAWAREHOUSE = "datawarehouse";
    public static final String DATAWAREHOUSE_READ = S + DATAWAREHOUSE + READ;
    public static final String DATAWAREHOUSE_EDIT = S + DATAWAREHOUSE + EDIT;
    public static final String DATAWAREHOUSE_CREATE = S + DATAWAREHOUSE + CREATE;
    public static final String DATAWAREHOUSE_DELETE = S + DATAWAREHOUSE + DELETE;
    public static final String DATAWAREHOUSE_GRANT = S + DATAWAREHOUSE + GRANT;
    public static final String DATAWAREHOUSE_WRITE = S + DATAWAREHOUSE + EDIT;

    /** ADR 0120 : un magasin géré non SQL ({@code DataStore} : le type RBAC est le nom de la classe en minuscules). */
    public static final String DATASTORE = "datastore";
    public static final String DATASTORE_READ = S + DATASTORE + READ;
    public static final String DATASTORE_EDIT = S + DATASTORE + EDIT;
    public static final String DATASTORE_CREATE = S + DATASTORE + CREATE;
    public static final String DATASTORE_DELETE = S + DATASTORE + DELETE;
    public static final String DATASTORE_GRANT = S + DATASTORE + GRANT;
    /** Le catalogue de graal (couches, bases, tables, champs) : ressource = la COUCHE. */
    public static final String CATALOG = "catalog";
    public static final String CATALOG_READ = S + CATALOG + READ;
    public static final String CATALOG_EDIT = S + CATALOG + EDIT;
    public static final String CATALOG_CREATE = S + CATALOG + CREATE;
    public static final String CATALOG_DELETE = S + CATALOG + DELETE;

    public static final String WORKFLOW = "workflow";
    public static final String WORKFLOW_READ = S + WORKFLOW + READ;
    public static final String WORKFLOW_EDIT = S + WORKFLOW + EDIT;
    public static final String WORKFLOW_CREATE = S + WORKFLOW + CREATE;
    public static final String WORKFLOW_DELETE = S + WORKFLOW + DELETE;
    public static final String WORKFLOW_GRANT = S + WORKFLOW + GRANT;
    public static final String WORKFLOW_WRITE = S + WORKFLOW + EDIT;

    public static final String USER = "user";
    public static final String USER_READ = S + USER + READ;
    public static final String USER_EDIT = S + USER + EDIT;
    public static final String USER_CREATE = S + USER + CREATE;
    public static final String USER_DELETE = S + USER + DELETE;
    public static final String USER_GRANT = S + USER + GRANT;
    public static final String USER_WRITE = S + USER + EDIT;

    public static final String IDENTITY = "identity";
    public static final String IDENTITY_READ = S + IDENTITY + READ;
    public static final String IDENTITY_EDIT = S + IDENTITY + EDIT;
    public static final String IDENTITY_CREATE = S + IDENTITY + CREATE;
    public static final String IDENTITY_DELETE = S + IDENTITY + DELETE;
    public static final String IDENTITY_GRANT = S + IDENTITY + GRANT;
    /** Poser cette identité sur un job (revue du 2026-10-02) : ni la lire en entier, ni la modifier. */
    public static final String IDENTITY_USE = S + IDENTITY + S + "use";
    public static final String IDENTITY_WRITE = S + IDENTITY + EDIT;

    public static final String IDENTITY_PROVIDER = "identity-provider";
    public static final String IDENTITY_PROVIDER_READ = S + IDENTITY_PROVIDER + READ;
    public static final String IDENTITY_PROVIDER_EDIT = S + IDENTITY_PROVIDER + EDIT;
    public static final String IDENTITY_PROVIDER_CREATE = S + IDENTITY_PROVIDER + CREATE;
    public static final String IDENTITY_PROVIDER_DELETE = S + IDENTITY_PROVIDER + DELETE;
    public static final String IDENTITY_PROVIDER_GRANT = S + IDENTITY_PROVIDER + GRANT;
    public static final String IDENTITY_PROVIDER_WRITE = S + IDENTITY_PROVIDER + EDIT;

    public static final String APPLICATION = "application";
    public static final String APPLICATION_READ = S + APPLICATION + READ;
    public static final String APPLICATION_EDIT = S + APPLICATION + EDIT;
    public static final String APPLICATION_CREATE = S + APPLICATION + CREATE;
    public static final String APPLICATION_DELETE = S + APPLICATION + DELETE;
    public static final String APPLICATION_GRANT = S + APPLICATION + GRANT;
    public static final String APPLICATION_WRITE = S + APPLICATION + EDIT;

    public static final String GROUP = "group";
    public static final String GROUP_READ = S + GROUP + READ;
    public static final String GROUP_EDIT = S + GROUP + EDIT;
    public static final String GROUP_CREATE = S + GROUP + CREATE;
    public static final String GROUP_DELETE = S + GROUP + DELETE;
    public static final String GROUP_GRANT = S + GROUP + GRANT;
    public static final String GROUP_WRITE = S + GROUP + EDIT;

    public static final String INFRASTRUCTURE = "infrastructure";
    public static final String INFRASTRUCTURE_READ = S + INFRASTRUCTURE + READ;
    public static final String INFRASTRUCTURE_DELETE = S + INFRASTRUCTURE + DELETE;
    public static final String INFRASTRUCTURE_EDIT = S + INFRASTRUCTURE + EDIT;
    public static final String INFRASTRUCTURE_GRANT = S + INFRASTRUCTURE + GRANT;
    public static final String INFRASTRUCTURE_EXECUTE = S + INFRASTRUCTURE + EXECUTE;

    public static final String PROJECT = "project";
    public static final String PROJECT_CREATE = S + PROJECT + CREATE;
    public static final String PROJECT_READ = S + PROJECT + READ;
    public static final String PROJECT_ADMIN = S + PROJECT + ADMIN;
    public static final String PROJECT_DELETE = S + PROJECT + DELETE;
    public static final String PROJECT_EDIT = S + PROJECT + EDIT;
    public static final String PROJECT_GRANT = S + PROJECT + GRANT;
    public static final String PROJECT_INSPECT = S + PROJECT + INSPECT;

    public static final String JOB = "job";
    public static final String JOB_READ = S + JOB + READ;
    public static final String JOB_ADMIN = S + JOB + ADMIN;
    public static final String JOB_DELETE = S + JOB + DELETE;
    public static final String JOB_EDIT = S + JOB + EDIT;
    public static final String JOB_GRANT = S + JOB + GRANT;
    public static final String JOB_EXECUTE = S + JOB + EXECUTE;
    public static final String JOB_INSPECT = S + JOB + INSPECT;

    public static final String RUN = "run";
    public static final String RUN_CREATE = S + RUN + CREATE;
    public static final String RUN_READ = S + RUN + READ;
    public static final String RUN_ADMIN = S + RUN + ADMIN;
    public static final String RUN_DELETE = S + RUN + DELETE;
    public static final String RUN_EDIT = S + RUN + EDIT;
    public static final String RUN_GRANT = S + RUN + GRANT;
    public static final String RUN_EXECUTE = S + RUN + EXECUTE;
    public static final String RUN_CANCEL = S + RUN + S + "cancel";
    public static final String RUN_INSPECT = S + RUN + INSPECT;

    public static final String BUCKET = "bucket";
    public static final String BUCKET_READ = S + BUCKET + READ;
    public static final String BUCKET_DELETE = S + BUCKET + DELETE;
    public static final String BUCKET_GRANT = S + BUCKET + GRANT;
    public static final String BUCKET_EDIT = S + BUCKET + EDIT;
    /**
     * Créer (gérer) ou déclarer un bucket (ADR 0096, 2026-10-27). Avant, la création exigeait
     * {@code /bucket/edit} sur le locataire — donc le droit d'écrire dans TOUS ses buckets. La migration
     * {@code iam-updates-1.9-ressources-donnees} pose {@code /bucket/create} sur chaque rôle qui portait
     * {@code /bucket/edit} : personne ne perd la création.
     */
    public static final String BUCKET_CREATE = S + BUCKET + CREATE;

    public static final String STREAM = "stream";
    public static final String STREAM_READ = S + STREAM + READ;
    public static final String STREAM_DELETE = S + STREAM + DELETE;
    public static final String STREAM_GRANT = S + STREAM + GRANT;
    public static final String STREAM_EDIT = S + STREAM + EDIT;
    public static final String STREAM_CREATE = S + STREAM + CREATE;

    /**
     * Le low-code hors graphe (2026-10-06, {@code feat/501-sessions-templates}) : la galerie de gabarits
     * ({@code GET /templates…}) et la liste des actions ({@code GET /tasks/actions}) exigent
     * {@code /lowcode/read} ; rendre un gabarit ({@code POST /renders…}) et appliquer une action à un DAG
     * ({@code POST /tasks/actions}) exigent {@code /lowcode/execute}. Ressource = le LOCATAIRE. Seedés par
     * {@code iam-updates-1.4-lowcode} : Tenant Member lit, Tenant Developer et Tenant Privileged ont
     * {@code /lowcode/*}, Tenant Administrator les a déjà ({@code /*}).
     */
    public static final String LOWCODE = "lowcode";
    public static final String LOWCODE_READ = S + LOWCODE + READ;
    public static final String LOWCODE_EXECUTE = S + LOWCODE + EXECUTE;
}
