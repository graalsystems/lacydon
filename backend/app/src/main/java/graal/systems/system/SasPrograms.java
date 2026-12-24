package graal.systems.system;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */


import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The program of a {@code sas} job (ADR 0052). Two forms:
 * <ul>
 *   <li>an INLINE program: its lines ({@code options.lines}) go as they are into the run's ConfigMap
 *       ({@code program.sas}), interpreted by graal-sas in the pod;</li>
 *   <li>a PROJECT: a zip archive ({@code options.archive}) or a git repository ({@code
 *   options.repository}), in which
 *       {@code options.program} designates the main program; the lines, optional, then run
 *       BEFORE it (autoexec: {@code %LET}, {@code OPTIONS}, {@code LIBNAME}). With no archive or repository,
 *       {@code program} is looked up in the run directory, where the job's libraries arrive.</li>
 * </ul>
 *
 * <p>Checked when the job is created and updated (400 {@code INVALID_DEFINITION}, field named): a program
 * (non-empty lines OR main program); at most {@value #MAX_BYTES} bytes of lines in UTF-8 — a ConfigMap
 * cannot exceed 1 MiB, script and metadata included; relative paths without {@code ..}; a repository over
 * {@code https://} with no credential in the URL; archive and repository mutually exclusive; {@code output}
 * of the form {@code s3://<bucket>[/<prefix>]}. The SAS syntax itself is the engine's, which returns an
 * explicit ERROR (code 2) or "construct not in the list" (code 3).</p>
 *
 * <p>None of these values is interpreted by a shell: the {@code sas.run.sh.ftl} template passes all of them
 * through {@code shq}. The rules here close what {@code shq} does not see: a path that leaves the project, a
 * graal-sas option disguised as a value (leading {@code -}), a bucket that is not one.</p>
 */
public final class SasPrograms {

    public static final int MAX_BYTES = 900 * 1024;
    private static final int MAX_TEXT = 512;

    /** An S3 bucket name (lowercase, 3 to 63 characters), then an optional prefix. */
    private static final Pattern OUTPUT = Pattern.compile("s3://([a-z0-9][a-z0-9.-]{1,61}[a-z0-9])(/[\\p{L}\\p{N}._\\-/=+@~]*)?");
    /** {@code LIBNAME <ref> S3 's3://<bucket>…' …;} — the bucket, then the options of the statement. */
    private static final Pattern LIBNAME_S3 = Pattern.compile(
            "(?is)(?:^|;)\\s*libname\\s+\\w+\\s+s3\\s+(['\"])s3://([^/'\"\\s]*)[^'\"]*\\1([^;]*)");
    private static final Pattern COMMENT = Pattern.compile("(?s)/\\*.*?\\*/");
    private static final Pattern KEY_OPTION = Pattern.compile("(?i)\\b(accesskey|secretkey|keyid|secret)\\s*=");

    private SasPrograms() {
    }

    public static void check(SASOptions options) {
        List<String> lines = options.getLines();
        String program = options.getProgram();
        if (!hasLines(options) && isBlank(program)) {
            throw invalid("options.lines, options.program: the SAS program is empty (lines, or the project's main program)");
        }
        if (lines != null) {
            long bytes = 0;
            for (String l : lines) {
                bytes += (l == null ? 0 : l.getBytes(StandardCharsets.UTF_8).length) + 1;
            }
            if (bytes > MAX_BYTES) {
                throw invalid("options.lines: the SAS program exceeds " + MAX_BYTES + " bytes (" + bytes + ")");
            }
        }
        if (!isBlank(program)) {
            checkRelativePath("options.program", program);
            if (!program.toLowerCase(Locale.ROOT).endsWith(".sas")) {
                throw invalid("options.program: the main program is a .sas file, got " + abbreviate(program));
            }
        }
        if (options.getArchive() != null && options.getRepository() != null) {
            throw invalid("options.archive, options.repository: a project comes from an archive OR from a git repository, not both");
        }
        if (options.getArchive() != null && isBlank(options.getArchive().getKey())) {
            throw invalid("options.archive.key: the library key (zip archive of the project) is empty");
        }
        if (options.getRepository() != null) {
            checkRepository(options.getRepository());
        }
        if (!isBlank(options.getOutput())) {
            outputBucket(options.getOutput());
        }
    }

    /** True if the job carries non-empty lines (inline program, or autoexec of a project). */
    public static boolean hasLines(SASOptions options) {
        return options.getLines() != null && options.getLines().stream().anyMatch(l -> l != null && !l.isBlank());
    }

    /** The bucket of {@code output} ({@code s3://<bucket>[/<prefix>]}); explicit 400 if it is not of that form. */
    public static String outputBucket(String output) {
        Matcher m = OUTPUT.matcher(output == null ? "" : output);
        if (output == null || output.length() > MAX_TEXT || !m.matches()) {
            throw invalid("options.output: s3://<bucket>/<prefix> expected (lowercase bucket, prefix without whitespace), got "
                    + abbreviate(output));
        }
        String prefix = m.group(2) == null ? "" : m.group(2);
        for (String segment : prefix.split("/")) {
            if (segment.equals("..") || segment.equals(".")) {
                throw invalid("options.output: a prefix without a . or .. segment, got " + abbreviate(output));
            }
        }
        return m.group(1);
    }

    /**
     * The buckets named by a {@code LIBNAME <ref> S3 's3://<bucket>/…'} WITHOUT keys ({@code ACCESSKEY=},
     * {@code SECRETKEY=}) in the job's lines: those read the pod's AWS credential chain, which graal
     * sets for the project's bucket. {@code /* … *}{@code /} comments are ignored. The text of a project
     * program (archive, repository) is not read here: it is {@code output} or the lines that name its bucket.
     */
    public static List<String> libnameS3Buckets(SASOptions options) {
        if (!hasLines(options)) {
            return List.of();
        }
        String text = COMMENT.matcher(String.join("\n", options.getLines().stream().map(l -> l == null ? "" : l).toList()))
                .replaceAll(" ");
        List<String> buckets = new ArrayList<>();
        Matcher m = LIBNAME_S3.matcher(text);
        while (m.find()) {
            if (!KEY_OPTION.matcher(m.group(3)).find()) {
                buckets.add(m.group(2));
            }
        }
        return buckets;
    }

    /** The sealing key of a job's git password (ADR 0015): {@link GitRepositories#passwordKey}. */
    public static String gitPasswordKey(String jobId) {
        return GitRepositories.passwordKey(jobId);
    }

    /** The job's git password, if there is one (clear on write, sealed once stored). */
    public static Optional<String> gitPassword(SASOptions options) {
        return GitRepositories.password(options);
    }

    /** The repository rules are common to the types that pull their code from git (sas, dlt): {@link GitRepositories}. */
    private static void checkRepository(GitLibrary repository) {
        GitRepositories.check("options.repository", repository);
    }

    /** A path INSIDE the project: {@link GitRepositories#relativePath}. */
    private static void checkRelativePath(String field, String path) {
        GitRepositories.relativePath(field, path);
    }

    private static boolean isBlank(String s) {
        return s == null || s.isBlank();
    }

    private static String abbreviate(String s) {
        if (s == null) {
            return "nothing";
        }
        String printable = s.codePoints().map(c -> Character.isISOControl(c) || c == 0x2028 || c == 0x2029 ? '?' : c)
                .collect(StringBuilder::new, StringBuilder::appendCodePoint, StringBuilder::append).toString();
        return printable.length() > 80 ? printable.substring(0, 77) + "..." : printable;
    }

    private static RuntimeException invalid(String message) {
        return StandardErrorCodes.INVALID_DEFINITION.wrapAsException(message);
    }
}
