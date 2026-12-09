package graal.systems.system;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import java.net.URI;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * Le dépôt git d'un job ({@code options.repository}, un {@link GitLibrary}) : la forme commune aux types qui tirent
 * leur code d'un dépôt — {@code sas} (projet SAS, ADR 0052) et {@code dlt} (ADR 0110). Sortie de
 * {@link SasPrograms} le 2026-11-05 pour que les deux types aient LES MÊMES règles :
 * <ul>
 *   <li>une URL {@code https://} avec un hôte, sans identifiant dans l'URL (ni ssh, ni {@code git://}, ni
 *       {@code file://}) : l'utilisateur et le mot de passe vont dans {@code username} et {@code password} ;</li>
 *   <li>une révision (branche, étiquette ou commit) aux caractères d'un nom de référence, sans {@code -} en tête ;</li>
 *   <li>un sous-dossier relatif, sans {@code ..} ;</li>
 *   <li>un mot de passe de 4096 caractères au plus, SCELLÉ à l'écriture du job ({@code SasGitPasswords}, ADR 0015) et
 *       ouvert au lancement pour le seul Secret du run ({@code GRAAL_GIT_PASSWORD}, ADR 0025).</li>
 * </ul>
 * Refus : 400 {@code INVALID_DEFINITION} qui nomme le champ.
 */
public final class GitRepositories {

    private static final int MAX_TEXT = 512;
    /** Une branche, une étiquette ou un commit : les caractères d'un nom de référence git courant, pas de - en tête. */
    private static final Pattern REVISION = Pattern.compile("[A-Za-z0-9._/@+][A-Za-z0-9._/@+-]{0,254}");

    private GitRepositories() {
    }

    /** Le dépôt du job, pour les types qui en portent un ({@code sas}, {@code dlt}). */
    public static Optional<GitLibrary> of(Options options) {
        if (options instanceof SASOptions sas) {
            return Optional.ofNullable(sas.getRepository());
        }
        if (options instanceof DltOptions dlt) {
            return Optional.ofNullable(dlt.getRepository());
        }
        if (options instanceof DbtOptions dbt) {
            return Optional.ofNullable(dbt.getRepository());
        }
        if (options instanceof DbmateOptions dbmate) {
            return Optional.ofNullable(dbmate.getRepository());
        }
        return Optional.empty();
    }

    /** Le mot de passe git du job, s'il y en a un (clair à l'écriture, scellé une fois rangé). */
    public static Optional<String> password(Options options) {
        return of(options).map(GitLibrary::getPassword).filter(p -> !p.isEmpty());
    }

    /** La clé de scellement du mot de passe git d'un job (ADR 0015) : liée au job, en données associées. */
    public static String passwordKey(String jobId) {
        return "job:" + jobId + ":git-password";
    }

    /** Les règles d'un dépôt ; {@code field} nomme le champ dans le message ({@code options.repository}). */
    public static void check(String field, GitLibrary repository) {
        String url = repository.getUrl();
        if (isBlank(url) || url.length() > MAX_TEXT || !url.startsWith("https://") || hasControlOrBlank(url)) {
            throw invalid(field + ".url : une URL https:// est attendue (ni ssh, ni git://, ni file://), reçu "
                    + abbreviate(url));
        }
        URI uri;
        try {
            uri = URI.create(url);
        } catch (IllegalArgumentException e) {
            throw invalid(field + ".url : URL illisible, reçu " + abbreviate(url));
        }
        if (uri.getHost() == null || uri.getRawUserInfo() != null) {
            throw invalid(field + ".url : une URL https:// avec un hôte et sans identifiant (l'utilisateur et le"
                    + " mot de passe vont dans " + field + ".username et " + field + ".password)");
        }
        if (uri.getRawQuery() != null || uri.getRawFragment() != null) {
            throw invalid(field + ".url : sans paramètre (?…) ni fragment (#…)");
        }
        String revision = repository.getRevision();
        if (!isBlank(revision) && !REVISION.matcher(revision).matches()) {
            throw invalid(field + ".revision : une branche, une étiquette ou un commit (lettres, chiffres, . _ / @ + -,"
                    + " pas de - en tête), reçu " + abbreviate(revision));
        }
        if (!isBlank(repository.getPath())) {
            relativePath(field + ".path", repository.getPath());
        }
        String username = repository.getUsername();
        if (!isBlank(username) && (username.length() > 255 || hasControlOrBlank(username) || username.startsWith("-"))) {
            throw invalid(field + ".username : un identifiant sans blanc, sans - en tête ni caractère de contrôle"
                    + " (255 au plus)");
        }
        String password = repository.getPassword();
        if (password != null && (password.length() > 4096 || password.indexOf('\0') >= 0)) {
            throw invalid(field + ".password : 4096 caractères au plus, sans caractère nul");
        }
    }

    /** Un chemin DANS le projet : relatif, sans segment {@code ..}, sans {@code -} en tête, sans contrôle ni {@code \}. */
    public static void relativePath(String field, String path) {
        if (path.length() > MAX_TEXT || path.startsWith("/") || path.startsWith("-") || path.indexOf('\\') >= 0
                || path.matches("(?s)^[A-Za-z]:.*") || hasControl(path)) {
            throw invalid(field + " : un chemin relatif au projet (ni / ni - en tête, ni \\, ni caractère de contrôle), reçu "
                    + abbreviate(path));
        }
        for (String segment : path.split("/")) {
            if (segment.equals("..")) {
                throw invalid(field + " : un chemin sans segment .., reçu " + abbreviate(path));
            }
        }
    }

    static boolean hasControl(String s) {
        return s.codePoints().anyMatch(c -> Character.isISOControl(c) || c == 0x2028 || c == 0x2029);
    }

    static boolean hasControlOrBlank(String s) {
        return hasControl(s) || s.codePoints().anyMatch(c -> Character.isWhitespace(c) || Character.isSpaceChar(c));
    }

    static boolean isBlank(String s) {
        return s == null || s.isBlank();
    }

    static String abbreviate(String s) {
        if (s == null) {
            return "rien";
        }
        String printable = s.codePoints().map(c -> Character.isISOControl(c) || c == 0x2028 || c == 0x2029 ? '?' : c)
                .collect(StringBuilder::new, StringBuilder::appendCodePoint, StringBuilder::append).toString();
        return printable.length() > 80 ? printable.substring(0, 77) + "..." : printable;
    }

    static RuntimeException invalid(String message) {
        return StandardErrorCodes.INVALID_DEFINITION.wrapAsException(message);
    }
}
