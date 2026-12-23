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
 * What a download that may have received a byte range ({@link ByteRange}) returns: the whole object
 * (200), a part (206) or nothing, the range falling outside the object (416). A MISSING object remains an
 * empty {@code Mono}, as before.
 *
 * <p>The content of a part is the storage stream, already bounded by the storage ({@code GetObject} with
 * {@code Range}): nothing is read into memory, and nothing beyond the range leaves the storage.</p>
 */
public sealed interface BlobDownload {

    /**
     * The whole object. {@code rangesAccepted}: the storage can serve a range (header
     * {@code Accept-Ranges: bytes}); false for an adapter that ignores {@code Range} (Azure today).
     */
    record Whole(Blob blob, boolean rangesAccepted) implements BlobDownload {
    }

    /** A part of the object; {@code blob.getMetadata().getSize()} remains the size of the WHOLE object. */
    record Partial(Blob blob, ContentRange range) implements BlobDownload {
    }

    /** The range covers no byte of an object of {@code size} bytes. */
    record Unsatisfiable(long size) implements BlobDownload {
    }
}
