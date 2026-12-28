package graal.systems.system;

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

import graal.systems.core.Error;
import graal.systems.core.InternalException;
import lombok.AllArgsConstructor;
import lombok.Getter;

@Getter
@AllArgsConstructor
public enum StandardErrorCodes {
    MISSING_PARAMETER("MISSING_PARAMETER", "Parameter %s is mandatory"),
    GRAPH_NOT_FOUND("GRAPH_NOT_FOUND", "Graph %s doesn't exist"),
    IDENTITY_NOT_FOUND("IDENTITY_NOT_FOUND", "Identity %s doesn't exist"),
    TENANT_NOT_FOUND("TENANT_NOT_FOUND", "Tenant %s doesn't exist"),
    WORKSPACE_NOT_FOUND("WORKSPACE_NOT_FOUND", "Workspace %s doesn't exist"),
    WORKSPACE_NOT_RUNNING("WORKSPACE_NOT_RUNNING", "Workspace %s is not running"),
    ENDPOINT_NOT_FOUND("ENDPOINT_NOT_FOUND", "Endpoint %s doesn't exist"),
    ENDPOINT_INVALID("ENDPOINT_INVALID", "Endpoint invalid: %s"),
    ENDPOINT_INFERENCE_INVALID("ENDPOINT_INFERENCE_INVALID", "The model refused the request: %s"),
    DATAWAREHOUSE_NOT_FOUND("DATAWAREHOUSE_NOT_FOUND", "Data Warehouse %s doesn't exist"),
    JOB_NOT_FOUND("JOB_NOT_FOUND", "Job id %s doesn't exist"),
    RUN_NOT_FOUND("RUN_NOT_FOUND", "Run id %s for job id %s doesn't exist"),
    BUILD_NOT_FOUND("BUILD_NOT_FOUND", "Build id %s for runtime id %s doesn't exist"),

    DEVICE_NOT_FOUND("DEVICE_NOT_FOUND", "Device id %s doesn't exist"),

