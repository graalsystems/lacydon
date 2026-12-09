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
 * Le logo televerse d'un locataire (marque blanche, 2026-11-17) : octets valides par
 * {@code LogoValidator}, servis du MEME ORIGINE par {@code GET /api/v1/brand/{tenant}/logo} (la CSP de la
 * console, {@code img-src 'self'}, refuse tout logo hebergé ailleurs).
 *
 * @param contentType {@code image/png} ou {@code image/svg+xml}
 * @param content     les octets, deja valides
 * @param sha256      l'empreinte hexadecimale du contenu (ETag, cle de cache {@code ?v=})
 */
public record StyleLogo(String contentType, byte[] content, String sha256, Instant updated) {
}
