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
 * Ce qu'un run a le droit de toucher dans le stockage objet de la plateforme ([ADR 0101]) : une liste de
 * {@link Grant}, NOMMÉS par le job (une bibliothèque, le préfixe de staging d'un job hadoop…), jamais « tout le
 * bucket » par défaut. Normalisée (triée, sans doublon) : deux runs qui nomment la même chose ont la même
 * {@link #key()}, et partagent les mêmes identifiants temporaires tant qu'ils sont valides.
 *
 * @param endpoint l'endpoint S3 des buckets nommés (comparé à celui du STS : un bucket ailleurs n'est pas couvert)
 * @param grants   ce que le run lit (et écrit, s'il le faut)
 */
public record RunStorageScope(String endpoint, List<Grant> grants) {

    /** Nom de bucket S3 (minuscules, 3 à 63). */
    private static final Pattern BUCKET = Pattern.compile("[a-z0-9][a-z0-9.-]{1,61}[a-z0-9]");

    /**
     * Clé accordable : ASCII {@code [A-Za-z0-9._/-]} SEULEMENT (revue sécurité du 2026-11-01). Un caractère
     * multi-octet ferait mentir toute borne comptée en caractères (« € » = 3 octets UTF-8), et un joker
     * ({@code * ? $}) élargirait la politique au-delà de ce que le run nomme.
     */
    private static final Pattern KEY = Pattern.compile("[A-Za-z0-9._/-]+");

    /** Octets UTF-8 au plus d'une clé accordée (l'ARN entière reste sous {@link SessionPolicy#MAX_ARN_BYTES}). */
    public static final int MAX_KEY_BYTES = 400;

    /**
     * Un droit : {@code key} exacte ({@code prefix} faux) ou tout ce qui commence par {@code key} ({@code prefix}
     * vrai, la clé finit alors par {@code /} : jamais « tout le bucket »), en lecture, ou en lecture-écriture si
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

    /** Deux portées, une seule : un run hadoop qui a aussi des bibliothèques ne fait qu'UN appel STS. */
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

    /** La clé de cache : l'endpoint et les droits, normalisés. Jamais un secret. */
    public String key() {
        StringBuilder b = new StringBuilder(String.valueOf(this.endpoint));
        for (Grant g : this.grants) {
            b.append('|').append(g.sortKey());
        }
        return b.toString();
    }

    /** {@code http(s)://hôte[:port]} sans barre finale ni casse, pour comparer deux endpoints. */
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
