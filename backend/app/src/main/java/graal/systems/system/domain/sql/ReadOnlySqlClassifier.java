package graal.systems.system.domain.sql;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.system.SqlStatement;
import graal.systems.system.StandardErrorCodes;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Le filtre de {@code POST /datawarehouses/{id}/queries} (ADR 0020 §5) : UNE instruction de LECTURE,
 * sinon 400 {@code DATAWAREHOUSE_QUERY_FORBIDDEN}.
 *
 * <p>Ce n'est pas la seule barrière, et il ne prétend pas l'être : sur le Trino de la plateforme,
 * l'utilisateur de session {@code graal-query} est en lecture seule dans les règles du moteur ; sur
 * un moteur externe, la connexion est ouverte en {@code readOnly}. Ce filtre dit NON tôt et
 * clairement, et il réduit la grammaire à ce que l'adaptateur sait isoler : il n'y a pas de
 * {@code SHOW SCHEMAS}, pas de {@code SHOW CATALOGS} (ils listeraient les schémas des autres
 * locataires), pas de {@code EXPLAIN ANALYZE} (qui EXÉCUTE), pas de fonction de table
 * ({@code TABLE(…)}, par exemple {@code table_changes(schema, table)} qui nomme un schéma par une
 * chaîne et échapperait à l'analyse des tables lues).</p>
 *
 * <p>Lexique : chaînes entre apostrophes ({@code ''} échappé), identifiants entre guillemets
 * ({@code ""} échappé), commentaires {@code --} et {@code /* … *}{@code /}. Un {@code ;} hors chaîne
 * qui n'est pas le dernier caractère utile est une SECONDE instruction : refusée.</p>
 */
public final class ReadOnlySqlClassifier {

    /** Taille maximale d'une requête : au-delà, ce n'est plus une requête d'exploration. */
    public static final int MAX_LENGTH = 100_000;

    private static final Pattern IDENT = Pattern.compile("\"((?:[^\"]|\"\")+)\"|([A-Za-z_][A-Za-z0-9_$@]*)");
    private static final Pattern TABLE_FUNCTION = Pattern.compile("(?i)\\bTABLE\\s*\\(");

    private ReadOnlySqlClassifier() {
    }

    public static SqlStatement classify(String sql) {
        if (sql == null || sql.isBlank()) {
            throw StandardErrorCodes.DATAWAREHOUSE_QUERY_INVALID.wrapAsException("the query is empty");
        }
        if (sql.length() > MAX_LENGTH) {
            throw StandardErrorCodes.DATAWAREHOUSE_QUERY_INVALID.wrapAsException("the query exceeds " + MAX_LENGTH + " characters");
        }
        Lexed lexed = lex(sql);
        String text = lexed.text.strip();
        while (text.endsWith(";")) {
            text = text.substring(0, text.length() - 1).strip();
        }
        if (text.isEmpty()) {
            throw StandardErrorCodes.DATAWAREHOUSE_QUERY_INVALID.wrapAsException("the query is empty");
        }
        if (lexed.unterminated) {
            throw StandardErrorCodes.DATAWAREHOUSE_QUERY_INVALID.wrapAsException("unterminated string, identifier or comment");
        }
        String masked = mask(text);
        if (masked.indexOf(';') >= 0) {
            throw StandardErrorCodes.DATAWAREHOUSE_QUERY_FORBIDDEN.wrapAsException("a single statement is accepted");
        }
        if (TABLE_FUNCTION.matcher(masked).find()) {
            throw StandardErrorCodes.DATAWAREHOUSE_QUERY_FORBIDDEN.wrapAsException("table functions are not accepted");
        }
        return classifyStatement(text, masked);
    }

    private static SqlStatement classifyStatement(String text, String masked) {
        String[] words = masked.strip().split("\\s+", 4);
        String first = words[0].toUpperCase(Locale.ROOT);
        switch (first) {
            case "SELECT", "WITH", "VALUES", "TABLE" -> {
                return new SqlStatement(SqlStatement.Kind.SELECT, text, null, List.of(), null);
            }
            case "SHOW" -> {
                String second = words.length > 1 ? words[1].toUpperCase(Locale.ROOT) : "";
                if (second.equals("TABLES")) {
                    return showTables(text, masked);
                }
                if (second.equals("COLUMNS")) {
                    String third = words.length > 2 ? words[2].toUpperCase(Locale.ROOT) : "";
                    if (!third.equals("FROM") && !third.equals("IN")) {
                        break;
                    }
                    return showColumns(text, afterWords(text, masked, 3));
                }
            }
            case "DESCRIBE", "DESC" -> {
                return showColumns(text, afterWords(text, masked, 1));
            }
            case "EXPLAIN" -> {
                return explain(text, masked);
            }
            default -> {
            }
        }
        throw StandardErrorCodes.DATAWAREHOUSE_QUERY_FORBIDDEN.wrapAsException(
                "read-only queries only: SELECT, WITH, VALUES, SHOW TABLES, SHOW COLUMNS, DESCRIBE, EXPLAIN");
    }

    private static SqlStatement showTables(String text, String masked) {
        String rest = afterWords(text, masked, 2).strip();
        if (rest.isEmpty()) {
            return new SqlStatement(SqlStatement.Kind.SHOW_TABLES, text, null, List.of(), null);
        }
        Matcher like = Pattern.compile("(?is)LIKE\\s+'((?:[^']|'')*)'").matcher(rest);
        if (like.matches()) {
            return new SqlStatement(SqlStatement.Kind.SHOW_TABLES, text, null, List.of(), like.group(1).replace("''", "'"));
        }
        // `SHOW TABLES FROM <schéma>` : l'entrepôt n'a qu'un schéma, et en nommer un autre est
        // précisément ce qu'on refuse.
        throw StandardErrorCodes.DATAWAREHOUSE_QUERY_FORBIDDEN.wrapAsException(
                "SHOW TABLES lists the tables of this data warehouse only (optionally LIKE 'pattern')");
    }

    private static SqlStatement showColumns(String text, String rest) {
        List<String> parts = new ArrayList<>();
        String remaining = rest.strip();
        while (true) {
            Matcher m = IDENT.matcher(remaining);
            if (!m.lookingAt()) {
                throw StandardErrorCodes.DATAWAREHOUSE_QUERY_INVALID.wrapAsException("a table name is expected");
            }
            parts.add(m.group(1) != null ? m.group(1).replace("\"\"", "\"") : m.group(2).toLowerCase(Locale.ROOT));
            remaining = remaining.substring(m.end()).strip();
            if (remaining.startsWith(".")) {
                remaining = remaining.substring(1).strip();
                continue;
            }
            break;
        }
        if (!remaining.isEmpty() || parts.size() > 3) {
            throw StandardErrorCodes.DATAWAREHOUSE_QUERY_INVALID.wrapAsException("a table name is expected");
        }
        return new SqlStatement(SqlStatement.Kind.SHOW_COLUMNS, text, null, parts, null);
    }

    private static SqlStatement explain(String text, String masked) {
        String rest = afterWords(text, masked, 1).strip();
        String restMasked = mask(rest);
        String head = restMasked.strip().split("\\s+", 2)[0].toUpperCase(Locale.ROOT);
        if (head.equals("ANALYZE") || head.startsWith("ANALYZE")) {
            throw StandardErrorCodes.DATAWAREHOUSE_QUERY_FORBIDDEN.wrapAsException("EXPLAIN ANALYZE executes the query: not accepted");
        }
        if (rest.startsWith("(")) {
            int close = restMasked.indexOf(')');
            if (close < 0) {
                throw StandardErrorCodes.DATAWAREHOUSE_QUERY_INVALID.wrapAsException("unterminated EXPLAIN options");
            }
            rest = rest.substring(close + 1).strip();
        }
        SqlStatement inner = classify(rest);
        if (inner.kind() != SqlStatement.Kind.SELECT) {
            throw StandardErrorCodes.DATAWAREHOUSE_QUERY_FORBIDDEN.wrapAsException("EXPLAIN accepts a SELECT only");
        }
        return new SqlStatement(SqlStatement.Kind.EXPLAIN, text, inner.sql(), List.of(), null);
    }

    /** Le texte qui suit les {@code n} premiers mots (positions lues sur la version masquée). */
    private static String afterWords(String text, String masked, int n) {
        Matcher m = Pattern.compile("\\S+").matcher(masked);
        int end = 0;
        for (int i = 0; i < n; i++) {
            if (!m.find()) {
                return "";
            }
            end = m.end();
        }
        return text.substring(end);
    }

    /**
     * Le texte où chaînes et identifiants entre guillemets sont remplacés par des espaces, positions
     * conservées : on y cherche les mots-clés et les {@code ;} sans se faire piéger par un littéral.
     */
    static String mask(String text) {
        StringBuilder out = new StringBuilder(text.length());
        int i = 0;
        while (i < text.length()) {
            char c = text.charAt(i);
            if (c == '\'' || c == '"') {
                int j = i + 1;
                while (j < text.length()) {
                    if (text.charAt(j) == c) {
                        if (j + 1 < text.length() && text.charAt(j + 1) == c) {
                            j += 2;
                            continue;
                        }
                        break;
                    }
                    j++;
                }
                int stop = Math.min(j, text.length() - 1);
                for (int k = i; k <= stop; k++) {
                    out.append(k == i || k == stop ? c : ' ');
                }
                i = stop + 1;
            } else {
                out.append(c);
                i++;
            }
        }
        return out.toString();
    }

    private record Lexed(String text, boolean unterminated) {
    }

    /** Retire les commentaires (remplacés par une espace), en respectant chaînes et identifiants. */
    static Lexed lex(String sql) {
        StringBuilder out = new StringBuilder(sql.length());
        int i = 0;
        boolean unterminated = false;
        while (i < sql.length()) {
            char c = sql.charAt(i);
            if (c == '\'' || c == '"') {
                int j = i + 1;
                boolean closed = false;
                while (j < sql.length()) {
                    if (sql.charAt(j) == c) {
                        if (j + 1 < sql.length() && sql.charAt(j + 1) == c) {
                            j += 2;
                            continue;
                        }
                        closed = true;
                        break;
                    }
                    j++;
                }
                if (!closed) {
                    unterminated = true;
                    out.append(sql, i, sql.length());
                    break;
                }
                out.append(sql, i, j + 1);
                i = j + 1;
            } else if (c == '-' && i + 1 < sql.length() && sql.charAt(i + 1) == '-') {
                int j = sql.indexOf('\n', i);
                out.append(' ');
                i = j < 0 ? sql.length() : j;
            } else if (c == '/' && i + 1 < sql.length() && sql.charAt(i + 1) == '*') {
                int j = sql.indexOf("*/", i + 2);
                if (j < 0) {
                    unterminated = true;
                    break;
                }
                out.append(' ');
                i = j + 2;
            } else {
                out.append(c);
                i++;
            }
        }
        return new Lexed(out.toString(), unterminated);
    }
}
