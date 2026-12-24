package graal.systems.system.scheduler.k8s;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

/**
 * The two URLs that {@link ImageCheckingRunEnricher} queries to verify an image: the registry
 * token, then the manifest. Extracted so that a test can point them at a local mock registry —
 * without that, the verification could only be tested by calling Docker Hub and Azure for real.
 */
interface RegistryEndpoints {

    String token(String registry, String repo, String image);

    String manifest(String registry, String repo, String image, String tag);

    /** The real registries, over HTTPS. Docker Hub issues its tokens from {@code auth.docker.io}. */
    RegistryEndpoints HTTPS = new RegistryEndpoints() {
        @Override
        public String token(String registry, String repo, String image) {
            if (registry.contains("docker.io")) {
                return "https://auth.docker.io/token?service=registry.docker.io&scope=repository:" + repo + "/" + image + ":pull";
            }
            return "https://" + registry + "/oauth2/token?service=" + registry + "&scope=repository:" + image + ":pull";
        }

        @Override
        public String manifest(String registry, String repo, String image, String tag) {
            // Without a namespace ("example.azurecr.io/app"), repo is empty: no empty segment, the URL
            // came out as /v2//app/… before extraction.
            String name = repo == null || repo.isEmpty() ? image : repo + "/" + image;
            return "https://" + registry + "/v2/" + name + "/manifests/" + tag;
        }
    };
}
