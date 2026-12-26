package graal.systems.system.api.sqlendpoint;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.system.ReadTables;
import graal.systems.system.StatementTokens;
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
import java.util.List;
import java.util.Map;

/**
 * What a BI tool may send to the SQL endpoint (ADR 0139): one statement that reads. It is read with the engine's own
 * grammar, the same version as the engine, and everything that is not named here is refused. It is not the only barrier:
 * the session the statement runs under may only read, and the engine asks before each table.
 */
final class BiSqlClassifier {

    static final int MAX_LENGTH = 100_000;

    /** How the statement runs: a plan is opened under another session, without the statistics of the tables. */
    enum Kind {
        READ, PLAN
    }

    /** What a request asks to run; {@code tables}: every table it names, as written, {@code WITH} queries left out. */
    record Asked(Kind kind, List<List<String>> tables) {
    }

    static final class Refused extends RuntimeException {
        Refused(String message) {
            super(message, null, false, false);
        }
    }

    private static final String ONLY = "this endpoint only reads: queries, SHOW CATALOGS, SCHEMAS, TABLES, COLUMNS and "
            + "FUNCTIONS, DESCRIBE, USE, EXPLAIN and prepared statements of these";

    private final Map<String, String> prepared;
    private final long until;
    private final List<List<String>> tables = new ArrayList<>();

    private BiSqlClassifier(Map<String, String> prepared, Duration longest) {
        this.prepared = prepared;
        this.until = StatementTokens.within(longest);
    }

    /**
     * Judges all that a request carries: each statement the client says it has prepared, run now or not, then the one it
     * asks to run.
     *
     * @param prepared by name, as the engine will receive them
     * @param longest  for all of them together
     */
    static Asked classify(String sql, Map<String, String> prepared, Duration longest) {
        BiSqlClassifier request = new BiSqlClassifier(prepared, longest);
        try {
            prepared.values().forEach(declared -> preparable(request.parse(declared)));
            Kind kind = request.kindOf(sql);
            return new Asked(kind, List.copyOf(request.tables));
        } catch (StackOverflowError e) {
            throw new Refused("the statement is nested too deeply");
        } catch (StatementTokens.TooLong | ReadTables.Unreadable e) {
            throw new Refused(e.getMessage());
        }
    }

    private Kind kindOf(String sql) {
        SqlBaseParser.StatementContext statement = parse(sql);
        return naming(statement, kindOf(statement));
    }

    private Kind kindOf(SqlBaseParser.StatementContext statement) {
        if (statement instanceof SqlBaseParser.PrepareContext prepare) {
            preparable(prepare.statement());
            return Kind.READ;
        }
        if (statement instanceof SqlBaseParser.ExecuteContext execute) {
            clean(execute);
            return kindOfPrepared(execute.identifier());
        }
        if (statement instanceof SqlBaseParser.ExecuteImmediateContext immediate) {
            clean(immediate);
            if (!(immediate.string() instanceof SqlBaseParser.BasicStringLiteralContext literal)) {
                throw new Refused("EXECUTE IMMEDIATE takes a plain string here");
            }
            String text = literal.getText();
            return through(text.substring(1, text.length() - 1).replace("''", "'"));
        }
        if (statement instanceof SqlBaseParser.DeallocateContext) {
            return Kind.READ;
        }
        if (statement instanceof SqlBaseParser.DescribeInputContext describe) {
            kindOfPrepared(describe.identifier());
            return Kind.PLAN;
        }
        if (statement instanceof SqlBaseParser.DescribeOutputContext describe) {
            kindOfPrepared(describe.identifier());
            return Kind.PLAN;
        }
        if (statement instanceof SqlBaseParser.UseContext) {
            return Kind.READ;
        }
        return preparable(statement);
    }

