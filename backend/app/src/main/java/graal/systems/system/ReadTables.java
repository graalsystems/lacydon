package graal.systems.system;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import io.trino.grammar.sql.SqlBaseLexer;
import io.trino.grammar.sql.SqlBaseParser;
import org.antlr.v4.runtime.BaseErrorListener;
import org.antlr.v4.runtime.CharStreams;
import org.antlr.v4.runtime.RecognitionException;
import org.antlr.v4.runtime.Recognizer;
import org.antlr.v4.runtime.atn.PredictionMode;
import org.antlr.v4.runtime.tree.ParseTree;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * The tables a statement NAMES, read from its syntax with the engine's own grammar (Trino), before anything is sent to
 * the engine (ADR 0131). The engine resolves names before it asks who may read them: whoever names a table they may not
 * read would learn from its errors that the table exists, its columns and their types.
 *
 * <p>The plan of {@code EXPLAIN (TYPE IO)} is not enough for a caller who may read some tables only: the planner
 * drops a table it does not need ({@code WHERE false}, a partition that holds nothing), so the answer, or the
 * error message, would tell about a table absent from the plan. A name in the text cannot be optimized away.</p>
 *
 * <p>Fails closed: a statement that is not a query (or the {@code EXPLAIN} of one), a table function, session
 * properties or inline functions, a quoting the engine refuses, a text the grammar cannot parse, or not in time.</p>
 */
public final class ReadTables {

    /** The statement is not one whose tables can be listed with certainty. */
    public static final class Unreadable extends RuntimeException {
        Unreadable(String reason) {
            super(reason, null, false, false);
        }
    }

    private ReadTables() {
    }

    /**
     * Every table name of the statement, as written (one to three parts), lowercased as the engine resolves it.
     * The names that designate a {@code WITH} query in scope are not tables and are left out.
     */
    public static List<List<String>> of(String sql) {
        return of(sql, StatementTokens.LONGEST);
    }

    static List<List<String>> of(String sql, Duration longest) {
        try {
            SqlBaseParser.StatementContext statement = parse(sql, longest).statement();
            if (statement instanceof SqlBaseParser.ExplainContext explain) {
                statement = explain.statement();
            }
            if (!(statement instanceof SqlBaseParser.StatementDefaultContext)) {
                throw new Unreadable("only a query is accepted");
            }
            return in(statement);
        } catch (StackOverflowError e) {
            throw new Unreadable("the query is nested too deeply");
        } catch (StatementTokens.TooLong e) {
            throw new Unreadable(e.getMessage());
        }
    }

    /** The same for a statement already parsed, of any kind: the table that {@code SHOW COLUMNS} describes is one of them. */
    public static List<List<String>> in(SqlBaseParser.StatementContext statement) {
        List<List<String>> names = new ArrayList<>();
        walk(statement, Set.of(), Set.of(), names);
        return names;
    }

    private static SqlBaseParser.SingleStatementContext parse(String sql, Duration longest) {
        SqlBaseLexer lexer = new SqlBaseLexer(CharStreams.fromString(sql));
        SqlBaseParser parser = new SqlBaseParser(new StatementTokens(lexer, StatementTokens.within(longest)));
        BaseErrorListener fail = new BaseErrorListener() {
            @Override
            public void syntaxError(Recognizer<?, ?> recognizer, Object offendingSymbol, int line, int charPositionInLine,
                                    String msg, RecognitionException e) {
                throw new Unreadable("line " + line + ":" + (charPositionInLine + 1) + ": " + msg);
            }
        };
        lexer.removeErrorListeners();
        lexer.addErrorListener(fail);
        parser.removeErrorListeners();
        parser.addErrorListener(fail);
        parser.getInterpreter().setPredictionMode(PredictionMode.LL);
        return parser.singleStatement();
    }

    /**
     * {@code recursive}: the names (lowercased) of the {@code WITH RECURSIVE} queries whose body holds {@code node}.
     */
    private static void walk(ParseTree node, Set<String> withQueries, Set<String> recursive, List<List<String>> names) {
        if (node instanceof SqlBaseParser.QueryContext query && query.with() != null) {
            // A WITH query is visible to the ones that follow it and to the body; to itself only when RECURSIVE.
            Set<String> visible = new HashSet<>(withQueries);
            for (SqlBaseParser.NamedQueryContext named : query.with().namedQuery()) {
                String name = lowercase(named.name);
                // Declared again inside a recursive query of that name, the engine stops seeing the recursion
                // there and resolves the reference as a TABLE: nothing here can follow that, refuse.
                if (recursive.contains(name)) {
                    throw new Unreadable("a WITH query may not take the name of the recursive query around it");
                }
                Set<String> around = recursive;
                if (query.with().RECURSIVE() != null) {
                    visible.add(name);
                    around = new HashSet<>(recursive);
                    around.add(name);
                }
                walk(named.query(), Set.copyOf(visible), around, names);
                visible.add(name);
            }
            walk(query.queryNoWith(), Set.copyOf(visible), recursive, names);
            return;
        }
        if (node instanceof SqlBaseParser.TableFunctionInvocationContext) {
            throw new Unreadable("table functions are not accepted");
        }
        if (node instanceof SqlBaseParser.RootQueryWithSessionContext root && root.SESSION() != null) {
            throw new Unreadable("session properties are not accepted");
        }
        if (node instanceof SqlBaseParser.FunctionSpecificationContext) {
            throw new Unreadable("inline functions are not accepted");
        }
        if (node instanceof SqlBaseParser.TableNameContext table) {
            add(table.qualifiedName(), withQueries, names);
        } else if (node instanceof SqlBaseParser.TableContext table) {
            add(table.qualifiedName(), withQueries, names);
        } else if (node instanceof SqlBaseParser.ShowColumnsContext columns) {
            add(columns.qualifiedName(), withQueries, names);
        }
        for (int i = 0; i < node.getChildCount(); i++) {
            walk(node.getChild(i), withQueries, recursive, names);
        }
    }

    private static void add(SqlBaseParser.QualifiedNameContext name, Set<String> withQueries, List<List<String>> names) {
        List<String> parts = name.identifier().stream().map(ReadTables::lowercase).toList();
        if (parts.size() > 1 || !withQueries.contains(parts.getFirst())) {
            names.add(parts);
        }
    }

    /** As the engine compares names, tables and {@code WITH} queries alike: in lowercase, even quoted. */
    private static String lowercase(SqlBaseParser.IdentifierContext identifier) {
        if (identifier instanceof SqlBaseParser.UnquotedIdentifierContext) {
            return identifier.getText().toLowerCase(Locale.ENGLISH);
        }
        if (identifier instanceof SqlBaseParser.QuotedIdentifierContext) {
            String text = identifier.getText();
            return text.substring(1, text.length() - 1).replace("\"\"", "\"").toLowerCase(Locale.ENGLISH);
        }
        throw new Unreadable("a name that starts with a digit, or is written between backquotes, goes between double quotes");
    }
}
