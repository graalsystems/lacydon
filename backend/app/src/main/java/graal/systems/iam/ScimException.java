package graal.systems.iam;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

/**
 * A SCIM refusal (RFC 7644 §3.12): the HTTP status, the {@code scimType} when the RFC names one
 * ({@code uniqueness}, {@code invalidValue}, {@code invalidFilter}, {@code invalidSyntax}, {@code mutability},
 * {@code tooMany}…) and a detail WITHOUT secret data. The SCIM server renders it in the
 * {@code urn:ietf:params:scim:api:messages:2.0:Error} format.
 */
public class ScimException extends RuntimeException {

    private final int status;
    private final String scimType;

    public ScimException(int status, String scimType, String detail) {
        super(detail, null, false, false);
        this.status = status;
        this.scimType = scimType;
    }

    public int getStatus() {
        return this.status;
    }

    public String getScimType() {
        return this.scimType;
    }

    /** The SINGLE refusal of any failed authentication (unknown tenant, SCIM not armed, token missing or wrong). */
    public static ScimException unauthorized() {
        return new ScimException(401, null, "Authentication failed");
    }

    public static ScimException notFound(String what) {
        return new ScimException(404, null, what + " not found");
    }

    public static ScimException uniqueness(String detail) {
        return new ScimException(409, "uniqueness", detail);
    }

    public static ScimException invalidValue(String detail) {
        return new ScimException(400, "invalidValue", detail);
    }

    public static ScimException invalidSyntax(String detail) {
        return new ScimException(400, "invalidSyntax", detail);
    }

    public static ScimException invalidFilter(String detail) {
        return new ScimException(400, "invalidFilter", detail);
    }

    public static ScimException invalidPath(String detail) {
        return new ScimException(400, "invalidPath", detail);
    }
}