    /** A statement that can be run on its own, or prepared. */
    private static Kind preparable(SqlBaseParser.StatementContext statement) {
        if (statement instanceof SqlBaseParser.StatementDefaultContext
                || statement instanceof SqlBaseParser.ShowCatalogsContext
                || statement instanceof SqlBaseParser.ShowSchemasContext
                || statement instanceof SqlBaseParser.ShowTablesContext
                || statement instanceof SqlBaseParser.ShowColumnsContext
                || statement instanceof SqlBaseParser.ShowFunctionsContext) {
            clean(statement);
            return Kind.READ;
        }
        if (statement instanceof SqlBaseParser.ExplainContext explain) {
            if (!(explain.statement() instanceof SqlBaseParser.StatementDefaultContext)) {
                throw new Refused("EXPLAIN takes a query");
            }
            clean(explain);
            return Kind.PLAN;
        }
        throw new Refused(reason(statement));
    }

    private Kind kindOfPrepared(SqlBaseParser.IdentifierContext name) {
        String sql = this.prepared.get(name(name));
        if (sql == null) {
            throw new Refused("no prepared statement of this name was sent with the request");
        }
        return through(sql);
    }

    /** A statement run, or described, by another one. */
    private Kind through(String sql) {
        SqlBaseParser.StatementContext statement = parse(sql);
        return naming(statement, preparable(statement));
    }

    /** The engine looks into this one: not into those the client only declares. */
    private Kind naming(SqlBaseParser.StatementContext statement, Kind kind) {
        this.tables.addAll(ReadTables.in(statement));
        return kind;
    }

    /** As the engine names a prepared statement: the case is kept. */
    private static String name(SqlBaseParser.IdentifierContext identifier) {
        if (identifier instanceof SqlBaseParser.UnquotedIdentifierContext) {
            return identifier.getText();
        }
        if (identifier instanceof SqlBaseParser.QuotedIdentifierContext) {
            String text = identifier.getText();
            return text.substring(1, text.length() - 1).replace("\"\"", "\"");
        }
        throw new Refused("this name of a prepared statement is not accepted");
    }

    /** What may hide anywhere inside a statement that reads. */
    private static void clean(ParseTree node) {
        if (node instanceof SqlBaseParser.TableFunctionInvocationContext) {
            throw new Refused("table functions are not accepted");
        }
        if (node instanceof SqlBaseParser.RootQueryWithSessionContext root && root.SESSION() != null) {
            throw new Refused("session properties are not accepted");
        }
        if (node instanceof SqlBaseParser.FunctionSpecificationContext) {
            throw new Refused("functions declared in a query are not accepted");
        }
        for (int i = 0; i < node.getChildCount(); i++) {
            clean(node.getChild(i));
        }
    }

    private static String reason(SqlBaseParser.StatementContext statement) {
        if (statement instanceof SqlBaseParser.ShowStatsContext || statement instanceof SqlBaseParser.ShowStatsForQueryContext) {
            return "SHOW STATS is not accepted: the statistics count rows you may not read";
        }
        if (statement instanceof SqlBaseParser.ExplainAnalyzeContext) {
            return "EXPLAIN ANALYZE runs the query and measures it: not accepted";
        }
        if (statement instanceof SqlBaseParser.SetSessionContext || statement instanceof SqlBaseParser.ResetSessionContext) {
            return "session properties cannot be changed on this endpoint";
        }
        return ONLY;
    }

    static void checkLength(String sql) {
        if (sql.length() > MAX_LENGTH) {
            throw new Refused("the statement exceeds " + MAX_LENGTH + " characters");
        }
    }

    private SqlBaseParser.StatementContext parse(String sql) {
        if (sql == null || sql.isBlank()) {
            throw new Refused("the statement is empty");
        }
        checkLength(sql);
        SqlBaseLexer lexer = new SqlBaseLexer(CharStreams.fromString(sql));
        SqlBaseParser parser = new SqlBaseParser(new StatementTokens(lexer, this.until));
        BaseErrorListener fail = new BaseErrorListener() {
            @Override
            public void syntaxError(Recognizer<?, ?> recognizer, Object offendingSymbol, int line, int charPositionInLine,
                                    String msg, RecognitionException e) {
                throw new Refused("line " + line + ":" + (charPositionInLine + 1) + ": one statement that reads is "
                        + "expected, without a semicolon");
            }
        };
        lexer.removeErrorListeners();
        lexer.addErrorListener(fail);
        parser.removeErrorListeners();
        parser.addErrorListener(fail);
        parser.getInterpreter().setPredictionMode(PredictionMode.LL);
        return parser.singleStatement().statement();
    }
}
