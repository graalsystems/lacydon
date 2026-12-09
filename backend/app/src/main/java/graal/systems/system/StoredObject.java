// SPDX-License-Identifier: Apache-2.0
package graal.systems.system;

import java.time.Instant;

/** Un objet d'un bucket, tel que le liste un capteur de préfixe (2026-10-10) : clé relative au bucket. */
public record StoredObject(String key, String etag, Long size, Instant lastModified) {
}