    ENROLLMENT_NOT_FOUND("ENROLLMENT_NOT_FOUND", "Enrollment id %s doesn't exist"),
    METRIC_NOT_FOUND("METRIC_NOT_FOUND", "Metric id %s doesn't exist"),
    EXPERIMENT_NOT_FOUND("EXPERIMENT_NOT_FOUND", "Experiment %s doesn't exist"),
    EXPERIMENT_INVALID("EXPERIMENT_INVALID", "Experiment invalid: %s"),
    PROJECT_NOT_FOUND("PROJECT_NOT_FOUND", "Project %s doesn't exist"),
    BUCKET_NOT_FOUND("BUCKET_NOT_FOUND", "Bucket %s doesn't exist"),
    STREAM_NOT_FOUND("STREAM_NOT_FOUND", "Stream %s doesn't exist"),
    PROJECT_LOCKED("PROJECT_LOCKED", "Project %s is locked"),
    INFRASTRUCTURE_NOT_FOUND("INFRASTRUCTURE_NOT_FOUND", "Infrastructure %s doesn't exist"),
    INSTANCE_TYPE_NOT_FOUND("INSTANCE_TYPE_NOT_FOUND", "Instance type %s doesn't exist"),
    MODEL_NOT_FOUND("MODEL_NOT_FOUND", "Model %s doesn't exist"),
    MODEL_VERSION_NOT_FOUND("MODEL_VERSION_NOT_FOUND", "Version %s of model %s doesn't exist"),
    MODEL_INVALID("MODEL_INVALID", "Model invalid: %s"),
    SESSION_NOT_FOUND("SESSION_NOT_FOUND", "Session %s doesn't exist"),
    SESSION_INVALID("SESSION_INVALID", "Session invalid: %s"),
    RUNTIME_NOT_FOUND("RUNTIME_NOT_FOUND", "Runtime %s doesn't exist"),
    RUNTIMEVERSION_NOT_FOUND("RUNTIMEVERSION_NOT_FOUND", "Runtime version %s doesn't exist"),
    // ADR 0097 (2026-10-27): runtime image build by the tenant.
    RUNTIME_BUILD_INVALID("RUNTIME_BUILD_INVALID", "Runtime build invalid: %s"),
    BRIDGE_NOT_FOUND("BRIDGE_NOT_FOUND", "Bridge %s doesn't exist"),
    BRIDGE_LOCKED("BRIDGE_LOCKED", "Bridge %s is locked"),
    INVALID_IMAGE("INVALID_IMAGE", "%s is not a valid image url"),
    IMAGE_REGISTRY_NOT_ALLOWED("IMAGE_REGISTRY_NOT_ALLOWED", "Image %s does not come from an allowed registry (%s)"),
    // Lot L1 (ADR 0083 §1, 2026-10-21): the image allowlist PER TENANT (prefixes set by the platform admin).
    IMAGE_NOT_ALLOWED_FOR_TENANT("IMAGE_NOT_ALLOWED_FOR_TENANT", "Image %s is not in the image allowlist of this tenant (%s): the platform administrator declares the registry prefixes a tenant may pull"),
    // Lot L1 (ADR 0083 §2): a connection cited by a job that is not a connection of its project, or unusable for a run.
    RUN_CONNECTION_INVALID("RUN_CONNECTION_INVALID", "%s"),
    // Lot L1 (ADR 0083 §1): the tenant's registry credential is missing or does not match the image.
    REGISTRY_SECRET_INVALID("REGISTRY_SECRET_INVALID", "%s"),
    WORKFLOW_NOT_FOUND("WORKFLOW_NOT_FOUND", "Workflow %s doesn't exist"),
    EVENT_ALREADY_PROCESSED("EVENT_ALREADY_PROCESSED", "Event already processed"),
    WORKFLOW_INVALID("WORKFLOW_INVALID", "Workflow invalid: %s"),
    /** Lot L6 (2026-10-21): apply by name does not choose between two objects of the same name in the project. */
    APPLY_AMBIGUOUS_NAME("APPLY_AMBIGUOUS_NAME", "%s \"%s\" is ambiguous: %s objects of this name exist in the project; rename or delete the duplicates"),
    /** Lot L6: the name in the body, if given, must be the one in the path. */
    APPLY_NAME_MISMATCH("APPLY_NAME_MISMATCH", "The name in the body (%s) differs from the name in the path (%s)"),
    // ADR 0137: the import of a project's definitions. The last two are answered with 409.
    PROJECT_IMPORT_INVALID("PROJECT_IMPORT_INVALID", "Project archive invalid: %s"),
    PROJECT_IMPORT_CHANGED("PROJECT_IMPORT_CHANGED", "The archive or the project is no longer what the plan was made from: make the plan again"),
    PROJECT_IMPORT_MISSING("PROJECT_IMPORT_MISSING", "The project cannot reach what the archive cites: %s"),
    // Lot L2 (2026-10-21): state refusals, answered with 409 (ConflictException). Lowercase codes, named in the contract.
    WORKFLOW_CONCURRENCY("workflow_concurrency", "Workflow %s already has %s active run(s) (max_active_runs = %s)"),
    WORKFLOW_RUN_NOT_FINISHED("workflow_run_not_finished", "Workflow run %s is not finished (status %s), it cannot be rerun"),
    // ADR 0102 (2026-11-03): a decision on a step that is not awaiting approval (409).
    WORKFLOW_REVISION_NOT_FOUND("WORKFLOW_REVISION_NOT_FOUND", "Revision %s of workflow %s doesn't exist"),
    WORKFLOW_STEP_NOT_WAITING("workflow_step_not_waiting", "Step %s of workflow run %s is not an approval waiting for a decision"),
    WORKSPACE_INVALID("WORKSPACE_INVALID", "Workspace invalid: %s"),
    DATAWAREHOUSE_INVALID("DATAWAREHOUSE_INVALID", "Data Warehouse invalid: %s"),
    // ADR 0120 (2026-11-14): non-SQL managed data stores; the message names the faulty field.
    DATASTORE_NOT_FOUND("DATASTORE_NOT_FOUND", "Data store %s doesn't exist"),
    DATASTORE_INVALID("DATASTORE_INVALID", "Data store invalid: %s"),
    /** ADR 0126 (2026-12-12): an option of a data store that fixes its index (embedding, lexical profile) does not change after creation — 400. */
    DATASTORE_OPTIONS_IMMUTABLE("DATASTORE_OPTIONS_IMMUTABLE", "Data store options can not be changed after creation: %s"),
    DATASTORE_ENGINE_POLICY_NOT_FOUND("DATASTORE_ENGINE_POLICY_NOT_FOUND", "No %s policy of the tenant %s for this data store engine"),
    /** ADR 0120 (2026-11-16): graal-api cannot reach the data store (network, timeout, TLS) — 502, never an anonymous 500. */
    DATASTORE_UNREACHABLE("DATASTORE_UNREACHABLE", "The data store %s cannot be reached: %s"),
    /** ADR 0113, review of 2026-11-11: a rotation (or a restart) of the engine is already in progress — 409. */
    DATAWAREHOUSE_ROTATION_IN_PROGRESS("DATAWAREHOUSE_ROTATION_IN_PROGRESS",
            "Data Warehouse %s: a rotation or a restart of the engine is in progress, retry once the engine has restarted"),
    /** ADR 0119: promotion of an adopted cluster that is not (or no longer) in standby — 409. */
    DATAWAREHOUSE_NOT_STANDBY("DATAWAREHOUSE_NOT_STANDBY", "Data Warehouse %s is not a standby adopted cluster (already promoted or not adopted)"),
    /** ADR 0100 / 0119, major upgrade of a managed PostgreSQL warehouse: refused or already in progress — 409. {@code %s}: the warehouse, then the reason. */
    DATAWAREHOUSE_UPGRADE_REFUSED("DATAWAREHOUSE_UPGRADE_REFUSED", "Data Warehouse %s cannot be upgraded: %s"),
    // Lot L07 (2026-10-10): data connections of a project.
    CONNECTION_NOT_FOUND("CONNECTION_NOT_FOUND", "Connection %s doesn't exist"),
    CONNECTION_INVALID("CONNECTION_INVALID", "Connection invalid: %s"),
    CONNECTION_SECRET("CONNECTION_SECRET", "%s"),
    LINEAGE_DATASET_NOT_FOUND("LINEAGE_DATASET_NOT_FOUND", "Dataset %s has no lineage"),
    PREVIEW_NOT_FOUND("PREVIEW_NOT_FOUND", "Preview %s doesn't exist"),
    PREVIEW_INVALID("PREVIEW_INVALID", "Preview invalid: %s"),
    // POST /datawarehouses/{id}/queries (ADR 0020 §5, 2026-09-30): read-only, one statement.
    DATAWAREHOUSE_QUERY_INVALID("DATAWAREHOUSE_QUERY_INVALID", "Query refused: %s"),
    DATAWAREHOUSE_QUERY_FORBIDDEN("DATAWAREHOUSE_QUERY_FORBIDDEN", "Query refused: %s"),
    // ADR 0131: ask for access, not rewrite. 403, and the same words whether the table exists or not. The argument
    // comes from the caller's own text, or is "a table of this query".
    DATAWAREHOUSE_TABLE_FORBIDDEN("DATAWAREHOUSE_TABLE_FORBIDDEN", "You cannot read %s, or it does not exist%s"),
    DATAWAREHOUSE_QUERY_TIMEOUT("DATAWAREHOUSE_QUERY_TIMEOUT", "Query exceeded %d seconds"),
    DATAWAREHOUSE_QUERY_FAILED("DATAWAREHOUSE_QUERY_FAILED", "Query failed: %s"),
    DATAWAREHOUSE_UNAVAILABLE("DATAWAREHOUSE_UNAVAILABLE", "Data Warehouse %s is unreachable: %s"),
    // ADR 0100 (2026-10-30): a dedicated SQL engine (Trino, Starburst) whose coordinator has not finished
    // starting — 503 with Retry-After (ServiceUnavailableException), no longer the 400
    // DATAWAREHOUSE_QUERY_FAILED of the first ~30 seconds.
    DATAWAREHOUSE_STARTING("DATAWAREHOUSE_STARTING", "Data Warehouse %s is starting, retry in %s seconds"),
    // 409: nothing is wrong with the query, somebody has to start the warehouse.
    DATAWAREHOUSE_STOPPED("DATAWAREHOUSE_STOPPED", "Data Warehouse %s is stopped: start it before you query it"),
    STREAM_INVALID("STREAM_INVALID", "Stream invalid: %s"),
    STREAM_UNAVAILABLE("STREAM_UNAVAILABLE", "Stream %s is unreachable: %s"),
    JOB_INVALID("JOB_INVALID", "Job invalid: %s"),
    SECRET_NOT_FOUND("SECRET_NOT_FOUND", "Secret %s doesn't exist"),
    SECRET_INVALID("SECRET_INVALID", "Secret invalid: %s"),
    SECRET_MANAGED("SECRET_MANAGED", "Secret %s is managed by the platform (%s): its value cannot be replaced"),
    SECRET_HELD("SECRET_HELD", "Secret %s is held by the platform (%s): it is never read, replaced nor deleted through /secrets or a job"),
    LIBRARY_NOT_FOUND("LIBRARY_NOT_FOUND", "Library %s doesn't exist"),
    TENANT_CONFIGURATION_ERROR("TENANT_CONFIGURATION_ERROR", "Tenant is misconfigured"),
    INFRASTRUCTURE_CONFIGURATION_ERROR("INFRASTRUCTURE_CONFIGURATION_ERROR", "Infrastructure is misconfigured"),
    INVALID_KUBECONFIG("INVALID_KUBECONFIG", "Kubeconfig refused: %s"),
    // 2026-10-23 (feat/infra-kubeconfig-namespace): an infrastructure by kubeconfig, in the chosen namespace.
    INFRASTRUCTURE_NAMESPACE_INVALID("INFRASTRUCTURE_NAMESPACE_INVALID", "Namespace '%s' is invalid: a Kubernetes namespace is a DNS-1123 label (lowercase letters, digits and '-', starting and ending with a letter or a digit, 63 characters at most)"),
    KUBECONFIG_UNREACHABLE("KUBECONFIG_UNREACHABLE", "The Kubernetes API server %s cannot be used with this kubeconfig: %s"),
    KUBECONFIG_INSUFFICIENT_RIGHTS("KUBECONFIG_INSUFFICIENT_RIGHTS", "The kubeconfig lacks rights in namespace %s: %s (POST /infrastructures/{id}/check lists every right)"),
    KUBECONFIG_SERVER_NOT_ALLOWED("KUBECONFIG_SERVER_NOT_ALLOWED", "Kubernetes API server %s is not allowed for a tenant administrator: %s"),
    // 2026-10-24 (security review, ADR 0025): an infrastructure whose target was written by the tenant.
    KUBECONFIG_REQUIRED("KUBECONFIG_REQUIRED", "Changing the %s of infrastructure %s, whose credentials were set by the platform, requires your own kubeconfig in the same request"),
    INFRASTRUCTURE_NOT_TRUSTED("INFRASTRUCTURE_NOT_TRUSTED", "Infrastructure %s is not trusted (its Kubernetes target was set by a tenant administrator, the cluster is controlled by the tenant): %s never leave the platform for it"),
    INFRASTRUCTURE_WORKLOAD_UNSUPPORTED("INFRASTRUCTURE_WORKLOAD_UNSUPPORTED", "Infrastructure %s cannot host a %s: %s"),
    KUBECONFIG_PATCH_REFUSED("KUBECONFIG_PATCH_REFUSED", "JSON Patch operation %s on %s is refused: the kubeconfig is never read, tested, copied or moved by a patch; set it with add or replace on /target/kubeconfig"),
    INFRASTRUCTURE_TARGET_IN_USE("INFRASTRUCTURE_TARGET_IN_USE", "The Kubernetes target of infrastructure %s cannot move to another cluster or namespace while %s workspaces, endpoints, streams or data warehouses run on it: delete them first"),
    INVALID_ACTION("INVALID_ACTION", "Action %s is invalid"),
    FILE_NOT_FOUND("FILE_NOT_FOUND", "File %s not found"),
    MANAGED_BUCKET_ON_BAREMETAL("MANAGED_BUCKET_ON_BAREMETAL", "Managed bucket are only available on baremetal infrastructure"),
    MISSING_OWNER("MISSING_OWNER", "No owner defined for resource"),
    INVALID_OWNER("INVALID_OWNER", "The owner of a resource created by a client token must be the client itself (%s)"),
    QUOTA_NOT_FOUND("QUOTA_NOT_FOUND", "Quota %s doesn't exist"),
    // D6 (2026-10-27): the limit a platform administrator sets for a tenant (PUT /tenants/{id}/quotas/{key}).
    QUOTA_INVALID("QUOTA_INVALID", "Quota invalid: %s"),
    QUOTA_EXCEEDED("QUOTA_EXCEEDED", "Operation results in exceeding quota limits of %s.\n" +
            "                                    Maximum allowed: %d, Current in use: %d, Additional requested: %d.\n" +
            "                                    Please delete some resources of this type before creating a new one."),
    // SEC-12 (2026-10-06): same code as QUOTA_EXCEEDED (400, like the object count quotas),
    // non-integer values (vCPU, GiB) and name of the quota key.
    RESOURCE_QUOTA_EXCEEDED("QUOTA_EXCEEDED", "Operation results in exceeding quota %s (%s). Maximum allowed: %s, Current in use: %s, Additional requested: %s."),
    NO_VALID_PAYMENT_METHOD("NO_VALID_PAYMENT_METHOD", "No valid payment method found"),

