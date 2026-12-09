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
    /** 400 : l'affectation désigne une ressource absente du locataire (type, id). */
    RESOURCE_NOT_FOUND("RESOURCE_NOT_FOUND", "Resource %s %s doesn't exist"),
    INTERNAL_ROLE("INTERNAL_ROLE", "Can not delete internal role %s"),
    ASSIGNMENT_NOT_FOUND("ASSIGNMENT_NOT_FOUND", "Assignment %s doesn't exist"),
    /** 400 (lot KG2b) : un client PUBLIC partagé par tous les utilisateurs du realm (console, CLI) ne reçoit aucun rôle. */
    ASSIGNMENT_PRINCIPAL_RESERVED("ASSIGNMENT_PRINCIPAL_RESERVED", "The client %s is shared by every user of the realm: it receives no role"),
    EXTERNAL_USER_NOT_FOUND("EXTERNAL_USER_NOT_FOUND", "External user %s doesn't exist"),
    IDENTITY_CREATION_FAILED("IDENTITY_CREATION_FAILED", "Can not create the identity %s"),
    IDENTITY_DELETION_FAILED("IDENTITY_DELETION_FAILED", "Can not delete the identity %s"),
    IDENTITY_SECRET_ROTATION_FAILED("IDENTITY_SECRET_ROTATION_FAILED", "Can not rotate the secret of the identity %s"),
    IDENTITY_PROVIDER_CREATION_FAILED("IDENTITY_PROVIDER_CREATION_FAILED", "Can not create the identity provider %s"),
    IDENTITY_PROVIDER_DELETION_FAILED("IDENTITY_PROVIDER_DELETION_FAILED", "Can not delete the identity provider %s"),
    IDENTITY_PROVIDER_UPDATE_FAILED("IDENTITY_PROVIDER_UPDATE_FAILED", "Can not update the identity provider %s on the identity server: nothing was changed"),
    IDENTITY_PROVIDER_INVALID("IDENTITY_PROVIDER_INVALID", "Identity provider invalid: %s"),
    MFA_POLICY_INVALID("MFA_POLICY_INVALID", "MFA policy invalid: %s"),
    MFA_POLICY_UPDATE_FAILED("MFA_POLICY_UPDATE_FAILED", "Can not apply the MFA policy on the identity server: %s"),
    USER_PASSWORD_NOT_PATCHABLE("USER_PASSWORD_NOT_PATCHABLE", "The password of a user is not changed by a PATCH: it is changed on the identity server"),
    /** 403 (revue sécurité du 2026-12-06) : sur sa propre fiche, sans /user/edit, seuls firstname, lastname et description se changent. */
    USER_FIELD_NOT_SELF_EDITABLE("USER_FIELD_NOT_SELF_EDITABLE", "A user changes only firstname, lastname and description of his own account: %s requires the permission to edit the user"),
    /** 400 (revue sécurité de #1035) : prénom ou nom de plus de 255 caractères, ou porteur d'un caractère de contrôle. */
    USER_FIELD_INVALID("USER_FIELD_INVALID", "Field %s of the user is invalid: %s"),
    IDENTITY_PROVIDER_TYPE_IMMUTABLE("IDENTITY_PROVIDER_TYPE_IMMUTABLE", "The type of identity provider %s can not be changed: delete it and create a new one"),
    USER_CREATION_FAILED("USER_CREATION_FAILED", "Can not create the user %s"),
    USER_DELETION_FAILED("USER_DELETION_FAILED", "Can not delete the user %s"),
    /** 409 (ADR 0121 §4) : un groupe géré par l'annuaire ne se modifie que par SCIM. */
    GROUP_MANAGED_BY_SCIM("GROUP_MANAGED_BY_SCIM", "Group %s is managed by the directory of the tenant (SCIM): change it there"),
    /** 409 (ADR 0121 §3) : l'identité du fournisseur courtier est déjà liée à un autre compte du realm. */
    FEDERATED_IDENTITY_TAKEN("FEDERATED_IDENTITY_TAKEN", "The identity %s of the identity provider %s is already linked to another account"),
    /** 400 (ADR 0121 §2) : le fournisseur de liaison SCIM doit être un fournisseur courtier du locataire (pas une fédération LDAP). */
    SCIM_IDENTITY_PROVIDER_INVALID("SCIM_IDENTITY_PROVIDER_INVALID", "Identity provider %s can not be the SCIM binding: %s"),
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
