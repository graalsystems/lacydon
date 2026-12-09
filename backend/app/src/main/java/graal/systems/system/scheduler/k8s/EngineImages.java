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
 * Ce que les moteurs de magasins gérés partagent (ADR 0120, lots 6 à 8) : la règle d'image, la version lue sur
 * l'étiquette, et les mots de passe tirés par graal-api — ALPHANUMÉRIQUES, sûrs entre les guillemets d'un JSON, d'un
 * Cypher ou d'un en-tête Basic. Image (DP-1, 2026-11-12) : AUCUN défaut dans le code — vide, le moteur répond 501
 * {@code datastore.<engine>} ; l'exploitant la pose dans ses valeurs de déploiement ({@code api.datastoreImages} du
 * chart). Si l'exploitant nomme ses registres ({@value #IMAGE_REGISTRIES}, miroir de sa règle d'admission, la même
 * propriété que les bases gérées), une image hors de ces registres répond aussi 501.
 */
final class EngineImages {

    /** Les registres admis pour les images des bases gérées ET des magasins gérés (vide : aucune contrainte). */
    static final String IMAGE_REGISTRIES = "graal.datawarehouse.managed.image-registries";
    static final int PASSWORD_LENGTH = 32;

    private static final char[] ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789".toCharArray();
    private static final SecureRandom RANDOM = new SecureRandom();

    private EngineImages() {
    }

    /** Le motif du 501 d'une image : vide, mal formée ou hors des registres admis ; {@code null} si elle sert. */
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

    /** Les registres admis, lus de {@value #IMAGE_REGISTRIES} (virgules). */
    static List<String> registries(String value) {
        return graal.systems.system.ImageRegistryAllowlist.parse(value);
    }

    /** L'étiquette de {@code …/image:tag@sha256:…}, sans le suffixe {@code suffix} ; {@code unknown} sans étiquette. */
    static String tag(String image, String suffix) {
        String noDigest = image.contains("@") ? image.substring(0, image.indexOf('@')) : image;
        int slash = noDigest.lastIndexOf('/');
        int colon = noDigest.lastIndexOf(':');
        String tag = colon > slash ? noDigest.substring(colon + 1) : "unknown";
        return suffix != null && tag.endsWith(suffix) ? tag.substring(0, tag.length() - suffix.length()) : tag;
    }

    /** Un mot de passe de {@value #PASSWORD_LENGTH} caractères alphanumériques. */
    static String password() {
        char[] key = new char[PASSWORD_LENGTH];
        for (int i = 0; i < key.length; i++) {
            key[i] = ALPHABET[RANDOM.nextInt(ALPHABET.length)];
        }
        return new String(key);
    }

    /** Vrai si {@code value} est un mot de passe tel que graal les tire (alphanumérique) : sûr dans un script ou un JSON. */
    static boolean safe(String value) {
        return value != null && !value.isEmpty() && value.chars().allMatch(c -> c < 128 && Character.isLetterOrDigit(c));
    }
}
