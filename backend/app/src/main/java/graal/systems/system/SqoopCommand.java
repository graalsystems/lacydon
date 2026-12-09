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
 * La ligne Sqoop d'un job {@code apachesqoop} (façade Spark JDBC, ADR 0045), découpée en mots SANS shell : espaces séparateurs,
 * apostrophes et guillemets regroupent, la barre oblique inverse protège le caractère suivant. Aucun
 * {@code $}, aucune substitution : chaque mot part au script du run comme un mot inerte ({@code shq}).
 *
 * <p>Règles, vérifiées à la création du job (400 {@code INVALID_DEFINITION}) et relues au lancement :</p>
 * <ul>
 *   <li>le premier mot est un outil de la liste {@link #TOOLS}, chaque option suivante une option de la
 *       façade ({@link #VALUED} suivie de sa valeur, ou {@link #FLAGS}) ;</li>
 *   <li>aucun mot de passe sur la ligne : {@code --password}, {@code -P}, {@code --password-file} et
 *       {@code --password-alias} sont refusés — le mot de passe vient d'un secret du job
 *       ({@code password_env}) ;</li>
 *   <li>au plus {@value #MAX_WORDS} mots de {@value #MAX_WORD_LENGTH} caractères.</li>
 * </ul>
 */
public final class SqoopCommand {

    /** Les outils de la façade Sqoop de graal (ADR 0045, {@code sqoop.facade.py.ftl}). */
    public static final Set<String> TOOLS = Set.of("import", "export", "eval", "list-databases", "list-tables");
    static final Set<String> FORBIDDEN = Set.of("--password", "-p", "--password-file", "--password-alias");
    /** Les options à valeur de la façade — la MÊME liste que {@code VALUED} de {@code sqoop.facade.py.ftl}. */
    static final Set<String> VALUED = Set.of("--connect", "--username", "--driver", "--table", "--query", "-e",
            "--columns", "--where", "--split-by", "-m", "--num-mappers", "--target-dir", "--warehouse-dir",
            "--hive-table", "--fields-terminated-by", "--null-string", "--null-non-string", "--fetch-size",
            "--export-dir", "--input-fields-terminated-by", "--input-null-string", "--input-null-non-string", "-D",
            "--connection-param-file", "--schema",
            // ADR 0105, lot H7 : import incrémental (append ou lastmodified), colonne de contrôle, dernière valeur, clé de fusion.
            "--incremental", "--check-column", "--last-value", "--merge-key");
    /** Les modes de {@code --incremental}. */
    static final Set<String> INCREMENTAL_MODES = Set.of("append", "lastmodified");
    /** Une colonne de contrôle ou une clé de fusion : un identifiant SQL simple (la façade le compose en SQL). */
    static final java.util.regex.Pattern COLUMN = java.util.regex.Pattern.compile("[A-Za-z_][A-Za-z0-9_]{0,127}");
    /** Les options sans valeur — la MÊME liste que {@code FLAGS} de la façade. */
    static final Set<String> FLAGS = Set.of("--delete-target-dir", "--append", "--as-textfile", "--as-parquetfile",
            "--hive-import", "--hive-overwrite", "--create-hive-table", "-z", "--compress", "--verbose");
    static final int MAX_WORDS = 200;
    static final int MAX_WORD_LENGTH = 4096;

    private SqoopCommand() {
    }

    /** Les mots de la ligne, outil en tête ; {@link IllegalArgumentException} si une règle n'est pas tenue. */
    public static List<String> parse(String command) {
        if (command == null || command.isBlank()) {
            throw new IllegalArgumentException("command : la ligne Sqoop est requise (ex. « import --connect … --table … »)");
        }
        List<String> words = split(command);
        String tool = words.get(0).toLowerCase(Locale.ROOT);
        if (!TOOLS.contains(tool)) {
            throw new IllegalArgumentException("command : outil Sqoop « " + words.get(0) + " » refusé, attendu l'un de "
                    + String.join(", ", TOOLS.stream().sorted().toList()));
        }
        for (int i = 1; i < words.size(); i++) {
            String word = words.get(i);
            String option = word.startsWith("--") && word.contains("=") ? word.substring(0, word.indexOf('=')) : word;
            if (FORBIDDEN.contains(option.toLowerCase(Locale.ROOT))) {
                throw new IllegalArgumentException("command : « " + option + " » refusé, pas de mot de passe sur la ligne"
                        + " — nommer le secret du job dans password_env");
            }
            if (VALUED.contains(option)) {
                if (option.equals(word)) {
                    i++;
                    if (i >= words.size()) {
                        throw new IllegalArgumentException("command : « " + option + " » attend une valeur");
                    }
                }
            } else if (!FLAGS.contains(option)) {
                throw new IllegalArgumentException("command : option « " + option + " » non prise en charge par la"
                        + " façade Sqoop de graal (ADR 0045)");
            }
        }
        checkIncremental(tool, words);
        return words;
    }

    /** La valeur d'une option ({@code --opt v} ou {@code --opt=v}), ou {@code null}. */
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

    /** {@code --incremental} (ADR 0105, H7) : import seulement, mode connu, colonne de contrôle, clé de fusion en lastmodified. */
    private static void checkIncremental(String tool, List<String> words) {
        String mode = value(words, "--incremental");
        String check = value(words, "--check-column");
        String merge = value(words, "--merge-key");
        String last = value(words, "--last-value");
        if (mode == null) {
            if (check != null || merge != null || last != null) {
                throw new IllegalArgumentException("command : --check-column, --last-value et --merge-key vont avec --incremental");
            }
            return;
        }
        if (!"import".equals(tool)) {
            throw new IllegalArgumentException("command : --incremental ne vaut que pour import");
        }
        if (!INCREMENTAL_MODES.contains(mode)) {
            throw new IllegalArgumentException("command : --incremental append ou lastmodified");
        }
        if (check == null || !COLUMN.matcher(check).matches()) {
            throw new IllegalArgumentException("command : --incremental exige --check-column <colonne> (identifiant simple)");
        }
        if (merge != null && (!"lastmodified".equals(mode) || !COLUMN.matcher(merge).matches())) {
            throw new IllegalArgumentException("command : --merge-key <colonne> ne vaut qu'avec --incremental lastmodified");
        }
        if (last != null && (last.isEmpty() || last.length() > 256 || last.chars().anyMatch(Character::isISOControl))) {
            throw new IllegalArgumentException("command : --last-value hors forme");
        }
    }

    /** Vrai si la ligne demande un import incrémental sans dernière valeur : graal-api la relit du dernier run réussi. */
    public static boolean needsLastValue(List<String> words) {
        return value(words, "--incremental") != null && value(words, "--last-value") == null;
    }

    /** Les mots d'une ligne, guillemets compris (pour {@code spark-opts} de l'import Oozie, ADR 0105 H5). */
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
                    // Comme bash entre guillemets : \" \\ \$ \` désignent le caractère lui-même.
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
            throw new IllegalArgumentException("command : guillemet ou apostrophe non fermé");
        }
        if (inWord) {
            add(words, current);
        }
        if (words.isEmpty()) {
            throw new IllegalArgumentException("command : la ligne Sqoop est requise");
        }
        return words;
    }

    private static void add(List<String> words, StringBuilder current) {
        if (current.length() > MAX_WORD_LENGTH) {
            throw new IllegalArgumentException("command : un mot dépasse " + MAX_WORD_LENGTH + " caractères");
        }
        words.add(current.toString());
        current.setLength(0);
        if (words.size() > MAX_WORDS) {
            throw new IllegalArgumentException("command : plus de " + MAX_WORDS + " mots");
        }
    }
}
