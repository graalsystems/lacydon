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
 * Le programme d'un job {@code sas} (ADR 0052). Deux formes :
 * <ul>
 *   <li>un programme EN LIGNE : ses lignes ({@code options.lines}) partent telles quelles dans la ConfigMap du run
 *       ({@code program.sas}), interprétées par graal-sas dans le pod ;</li>
 *   <li>un PROJET : une archive zip ({@code options.archive}) ou un dépôt git ({@code options.repository}), dont
 *       {@code options.program} désigne le programme principal ; les lignes, facultatives, s'exécutent alors
 *       AVANT lui (autoexec : {@code %LET}, {@code OPTIONS}, {@code LIBNAME}). Sans archive ni dépôt,
 *       {@code program} se cherche dans le répertoire du run, où arrivent les bibliothèques du job.</li>
 * </ul>
 *
 * <p>Vérifié à la création et à la mise à jour du job (400 {@code INVALID_DEFINITION}, champ nommé) : un programme
 * (lignes non vides OU programme principal) ; au plus {@value #MAX_BYTES} octets de lignes en UTF-8 — une ConfigMap
 * ne dépasse pas 1 Mio, script et métadonnées compris ; des chemins relatifs sans {@code ..} ; un dépôt en
 * {@code https://} sans identifiant dans l'URL ; archive et dépôt exclusifs ; {@code output} de la forme
 * {@code s3://<bucket>[/<préfixe>]}. La syntaxe SAS, elle, est celle du moteur, qui rend une ERROR nommée (code 2)
 * ou « construction hors liste » (code 3).</p>
 *
 * <p>Aucune de ces valeurs n'est interprétée par un shell : le gabarit {@code sas.run.sh.ftl} les passe toutes
 * par {@code shq}. Les règles d'ici ferment ce que {@code shq} ne voit pas : un chemin qui sort du projet, une
 * option de graal-sas déguisée en valeur ({@code -} en tête), un bucket qui n'en est pas un.</p>
 */
public final class SasPrograms {

    public static final int MAX_BYTES = 900 * 1024;
    private static final int MAX_TEXT = 512;

    /** Un nom de bucket S3 (minuscules, 3 à 63 caractères), puis un préfixe facultatif. */
    private static final Pattern OUTPUT = Pattern.compile("s3://([a-z0-9][a-z0-9.-]{1,61}[a-z0-9])(/[\\p{L}\\p{N}._\\-/=+@~]*)?");
    /** {@code LIBNAME <ref> S3 's3://<bucket>…' …;} — le bucket, puis les options de l'instruction. */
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
            throw invalid("options.lines, options.program : le programme SAS est vide (des lignes, ou le programme principal du projet)");
        }
        if (lines != null) {
            long bytes = 0;
            for (String l : lines) {
                bytes += (l == null ? 0 : l.getBytes(StandardCharsets.UTF_8).length) + 1;
            }
            if (bytes > MAX_BYTES) {
                throw invalid("options.lines : le programme SAS dépasse " + MAX_BYTES + " octets (" + bytes + ")");
            }
        }
        if (!isBlank(program)) {
            checkRelativePath("options.program", program);
            if (!program.toLowerCase(Locale.ROOT).endsWith(".sas")) {
                throw invalid("options.program : le programme principal est un fichier .sas, reçu " + abbreviate(program));
            }
        }
        if (options.getArchive() != null && options.getRepository() != null) {
            throw invalid("options.archive, options.repository : un projet vient d'une archive OU d'un dépôt git, pas des deux");
        }
        if (options.getArchive() != null && isBlank(options.getArchive().getKey())) {
            throw invalid("options.archive.key : la clé de la bibliothèque (archive zip du projet) est vide");
        }
        if (options.getRepository() != null) {
            checkRepository(options.getRepository());
        }
        if (!isBlank(options.getOutput())) {
            outputBucket(options.getOutput());
        }
    }

    /** Vrai si le job porte des lignes non vides (programme en ligne, ou autoexec d'un projet). */
    public static boolean hasLines(SASOptions options) {
        return options.getLines() != null && options.getLines().stream().anyMatch(l -> l != null && !l.isBlank());
    }

    /** Le bucket de {@code output} ({@code s3://<bucket>[/<préfixe>]}) ; 400 nommé si la forme n'y est pas. */
    public static String outputBucket(String output) {
        Matcher m = OUTPUT.matcher(output == null ? "" : output);
        if (output == null || output.length() > MAX_TEXT || !m.matches()) {
            throw invalid("options.output : s3://<bucket>/<préfixe> attendu (bucket en minuscules, préfixe sans blanc), reçu "
                    + abbreviate(output));
        }
        String prefix = m.group(2) == null ? "" : m.group(2);
        for (String segment : prefix.split("/")) {
            if (segment.equals("..") || segment.equals(".")) {
                throw invalid("options.output : un préfixe sans segment . ni .., reçu " + abbreviate(output));
            }
        }
        return m.group(1);
    }

    /**
     * Les buckets nommés par un {@code LIBNAME <ref> S3 's3://<bucket>/…'} SANS clés ({@code ACCESSKEY=},
     * {@code SECRETKEY=}) dans les lignes du job : ceux-là lisent la chaîne d'identifiants AWS du pod, que graal
     * pose pour le bucket du projet. Les commentaires {@code /* … *}{@code /} sont ignorés. Le texte d'un programme
     * de projet (archive, dépôt) n'est pas lu ici : c'est {@code output} ou les lignes qui nomment son bucket.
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

    /** La clé de scellement du mot de passe git d'un job (ADR 0015) : {@link GitRepositories#passwordKey}. */
    public static String gitPasswordKey(String jobId) {
        return GitRepositories.passwordKey(jobId);
    }

    /** Le mot de passe git du job, s'il y en a un (clair à l'écriture, scellé une fois rangé). */
    public static Optional<String> gitPassword(SASOptions options) {
        return GitRepositories.password(options);
    }

    /** Les règles du dépôt sont communes aux types qui tirent leur code de git (sas, dlt) : {@link GitRepositories}. */
    private static void checkRepository(GitLibrary repository) {
        GitRepositories.check("options.repository", repository);
    }

    /** Un chemin DANS le projet : {@link GitRepositories#relativePath}. */
    private static void checkRelativePath(String field, String path) {
        GitRepositories.relativePath(field, path);
    }

    private static boolean isBlank(String s) {
        return s == null || s.isBlank();
    }

    private static String abbreviate(String s) {
        if (s == null) {
            return "rien";
        }
        String printable = s.codePoints().map(c -> Character.isISOControl(c) || c == 0x2028 || c == 0x2029 ? '?' : c)
                .collect(StringBuilder::new, StringBuilder::appendCodePoint, StringBuilder::append).toString();
        return printable.length() > 80 ? printable.substring(0, 77) + "..." : printable;
    }

    private static RuntimeException invalid(String message) {
        return StandardErrorCodes.INVALID_DEFINITION.wrapAsException(message);
    }
}
