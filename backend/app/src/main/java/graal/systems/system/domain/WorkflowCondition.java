// SPDX-License-Identifier: Apache-2.0
package graal.systems.system.domain;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * The expression of a {@code ConditionTask} (2026-10-19), extended by ADR 0102 (2026-11-03) for templates
 * ({@link WorkflowTemplate}), sensor and HTTP conditions. A CLOSED grammar parsed and evaluated by graal-api: no code
 * is ever executed — no script, no SpEL, no JavaScript engine — only reads of values, literals and comparisons.
 *
 * <pre>
 * expr       := and ( '||' and )*
 * and        := unary ( '&amp;&amp;' unary )*
 * unary      := '!' unary | '(' expr ')' | comparison
 * comparison := operand ( ('==' | '!=' | '&lt;' | '&lt;=' | '&gt;' | '&gt;=') operand )?
 * operand    := 'string' | "string" | number | true | false | null | ref | 'len' '(' operand ')'
 * ref        := 'steps' step ('.status' | '.error' | '.results' key+ | '.outputs' key*)
 *             | ('params' | 'run' | 'workflow' | 'response' | 'results') key+
 *             | ('item' | 'item_index' | 'attempt' | 'outputs') key*
 * step, key  := '.' identifier | '[' string ']' | '[' integer ']'
 * </pre>
 *
 * <ul>
 *   <li>{@code steps.<x>.status}, {@code .error} : the status and error of the step {@code x} ;</li>
 *   <li>{@code steps.<x>.outputs…} (alias {@code results}, which needs a key) : what the step produced — the results
 *   a job published ({@code GRAAL_RUN_RESULTS}), the response of an HTTP/agent/inference/catalog step… A missing key
 *   is {@code null}, never an error ;</li>
 *   <li>{@code params.<name>} (parameters of the run), {@code item} / {@code item_index} (an item of a
 *   {@code for_each}), {@code run.id|name|logical_date}, {@code workflow.id|name}, {@code attempt},
 *   {@code response.status|body|headers} (HTTP step and sensor) ;</li>
 *   <li>{@code results.<key>…} and its alias {@code outputs…} (2026-11-05) : the results published by the job run of
 *   the step ITSELF, read by the {@code success_condition} of a job or script step only ({@link WorkflowDag}). The
 *   engine evaluates it with these roots REQUIRED ({@link Context#required()}) : a result it reads that is absent
 *   fails the evaluation instead of reading {@code null} ;</li>
 *   <li>a cited step must be an ANCESTOR (checked when the workflow is written, {@link WorkflowDag}) ;</li>
 *   <li>numbers compare by value ({@code 1 == 1.0}) ; {@code <}, {@code <=}, {@code >}, {@code >=} between two
 *   numbers or two strings only ; a lone operand must be a boolean. Otherwise the evaluation FAILS : never an
 *   implicit conversion.</li>
 * </ul>
 */
public final class WorkflowCondition {

    /** Longest expression. */
    public static final int MAX_LENGTH = 1024;
    /** Deepest nesting (parentheses, negations, functions). */
    public static final int MAX_DEPTH = 32;

    /** The roots an expression may read besides {@code steps}. */
    public static final Set<String> ROOTS = Set.of("params", "item", "item_index", "run", "workflow", "attempt", "response",
            "results", "outputs");

    /** The roots of the {@code success_condition} of a job or script step : the results of its own run (2026-11-05). */
    public static final Set<String> OWN_RESULTS = Set.of("results", "outputs");

    /** What an expression reads of a finished step. */
    public record Outcome(String status, Map<String, Object> results, String error) {
        public Outcome(String status, Map<String, Object> results) {
            this(status, results, null);
        }
    }

    /**
     * What an expression is evaluated against : the steps it cites and the other roots ({@link #ROOTS}). A missing
     * root reads as {@code null}, unless it is {@code required} : a read of a required root that finds nothing FAILS
     * ({@link IllegalArgumentException} « results.x is absent »).
     */
    public record Context(Map<String, Outcome> steps, Map<String, Object> roots, Set<String> required) {
        public Context {
            steps = steps == null ? Map.of() : steps;
            roots = roots == null ? Map.of() : roots;
            required = required == null ? Set.of() : required;
        }

        public Context(Map<String, Outcome> steps, Map<String, Object> roots) {
            this(steps, roots, Set.of());
        }

        public static Context of(Map<String, Outcome> steps) {
            return new Context(steps, Map.of());
        }
    }

    private final Node root;
    private final Set<String> steps;
    private final Set<String> roots;
    private final List<RootRef> reads;

    private WorkflowCondition(Node root, Set<String> steps, Set<String> roots, List<RootRef> reads) {
        this.root = root;
        this.steps = steps;
        this.roots = roots;
        this.reads = reads;
    }

    /** Parses the expression ; {@link IllegalArgumentException} saying where, when it is malformed. */
    public static WorkflowCondition parse(String expression) {
        Parser parser = parser(expression);
        Node root = parser.expr(0);
        if (!parser.atEnd()) {
            throw new IllegalArgumentException("élément inattendu : « " + parser.peek().text + " »");
        }
        return new WorkflowCondition(root, Collections.unmodifiableSet(parser.steps), Collections.unmodifiableSet(parser.roots),
                List.copyOf(parser.reads));
    }

    private static Parser parser(String expression) {
        if (expression == null || expression.isBlank()) {
            throw new IllegalArgumentException("expression vide");
        }
        if (expression.length() > MAX_LENGTH) {
            throw new IllegalArgumentException("expression de plus de " + MAX_LENGTH + " caractères");
        }
        return new Parser(tokenize(expression));
    }

    /** A single value (an operand of the grammar), for templates. */
    public static final class Value {
        private final Operand operand;
        private final Set<String> steps;
        private final Set<String> roots;

        private Value(Operand operand, Set<String> steps, Set<String> roots) {
            this.operand = operand;
            this.steps = steps;
            this.roots = roots;
        }

        public Object value(Context context) {
            return this.operand.value(context);
        }

        public Set<String> references() {
            return this.steps;
        }

        public Set<String> roots() {
            return this.roots;
        }
    }

    /** Parses ONE operand (a reference, a literal or {@code len(…)}) : the body of a {@code {{ … }}}. */
    public static Value parseValue(String expression) {
        Parser parser = parser(expression);
        Operand operand = parser.operand(0);
        if (!parser.atEnd()) {
            throw new IllegalArgumentException("élément inattendu : « " + parser.peek().text + " »");
        }
        return new Value(operand, Collections.unmodifiableSet(parser.steps), Collections.unmodifiableSet(parser.roots));
    }

    /** The cited steps. */
    public Set<String> references() {
        return this.steps;
    }

    /** The other roots read ({@link #ROOTS}). */
    public Set<String> roots() {
        return this.roots;
    }

    /** Evaluates ; {@link IllegalArgumentException} when a value does not fit the operation. */
    public boolean evaluate(Map<String, Outcome> outcomes) {
        return evaluate(Context.of(outcomes));
    }

    public boolean evaluate(Context context) {
        return this.root.test(context);
    }

    /**
     * What the expression reads of these roots, for a readable reason (2026-11-05) : {@code results.rows = 0, results.mode
     * = "full"}, each read once, in the order of the text ; an absent value says {@code absent}. Never fails.
     */
    public String describeReads(Context context, Set<String> ofRoots) {
        Set<String> seen = new LinkedHashSet<>();
        for (RootRef read : this.reads) {
            if (ofRoots.contains(read.root())) {
                seen.add(read.text() + " = " + show(walk(context.roots().get(read.root()), read.path())));
            }
        }
        String text = String.join(", ", seen);
        return text.length() > 512 ? text.substring(0, 512) + "…" : text;
    }

    private static String show(Object value) {
        Object v = normalize(value);
        if (v == null) {
            return "absent";
        }
        if (v instanceof BigDecimal number) {
            return number.toPlainString();
        }
        if (v instanceof String text) {
            return "\"" + (text.length() > 64 ? text.substring(0, 64) + "…" : text) + "\"";
        }
        if (v instanceof Map<?, ?> map) {
            return "{object of " + map.size() + " key(s)}";
        }
        if (v instanceof List<?> list) {
            return "[list of " + list.size() + "]";
        }
        return String.valueOf(v);
    }

    // ---------------------------------------------------------------- évaluation

    private interface Node {
        boolean test(Context context);
    }

    private interface Operand {
        Object value(Context context);
    }

    private record Or(List<Node> nodes) implements Node {
        public boolean test(Context context) {
            for (Node node : this.nodes) {
                if (node.test(context)) {
                    return true;
                }
            }
            return false;
        }
    }

    private record And(List<Node> nodes) implements Node {
        public boolean test(Context context) {
            for (Node node : this.nodes) {
                if (!node.test(context)) {
                    return false;
                }
            }
            return true;
        }
    }

    private record Not(Node node) implements Node {
        public boolean test(Context context) {
            return !this.node.test(context);
        }
    }

    private record Truth(Operand operand, String text) implements Node {
        public boolean test(Context context) {
            Object value = this.operand.value(context);
            if (value instanceof Boolean b) {
                return b;
            }
            throw new IllegalArgumentException("« " + this.text + " » ne vaut pas un booléen (" + describe(value) + ")");
        }
    }

    private record Compare(Operand left, String op, Operand right) implements Node {
        public boolean test(Context context) {
            Object l = normalize(this.left.value(context));
            Object r = normalize(this.right.value(context));
            switch (this.op) {
                case "==":
                    return equal(l, r);
                case "!=":
                    return !equal(l, r);
                default:
                    int c;
                    if (l instanceof BigDecimal a && r instanceof BigDecimal b) {
                        c = a.compareTo(b);
                    } else if (l instanceof String a && r instanceof String b) {
                        c = a.compareTo(b);
                    } else {
                        throw new IllegalArgumentException("« " + this.op + " » compare deux nombres ou deux chaînes, pas "
                                + describe(l) + " et " + describe(r));
                    }
                    return switch (this.op) {
                        case "<" -> c < 0;
                        case "<=" -> c <= 0;
                        case ">" -> c > 0;
                        default -> c >= 0;
                    };
            }
        }
    }

    private static boolean equal(Object l, Object r) {
        if (l instanceof BigDecimal a && r instanceof BigDecimal b) {
            return a.compareTo(b) == 0;
        }
        return Objects.equals(l, r);
    }

    private static Object normalize(Object value) {
        if (value instanceof BigDecimal) {
            return value;
        }
        if (value instanceof Number number) {
            try {
                return new BigDecimal(number.toString());
            } catch (NumberFormatException e) {
                return value; // NaN, infinity: never equal to a literal
            }
        }
        return value;
    }

    private static String describe(Object value) {
        if (value == null) {
            return "null";
        }
        if (value instanceof String) {
            return "une chaîne";
        }
        if (value instanceof Number) {
            return "un nombre";
        }
        if (value instanceof Boolean) {
            return "un booléen";
        }
        if (value instanceof Map) {
            return "un objet";
        }
        if (value instanceof List) {
            return "une liste";
        }
        return value.getClass().getSimpleName();
    }

    private record Literal(Object value) implements Operand {
        public Object value(Context context) {
            return this.value;
        }
    }

    /** A path segment : a key of an object, or an index of a list. */
    private record Segment(String key, Integer index) {
    }

    static Object walk(Object current, List<Segment> path) {
        for (Segment segment : path) {
            if (segment.index != null) {
                if (current instanceof List<?> list && segment.index >= 0 && segment.index < list.size()) {
                    current = list.get(segment.index);
                } else {
                    return null;
                }
            } else if (current instanceof Map<?, ?> map) {
                current = map.get(segment.key);
            } else {
                return null;
            }
        }
        return current;
    }

    private record StepRef(String step, String field, List<Segment> path) implements Operand {
        public Object value(Context context) {
            Outcome outcome = context.steps().get(this.step);
            if (outcome == null) {
                throw new IllegalArgumentException("l'étape « " + this.step + " » n'est pas terminée");
            }
            return switch (this.field) {
                case "status" -> outcome.status();
                case "error" -> outcome.error();
                default -> walk(outcome.results() == null ? Map.of() : outcome.results(), this.path);
            };
        }
    }

    private record RootRef(String root, List<Segment> path) implements Operand {
        public Object value(Context context) {
            Object value = walk(context.roots().get(this.root), this.path);
            if (value == null && context.required().contains(this.root)) {
                throw new IllegalArgumentException(text() + " is absent");
            }
            return value;
        }

        /** {@code results.rows}, {@code results["a b"]}, {@code outputs.files[0]}. */
        String text() {
            StringBuilder b = new StringBuilder(this.root);
            for (Segment segment : this.path) {
                if (segment.index() != null) {
                    b.append('[').append(segment.index()).append(']');
                } else if (segment.key().matches("[A-Za-z_][A-Za-z0-9_-]*")) {
                    b.append('.').append(segment.key());
                } else {
                    b.append("[\"").append(segment.key()).append("\"]");
                }
            }
            return b.toString();
        }
    }

    private record Length(Operand operand) implements Operand {
        public Object value(Context context) {
            Object value = this.operand.value(context);
            if (value == null) {
                return BigDecimal.ZERO;
            }
            if (value instanceof List<?> list) {
                return BigDecimal.valueOf(list.size());
            }
            if (value instanceof Map<?, ?> map) {
                return BigDecimal.valueOf(map.size());
            }
            if (value instanceof String text) {
                return BigDecimal.valueOf(text.length());
            }
            throw new IllegalArgumentException("len() mesure une liste, un objet ou une chaîne, pas " + describe(value));
        }
    }

    // ---------------------------------------------------------------- analyse

    private enum Kind { IDENT, STRING, NUMBER, OP, LPAREN, RPAREN, DOT, LBRACKET, RBRACKET }

    private record Token(Kind kind, String text, int at) {
    }

    private static List<Token> tokenize(String s) {
        List<Token> tokens = new ArrayList<>();
        int i = 0;
        while (i < s.length()) {
            char c = s.charAt(i);
            if (Character.isWhitespace(c)) {
                i++;
            } else if (c == '(' || c == ')' || c == '.' || c == '[' || c == ']') {
                Kind kind = switch (c) {
                    case '(' -> Kind.LPAREN;
                    case ')' -> Kind.RPAREN;
                    case '.' -> Kind.DOT;
                    case '[' -> Kind.LBRACKET;
                    default -> Kind.RBRACKET;
                };
                tokens.add(new Token(kind, String.valueOf(c), i));
                i++;
            } else if (c == '\'' || c == '"') {
                StringBuilder value = new StringBuilder();
                int start = i++;
                boolean closed = false;
                while (i < s.length()) {
                    char d = s.charAt(i++);
                    if (d == '\\' && i < s.length()) {
                        value.append(s.charAt(i++));
                    } else if (d == c) {
                        closed = true;
                        break;
                    } else {
                        value.append(d);
                    }
                }
                if (!closed) {
                    throw new IllegalArgumentException("chaîne non fermée à la position " + start);
                }
                tokens.add(new Token(Kind.STRING, value.toString(), start));
            } else if (Character.isDigit(c) || (c == '-' && i + 1 < s.length() && Character.isDigit(s.charAt(i + 1)))) {
                int start = i++;
                while (i < s.length() && (Character.isDigit(s.charAt(i)) || s.charAt(i) == '.')) {
                    i++;
                }
                String text = s.substring(start, i);
                try {
                    new BigDecimal(text);
                } catch (NumberFormatException e) {
                    throw new IllegalArgumentException("nombre illisible « " + text + " »");
                }
                tokens.add(new Token(Kind.NUMBER, text, start));
            } else if (Character.isLetter(c) || c == '_') {
                int start = i++;
                while (i < s.length() && (Character.isLetterOrDigit(s.charAt(i)) || s.charAt(i) == '_' || s.charAt(i) == '-')) {
                    i++;
                }
                tokens.add(new Token(Kind.IDENT, s.substring(start, i), start));
            } else {
                String two = i + 1 < s.length() ? s.substring(i, i + 2) : "";
                if (List.of("==", "!=", "<=", ">=", "&&", "||").contains(two)) {
                    tokens.add(new Token(Kind.OP, two, i));
                    i += 2;
                } else if (c == '<' || c == '>' || c == '!') {
                    tokens.add(new Token(Kind.OP, String.valueOf(c), i));
                    i++;
                } else {
                    throw new IllegalArgumentException("caractère inattendu « " + c + " » à la position " + i);
                }
            }
        }
        return tokens;
    }

    private static final class Parser {
        private final List<Token> tokens;
        private int at;
        private final Set<String> steps = new LinkedHashSet<>();
        private final Set<String> roots = new LinkedHashSet<>();
        private final List<RootRef> reads = new ArrayList<>();

        Parser(List<Token> tokens) {
            this.tokens = tokens;
        }

        boolean atEnd() {
            return this.at >= this.tokens.size();
        }

        Token peek() {
            if (atEnd()) {
                throw new IllegalArgumentException("expression incomplète");
            }
            return this.tokens.get(this.at);
        }

        boolean accept(Kind kind, String text) {
            if (!atEnd() && this.tokens.get(this.at).kind == kind && (text == null || text.equals(this.tokens.get(this.at).text))) {
                this.at++;
                return true;
            }
            return false;
        }

        Token expect(Kind kind, String what) {
            Token token = peek();
            if (token.kind != kind) {
                throw new IllegalArgumentException(what + " attendu à la position " + token.at + ", trouvé « " + token.text + " »");
            }
            this.at++;
            return token;
        }

        private static void depth(int depth) {
            if (depth > MAX_DEPTH) {
                throw new IllegalArgumentException("expression imbriquée sur plus de " + MAX_DEPTH + " niveaux");
            }
        }

        Node expr(int depth) {
            depth(depth);
            List<Node> nodes = new ArrayList<>();
            nodes.add(and(depth));
            while (accept(Kind.OP, "||")) {
                nodes.add(and(depth));
            }
            return nodes.size() == 1 ? nodes.getFirst() : new Or(List.copyOf(nodes));
        }

        Node and(int depth) {
            List<Node> nodes = new ArrayList<>();
            nodes.add(unary(depth));
            while (accept(Kind.OP, "&&")) {
                nodes.add(unary(depth));
            }
            return nodes.size() == 1 ? nodes.getFirst() : new And(List.copyOf(nodes));
        }

        Node unary(int depth) {
            depth(depth);
            if (accept(Kind.OP, "!")) {
                return new Not(unary(depth + 1));
            }
            if (accept(Kind.LPAREN, null)) {
                Node inner = expr(depth + 1);
                expect(Kind.RPAREN, "« ) »");
                return inner;
            }
            int start = this.at;
            Operand left = operand(depth);
            if (!atEnd() && peek().kind == Kind.OP && List.of("==", "!=", "<", "<=", ">", ">=").contains(peek().text)) {
                String op = this.tokens.get(this.at++).text;
                return new Compare(left, op, operand(depth));
            }
            return new Truth(left, text(start, this.at));
        }

        private String text(int from, int to) {
            StringBuilder b = new StringBuilder();
            for (int i = from; i < to; i++) {
                b.append(this.tokens.get(i).text);
            }
            return b.toString();
        }

        Operand operand(int depth) {
            depth(depth);
            Token token = peek();
            switch (token.kind) {
                case STRING:
                    this.at++;
                    return new Literal(token.text);
                case NUMBER:
                    this.at++;
                    return new Literal(new BigDecimal(token.text));
                case IDENT:
                    this.at++;
                    return switch (token.text) {
                        case "true" -> new Literal(Boolean.TRUE);
                        case "false" -> new Literal(Boolean.FALSE);
                        case "null" -> new Literal(null);
                        case "steps" -> stepRef();
                        case "len" -> {
                            expect(Kind.LPAREN, "« ( »");
                            Operand inner = operand(depth + 1);
                            expect(Kind.RPAREN, "« ) »");
                            yield new Length(inner);
                        }
                        default -> {
                            if (!ROOTS.contains(token.text)) {
                                throw new IllegalArgumentException("nom inconnu « " + token.text + " » à la position " + token.at
                                        + " (attendu : steps, params, item, item_index, run, workflow, attempt, response, results, outputs, len, true, false, null)");
                            }
                            yield rootRef(token.text);
                        }
                    };
                default:
                    throw new IllegalArgumentException("opérande attendu à la position " + token.at + ", trouvé « " + token.text + " »");
            }
        }

        private boolean atSegment() {
            return !atEnd() && (peek().kind == Kind.DOT || peek().kind == Kind.LBRACKET);
        }

        private Segment segment() {
            if (accept(Kind.DOT, null)) {
                return new Segment(expect(Kind.IDENT, "un nom").text, null);
            }
            if (accept(Kind.LBRACKET, null)) {
                Token token = peek();
                Segment segment;
                if (token.kind == Kind.NUMBER) {
                    this.at++;
                    try {
                        segment = new Segment(null, Integer.parseInt(token.text));
                    } catch (NumberFormatException e) {
                        throw new IllegalArgumentException("indice illisible « " + token.text + " »");
                    }
                } else {
                    segment = new Segment(expect(Kind.STRING, "une chaîne").text, null);
                }
                expect(Kind.RBRACKET, "« ] »");
                return segment;
            }
            Token token = peek();
            throw new IllegalArgumentException("« . » ou « [ » attendu à la position " + token.at + ", trouvé « " + token.text + " »");
        }

        private String name(Segment segment) {
            if (segment.key == null) {
                throw new IllegalArgumentException("un nom est attendu, pas un indice");
            }
            return segment.key;
        }

        private List<Segment> path() {
            List<Segment> path = new ArrayList<>();
            while (atSegment()) {
                path.add(segment());
            }
            return List.copyOf(path);
        }

        Operand stepRef() {
            String step = name(segment());
            this.steps.add(step);
            String field = name(segment());
            switch (field) {
                case "status", "error":
                    return new StepRef(step, field, List.of());
                case "results": {
                    List<Segment> path = path();
                    if (path.isEmpty()) {
                        throw new IllegalArgumentException("steps." + step + ".results : une clé est attendue");
                    }
                    return new StepRef(step, field, path);
                }
                case "outputs":
                    return new StepRef(step, field, path());
                default:
                    throw new IllegalArgumentException("steps." + step + "." + field + " : seuls status, error, outputs et results existent");
            }
        }

        Operand rootRef(String root) {
            this.roots.add(root);
            List<Segment> path = path();
            if (path.isEmpty() && Set.of("params", "run", "workflow", "response", "results").contains(root)) {
                throw new IllegalArgumentException(root + " : une clé est attendue");
            }
            RootRef ref = new RootRef(root, path);
            this.reads.add(ref);
            return ref;
        }
    }
}
