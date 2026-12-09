package graal.systems.system;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Tenant;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Les images qu'un LOCATAIRE peut tirer, au-delà du projet public {@code graal-runtime} du registre de
 * la plateforme (lot L1, ADR 0083 §1, 2026-10-21).
 *
 * <p>Deux clés de métadonnées du locataire, posées par l'administrateur de la plateforme (c'est le
 * seul à écrire les métadonnées d'un locataire) :</p>
 * <ul>
 *   <li>{@value #KEY_ALLOWED} : préfixes d'image, séparés par des virgules (même grammaire que
 *       {@link ImageRegistryAllowlist}), p. ex. {@code registry.example.com/acme/} ;</li>
 *   <li>{@value #KEY_REGISTRY_SECRET} : l'id d'un secret du locataire (scellé, ADR 0015) dont les
 *       données sont {@code {"server","username","password"}} ; le robot Harbor en lecture seule
 *       du projet du client.</li>
 * </ul>
 *
 * <p>Règle : une image du projet public passe toujours (l'allowlist globale reste). Si le locataire
 * déclare une liste, toute autre image doit en porter un préfixe (400 {@code IMAGE_NOT_ALLOWED_FOR_TENANT}).
 * L'identifiant de registre n'est remis qu'à une image que la liste du locataire autorise : une liste
 * vide ne remet rien. Jamais un identifiant par job (règle 9).</p>
 *
 * <p>Le projet public ({@value #PUBLIC_PROPERTY}, {@code GRAAL_RUNTIME_PUBLIC_IMAGE_PREFIX}) n'a <strong>aucun
 * défaut</strong> (DP-1, 2026-11-12) : vide, aucune image n'est « publique » et la liste du locataire, s'il en
 * déclare une, s'applique à toutes. Le chart le dérive de {@code global.imageRegistry}
 * ({@code <registre>/graal-runtime/}).</p>
 */
public final class TenantImages {

    public static final String KEY_ALLOWED = "runtime-allowed-registries";
    public static final String KEY_REGISTRY_SECRET = "registry-secret-id";
    public static final String PUBLIC_PROPERTY = "graal.runtime.public-image-prefix";
    /** Vide : aucun projet public tant que l'installation n'en nomme pas un. */
    public static final String PUBLIC_DEFAULT = "";

    private TenantImages() {
    }

    /** Les préfixes que l'administrateur a déclarés pour ce locataire ; vide si aucun. */
    public static List<String> prefixes(Tenant tenant) {
        Object value = metadata(tenant).get(KEY_ALLOWED);
        return value == null ? List.of() : ImageRegistryAllowlist.parse(value.toString());
    }

    /** L'id du secret de registre du locataire, ou {@code null}. */
    public static String registrySecretId(Tenant tenant) {
        Object value = metadata(tenant).get(KEY_REGISTRY_SECRET);
        return value == null || value.toString().isBlank() ? null : value.toString().trim();
    }

    private static Map<String, Object> metadata(Tenant tenant) {
        return tenant == null || tenant.getMetadata() == null ? Map.of() : tenant.getMetadata().any();
    }

    /** Les images que le job désigne lui-même ({@code docker_image}, {@code options.image} et {@code init_steps} d'un job docker). */
    public static List<String> imagesOf(Job job) {
        List<String> images = new ArrayList<>();
        if (job != null && job.getOptions() != null) {
            add(images, job.getOptions().getDockerImage());
            if (job.getOptions() instanceof DockerOptions docker) {
                add(images, docker.getImage());
                DockerInitStep.images(docker.getInitSteps()).forEach(image -> add(images, image));
            }
        }
        return images;
    }

    private static void add(List<String> images, String image) {
        if (image != null && !image.isEmpty()) {
            images.add(image);
        }
    }

    /** Vrai si l'image est sous le projet public ; jamais si aucun projet public n'est configuré. */
    public static boolean isPublic(String image, String publicPrefix) {
        return image != null && publicPrefix != null && !publicPrefix.isBlank()
                && image.startsWith(publicPrefix.endsWith("/") ? publicPrefix : publicPrefix + "/");
    }

    /** Le registre (hôte[:port]) d'une référence d'image bien formée. */
    public static String registryOf(String image) {
        int slash = image.indexOf('/');
        return slash < 0 ? image : image.substring(0, slash);
    }

    /**
     * 400 {@code IMAGE_NOT_ALLOWED_FOR_TENANT} si le locataire déclare une liste et qu'une image du job
     * (hors projet public) n'en porte aucun préfixe. Sans liste : rien (l'allowlist globale a déjà parlé).
     */
    public static void check(Job job, Tenant tenant, String publicPrefix) {
        List<String> prefixes = prefixes(tenant);
        if (prefixes.isEmpty()) {
            return;
        }
        for (String image : imagesOf(job)) {
            if (!isPublic(image, publicPrefix) && !ImageRegistryAllowlist.isAllowed(image, prefixes)) {
                throw StandardErrorCodes.IMAGE_NOT_ALLOWED_FOR_TENANT.wrapAsException(image, String.join(", ", prefixes));
            }
        }
    }

    /**
     * Les images du run qui demandent l'identifiant de registre du locataire : hors projet public ET
     * autorisées par sa liste. {@code resolved} est l'image du conteneur principal telle que rendue.
     */
    public static List<String> needingCredentials(Job job, String resolved, Tenant tenant, String publicPrefix) {
        List<String> prefixes = prefixes(tenant);
        List<String> images = new ArrayList<>(imagesOf(job));
        if (resolved != null && !images.contains(resolved)) {
            images.add(resolved);
        }
        return images.stream()
                .filter(i -> !isPublic(i, publicPrefix) && ImageRegistryAllowlist.isAllowed(i, prefixes))
                .toList();
    }
}
