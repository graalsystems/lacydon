package graal.systems.system;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import java.time.Instant;

/**
 * The logo uploaded by a tenant (white label, 2026-11-17): bytes validated by {@code LogoValidator}, served
 * from the SAME ORIGIN by {@code GET /api/v1/brand/{tenant}/logo} (the console's CSP, {@code img-src
 * 'self'}, refuses any logo hosted elsewhere).
 *
 * @param contentType {@code image/png} or {@code image/svg+xml}
 * @param content     the bytes, already validated
 * @param sha256      the hexadecimal digest of the content (ETag, cache key {@code ?v=})
 */
public record StyleLogo(String contentType, byte[] content, String sha256, Instant updated) {
}
