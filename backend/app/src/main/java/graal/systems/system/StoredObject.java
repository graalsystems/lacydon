// SPDX-License-Identifier: Apache-2.0
package graal.systems.system;

import java.time.Instant;

/** An object of a bucket, as a prefix sensor lists it (2026-10-10): key relative to the bucket. */
public record StoredObject(String key, String etag, Long size, Instant lastModified) {
}
