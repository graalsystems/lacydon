package graal.systems.system.scheduler.k8s;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Tenant;
import graal.systems.system.Dependency;
import graal.systems.system.JobRun;
import graal.systems.system.RuntimeBuilds;
import graal.systems.system.StandardErrorCodes;
import graal.systems.system.TenantImages;
import org.apache.commons.lang3.StringUtils;

import java.net.URI;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Le modèle d'un run de CONSTRUCTION d'image de runtime (ADR 0097), recalculé par l'ordonnanceur au lancement :
 * la spécification posée par le domaine dans le run ({@link RuntimeBuilds#RUN_METADATA}) n'est crue qu'après
 * vérification contre ce qui fait foi ici — la table des images (la base), les métadonnées du LOCATAIRE (le dépôt
 * de destination), la configuration de la plateforme (l'index des paquets). Sans Spring, pour les tests.
 *
 * <p>Le pod rendu ({@code runtime-build.yaml.ftl}) a deux conteneurs, et la séparation est la sécurité :</p>
 * <ol>
 *   <li>{@code install} (init, l'image de BASE elle-même, code du locataire) : {@code pip install --user
 *       --only-binary=:all:} dans {@code /layer}, PYTHONUSERBASE déplacé ; aucun Secret, aucun jeton ;</li>
 *   <li>{@code <clé>-driver} (l'outil de la plateforme, {@code image-builder}) : archive {@code /layer}, puis
 *       {@code crane append} sur la base et poussée ; lui SEUL monte l'identifiant de poussée (la clé
 *       {@value #AUTH_KEY} du Secret du run, en {@code config.json}), et publie le digest par
 *       {@code GRAAL_RUN_RESULTS}.</li>
 * </ol>
 */
final class RuntimeBuildRun {

    /** La clé du modèle FreeMarker. */
    static final String MODEL = "runtimeBuild";
    /** La clé du Secret du run qui porte le {@code config.json} de poussée (ADR 0025 : Secret possédé par le Job). */
    static final String AUTH_KEY = "GRAAL_REGISTRY_AUTH";

    /** La configuration de la plateforme ({@code graal.runtime.build.*}). */
    record Settings(String pipIndexUrl, List<String> bases, String platform, String layerSizeLimit, List<String> insecureRegistries) {

        static Settings of(String pipIndexUrl, String bases, String platform, String layerSizeLimit, String insecureRegistries) {
            return new Settings(StringUtils.trimToEmpty(pipIndexUrl), split(bases),
                    StringUtils.defaultIfBlank(platform, "linux/amd64").strip(),
                    StringUtils.defaultIfBlank(layerSizeLimit, "4Gi").strip(), split(insecureRegistries));
        }

        private static List<String> split(String value) {
            return value == null ? List.of() : Arrays.stream(value.split(",")).map(String::strip).filter(s -> !s.isEmpty()).toList();
        }
    }

    private RuntimeBuildRun() {
    }

    /**
     * Le modèle du gabarit, ou 400 {@code RUNTIME_BUILD_INVALID} / 501 nommé. Ne fait confiance à la spécification
     * du run que pour ce qu'elle ne peut pas falsifier : chaque champ est recoupé.
     */
    static Map<String, Object> model(Tenant tenant, JobRun run, Settings settings, RuntimeImageResolver resolver) {
        Map<String, Object> spec = RuntimeBuilds.specOf(run).orElseThrow(() ->
                StandardErrorCodes.RUNTIME_BUILD_INVALID.wrapAsException("run " + run.getId() + " carries no runtime_build specification"));
        if (settings.pipIndexUrl().isEmpty()) {
            throw new graal.systems.core.FeatureDisabledException(graal.systems.system.RuntimeOptions.BUILD_FEATURE);
        }
        String base = text(spec, "base");
        if (!settings.bases().contains(base)) {
            throw StandardErrorCodes.RUNTIME_BUILD_INVALID.wrapAsException("base " + base + " is not a platform base");
        }
        String baseImage = resolver.require(base);
        if (!baseImage.equals(text(spec, RuntimeBuilds.SPEC_BASE_IMAGE))) {
            // La table a changé entre le lancement et le rendu : on construit sur la base de la TABLE, et on le dit.
            org.slf4j.LoggerFactory.getLogger(RuntimeBuildRun.class)
                    .info("Construction {} : base {} relue dans la table ({}), la spécification portait {}", run.getId(), base, baseImage,
                            text(spec, RuntimeBuilds.SPEC_BASE_IMAGE));
        }
        String repository = RuntimeBuilds.repository(tenant).orElseThrow(() ->
                new graal.systems.core.FeatureDisabledException(graal.systems.system.RuntimeOptions.BUILD_FEATURE));
        String targetRepository = RuntimeBuilds.target(repository, text(spec, "runtime_id"));
        if (!targetRepository.equals(text(spec, RuntimeBuilds.SPEC_TARGET_REPOSITORY)) || !RuntimeBuilds.isRepository(targetRepository)) {
            throw StandardErrorCodes.RUNTIME_BUILD_INVALID.wrapAsException("the target repository of run " + run.getId()
                    + " is not the repository of the tenant (" + RuntimeBuilds.KEY_REPOSITORY + ")");
        }
        List<String> requirements = requirements(spec);
        String registry = TenantImages.registryOf(targetRepository);
        Map<String, Object> model = new LinkedHashMap<>();
        model.put("baseImage", baseImage);
        model.put("baseRegistry", TenantImages.registryOf(baseImage));
        model.put("target", RuntimeBuilds.tagged(targetRepository, run.getId()));
        model.put("targetRepository", targetRepository);
        model.put("registry", registry);
        model.put("requirements", String.join("\n", requirements) + "\n");
        model.put("requirementCount", requirements.size());
        model.put("pipIndexUrl", settings.pipIndexUrl());
        model.put("pipTrustedHost", settings.pipIndexUrl().startsWith("http://") ? hostOf(settings.pipIndexUrl()) : "");
        model.put("platform", settings.platform());
        model.put("layerSizeLimit", settings.layerSizeLimit());
        model.put("insecure", settings.insecureRegistries().contains(registry));
        model.put("tenantId", tenant.getId());
        model.put("runtimeId", text(spec, "runtime_id"));
        model.put("versionId", text(spec, "version_id"));
        return model;
    }

    /** Les lignes {@code nom==version} de la spécification, revalidées (aucune option pip ne passe). */
    @SuppressWarnings("unchecked")
    static List<String> requirements(Map<String, Object> spec) {
        Object raw = spec.get(RuntimeBuilds.SPEC_REQUIREMENTS);
        if (!(raw instanceof List<?> lines)) {
            throw StandardErrorCodes.RUNTIME_BUILD_INVALID.wrapAsException("no requirements in the runtime_build specification");
        }
        List<Dependency> dependencies = new ArrayList<>();
        for (Object line : lines) {
            String text = String.valueOf(line);
            int eq = text.indexOf("==");
            Dependency d = new Dependency();
            d.setReference(eq < 0 ? text : text.substring(0, eq));
            d.setVersion(eq < 0 ? "" : text.substring(eq + 2));
            dependencies.add(d);
        }
        return RuntimeBuilds.requirements(dependencies);
    }

    /** {@code hôte:port} du registre de destination, du registre de base et de l'index : l'egress du run, rien d'autre. */
    static Set<String> destinations(Map<String, Object> model) {
        Set<String> destinations = new LinkedHashSet<>();
        boolean insecure = Boolean.TRUE.equals(model.get("insecure"));
        destinations.add(hostPort(String.valueOf(model.get("registry")), insecure ? 80 : 443));
        destinations.add(hostPort(String.valueOf(model.get("baseRegistry")), 443));
        URI index = URI.create(String.valueOf(model.get("pipIndexUrl")));
        destinations.add(index.getHost() + ":" + (index.getPort() > 0 ? index.getPort() : "https".equalsIgnoreCase(index.getScheme()) ? 443 : 80));
        return destinations;
    }

    /** Les noms d'hôte (sans port) des destinations : la CiliumNetworkPolicy du run les ouvre en 443. */
    static List<String> fqdns(Set<String> destinations) {
        return destinations.stream().filter(d -> d.endsWith(":443")).map(d -> d.substring(0, d.lastIndexOf(':')))
                .filter(h -> !h.matches("[0-9.]+") && h.contains(".")).distinct().toList();
    }

    private static String hostPort(String registry, int defaultPort) {
        int colon = registry.lastIndexOf(':');
        return colon > 0 ? registry : registry + ":" + defaultPort;
    }

    private static String hostOf(String url) {
        return Optional.ofNullable(URI.create(url).getHost()).orElse("");
    }

    private static String text(Map<String, Object> spec, String key) {
        Object value = spec.get(key);
        if (!(value instanceof String s) || s.isBlank()) {
            throw StandardErrorCodes.RUNTIME_BUILD_INVALID.wrapAsException("the runtime_build specification has no " + key);
        }
        return s;
    }
}
