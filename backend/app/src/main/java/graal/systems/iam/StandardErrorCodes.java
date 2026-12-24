package graal.systems.iam;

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
    TENANT_NOT_FOUND("TENANT_NOT_FOUND", "Tenant %s doesn't exist"),
    IDENTITY_NOT_FOUND("IDENTITY_NOT_FOUND", "Identity %s doesn't exist"),
    IDENTITY_PROVIDER_NOT_FOUND("IDENTITY_PROVIDER_NOT_FOUND", "Identity provider %s doesn't exist"),
    IDENTITY_LOCKED("IDENTITY_LOCKED", "Identity %s is locked"),
    APPLICATION_NOT_FOUND("APPLICATION_NOT_FOUND", "Application %s doesn't exist"),
    APPLICATION_LOCKED("APPLICATION_LOCKED", "Application %s is locked"),
    APPLICATION_CREATION_FAILED("APPLICATION_CREATION_FAILED", "Can not create the application %s"),
    APPLICATION_DELETION_FAILED("APPLICATION_DELETION_FAILED", "Can not delete the application %s"),
    GROUP_NOT_FOUND("GROUP_NOT_FOUND", "Group %s doesn't exist"),
    GROUP_MEMBER_NOT_FOUND("GROUP_MEMBER_NOT_FOUND", "User %s is not a member of group %s"),
    GROUP_LOCKED("GROUP_LOCKED", "Group %s is locked"),
    USER_NOT_FOUND("USER_NOT_FOUND", "User %s doesn't exist"),
    USER_LOCKED("USER_LOCKED", "User %s is locked"),
    ROLE_NOT_FOUND("ROLE_NOT_FOUND", "Role %s doesn't exist"),
    /** 400: the assignment designates a resource absent from the tenant (type, id). */
    RESOURCE_NOT_FOUND("RESOURCE_NOT_FOUND", "Resource %s %s doesn't exist"),
    INTERNAL_ROLE("INTERNAL_ROLE", "Can not delete internal role %s"),
    /** 400: a built-in role is what the platform ships. */
    ROLE_READ_ONLY("ROLE_READ_ONLY", "Role %s is built in: its permissions can not be changed"),
    /** 400: a custom role carries permissions of the catalogue ({@code GET /permissions/catalog}) only. */
    UNKNOWN_PERMISSION("UNKNOWN_PERMISSION", "Permission %s can not be given to a role"),
    ASSIGNMENT_NOT_FOUND("ASSIGNMENT_NOT_FOUND", "Assignment %s doesn't exist"),
    /** 403 (ADR 0143): the role given or removed carries what the sharer does not hold. */
    SHARE_BEYOND_OWN_RIGHTS("SHARE_BEYOND_OWN_RIGHTS", "You can only give or remove what you hold here: %s"),
    /** 403 (ADR 0143): what the sharer draws on ends; what they give ends no later. */
    SHARE_BEYOND_OWN_END("SHARE_BEYOND_OWN_END",
            "What you give can not outlive what you hold: set an end date no later than %s"),
    /** 400 (lot KG2b): a PUBLIC client shared by all the users of the realm (console, CLI) receives no role. */
    ASSIGNMENT_PRINCIPAL_RESERVED("ASSIGNMENT_PRINCIPAL_RESERVED", "The client %s is shared by every user of the realm: it receives no role"),
    /** 400 (ADR 0134): an end date in the past, or too far ahead. */
    ASSIGNMENT_EXPIRY_INVALID("ASSIGNMENT_EXPIRY_INVALID", "expires_at must be in the future and at most %s years ahead"),
    /** 400 (ADR 0134): an end date that would leave the tenant without a permanent Tenant Administrator. */
    ASSIGNMENT_LAST_ADMINISTRATOR("ASSIGNMENT_LAST_ADMINISTRATOR",
            "The last permanent Tenant Administrator assignment can not get an end date: grant another permanent one first"),
    EXTERNAL_USER_NOT_FOUND("EXTERNAL_USER_NOT_FOUND", "External user %s doesn't exist"),
    IDENTITY_CREATION_FAILED("IDENTITY_CREATION_FAILED", "Can not create the identity %s"),
    IDENTITY_DELETION_FAILED("IDENTITY_DELETION_FAILED", "Can not delete the identity %s"),
    IDENTITY_SECRET_ROTATION_FAILED("IDENTITY_SECRET_ROTATION_FAILED", "Can not rotate the secret of the identity %s"),
    IDENTITY_PROVIDER_CREATION_FAILED("IDENTITY_PROVIDER_CREATION_FAILED", "Can not create the identity provider %s"),
    IDENTITY_PROVIDER_DELETION_FAILED("IDENTITY_PROVIDER_DELETION_FAILED", "Can not delete the identity provider %s"),
    IDENTITY_PROVIDER_UPDATE_FAILED("IDENTITY_PROVIDER_UPDATE_FAILED", "Can not update the identity provider %s on the identity server: nothing was changed"),
    IDENTITY_PROVIDER_DECLARED("IDENTITY_PROVIDER_DECLARED", "Identity provider %s is declared in the deployment (api.declaredIdentityProviders): change it there"),
    IDENTITY_PROVIDER_INVALID("IDENTITY_PROVIDER_INVALID", "Identity provider invalid: %s"),
    MFA_POLICY_INVALID("MFA_POLICY_INVALID", "MFA policy invalid: %s"),
    MFA_POLICY_UPDATE_FAILED("MFA_POLICY_UPDATE_FAILED", "Can not apply the MFA policy on the identity server: %s"),
    USER_PASSWORD_NOT_PATCHABLE("USER_PASSWORD_NOT_PATCHABLE", "The password of a user is not changed by a PATCH: it is changed on the identity server"),
    /** 403: the account administers the tenant, {@code /user/*} and {@code /identity/*} do not reach it. */
    PRINCIPAL_ADMINISTERS_TENANT("PRINCIPAL_ADMINISTERS_TENANT", "This account or group administers the tenant: only a Tenant Administrator can change it, delete it, change its members or renew its secret"),
    /** 403 (security review of 2026-12-06): without /user/edit, only name and description of one's own record. */
    USER_FIELD_NOT_SELF_EDITABLE("USER_FIELD_NOT_SELF_EDITABLE", "A user changes only firstname, lastname and description of his own account: %s requires the permission to edit the user"),
    /** 400 (security review of #1035): first or last name over 255 characters, or containing a control character. */
    USER_FIELD_INVALID("USER_FIELD_INVALID", "Field %s of the user is invalid: %s"),
    IDENTITY_PROVIDER_TYPE_IMMUTABLE("IDENTITY_PROVIDER_TYPE_IMMUTABLE", "The type of identity provider %s can not be changed: delete it and create a new one"),
    USER_CREATION_FAILED("USER_CREATION_FAILED", "Can not create the user %s"),
    USER_DELETION_FAILED("USER_DELETION_FAILED", "Can not delete the user %s"),
    /** 409 (ADR 0121 §4): a group managed by the directory is only changed through SCIM. */
    GROUP_MANAGED_BY_SCIM("GROUP_MANAGED_BY_SCIM", "Group %s is managed by the directory of the tenant (SCIM): change it there"),
    /** 409 (ADR 0121 §3): the identity of the brokered provider is already linked to another account of the realm. */
    FEDERATED_IDENTITY_TAKEN("FEDERATED_IDENTITY_TAKEN", "The identity %s of the identity provider %s is already linked to another account"),
    /** 400 (ADR 0121 §2): the SCIM linking provider must be a brokered provider of the tenant (not LDAP federation). */
    SCIM_IDENTITY_PROVIDER_INVALID("SCIM_IDENTITY_PROVIDER_INVALID", "Identity provider %s can not be the SCIM binding: %s"),
    /** 400 (ADR 0138). */
    PERSONAL_TOKEN_INVALID("PERSONAL_TOKEN_INVALID", "Personal token invalid: %s"),
    PERSONAL_TOKEN_NOT_FOUND("PERSONAL_TOKEN_NOT_FOUND", "Personal token %s doesn't exist"),
    /** 409: the most usable tokens one person may hold. */
    PERSONAL_TOKEN_LIMIT("PERSONAL_TOKEN_LIMIT", "A user holds at most %s usable personal tokens: revoke one first"),
    /** 403: not a person signed in through the browser to their own organization. */
    PERSONAL_TOKEN_BROWSER_ONLY("PERSONAL_TOKEN_BROWSER_ONLY", "Personal tokens are managed by a user of the organization signed in through the browser"),
    AUTH_ERROR("AUTH_ERROR", "Unable to authenticate");

    private final String code;
    private final String message;

    public Error getError(String... args) {
        Error error = new Error();
        error.setCode(this.getCode());
        error.setMessage(this.getMessage().formatted(args));
        return error;
    }

    public InternalException wrapAsException(String... args) {
        Error error = getError(args);
        return new InternalException(error);
    }
}
