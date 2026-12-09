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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * La construction d'une image de runtime PAR LE LOCATAIRE (ADR 0097, 2026-10-27 ; dette 53 rouverte) : ce que
 * le domaine et l'ordonnanceur partagent, sans Spring.
 *
 * <h2>La méthode</h2>
 * <p>Pas de Dockerfile. Une image de BASE de la plateforme (un nom logique de la table des runtimes, p. ex.
 * {@code python}) plus UNE couche de dépendances : un init-container non-root, dans l'image de base elle-même,
 * installe les paquets pip déclarés par la version ({@code nom==version}, roues seulement) dans le site
 * utilisateur de l'image ; le conteneur de la plateforme en fait une archive tar et l'ajoute à la base par
 * {@code crane append} (go-containerregistry), sans démon, sans root, sans privilège — PSA {@code restricted}.
 * L'image est poussée vers le dépôt du locataire ({@value #KEY_REPOSITORY}) et épinglée par digest dans la
 * version.</p>
 *
 * <h2>Ce que le locataire ne choisit pas</h2>
 * <ul>
 *   <li>la base : une clé de {@code graal.runtime.build.bases}, jamais une référence d'image ;</li>
 *   <li>le dépôt de destination et son identifiant : métadonnées du locataire que seul l'administrateur de la
 *       plateforme écrit ({@value #KEY_REPOSITORY}, {@value #KEY_SECRET}) ;</li>
 *   <li>l'index des paquets : celui de la plateforme ({@code graal.runtime.build.pip-index-url}, par exemple
 *       un cache Artifact Keeper) ;</li>
 *   <li>la commande : pas de script, pas d'{@code apt}, pas de construction depuis les sources
 *       ({@code --only-binary=:all:} : aucun {@code setup.py} n'est exécuté).</li>
 * </ul>
 */
public final class RuntimeBuilds {

    /** Le dépôt où la plateforme pousse les images construites du locataire, p. ex. {@code registry.example.com/graal-builds/acme}. */
    public static final String KEY_REPOSITORY = "runtime-build-repository";
    /** L'id du secret du locataire (scellé, ADR 0015) qui porte {@code {"server","username","password"}} du robot de poussée. */
    public static final String KEY_SECRET = "runtime-build-secret-id";

    /** Les métadonnées du run de construction : la spécification calculée par le domaine, lue par l'ordonnanceur. */
    public static final String RUN_METADATA = "runtime_build";
    /** Les résultats publiés par le conteneur de poussée (ligne {@code GRAAL_RUN_RESULTS}). */
    public static final String RESULT_IMAGE = "image";
    public static final String RESULT_DIGEST = "digest";
    public static final String RESULT_BASE_DIGEST = "base_digest";

    /** Le gestionnaire de paquets de la v1 ; conda et R : ADR 0097, « ce qui reste ». */
    public static final String MANAGER_PIP = "pip";

    public static final int MAX_DEPENDENCIES = 200;

    /** Nom de distribution PEP 508 (avec extras facultatifs), sans opérateur ni URL ni option. */
    private static final Pattern NAME = Pattern.compile("[A-Za-z0-9](?:[A-Za-z0-9._-]{0,98}[A-Za-z0-9])?(?:\\[[A-Za-z0-9._,-]{1,100}\\])?");
    /** Version EXACTE PEP 440 (caractères permis seulement) : l'épinglage est obligatoire, pas d'intervalle. */
    private static final Pattern VERSION = Pattern.compile("[0-9][0-9A-Za-z.+!_-]{0,62}");
    /** Préfixe de dépôt : {@code hôte[:port]/chemin}, minuscules (grammaire des références OCI). */
    private static final Pattern REPOSITORY = Pattern.compile("[a-z0-9]([a-z0-9.-]*[a-z0-9])?(:[0-9]{1,5})?(/[a-z0-9]+([._-][a-z0-9]+)*)+");

    private RuntimeBuilds() {
    }

    /**
     * Marque, dans le contexte Reactor, un lancement fait PAR {@code RuntimeManager} : seul ce chemin crée le
     * job de construction et lance ses runs. Un {@code POST /jobs} de type {@code runtime}, ou un
     * {@code POST /jobs/{id}/runs} sur le job de construction, n'a pas ce marqueur (aucun client HTTP ne
     * peut le poser) et reçoit 400 {@code JOB_INVALID}.
     */
    public record InternalLaunch() {
    }

    public static final String NOT_A_PUBLIC_JOB = "a runtime build job is created by POST /runtimes and run by PATCH /runtimes/{runtime_id}/builds";

    /** Le dépôt de destination déclaré pour ce locataire, sans barre finale ; vide s'il n'en a pas. */
    public static Optional<String> repository(Tenant tenant) {
        Object value = metadata(tenant).get(KEY_REPOSITORY);
        if (value == null || value.toString().isBlank()) {
            return Optional.empty();
        }
        String repository = value.toString().strip();
        while (repository.endsWith("/")) {
            repository = repository.substring(0, repository.length() - 1);
        }
        return Optional.of(repository);
    }

    /** L'id du secret de poussée du locataire, vide s'il n'en a pas. */
    public static Optional<String> secretId(Tenant tenant) {
        Object value = metadata(tenant).get(KEY_SECRET);
        return value == null || value.toString().isBlank() ? Optional.empty() : Optional.of(value.toString().strip());
    }

    private static Map<String, Object> metadata(Tenant tenant) {
        return tenant == null || tenant.getMetadata() == null ? Map.of() : tenant.getMetadata().any();
    }

    /** Vrai si le dépôt est une référence OCI bien formée (préfixe, sans tag ni digest). */
    public static boolean isRepository(String repository) {
        return repository != null && repository.length() <= 200 && REPOSITORY.matcher(repository).matches();
    }

    /**
     * Les dépendances d'une version, validées : 1 à {@value #MAX_DEPENDENCIES} paquets, noms PEP 508 sans
     * opérateur, versions EXACTES, pas de doublon. 400 {@code RUNTIME_BUILD_INVALID} nommé sinon.
     */
    public static List<Dependency> validate(List<Dependency> dependencies) {
        if (dependencies == null || dependencies.isEmpty()) {
            throw StandardErrorCodes.RUNTIME_BUILD_INVALID.wrapAsException("a version declares at least one dependency (pip package name and exact version)");
        }
        if (dependencies.size() > MAX_DEPENDENCIES) {
            throw StandardErrorCodes.RUNTIME_BUILD_INVALID.wrapAsException("a version declares at most " + MAX_DEPENDENCIES + " dependencies");
        }
        Set<String> seen = new java.util.HashSet<>();
        List<Dependency> valid = new ArrayList<>();
        for (Dependency dependency : dependencies) {
            String name = dependency == null || dependency.getReference() == null ? "" : dependency.getReference().strip();
            String version = dependency == null || dependency.getVersion() == null ? "" : dependency.getVersion().strip();
            if (!NAME.matcher(name).matches()) {
                throw StandardErrorCodes.RUNTIME_BUILD_INVALID.wrapAsException("dependency reference \"" + abbreviate(name)
                        + "\" is not a pip package name (letters, digits, . _ -, optional [extras]; no operator, URL or option)");
            }
            if (!VERSION.matcher(version).matches()) {
                throw StandardErrorCodes.RUNTIME_BUILD_INVALID.wrapAsException("dependency " + name + " needs an EXACT version (e.g. 2.2.3), not \""
                        + abbreviate(version) + "\"");
            }
            String key = name.replaceAll("\\[.*", "").toLowerCase(Locale.ROOT).replaceAll("[-_.]+", "-");
            if (!seen.add(key)) {
                throw StandardErrorCodes.RUNTIME_BUILD_INVALID.wrapAsException("dependency " + name + " is declared twice");
            }
            Dependency clean = new Dependency();
            clean.setId(dependency.getId());
            clean.setReference(name);
            clean.setVersion(version);
            valid.add(clean);
        }
        return valid;
    }

    private static String abbreviate(String value) {
        return value.length() > 40 ? value.substring(0, 40) + "…" : value;
    }

    /** Les lignes du fichier d'exigences : {@code nom==version}, une par paquet, dans l'ordre déclaré. */
    public static List<String> requirements(List<Dependency> dependencies) {
        return validate(dependencies).stream().map(d -> d.getReference() + "==" + d.getVersion()).toList();
    }

    /**
     * {@code <dépôt du locataire>/runtime-<id du runtime>} : le nom ne vient JAMAIS de l'appelant. Le tag est l'id
     * du run de construction, posé par l'ordonnanceur ({@link #tagged}).
     */
    public static String target(String repository, String runtimeId) {
        return repository + "/runtime-" + runtimeId.toLowerCase(Locale.ROOT);
    }

    /** {@code <dépôt cible>:<id du run>}. */
    public static String tagged(String targetRepository, String runId) {
        return targetRepository + ":" + runId;
    }

    public static final String SPEC_TARGET_REPOSITORY = "target_repository";
    public static final String SPEC_BASE_IMAGE = "base_image";
    public static final String SPEC_REQUIREMENTS = "requirements";

    /** La spécification d'une construction, telle que le domaine la pose dans les métadonnées du run. */
    public static Map<String, Object> spec(String runtimeId, String versionId, String base, String baseImage, String targetRepository, List<String> requirements) {
        Map<String, Object> spec = new LinkedHashMap<>();
        spec.put("runtime_id", runtimeId);
        spec.put("version_id", versionId);
        spec.put("manager", MANAGER_PIP);
        spec.put("base", base);
        spec.put(SPEC_BASE_IMAGE, baseImage);
        spec.put(SPEC_TARGET_REPOSITORY, targetRepository);
        spec.put(SPEC_REQUIREMENTS, List.copyOf(requirements));
        return spec;
    }

    /** La spécification d'un run de construction, ou vide si le run n'en porte pas. */
    @SuppressWarnings("unchecked")
    public static Optional<Map<String, Object>> specOf(JobRun run) {
        if (run == null || run.getMetadata() == null) {
            return Optional.empty();
        }
        Object spec = run.getMetadata().any().get(RUN_METADATA);
        return spec instanceof Map<?, ?> map ? Optional.of((Map<String, Object>) map) : Optional.empty();
    }

    /**
     * L'image qu'un run de construction a publiée : le dépôt cible de la spécification, épinglé par le digest
     * sha256 publié. Vide si l'un manque ou si le digest est mal formé (rien d'incohérent n'est recopié).
     */
    public static Optional<String> builtImage(Map<String, Object> spec, Map<String, Object> results) {
        if (spec == null || results == null) {
            return Optional.empty();
        }
        Object repository = spec.get(SPEC_TARGET_REPOSITORY);
        Object digest = results.get(RESULT_DIGEST);
        if (!(repository instanceof String r) || !isRepository(r) || !(digest instanceof String d) || !d.matches("sha256:[0-9a-f]{64}")) {
            return Optional.empty();
        }
        return Optional.of(r + "@" + d);
    }
}
