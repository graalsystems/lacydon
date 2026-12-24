package graal.systems.core.storage.sts;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.TreeSet;
import java.util.regex.Pattern;

/**
 * What a run is allowed to touch in the platform's object storage ([ADR 0101]): a list of
 * {@link Grant}s, NAMED by the job (a library, the staging prefix of a hadoop job…), never "the whole
 * bucket" by default. Normalized (sorted, without duplicates): two runs that name the same thing have the same
 * {@link #key()}, and share the same temporary credentials as long as they are valid.
 *
 * @param endpoint the S3 endpoint of the named buckets (compared to that of the STS: a bucket elsewhere is not
 * covered)
 * @param grants   what the run reads (and writes, if needed)
 */
public record RunStorageScope(String endpoint, List<Grant> grants) {

    /** S3 bucket name (lower case, 3 to 63). */
    private static final Pattern BUCKET = Pattern.compile("[a-z0-9][a-z0-9.-]{1,61}[a-z0-9]");

    /**
     * Grantable key: ASCII {@code [A-Za-z0-9._/-]} ONLY (security review of 2026-11-01). A multi-byte
     * character would make any bound counted in characters lie ("€" = 3 UTF-8 bytes), and a wildcard
     * ({@code * ? $}) would widen the policy beyond what the run names.
     */
    private static final Pattern KEY = Pattern.compile("[A-Za-z0-9._/-]+");

    /** Maximum UTF-8 bytes of a granted key (the whole ARN stays under {@link SessionPolicy#MAX_ARN_BYTES}). */
    public static final int MAX_KEY_BYTES = 400;

    /**
     * A permission: exact {@code key} ({@code prefix} false) or everything that starts with {@code key} ({@code
     * prefix}
     * true, the key then ends with {@code /}: never "the whole bucket"), read-only, or read-write if
     * {@code write}.
     */
    public record Grant(String bucket, String key, boolean prefix, boolean write) {

        public Grant {
            if (bucket == null || !BUCKET.matcher(bucket).matches()) {
                throw new IllegalArgumentException("not a S3 bucket name");
            }
            if (key == null || key.isEmpty()) {
                throw new IllegalArgumentException("a grant needs a non-empty key or prefix (never the whole bucket)");
            }
            if (!KEY.matcher(key).matches()) {
                throw new IllegalArgumentException("a granted key must be ASCII [A-Za-z0-9._/-]");
            }
            if (key.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > MAX_KEY_BYTES) {
                throw new IllegalArgumentException("a granted key is longer than " + MAX_KEY_BYTES + " bytes");
            }
            for (String segment : key.split("/", -1)) {
                if (segment.equals(".") || segment.equals("..")) {
                    throw new IllegalArgumentException("a granted key cannot hold a . or .. segment");
                }
            }
            if (key.startsWith("/") || key.contains("//")) {
                throw new IllegalArgumentException("a granted key cannot hold an empty segment");
            }
            if (prefix && !key.endsWith("/")) {
                throw new IllegalArgumentException("a granted prefix must end with /");
            }
        }

        public static Grant readObject(String bucket, String key) {
            return new Grant(bucket, key, false, false);
        }

        public static Grant readPrefix(String bucket, String prefix) {
            return new Grant(bucket, prefix, true, false);
        }

        public static Grant writePrefix(String bucket, String prefix) {
            return new Grant(bucket, prefix, true, true);
        }

        String sortKey() {
            return this.bucket + "\u0000" + this.key + "\u0000" + this.prefix + "\u0000" + this.write;
        }
    }

    public RunStorageScope {
        Objects.requireNonNull(grants, "grants");
        TreeSet<Grant> sorted = new TreeSet<>(Comparator.comparing(Grant::sortKey));
        sorted.addAll(grants);
        grants = List.copyOf(sorted);
        endpoint = normalizeEndpoint(endpoint);
    }

    public static RunStorageScope of(String endpoint, Collection<Grant> grants) {
        return new RunStorageScope(endpoint, new ArrayList<>(grants));
    }

    public boolean isEmpty() {
        return this.grants.isEmpty();
    }

    /** Two scopes, only one: a hadoop run that also has libraries makes only ONE STS call. */
    public RunStorageScope plus(RunStorageScope other) {
        if (other == null || other.isEmpty()) {
            return this;
        }
        if (isEmpty()) {
            return other;
        }
        if (!Objects.equals(this.endpoint, other.endpoint)) {
            throw new RunStorageCredentialsException(RunStorageCredentialsException.Reason.NOT_ON_PLATFORM_STORE,
                    "the run names buckets on two different object stores");
        }
        List<Grant> all = new ArrayList<>(this.grants);
        all.addAll(other.grants);
        return new RunStorageScope(this.endpoint, all);
    }

    /** The cache key: the endpoint and the permissions, normalized. Never a secret. */
    public String key() {
        StringBuilder b = new StringBuilder(String.valueOf(this.endpoint));
        for (Grant g : this.grants) {
            b.append('|').append(g.sortKey());
        }
        return b.toString();
    }

    /** {@code http(s)://host[:port]} without trailing slash or case, to compare two endpoints. */
    public static String normalizeEndpoint(String endpoint) {
        if (endpoint == null || endpoint.isBlank()) {
            return null;
        }
        String e = endpoint.trim();
        while (e.endsWith("/")) {
            e = e.substring(0, e.length() - 1);
        }
        return e.toLowerCase(java.util.Locale.ROOT);
    }
}
