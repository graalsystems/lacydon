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
 * Les deux URL qu'{@link ImageCheckingRunEnricher} interroge pour vérifier une image : le jeton du
 * registre, puis le manifeste. Extraites pour qu'un test les dirige vers un registre simulé local —
 * sans quoi la vérification ne se testait qu'en appelant Docker Hub et Azure pour de vrai.
 */
interface RegistryEndpoints {

    String token(String registry, String repo, String image);

    String manifest(String registry, String repo, String image, String tag);

    /** Les registres réels, en HTTPS. Docker Hub délivre ses jetons depuis {@code auth.docker.io}. */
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
            // Sans namespace (« example.azurecr.io/app »), repo est vide : pas de segment vide, l'URL
            // sortait en /v2//app/… avant l'extraction.
            String name = repo == null || repo.isEmpty() ? image : repo + "/" + image;
            return "https://" + registry + "/v2/" + name + "/manifests/" + tag;
        }
    };
}
