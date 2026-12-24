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
 * The rules of a {@code dbmate} job (ADR 0118), checked at creation and update of the job (400
 * {@code INVALID_DEFINITION}, named field):
 * <ul>
 *   <li>a repository ({@code options.repository}) under the rules of {@link GitRepositories}; its {@code
 *   path} is moot
 *       (the folders are given by {@code migrations_dir});</li>
 *   <li>{@code migrations_dir} and {@code python_path}: paths RELATIVE to the repository, made of
 *       {@code [A-Za-z0-9._/-]}, without a {@code ..} segment or a leading {@code -};</li>
 *   <li>{@code command}: {@link #COMMANDS} — {@code drop}, {@code create}, {@code new}, {@code load}, {@code
 *   dump},
 *       {@code wait} are refused: a job does not delete a database;</li>
 *   <li>{@code after}: a {@code .py} relative to the repository, same characters; refused with {@code status}
 *   and
 *       {@code rollback} (it only follows applied migrations);</li>
 *   <li>a {@code destination} binding OR a {@code DATABASE_URL} in {@code env}: failing that, the run would
 *   not know
 *       which database to migrate. The job's {@code DATABASE_URL} secret is checked at launch (the script stops,
 *       code 2).</li>
 * </ul>
 * None of these values is interpreted by a shell: {@code dbmate.run.sh.ftl} passes them all through {@code shq}.
 */
public final class DbmatePrograms {

    /** The dbmate commands that a job accepts. */
    public static final List<String> COMMANDS = List.of("up", "migrate", "status", "rollback");
    private static final Pattern PATH = Pattern.compile("[A-Za-z0-9._][A-Za-z0-9._/-]{0,254}");

    private DbmatePrograms() {
    }

    /** The effective command: {@code up} if the job sets none. */
    public static String command(DbmateOptions options) {
        return GitRepositories.isBlank(options.getCommand()) ? "up" : options.getCommand().trim();
    }

    /** The effective migrations folder. */
    public static String migrationsDir(DbmateOptions options) {
        return GitRepositories.isBlank(options.getMigrationsDir()) ? DbmateOptions.DEFAULT_MIGRATIONS_DIR
                : options.getMigrationsDir().trim();
    }

    public static void check(DbmateOptions options) {
        check(options, false);
    }

    /** {@code hasSecrets}: the job has at least one secret (a DATABASE_URL secret may target it; only ids here). */
    public static void check(DbmateOptions options, boolean hasSecrets) {
        GitLibrary repository = options.getRepository();
        if (repository == null) {
            throw GitRepositories.invalid("options.repository: the git repository of the migrations is required (url https://…)");
        }
        GitRepositories.check("options.repository", repository);
        if (!GitRepositories.isBlank(repository.getPath())) {
            throw GitRepositories.invalid("options.repository.path: not applicable to a dbmate job, the folder of the"
                    + " migrations in the repository is options.migrations_dir");
        }
        checkPath("options.migrations_dir", options.getMigrationsDir());
        checkPath("options.python_path", options.getPythonPath());
        String command = command(options);
        if (!COMMANDS.contains(command)) {
            throw GitRepositories.invalid("options.command: " + COMMANDS + " (never drop or create: a job does not delete"
                    + " a database), got " + GitRepositories.abbreviate(options.getCommand()));
        }
        if (!GitRepositories.isBlank(options.getAfter())) {
            checkPath("options.after", options.getAfter());
            if (!options.getAfter().endsWith(".py")) {
                throw GitRepositories.invalid("options.after: a .py file of the repository, got "
                        + GitRepositories.abbreviate(options.getAfter()));
            }
            if (command.equals("status") || command.equals("rollback")) {
                throw GitRepositories.invalid("options.after: not applicable with the command " + command
                        + " (the script only follows applied migrations: up or migrate)");
            }
        }
        String envUrl = options.getEnv() == null ? null : options.getEnv().get("DATABASE_URL");
        if (envUrl != null && envUserinfoHasPassword(envUrl)) {
            throw GitRepositories.invalid("options.env.DATABASE_URL: without a password (env is readable in clear text);"
                    + " a URL with a password goes into a secret named DATABASE_URL");
        }
        if (!hasTarget(options) && !hasSecrets) {
            throw GitRepositories.invalid("options.connection_bindings: a binding with the destination role (the database to migrate,"
                    + " its <prefix>_URL variable becomes DATABASE_URL), a DATABASE_URL secret or options.env.DATABASE_URL");
        }
    }

    /** True if the URL carries {@code user:pass@}. */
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

    /** A {@code destination} binding, or {@code DATABASE_URL} set in {@code env}. */
    public static boolean hasTarget(DbmateOptions options) {
        return destination(options) != null
                || (options.getEnv() != null && options.getEnv().containsKey("DATABASE_URL"));
    }

    /** The {@code destination} binding (the first one): the database to migrate; {@code null} without a binding. */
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
            throw GitRepositories.invalid(field + ": a path relative to the repository made of letters, digits, . _ / -"
                    + " (no whitespace and no :), got " + GitRepositories.abbreviate(path));
        }
    }
}
