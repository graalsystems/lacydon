package graal.systems.system;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import java.util.List;
import java.util.regex.Pattern;

/**
 * Les règles d'un job {@code dbmate} (ADR 0118), vérifiées à la création et à la mise à jour du job (400
 * {@code INVALID_DEFINITION}, champ nommé) :
 * <ul>
 *   <li>un dépôt ({@code options.repository}) aux règles de {@link GitRepositories} ; son {@code path} est sans objet
 *       (les dossiers se donnent par {@code migrations_dir}) ;</li>
 *   <li>{@code migrations_dir} et {@code python_path} : des chemins RELATIFS au dépôt, faits de
 *       {@code [A-Za-z0-9._/-]}, sans segment {@code ..} ni {@code -} en tête ;</li>
 *   <li>{@code command} : {@link #COMMANDS} — {@code drop}, {@code create}, {@code new}, {@code load}, {@code dump},
 *       {@code wait} sont refusés : un job ne supprime pas une base ;</li>
 *   <li>{@code after} : un {@code .py} relatif au dépôt, mêmes caractères ; refusé avec {@code status} et
 *       {@code rollback} (il ne suit que des migrations appliquées) ;</li>
 *   <li>une liaison {@code destination} OU un {@code DATABASE_URL} dans {@code env} : à défaut, le run ne saurait pas
 *       quelle base migrer. Le secret {@code DATABASE_URL} du job se vérifie au lancement (le script s'arrête, code 2).</li>
 * </ul>
 * Aucune de ces valeurs n'est interprétée par un shell : {@code dbmate.run.sh.ftl} les passe toutes par {@code shq}.
 */
public final class DbmatePrograms {

    /** Les commandes de dbmate qu'un job accepte. */
    public static final List<String> COMMANDS = List.of("up", "migrate", "status", "rollback");
    private static final Pattern PATH = Pattern.compile("[A-Za-z0-9._][A-Za-z0-9._/-]{0,254}");

    private DbmatePrograms() {
    }

    /** La commande effective : {@code up} si le job n'en pose pas. */
    public static String command(DbmateOptions options) {
        return GitRepositories.isBlank(options.getCommand()) ? "up" : options.getCommand().trim();
    }

    /** Le dossier des migrations effectif. */
    public static String migrationsDir(DbmateOptions options) {
        return GitRepositories.isBlank(options.getMigrationsDir()) ? DbmateOptions.DEFAULT_MIGRATIONS_DIR
                : options.getMigrationsDir().trim();
    }

    public static void check(DbmateOptions options) {
        check(options, false);
    }

    /** {@code hasSecrets} : le job porte au moins un secret (un secret DATABASE_URL peut viser la base ; ids seuls ici). */
    public static void check(DbmateOptions options, boolean hasSecrets) {
        GitLibrary repository = options.getRepository();
        if (repository == null) {
            throw GitRepositories.invalid("options.repository : le dépôt git des migrations est obligatoire (url https://…)");
        }
        GitRepositories.check("options.repository", repository);
        if (!GitRepositories.isBlank(repository.getPath())) {
            throw GitRepositories.invalid("options.repository.path : sans objet pour un job dbmate, le dossier des"
                    + " migrations dans le dépôt est options.migrations_dir");
        }
        checkPath("options.migrations_dir", options.getMigrationsDir());
        checkPath("options.python_path", options.getPythonPath());
        String command = command(options);
        if (!COMMANDS.contains(command)) {
            throw GitRepositories.invalid("options.command : " + COMMANDS + " (jamais drop ni create : un job ne supprime"
                    + " pas une base), reçu " + GitRepositories.abbreviate(options.getCommand()));
        }
        if (!GitRepositories.isBlank(options.getAfter())) {
            checkPath("options.after", options.getAfter());
            if (!options.getAfter().endsWith(".py")) {
                throw GitRepositories.invalid("options.after : un fichier .py du dépôt, reçu "
                        + GitRepositories.abbreviate(options.getAfter()));
            }
            if (command.equals("status") || command.equals("rollback")) {
                throw GitRepositories.invalid("options.after : sans objet avec la commande " + command
                        + " (le script ne suit que des migrations appliquées : up ou migrate)");
            }
        }
        String envUrl = options.getEnv() == null ? null : options.getEnv().get("DATABASE_URL");
        if (envUrl != null && envUserinfoHasPassword(envUrl)) {
            throw GitRepositories.invalid("options.env.DATABASE_URL : sans mot de passe (env est lisible en clair) ;"
                    + " une URL avec mot de passe va dans un secret nommé DATABASE_URL");
        }
        if (!hasTarget(options) && !hasSecrets) {
            throw GitRepositories.invalid("options.connection_bindings : une liaison de rôle destination (la base à migrer,"
                    + " sa variable <préfixe>_URL devient DATABASE_URL), un secret DATABASE_URL ou options.env.DATABASE_URL");
        }
    }

    /** Vrai si l'URL porte {@code user:pass@}. */
    static boolean envUserinfoHasPassword(String url) {
        int scheme = url.indexOf("://");
        if (scheme < 0) {
            return false;
        }
        String rest = url.substring(scheme + 3);
        int end = rest.length();
        for (char c : new char[] {'/', '?', '#'}) {
            int i = rest.indexOf(c);
            if (i >= 0 && i < end) {
                end = i;
            }
        }
        int at = rest.lastIndexOf('@', end - 1 < 0 ? 0 : end);
        if (at < 0 || at > end) {
            return false;
        }
        return rest.substring(0, at).contains(":");
    }

    /** Une liaison {@code destination}, ou {@code DATABASE_URL} posé dans {@code env}. */
    public static boolean hasTarget(DbmateOptions options) {
        return destination(options) != null
                || (options.getEnv() != null && options.getEnv().containsKey("DATABASE_URL"));
    }

    /** La liaison {@code destination} (la première) : la base à migrer ; {@code null} sans liaison. */
    public static ConnectionBinding destination(Options options) {
        if (options.getConnectionBindings() == null) {
            return null;
        }
        return options.getConnectionBindings().stream()
                .filter(b -> b != null && ConnectionBinding.DESTINATION.equals(b.getRole()))
                .findFirst().orElse(null);
    }

    public static void checkPath(String field, String path) {
        if (GitRepositories.isBlank(path)) {
            return;
        }
        GitRepositories.relativePath(field, path);
        if (!PATH.matcher(path).matches()) {
            throw GitRepositories.invalid(field + " : un chemin relatif au dépôt fait de lettres, chiffres, . _ / -"
                    + " (ni blanc ni :), reçu " + GitRepositories.abbreviate(path));
        }
    }
}
