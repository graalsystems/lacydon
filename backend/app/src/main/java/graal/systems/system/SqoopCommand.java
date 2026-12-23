package graal.systems.system;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * The Sqoop line of an {@code apachesqoop} job (Spark JDBC façade, ADR 0045), split into words WITHOUT a
 * shell: spaces separate, apostrophes and quotes group, the backslash protects the next character. No {@code
 * $}, no substitution: each word goes to the run script as an inert word ({@code shq}).
 *
 * <p>Rules, checked when the job is created (400 {@code INVALID_DEFINITION}) and read again at launch:</p>
 * <ul>
 *   <li>the first word is a tool from the {@link #TOOLS} list, each following option an option of the
 *       façade ({@link #VALUED} followed by its value, or {@link #FLAGS});</li>
 *   <li>no password on the line: {@code --password}, {@code -P}, {@code --password-file} and
 *       {@code --password-alias} are refused — the password comes from a job secret
 *       ({@code password_env});</li>
 *   <li>at most {@value #MAX_WORDS} words of {@value #MAX_WORD_LENGTH} characters.</li>
 * </ul>
 */
public final class SqoopCommand {

    /** The tools of graal's Sqoop façade (ADR 0045, {@code sqoop.facade.py.ftl}). */
    public static final Set<String> TOOLS = Set.of("import", "export", "eval", "list-databases", "list-tables");
    static final Set<String> FORBIDDEN = Set.of("--password", "-p", "--password-file", "--password-alias");
    /** The options with a value of the façade — the SAME list as {@code VALUED} in {@code sqoop.facade.py.ftl}. */
    static final Set<String> VALUED = Set.of("--connect", "--username", "--driver", "--table", "--query", "-e",
            "--columns", "--where", "--split-by", "-m", "--num-mappers", "--target-dir", "--warehouse-dir",
            "--hive-table", "--fields-terminated-by", "--null-string", "--null-non-string", "--fetch-size",
            "--export-dir", "--input-fields-terminated-by", "--input-null-string", "--input-null-non-string", "-D",
            "--connection-param-file", "--schema",
            // ADR 0105, lot H7: incremental import (append or lastmodified), check column, last value, merge key.
            "--incremental", "--check-column", "--last-value", "--merge-key");
    /** The modes of {@code --incremental}. */
    static final Set<String> INCREMENTAL_MODES = Set.of("append", "lastmodified");
    /** A check column or a merge key: a simple SQL identifier (the façade composes it into SQL). */
    static final java.util.regex.Pattern COLUMN = java.util.regex.Pattern.compile("[A-Za-z_][A-Za-z0-9_]{0,127}");
    /** The options without a value — the SAME list as {@code FLAGS} in the façade. */
    static final Set<String> FLAGS = Set.of("--delete-target-dir", "--append", "--as-textfile", "--as-parquetfile",
            "--hive-import", "--hive-overwrite", "--create-hive-table", "-z", "--compress", "--verbose");
    static final int MAX_WORDS = 200;
    static final int MAX_WORD_LENGTH = 4096;

    private SqoopCommand() {
    }

    /** The words of the line, tool first; {@link IllegalArgumentException} if a rule is not met. */
    public static List<String> parse(String command) {
        if (command == null || command.isBlank()) {
            throw new IllegalArgumentException("command: the Sqoop command line is required (e.g. 'import --connect … --table …')");
        }
        List<String> words = split(command);
        String tool = words.get(0).toLowerCase(Locale.ROOT);
        if (!TOOLS.contains(tool)) {
            throw new IllegalArgumentException("command: Sqoop tool '" + words.get(0) + "' refused, expected one of "
                    + String.join(", ", TOOLS.stream().sorted().toList()));
        }
        for (int i = 1; i < words.size(); i++) {
            String word = words.get(i);
            String option = word.startsWith("--") && word.contains("=") ? word.substring(0, word.indexOf('=')) : word;
            if (FORBIDDEN.contains(option.toLowerCase(Locale.ROOT))) {
                throw new IllegalArgumentException("command: '" + option + "' refused, no password on the command line"
                        + " — name the job's secret in password_env");
            }
            if (VALUED.contains(option)) {
                if (option.equals(word)) {
                    i++;
                    if (i >= words.size()) {
                        throw new IllegalArgumentException("command: '" + option + "' expects a value");
                    }
                }
            } else if (!FLAGS.contains(option)) {
                throw new IllegalArgumentException("command: option '" + option + "' not supported by graal's"
                        + " Sqoop facade (ADR 0045)");
            }
        }
        checkIncremental(tool, words);
        return words;
    }

    /** The value of an option ({@code --opt v} or {@code --opt=v}), or {@code null}. */
    static String value(List<String> words, String option) {
        for (int i = 1; i < words.size(); i++) {
            String word = words.get(i);
            if (word.equals(option) && i + 1 < words.size()) {
                return words.get(i + 1);
            }
            if (word.startsWith(option + "=")) {
                return word.substring(option.length() + 1);
            }
        }
        return null;
    }

    /** {@code --incremental} (ADR 0105, H7): import only, known mode, check column, merge key in lastmodified. */
    private static void checkIncremental(String tool, List<String> words) {
        String mode = value(words, "--incremental");
        String check = value(words, "--check-column");
        String merge = value(words, "--merge-key");
        String last = value(words, "--last-value");
        if (mode == null) {
            if (check != null || merge != null || last != null) {
                throw new IllegalArgumentException("command: --check-column, --last-value and --merge-key go with --incremental");
            }
            return;
        }
        if (!"import".equals(tool)) {
            throw new IllegalArgumentException("command: --incremental only applies to import");
        }
        if (!INCREMENTAL_MODES.contains(mode)) {
            throw new IllegalArgumentException("command: --incremental append or lastmodified");
        }
        if (check == null || !COLUMN.matcher(check).matches()) {
            throw new IllegalArgumentException("command: --incremental requires --check-column <column> (simple identifier)");
        }
        if (merge != null && (!"lastmodified".equals(mode) || !COLUMN.matcher(merge).matches())) {
            throw new IllegalArgumentException("command: --merge-key <column> only applies with --incremental lastmodified");
        }
        if (last != null && (last.isEmpty() || last.length() > 256 || last.chars().anyMatch(Character::isISOControl))) {
            throw new IllegalArgumentException("command: malformed --last-value");
        }
    }

    /** True if the line asks for an incremental import without a last value: graal-api reads it back from the last successful run. */
    public static boolean needsLastValue(List<String> words) {
        return value(words, "--incremental") != null && value(words, "--last-value") == null;
    }

    /** The words of a line, quotes included (for the {@code spark-opts} of the Oozie import, ADR 0105 H5). */
    public static List<String> words(String line) {
        return split(line);
    }

    static List<String> split(String command) {
        List<String> words = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        boolean inWord = false;
        char quote = 0;
        for (int i = 0; i < command.length(); i++) {
            char c = command.charAt(i);
            if (quote != 0) {
                if (c == quote) {
                    quote = 0;
                } else if (c == '\\' && quote == '"' && i + 1 < command.length()
                        && "\"\\$`".indexOf(command.charAt(i + 1)) >= 0) {
                    // Like bash between double quotes: \" \\ \$ \` denote the character itself.
                    current.append(command.charAt(++i));
                } else {
                    current.append(c);
                }
            } else if (c == '\'' || c == '"') {
                quote = c;
                inWord = true;
            } else if (c == '\\' && i + 1 < command.length()) {
                current.append(command.charAt(++i));
                inWord = true;
            } else if (Character.isWhitespace(c)) {
                if (inWord) {
                    add(words, current);
                    inWord = false;
                }
            } else {
                current.append(c);
                inWord = true;
            }
        }
        if (quote != 0) {
            throw new IllegalArgumentException("command: unclosed quotation mark or apostrophe");
        }
        if (inWord) {
            add(words, current);
        }
        if (words.isEmpty()) {
            throw new IllegalArgumentException("command: the Sqoop command line is required");
        }
        return words;
    }

    private static void add(List<String> words, StringBuilder current) {
        if (current.length() > MAX_WORD_LENGTH) {
            throw new IllegalArgumentException("command: a word exceeds " + MAX_WORD_LENGTH + " characters");
        }
        words.add(current.toString());
        current.setLength(0);
        if (words.size() > MAX_WORDS) {
            throw new IllegalArgumentException("command: more than " + MAX_WORDS + " words");
        }
    }
}
