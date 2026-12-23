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
 * The git repository of a job ({@code options.repository}, a {@link GitLibrary}): the shape common to the
 * types that
 * pull their code from a repository — {@code sas} (SAS project, ADR 0052) and {@code dlt} (ADR 0110).
 * Extracted from
 * {@link SasPrograms} on 2026-11-05 so that the two types have THE SAME rules:
 * <ul>
 *   <li>an {@code https://} URL with a host, without credentials in the URL (neither ssh,
 *       nor {@code git://}, nor {@code file://}): user and password go into {@code username} and {@code password};</li>
 *   <li>a revision (branch, tag or commit) with the characters of a ref name, without a leading {@code -};</li>
 *   <li>a relative subfolder, without {@code ..};</li>
 *   <li>a password of 4096 characters at most, SEALED when the job is written
 *       ({@code SasGitPasswords}, ADR 0015) and opened at launch
 *       for the run's Secret only ({@code GRAAL_GIT_PASSWORD}, ADR 0025).</li>
 * </ul>
 * Refusal: 400 {@code INVALID_DEFINITION} that names the field.
 */
public final class GitRepositories {

    private static final int MAX_TEXT = 512;
    /** A branch, a tag or a commit: the characters of a common git ref name, no leading -. */
    private static final Pattern REVISION = Pattern.compile("[A-Za-z0-9._/@+][A-Za-z0-9._/@+-]{0,254}");

    private GitRepositories() {
    }

    /** The job's repository, for the types that carry one ({@code sas}, {@code dlt}). */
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

    /** The job's git password, if there is one (clear on write, sealed once stored). */
    public static Optional<String> password(Options options) {
        return of(options).map(GitLibrary::getPassword).filter(p -> !p.isEmpty());
    }

    /** The sealing key of a job's git password (ADR 0015): bound to the job, as associated data. */
    public static String passwordKey(String jobId) {
        return "job:" + jobId + ":git-password";
    }

    /** The rules of a repository; {@code field} names the field in the message ({@code options.repository}). */
    public static void check(String field, GitLibrary repository) {
        String url = repository.getUrl();
        if (isBlank(url) || url.length() > MAX_TEXT || !url.startsWith("https://") || hasControlOrBlank(url)) {
            throw invalid(field + ".url: an https:// URL is expected (not ssh, git:// or file://), got "
                    + abbreviate(url));
        }
        URI uri;
        try {
            uri = URI.create(url);
        } catch (IllegalArgumentException e) {
            throw invalid(field + ".url: unreadable URL, got " + abbreviate(url));
        }
        if (uri.getHost() == null || uri.getRawUserInfo() != null) {
            throw invalid(field + ".url: an https:// URL with a host and no credentials (the user and the"
                    + " password go into " + field + ".username and " + field + ".password)");
        }
        if (uri.getRawQuery() != null || uri.getRawFragment() != null) {
            throw invalid(field + ".url: without a query (?…) or a fragment (#…)");
        }
        String revision = repository.getRevision();
        if (!isBlank(revision) && !REVISION.matcher(revision).matches()) {
            throw invalid(field + ".revision: a branch, a tag or a commit (letters, digits, . _ / @ + -,"
                    + " no leading -), got " + abbreviate(revision));
        }
        if (!isBlank(repository.getPath())) {
            relativePath(field + ".path", repository.getPath());
        }
        String username = repository.getUsername();
        if (!isBlank(username) && (username.length() > 255 || hasControlOrBlank(username) || username.startsWith("-"))) {
            throw invalid(field + ".username: a user name without whitespace, leading - or control character"
                    + " (at most 255)");
        }
        String password = repository.getPassword();
        if (password != null && (password.length() > 4096 || password.indexOf('\0') >= 0)) {
            throw invalid(field + ".password: at most 4096 characters, without a null character");
        }
    }

    /** A path IN the project: relative, no {@code ..} segment, no leading {@code -}, no control chars or {@code \}. */
    public static void relativePath(String field, String path) {
        if (path.length() > MAX_TEXT || path.startsWith("/") || path.startsWith("-") || path.indexOf('\\') >= 0
                || path.matches("(?s)^[A-Za-z]:.*") || hasControl(path)) {
            throw invalid(field + ": a path relative to the project (no leading / or -, no \\, no control character), got "
                    + abbreviate(path));
        }
        for (String segment : path.split("/")) {
            if (segment.equals("..")) {
                throw invalid(field + ": a path without a .. segment, got " + abbreviate(path));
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
            return "nothing";
        }
        String printable = s.codePoints().map(c -> Character.isISOControl(c) || c == 0x2028 || c == 0x2029 ? '?' : c)
                .collect(StringBuilder::new, StringBuilder::appendCodePoint, StringBuilder::append).toString();
        return printable.length() > 80 ? printable.substring(0, 77) + "..." : printable;
    }

    static RuntimeException invalid(String message) {
        return StandardErrorCodes.INVALID_DEFINITION.wrapAsException(message);
    }
}