    INVALID_BRIDGE_USAGE("INVALID_BRIDGE_USAGE", "%s"),
    LOGS_NOT_READY("LOGS_NOT_READY", "%s"),
    INSUFFICIENT_RESOURCES("INSUFFICIENT_RESOURCES", "Insufficient resources"),
    WRONG_RESOURCES_CONFIGURATION("WRONG_RESOURCES_CONFIGURATION", "Wrong resources configuration"),
    INVALID_SIGNATURE("INVALID_SIGNATURE", "Signature invalid"),
    // ADR 0027 (2026-09-30): devices work again. The code stays INVALID_SIGNATURE, the reason is stated.
    SIGNATURE_REJECTED("INVALID_SIGNATURE", "Signature invalid: %s"),
    ENROLLMENT_REFUSED("ENROLLMENT_REFUSED", "Enrollment refused: %s"),
    // Review of 2026-10-01, item 5: what the ANONYMOUS caller of POST /devices sees — a single
    // response, whatever the reason (logged server side). Does not say whether a tenant or
    // an enrollment exists.
    ENROLLMENT_REFUSED_OPAQUE("ENROLLMENT_REFUSED", "Enrollment refused"),
    INVALID_DEVICE_TARGET("INVALID_DEVICE_TARGET", "Device target refused: %s"),
    DEVICE_NOT_TRUSTED("DEVICE_NOT_TRUSTED", "Device %s is not trusted: a run carrying the job identity, a database migration password or registry credentials can only target a device marked trusted by the platform administrator"),
    DEVICE_S3_UNSUPPORTED("DEVICE_S3_UNSUPPORTED", "Device %s: the tenant's object storage keys never leave the platform cluster, a run with a file library or a low-code S3 source cannot target a device"),
    DEVICE_NOT_READY("DEVICE_NOT_READY", "Device %s has no Kubernetes target yet: its agent must first PATCH /devices/{id} with target.kubeconfig"),
    // ADR 0085 (lot E1, 2026-10-19): the event edge. Explicit refusals, as 400, before any message.
    EDGE_DISABLED("EDGE_DISABLED", "The edge agent mode is disabled on this platform: %s"),
    DEVICE_JOB_TYPE_UNSUPPORTED("DEVICE_JOB_TYPE_UNSUPPORTED", "Device %s is an edge agent: it runs python, docker (batch or service), bash and notebook jobs only; %s"),
    DEVICE_IDENTITY_UNSUPPORTED("DEVICE_IDENTITY_UNSUPPORTED", "Device %s is an edge agent: in v1 no job identity, secret or registry credential is ever sent to a device (ADR 0085); %s"),
    DEVICE_SPEC_TOO_LARGE("DEVICE_SPEC_TOO_LARGE", "Device %s: the run command would weigh %s bytes, %s at most (code and files travel inside the signed command)"),
    INVALID_DEFINITION("INVALID_DEFINITION", "%s"),
    // ADR 0135: maintenance of lake tables.
    TABLE_MAINTENANCE_ACTIVE("TABLE_MAINTENANCE_ACTIVE", "A maintenance of table %s is already queued or running"),
    TABLE_MAINTENANCE_STARTED("TABLE_MAINTENANCE_STARTED", "Only a queued maintenance can be cancelled; this one is %s"),
    TABLE_MAINTENANCE_NOT_FOUND("TABLE_MAINTENANCE_NOT_FOUND", "Maintenance %s doesn't exist"),
    INVALID_LOG_CURSOR("INVALID_LOG_CURSOR", "Log cursor is invalid: %s"),
    LOG_STREAM_LIMIT("LOG_STREAM_LIMIT", "Too many live log streams open (%s), retry later or read the logs with a cursor"),
    // Lot L05 (F4.2, F4.3, 2026-10-10): CLEAN refusals, before any Kubernetes object.
    GPU_UNAVAILABLE("GPU_UNAVAILABLE", "%s"),
    INSTANCE_TYPE_NOT_ALLOWED("INSTANCE_TYPE_NOT_ALLOWED", "Instance type %s is not allowed on %s"),
    INSTANCE_TYPE_INVALID("INSTANCE_TYPE_INVALID", "%s"),
    INSTANCE_TYPE_IN_USE("INSTANCE_TYPE_IN_USE", "Instance type %s is used by a job, a run or a workspace"),
    // fix/lowcode-definition (2026-09-29): a low-code DAG only carries environment references.
    LOWCODE_LITERAL_CREDENTIALS("LOWCODE_LITERAL_CREDENTIALS", "The %s carries a literal credential or endpoint at %s: S3 takes only the references ${AWS_ACCESS_KEY_ID}, ${AWS_SECRET_ACCESS_KEY}, ${AWS_SESSION_TOKEN} and ${AWS_ENDPOINT_URL} (the keys and the endpoint come from the bucket), a SQL password or an Azure SAS token only a ${secret:<id>} reference to a platform secret"),
    // Debt 34: a secret referenced by a low-code DAG, refused at launch (same message whatever the criterion).
    LOWCODE_SECRET("LOWCODE_SECRET", "%s"),
    LOWCODE_S3_BUCKET("LOWCODE_S3_BUCKET", "%s"),
    // Review of 2026-10-02: putting an identity on a job requires /identity/use on it. Same refusal whether it exists or not.
    RUN_IDENTITY_CHANGED("RUN_IDENTITY_CHANGED", "The identity of job %s changed after run %s was launched: the run keeps the identity it was launched with, launch a new run"),
    IDENTITY_NOT_USABLE("IDENTITY_NOT_USABLE", "The identity %s cannot be used as the identity of a job by this caller: /identity/use on it is required"),
    BUCKET_IMMUTABLE("BUCKET_IMMUTABLE", "%s"),
    // 2026-10-27 (Azure buckets): a refused declaration or path, and a refusal from the storage service
    // (credentials, permissions, missing container) — an explicit 400, no longer a 500. The message never
    // carries a secret.
    BUCKET_INVALID("BUCKET_INVALID", "Bucket invalid: %s"),
    BUCKET_STORAGE_REFUSED("BUCKET_STORAGE_REFUSED", "The storage service refused the request: %s"),
    EXPERIMENT_RUN_NOT_FOUND("EXPERIMENT_RUN_NOT_FOUND", "Experiment run %s doesn't exist"),
    // feat/social (2026-10-06): activities, comments, reactions, follows.
    RESOURCE_NOT_FOUND("RESOURCE_NOT_FOUND", "The %s %s doesn't exist"),
    ACTIVITY_NOT_FOUND("ACTIVITY_NOT_FOUND", "Activity %s doesn't exist"),
    COMMENT_NOT_FOUND("COMMENT_NOT_FOUND", "Comment %s doesn't exist on activity %s"),
    REACTION_NOT_FOUND("REACTION_NOT_FOUND", "You have no reaction %s on activity %s"),
    FOLLOW_NOT_FOUND("FOLLOW_NOT_FOUND", "You do not follow the %s %s"),
    FOLLOW_INVALID("FOLLOW_INVALID", "A user can not follow himself"),
    ACTIVITY_INVALID("ACTIVITY_INVALID", "Activity invalid: %s"),
    STYLE_INVALID("STYLE_INVALID", "Style invalid: %s"),
    DOMAIN_NOT_FOUND("DOMAIN_NOT_FOUND", "No tenant declares domain %s"),
    LOGO_NOT_FOUND("LOGO_NOT_FOUND", "Tenant %s has no uploaded logo"),
    // Backfills (2026-10-06, feat/scheduling-catchup)
    BACKFILL_INVALID("BACKFILL_INVALID", "Backfill invalid: %s"),
    BACKFILL_OVERLAP("BACKFILL_OVERLAP", "Backfill overlaps another backfill of the same %s: a logical date can only be replayed once at a time"),
    BACKFILL_NOT_FOUND("BACKFILL_NOT_FOUND", "Backfill %s doesn't exist"),
    // Event triggers (2026-10-10, complete/orchestration, F3.11)
    TRIGGER_INVALID("TRIGGER_INVALID", "Trigger invalid: %s"),
    TRIGGER_NOT_FOUND("TRIGGER_NOT_FOUND", "Trigger %s doesn't exist"),
    TRIGGER_SIGNATURE_INVALID("TRIGGER_SIGNATURE_INVALID", "Invalid or missing signature"),
    // ADR 0095 (2026-10-27): the tenant's external secrets vault. 400, 409 (conflict) and 502 (badGateway).
    SECRET_STORE_INVALID("SECRET_STORE_INVALID", "Secret store invalid: %s"),
    SECRET_STORE_NOT_FOUND("SECRET_STORE_NOT_FOUND", "The tenant has no external secret store"),
    SECRET_STORE_IN_USE("SECRET_STORE_IN_USE", "%s secret value(s) live in the external secret store (%s): migrate them back first (POST /secret-store/migrate, to: database)"),
    SECRET_STORE_NOT_CONFIGURED("SECRET_STORE_NOT_CONFIGURED", "%s"),
    SECRET_STORE_UNAVAILABLE("SECRET_STORE_UNAVAILABLE", "The external secret store (%s) cannot be reached: %s"),
    SECRET_STORE_DENIED("SECRET_STORE_DENIED", "The external secret store (%s) refused the request: %s"),
    SECRET_STORE_VALUE_MISSING("SECRET_STORE_VALUE_MISSING", "The external secret store (%s) has no value %s"),
    // 2026-12-28: a cancel whose program could not be stopped. 502 (badGateway); the reason is a fixed word, never an exception's text.
    RUN_NOT_STOPPED("RUN_NOT_STOPPED", "The run %s was not stopped (%s): its program may still be running. Try again later; if its cluster no longer exists, delete the run"),
    // ADR 0101 (2026-11-01): temporary credentials of a run. 503 + Retry-After (outage, cap, circuit breaker), 400 otherwise.
    RUN_STORAGE_CREDENTIALS_UNAVAILABLE("RUN_STORAGE_CREDENTIALS_UNAVAILABLE", "Temporary object storage credentials for the run are unavailable (%s), retry in %s seconds"),
    RUN_STORAGE_CREDENTIALS_REFUSED("RUN_STORAGE_CREDENTIALS_REFUSED", "Temporary object storage credentials for the run were refused (%s)"),
    KERBEROS_KDC_NOT_FOUND("KERBEROS_KDC_NOT_FOUND", "The tenant has no managed Kerberos KDC"),
    KERBEROS_KDC_INVALID("KERBEROS_KDC_INVALID", "Managed Kerberos KDC invalid: %s"),
    KERBEROS_KDC_ALREADY_EXISTS("KERBEROS_KDC_ALREADY_EXISTS", "The tenant already has a managed Kerberos KDC (realm %s)"),
    KERBEROS_KDC_NOT_READY("KERBEROS_KDC_NOT_READY", "The managed Kerberos KDC does not serve principal %s yet"),
    KERBEROS_PRINCIPAL_NOT_FOUND("KERBEROS_PRINCIPAL_NOT_FOUND", "Kerberos principal %s doesn't exist"),
    // Lot KG2b (2026-11-09, ADR 0114 addendum): user tickets through SSO.
    KERBEROS_SSO_USERS_DISABLED("KERBEROS_SSO_USERS_DISABLED", "The managed Kerberos KDC of the tenant does not issue tickets to its users (sso_users is false)"),
    KERBEROS_USER_NAME_INVALID("KERBEROS_USER_NAME_INVALID", "No Kerberos principal can be derived from the user name: %s"),
    KERBEROS_USER_NAME_TAKEN("KERBEROS_USER_NAME_TAKEN", "The Kerberos principal %s already belongs to another user"),
    KERBEROS_USER_REVOKED("KERBEROS_USER_REVOKED", "The Kerberos principal %s was removed by an administrator of the tenant"),
    KERBEROS_USER_LIMIT("KERBEROS_USER_LIMIT", "The managed Kerberos KDC serves at most %s users"),
    KERBEROS_PUBLIC_KEY_INVALID("KERBEROS_PUBLIC_KEY_INVALID", "Public key invalid: %s"),
    // Lot KG2c (2026-11-09, ADR 0114 addendum): the KKDCP relay and the rates.
    KERBEROS_KDC_PROXY_NOT_FOUND("KERBEROS_KDC_PROXY_NOT_FOUND", "No Kerberos KDC is served behind this proxy"),
    KERBEROS_KDC_PROXY_MESSAGE_INVALID("KERBEROS_KDC_PROXY_MESSAGE_INVALID", "KDC-PROXY-MESSAGE invalid: %s"),
    KERBEROS_KDC_UNREACHABLE("KERBEROS_KDC_UNREACHABLE", "The managed Kerberos KDC did not answer in time"),
    KERBEROS_KDC_PROXY_BUSY("KERBEROS_KDC_PROXY_BUSY", "Too many requests in flight to the managed Kerberos KDCs, retry later"),
    KERBEROS_RATE_LIMITED("KERBEROS_RATE_LIMITED", "Too many Kerberos requests, retry in %s seconds"),
    // Lot KG3 (2026-11-09, ADR 0114): inter-realm trusts (the customer's AD to the managed KDC).
    KERBEROS_TRUST_NOT_FOUND("KERBEROS_TRUST_NOT_FOUND", "Kerberos trust %s doesn't exist"),
    KERBEROS_TRUST_INVALID("KERBEROS_TRUST_INVALID", "Kerberos trust invalid: %s"),
    KERBEROS_TRUST_ALREADY_EXISTS("KERBEROS_TRUST_ALREADY_EXISTS", "The managed Kerberos KDC already trusts the realm %s"),
    KERBEROS_TRUST_LIMIT("KERBEROS_TRUST_LIMIT", "The managed Kerberos KDC has at most %s trusts"),
    // Lot K2 (2026-11-25, ADR 0114): the tenant's declared realms and the Kerberos identities of a project.
    KERBEROS_REALM_NOT_FOUND("KERBEROS_REALM_NOT_FOUND", "Kerberos realm %s doesn't exist"),
    KERBEROS_REALM_ALREADY_EXISTS("KERBEROS_REALM_ALREADY_EXISTS", "The tenant already has a Kerberos realm %s"),
    KERBEROS_REALM_INVALID("KERBEROS_REALM_INVALID", "Kerberos realm invalid: %s"),
    KERBEROS_REALM_IN_USE("KERBEROS_REALM_IN_USE", "Kerberos realm %s is used by %s identity(ies): delete or move them first"),
    KERBEROS_IDENTITY_NOT_FOUND("KERBEROS_IDENTITY_NOT_FOUND", "Kerberos identity %s doesn't exist"),
    KERBEROS_IDENTITY_ALREADY_EXISTS("KERBEROS_IDENTITY_ALREADY_EXISTS", "The project already has a Kerberos identity named %s"),
    KERBEROS_IDENTITY_INVALID("KERBEROS_IDENTITY_INVALID", "Kerberos identity invalid: %s"),
    KERBEROS_IDENTITY_IN_USE("KERBEROS_IDENTITY_IN_USE", "Kerberos identity %s is used by %s connection(s): change or delete them first"),
    // Security review of K4 (2026-11-25): only one in-flight connection test by a run per connection.
    CONNECTION_TEST_IN_PROGRESS("CONNECTION_TEST_IN_PROGRESS", "A test of the connection %s is already running, retry in %s seconds"),
    // 2026-12-05 (delegated compute): the external reference of a run and the Idempotency-Key header of creations.
    EXTERNAL_REF_INVALID("EXTERNAL_REF_INVALID", "External reference invalid: %s"),
    INVALID_IDEMPOTENCY_KEY("INVALID_IDEMPOTENCY_KEY", "Idempotency-Key invalid: %s"),
    IDEMPOTENCY_KEY_REUSED("IDEMPOTENCY_KEY_REUSED", "This Idempotency-Key was already used for a different request (%s): choose a new key"),
    IDEMPOTENCY_KEY_IN_PROGRESS("IDEMPOTENCY_KEY_IN_PROGRESS", "A request with this Idempotency-Key is still being processed, retry in %s seconds"),
    // SEC-10: a value is given to the run that needs it, never read back.
    RUN_SECRETS_RESERVED("UNAUTHORIZED", "Not authorized: only the identity of job %s gets the values of its secrets"),
    UNAUTHORIZED("UNAUTHORIZED", "Not authorized"),
    UNKNOWN("UNKNOWN", "Unknown error");

    private final String code;
    private final String message;

    public Error getError(Object... args) {
        Error error = new Error();
        error.setCode(this.getCode());
        error.setMessage(this.getMessage().formatted(args));
        return error;
    }

    /** A STATE refusal: 409 (lot L2). */
    public graal.systems.core.ConflictException conflict(Object... args) {
        return new graal.systems.core.ConflictException(getError(args));
    }

    /** What graal asks of another system failed there: 502 (the tenant's external vault, ADR 0095; the cluster of a run). */
    public graal.systems.core.BadGatewayException badGateway(Object... args) {
        return new graal.systems.core.BadGatewayException(getError(args));
    }

    public InternalException wrapAsException(Object... args) {
        Error error =  getError(args);
        return new InternalException(error);
    }
}
