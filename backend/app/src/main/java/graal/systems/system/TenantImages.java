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
 * The images a TENANT can pull, beyond the public {@code graal-runtime} project of the platform
 * registry (lot L1, ADR 0083 §1, 2026-10-21).
 *
 * <p>Two tenant metadata keys, set by the platform administrator (the only one
 * who writes a tenant's metadata):</p>
 * <ul>
 *   <li>{@value #KEY_ALLOWED}: image prefixes, comma separated (same grammar as
 *       {@link ImageRegistryAllowlist}), e.g. {@code registry.example.com/acme/};</li>
 *   <li>{@value #KEY_REGISTRY_SECRET}: the id of a tenant secret (sealed, ADR 0015) whose
 *       data are {@code {"server","username","password"}}; the read-only Harbor robot
 *       of the customer's project.</li>
 * </ul>
 *
 * <p>Rule: an image from the public project always passes (the global allowlist remains). If the tenant
 * declares a list, every other image must carry one of its prefixes (400 {@code
 * IMAGE_NOT_ALLOWED_FOR_TENANT}).
 * The registry credential is only handed to an image that the tenant's list allows: an empty
 * list hands out nothing. Never a credential per job (rule 9).</p>
 *
 * <p>The public project ({@value #PUBLIC_PROPERTY}, {@code GRAAL_RUNTIME_PUBLIC_IMAGE_PREFIX}) has
 * <strong>no
 * default</strong> (DP-1, 2026-11-12): when empty, no image is "public" and the tenant's list, if it
 * declares one, applies to all of them. The chart derives it from {@code global.imageRegistry}
 * ({@code <registry>/graal-runtime/}).</p>
 */
public final class TenantImages {

    public static final String KEY_ALLOWED = "runtime-allowed-registries";
    public static final String KEY_REGISTRY_SECRET = "registry-secret-id";
    public static final String PUBLIC_PROPERTY = "graal.runtime.public-image-prefix";
    /** Empty: no public project as long as the installation does not name one. */
    public static final String PUBLIC_DEFAULT = "";

    private TenantImages() {
    }

    /** The prefixes the administrator declared for this tenant; empty if none. */
    public static List<String> prefixes(Tenant tenant) {
        Object value = metadata(tenant).get(KEY_ALLOWED);
        return value == null ? List.of() : ImageRegistryAllowlist.parse(value.toString());
    }

    /** The id of the tenant's registry secret, or {@code null}. */
    public static String registrySecretId(Tenant tenant) {
        Object value = metadata(tenant).get(KEY_REGISTRY_SECRET);
        return value == null || value.toString().isBlank() ? null : value.toString().trim();
    }

    private static Map<String, Object> metadata(Tenant tenant) {
        return tenant == null || tenant.getMetadata() == null ? Map.of() : tenant.getMetadata().any();
    }

    /** The images the job itself designates ({@code docker_image}, {@code options.image} and {@code init_steps} of a docker job). */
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

    /** True if the image is under the public project; never if no public project is configured. */
    public static boolean isPublic(String image, String publicPrefix) {
        return image != null && publicPrefix != null && !publicPrefix.isBlank()
                && image.startsWith(publicPrefix.endsWith("/") ? publicPrefix : publicPrefix + "/");
    }

    /** The registry (host[:port]) of a well-formed image reference. */
    public static String registryOf(String image) {
        int slash = image.indexOf('/');
        return slash < 0 ? image : image.substring(0, slash);
    }

    /**
     * 400 {@code IMAGE_NOT_ALLOWED_FOR_TENANT} if the tenant declares a list and an image of the job
     * (outside the public project) carries none of its prefixes. Without a list: nothing (the global allowlist
     * has already spoken).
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
     * The images of the run that ask for the tenant's registry credential: outside the public project AND
     * allowed by its list. {@code resolved} is the image of the main container as rendered.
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
