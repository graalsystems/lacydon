package graal.systems.system.scheduler.k8s;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import java.security.SecureRandom;
import java.util.List;

/**
 * What managed data store engines share (ADR 0120, lots 6 to 8): the image rule, the version read from
 * the tag, and the passwords drawn by graal-api — ALPHANUMERIC, safe between the quotes of a JSON, a
 * Cypher statement or a Basic header. Image (DP-1, 2026-11-12): NO default in the code — empty, the engine
 * answers 501 {@code datastore.<engine>}; the operator sets it in their deployment values ({@code
 * api.datastoreImages} of the chart). If the operator names their registries ({@value #IMAGE_REGISTRIES},
 * mirror of their admission rule, the same property as for managed databases), an image outside these
 * registries also answers 501.
 */
final class EngineImages {

    /** The registries allowed for the images of managed databases AND managed data stores (empty: no constraint). */
    static final String IMAGE_REGISTRIES = "graal.datawarehouse.managed.image-registries";
    static final int PASSWORD_LENGTH = 32;

    private static final char[] ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789".toCharArray();
    private static final SecureRandom RANDOM = new SecureRandom();

    private EngineImages() {
    }

    /** The reason for an image's 501: empty, malformed or outside the allowed registries; {@code null} if it is usable. */
    static String unavailable(String property, String image, List<String> registries) {
        if (image == null || image.isEmpty()) {
            return property + " is empty";
        }
        if (image.chars().anyMatch(c -> c <= ' ')) {
            return property + " is not an image reference";
        }
        if (!graal.systems.system.ImageRegistryAllowlist.underAnyOrUnconstrained(image, registries == null ? List.of() : registries)) {
            return property + " is not under " + IMAGE_REGISTRIES;
        }
        return null;
    }

    /** The allowed registries, read from {@value #IMAGE_REGISTRIES} (commas). */
    static List<String> registries(String value) {
        return graal.systems.system.ImageRegistryAllowlist.parse(value);
    }

    /** The tag of {@code …/image:tag@sha256:…}, without the suffix {@code suffix}; {@code unknown} without a tag. */
    static String tag(String image, String suffix) {
        String noDigest = image.contains("@") ? image.substring(0, image.indexOf('@')) : image;
        int slash = noDigest.lastIndexOf('/');
        int colon = noDigest.lastIndexOf(':');
        String tag = colon > slash ? noDigest.substring(colon + 1) : "unknown";
        return suffix != null && tag.endsWith(suffix) ? tag.substring(0, tag.length() - suffix.length()) : tag;
    }

    /** A password of {@value #PASSWORD_LENGTH} alphanumeric characters. */
    static String password() {
        char[] key = new char[PASSWORD_LENGTH];
        for (int i = 0; i < key.length; i++) {
            key[i] = ALPHABET[RANDOM.nextInt(ALPHABET.length)];
        }
        return new String(key);
    }

    /** True if {@code value} is a password as graal draws them (alphanumeric): safe in a script or a JSON. */
    static boolean safe(String value) {
        return value != null && !value.isEmpty() && value.chars().allMatch(c -> c < 128 && Character.isLetterOrDigit(c));
    }
}
