package graal.systems.core;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

/**
 * An EXTERNAL service chosen by the tenant does not answer as it should — their secret vault (ADR 0095,
 * 2026-10-27): unreachable, credentials refused, value gone. {@code RefusalStatus} turns it into
 * <strong>502</strong>, with the explicit error code ({@code SECRET_STORE_UNAVAILABLE}…): neither an error of
 * the caller (400), nor a graal failure (500), nor an internal service of the platform (503).
 */
public class BadGatewayException extends InternalException {

    public BadGatewayException(Error error) {
        super(error);
    }
}
