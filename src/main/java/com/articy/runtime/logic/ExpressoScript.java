package com.articy.runtime.logic;

import com.articy.runtime.model.ArticyObject;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * A compiled Expresso script: lexer, parser and tree-walking evaluator.
 *
 * <p>This replaces Apache JEXL. JEXL cannot run on the ahead-of-time compiled console and Xbox/UWP
 * targets because its interpreter is built on reflection, {@code MethodHandle}s,
 * {@code java.beans} introspection and {@code AccessController}, none of which exist in the
 * stripped-down class library those targets provide. Articy only needs a small expression language,
 * so a purpose-built evaluator is both portable and far easier to reason about than a general
 * scripting engine running with unrestricted permissions.
 *
 * <p>The accepted grammar is what {@link ExpressoEngine#preprocess(String)} produces:
 * {@code ;}-separated statements of assignments, compound assignments, comparisons, logical and
 * arithmetic operators, literals, dotted variable paths, and calls — either unqualified built-ins
 * or {@code articy.invokeCustomMethod('name', ...)}. {@code if}/{@code else} and {@code return} are
 * supported because the preprocessor deliberately leaves those keywords intact. Loops are not:
 * articy conditions and instructions do not use them, and refusing them keeps a malformed script
 * from hanging the game.
 *
 * <p>The script value is the value of the last evaluated statement, matching JEXL, which is how
 * {@link ExpressoEngine#evaluateCondition} decides a condition's outcome.
 */
public final class ExpressoScript {

    private final Node root;

    private ExpressoScript(Node root) {
        this.root = root;
    }

    /** Parses {@code source}. Throws {@link ExpressoException} if it is not valid Expresso. */
    public static ExpressoScript compile(String source) {
        List<Token> tokens = Lexer.tokenize(source == null ? "" : source);
        Parser parser = new Parser(tokens);
        Node program = parser.parseProgram();
        return new ExpressoScript(program);
    }

    /** Evaluates the script, returning the value of its last statement (possibly {@code null}). */
    public Object execute(ExpressoContext context) {
        try {
            return root.eval(context);
        } catch (ReturnSignal signal) {
            return signal.value;
        }
    }

    // ------------------------------------------------------------------
    // Lexing
    // ------------------------------------------------------------------

    private enum Kind { NUMBER, STRING, IDENT, OP, EOF }

    private static final class Token {
        final Kind kind;
        final String text;
        final Object value;
        final int position;

        Token(Kind kind, String text, Object value, int position) {
            this.kind = kind;
            this.text = text;
            this.value = value;
            this.position = position;
        }

        boolean isOp(String op) {
            return kind == Kind.OP && text.equals(op);
        }

        boolean isIdent(String name) {
            return kind == Kind.IDENT && text.equals(name);
        }

        @Override
        public String toString() {
            return kind == Kind.EOF ? "end of script" : ("'" + text + "'");
        }
    }

    private static final class Lexer {

        /**
         * Multi-character operators, longest first so that greedy matching never splits {@code <=}
         * into {@code <} and {@code =}.
         */
        private static final String[] OPERATORS = {
                "&&", "||", "==", "!=", "<=", ">=", "+=", "-=", "*=", "/=", "%=",
                "(", ")", "[", "]", "{", "}", ".", ",", ";", "?", ":",
                "=", "<", ">", "+", "-", "*", "/", "%", "!"
        };

        static List<Token> tokenize(String src) {
            List<Token> tokens = new ArrayList<Token>();
            int i = 0;
            int n = src.length();
            while (i < n) {
                char c = src.charAt(i);

                if (c == ' ' || c == '\t' || c == '\r' || c == '\n' || c == '\f') {
                    i++;
                    continue;
                }

                // Comments survive preprocessing inside masked segments; skip them defensively.
                if (c == '/' && i + 1 < n && src.charAt(i + 1) == '/') {
                    while (i < n && src.charAt(i) != '\n') {
                        i++;
                    }
                    continue;
                }
                if (c == '/' && i + 1 < n && src.charAt(i + 1) == '*') {
                    int end = src.indexOf("*/", i + 2);
                    i = end < 0 ? n : end + 2;
                    continue;
                }

                if (c == '\'' || c == '"') {
                    int start = i;
                    StringBuilder sb = new StringBuilder();
                    char quote = c;
                    i++;
                    boolean closed = false;
                    while (i < n) {
                        char ch = src.charAt(i++);
                        if (ch == '\\' && i < n) {
                            char esc = src.charAt(i++);
                            switch (esc) {
                                case 'n': sb.append('\n'); break;
                                case 't': sb.append('\t'); break;
                                case 'r': sb.append('\r'); break;
                                case '\\': sb.append('\\'); break;
                                case '\'': sb.append('\''); break;
                                case '"': sb.append('"'); break;
                                default: sb.append(esc); break;
                            }
                            continue;
                        }
                        if (ch == quote) {
                            closed = true;
                            break;
                        }
                        sb.append(ch);
                    }
                    if (!closed) {
                        throw new ExpressoException("Unterminated string literal at offset " + start);
                    }
                    tokens.add(new Token(Kind.STRING, sb.toString(), sb.toString(), start));
                    continue;
                }

                if (isDigit(c) || (c == '.' && i + 1 < n && isDigit(src.charAt(i + 1)))) {
                    int start = i;
                    boolean fractional = false;
                    while (i < n) {
                        char ch = src.charAt(i);
                        if (isDigit(ch)) {
                            i++;
                        } else if (ch == '.' && !fractional) {
                            fractional = true;
                            i++;
                        } else if ((ch == 'e' || ch == 'E') && i + 1 < n
                                && (isDigit(src.charAt(i + 1)) || src.charAt(i + 1) == '-'
                                    || src.charAt(i + 1) == '+')) {
                            fractional = true;
                            i += 2;
                        } else {
                            break;
                        }
                    }
                    String text = src.substring(start, i);
                    Object value;
                    if (fractional) {
                        value = Double.valueOf(Double.parseDouble(text));
                    } else {
                        long asLong = Long.parseLong(text);
                        value = (asLong >= Integer.MIN_VALUE && asLong <= Integer.MAX_VALUE)
                                ? (Object) Integer.valueOf((int) asLong)
                                : (Object) Long.valueOf(asLong);
                    }
                    tokens.add(new Token(Kind.NUMBER, text, value, start));
                    continue;
                }

                if (isIdentStart(c)) {
                    int start = i;
                    while (i < n && isIdentPart(src.charAt(i))) {
                        i++;
                    }
                    String text = src.substring(start, i);
                    tokens.add(new Token(Kind.IDENT, text, null, start));
                    continue;
                }

                String op = matchOperator(src, i);
                if (op == null) {
                    throw new ExpressoException(
                            "Unexpected character '" + c + "' at offset " + i);
                }
                tokens.add(new Token(Kind.OP, op, null, i));
                i += op.length();
            }
            tokens.add(new Token(Kind.EOF, "", null, n));
            return tokens;
        }

        private static String matchOperator(String src, int at) {
            for (String op : OPERATORS) {
                if (src.startsWith(op, at)) {
                    return op;
                }
            }
            return null;
        }

        private static boolean isDigit(char c) {
            return c >= '0' && c <= '9';
        }

        private static boolean isIdentStart(char c) {
            return c == '_' || (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z');
        }

        private static boolean isIdentPart(char c) {
            return isIdentStart(c) || isDigit(c);
        }
    }

    // ------------------------------------------------------------------
    // Parsing
    // ------------------------------------------------------------------

    private static final class Parser {

        private final List<Token> tokens;
        private int index;

        Parser(List<Token> tokens) {
            this.tokens = tokens;
        }

        Node parseProgram() {
            Node body = parseStatements();
            expectEof();
            return body;
        }

        private void expectEof() {
            if (peek().kind != Kind.EOF) {
                throw new ExpressoException("Unexpected " + peek() + " at offset " + peek().position);
            }
        }

        private Node parseStatements() {
            List<Node> statements = new ArrayList<Node>();
            while (true) {
                while (peek().isOp(";")) {
                    next();
                }
                if (peek().kind == Kind.EOF || peek().isOp("}")) {
                    break;
                }
                statements.add(parseStatement());
                if (peek().isOp(";")) {
                    continue;
                }
                // A statement that is not followed by ';' must be the last one; anything else is a
                // syntax error rather than an implicit break, matching the previous JEXL behaviour.
                break;
            }
            if (statements.size() == 1) {
                return statements.get(0);
            }
            return new BlockNode(statements);
        }

        private Node parseStatement() {
            Token token = peek();
            if (token.isIdent("if")) {
                return parseIf();
            }
            if (token.isIdent("return")) {
                next();
                if (peek().isOp(";") || peek().kind == Kind.EOF || peek().isOp("}")) {
                    return new ReturnNode(null);
                }
                return new ReturnNode(parseExpression());
            }
            return parseExpression();
        }

        private Node parseIf() {
            next(); // 'if'
            expectOp("(");
            Node condition = parseExpression();
            expectOp(")");
            Node then = parseBlockOrStatement();
            Node otherwise = null;
            if (peek().isIdent("else")) {
                next();
                otherwise = peek().isIdent("if") ? parseIf() : parseBlockOrStatement();
            }
            return new IfNode(condition, then, otherwise);
        }

        private Node parseBlockOrStatement() {
            if (peek().isOp("{")) {
                next();
                Node body = parseStatements();
                expectOp("}");
                return body;
            }
            Node statement = parseStatement();
            if (peek().isOp(";")) {
                next();
            }
            return statement;
        }

        private Node parseExpression() {
            return parseAssignment();
        }

        private Node parseAssignment() {
            Node left = parseTernary();
            Token token = peek();
            if (token.kind == Kind.OP && isAssignmentOp(token.text)) {
                next();
                Node value = parseAssignment();
                if (!(left instanceof Assignable)) {
                    throw new ExpressoException(
                            "Left side of '" + token.text + "' is not assignable");
                }
                return new AssignNode((Assignable) left, token.text, value);
            }
            return left;
        }

        private static boolean isAssignmentOp(String op) {
            return "=".equals(op) || "+=".equals(op) || "-=".equals(op)
                    || "*=".equals(op) || "/=".equals(op) || "%=".equals(op);
        }

        private Node parseTernary() {
            Node condition = parseOr();
            if (peek().isOp("?")) {
                next();
                Node whenTrue = parseExpression();
                expectOp(":");
                Node whenFalse = parseTernary();
                return new TernaryNode(condition, whenTrue, whenFalse);
            }
            return condition;
        }

        private Node parseOr() {
            Node left = parseAnd();
            while (peek().isOp("||")) {
                next();
                left = new LogicalNode(left, parseAnd(), false);
            }
            return left;
        }

        private Node parseAnd() {
            Node left = parseEquality();
            while (peek().isOp("&&")) {
                next();
                left = new LogicalNode(left, parseEquality(), true);
            }
            return left;
        }

        private Node parseEquality() {
            Node left = parseRelational();
            while (peek().isOp("==") || peek().isOp("!=")) {
                String op = next().text;
                left = new BinaryNode(op, left, parseRelational());
            }
            return left;
        }

        private Node parseRelational() {
            Node left = parseAdditive();
            while (peek().isOp("<") || peek().isOp("<=") || peek().isOp(">") || peek().isOp(">=")) {
                String op = next().text;
                left = new BinaryNode(op, left, parseAdditive());
            }
            return left;
        }

        private Node parseAdditive() {
            Node left = parseMultiplicative();
            while (peek().isOp("+") || peek().isOp("-")) {
                String op = next().text;
                left = new BinaryNode(op, left, parseMultiplicative());
            }
            return left;
        }

        private Node parseMultiplicative() {
            Node left = parseUnary();
            while (peek().isOp("*") || peek().isOp("/") || peek().isOp("%")) {
                String op = next().text;
                left = new BinaryNode(op, left, parseUnary());
            }
            return left;
        }

        private Node parseUnary() {
            Token token = peek();
            if (token.isOp("!") || token.isOp("-") || token.isOp("+")) {
                next();
                return new UnaryNode(token.text, parseUnary());
            }
            return parsePostfix();
        }

        private Node parsePostfix() {
            Node node = parsePrimary();
            while (true) {
                if (peek().isOp(".")) {
                    next();
                    Token name = next();
                    if (name.kind != Kind.IDENT) {
                        throw new ExpressoException(
                                "Expected a property name after '.' but got " + name);
                    }
                    if (peek().isOp("(")) {
                        node = new CallNode(node, name.text, parseArguments());
                    } else {
                        node = new MemberNode(node, name.text);
                    }
                    continue;
                }
                if (peek().isOp("[")) {
                    next();
                    Node index = parseExpression();
                    expectOp("]");
                    node = new IndexNode(node, index);
                    continue;
                }
                if (peek().isOp("(")) {
                    if (!(node instanceof IdentifierNode)) {
                        throw new ExpressoException("Only named functions can be called");
                    }
                    node = new CallNode(null, ((IdentifierNode) node).name, parseArguments());
                    continue;
                }
                return node;
            }
        }

        private List<Node> parseArguments() {
            expectOp("(");
            List<Node> args = new ArrayList<Node>();
            if (peek().isOp(")")) {
                next();
                return args;
            }
            while (true) {
                args.add(parseExpression());
                if (peek().isOp(",")) {
                    next();
                    continue;
                }
                expectOp(")");
                return args;
            }
        }

        private Node parsePrimary() {
            Token token = next();
            switch (token.kind) {
                case NUMBER:
                case STRING:
                    return new LiteralNode(token.value);
                case IDENT:
                    if ("true".equals(token.text)) {
                        return new LiteralNode(Boolean.TRUE);
                    }
                    if ("false".equals(token.text)) {
                        return new LiteralNode(Boolean.FALSE);
                    }
                    if ("null".equals(token.text)) {
                        return new LiteralNode(null);
                    }
                    return new IdentifierNode(token.text);
                case OP:
                    if ("(".equals(token.text)) {
                        Node inner = parseExpression();
                        expectOp(")");
                        return inner;
                    }
                    break;
                default:
                    break;
            }
            throw new ExpressoException("Unexpected " + token + " at offset " + token.position);
        }

        private void expectOp(String op) {
            Token token = next();
            if (!token.isOp(op)) {
                throw new ExpressoException(
                        "Expected '" + op + "' but got " + token + " at offset " + token.position);
            }
        }

        private Token peek() {
            return tokens.get(index);
        }

        private Token next() {
            return tokens.get(index++);
        }
    }

    // ------------------------------------------------------------------
    // Syntax tree
    // ------------------------------------------------------------------

    private abstract static class Node {
        abstract Object eval(ExpressoContext context);
    }

    /** A node that can appear on the left of an assignment. */
    private interface Assignable {
        Object read(ExpressoContext context);

        void write(ExpressoContext context, Object value);
    }

    private static final class BlockNode extends Node {
        private final List<Node> statements;

        BlockNode(List<Node> statements) {
            this.statements = statements;
        }

        @Override
        Object eval(ExpressoContext context) {
            Object last = null;
            for (int i = 0; i < statements.size(); i++) {
                last = statements.get(i).eval(context);
            }
            return last;
        }
    }

    private static final class LiteralNode extends Node {
        private final Object value;

        LiteralNode(Object value) {
            this.value = value;
        }

        @Override
        Object eval(ExpressoContext context) {
            return value;
        }
    }

    private static final class IdentifierNode extends Node implements Assignable {
        private final String name;

        IdentifierNode(String name) {
            this.name = name;
        }

        @Override
        Object eval(ExpressoContext context) {
            return context.get(name);
        }

        @Override
        public Object read(ExpressoContext context) {
            // A compound assignment to a not-yet-defined local starts from null rather than failing.
            return context.has(name) ? context.get(name) : null;
        }

        @Override
        public void write(ExpressoContext context, Object value) {
            context.set(name, value);
        }
    }

    private static final class MemberNode extends Node implements Assignable {
        private final Node target;
        private final String name;

        MemberNode(Node target, String name) {
            this.target = target;
            this.name = name;
        }

        @Override
        Object eval(ExpressoContext context) {
            return read(context);
        }

        @Override
        public Object read(ExpressoContext context) {
            return readMember(target.eval(context), name);
        }

        @Override
        public void write(ExpressoContext context, Object value) {
            writeMember(target.eval(context), name, value);
        }
    }

    private static final class IndexNode extends Node implements Assignable {
        private final Node target;
        private final Node index;

        IndexNode(Node target, Node index) {
            this.target = target;
            this.index = index;
        }

        @Override
        Object eval(ExpressoContext context) {
            return read(context);
        }

        @Override
        public Object read(ExpressoContext context) {
            return readMember(target.eval(context), ExpressoOps.str(index.eval(context)));
        }

        @Override
        public void write(ExpressoContext context, Object value) {
            writeMember(target.eval(context), ExpressoOps.str(index.eval(context)), value);
        }
    }

    private static final class UnaryNode extends Node {
        private final String op;
        private final Node operand;

        UnaryNode(String op, Node operand) {
            this.op = op;
            this.operand = operand;
        }

        @Override
        Object eval(ExpressoContext context) {
            Object value = operand.eval(context);
            if ("!".equals(op)) {
                return Boolean.valueOf(!ExpressoOps.truthy(value));
            }
            if ("-".equals(op)) {
                return ExpressoOps.negate(value);
            }
            return value;
        }
    }

    private static final class BinaryNode extends Node {
        private final String op;
        private final Node left;
        private final Node right;

        BinaryNode(String op, Node left, Node right) {
            this.op = op;
            this.left = left;
            this.right = right;
        }

        @Override
        Object eval(ExpressoContext context) {
            Object l = left.eval(context);
            Object r = right.eval(context);
            return apply(op, l, r);
        }
    }

    private static final class LogicalNode extends Node {
        private final Node left;
        private final Node right;
        private final boolean isAnd;

        LogicalNode(Node left, Node right, boolean isAnd) {
            this.left = left;
            this.right = right;
            this.isAnd = isAnd;
        }

        @Override
        Object eval(ExpressoContext context) {
            boolean l = ExpressoOps.truthy(left.eval(context));
            if (isAnd) {
                // Short-circuit, so a guard like "obj != null && obj.x > 0" is safe.
                return l ? Boolean.valueOf(ExpressoOps.truthy(right.eval(context))) : Boolean.FALSE;
            }
            return l ? Boolean.TRUE : Boolean.valueOf(ExpressoOps.truthy(right.eval(context)));
        }
    }

    private static final class TernaryNode extends Node {
        private final Node condition;
        private final Node whenTrue;
        private final Node whenFalse;

        TernaryNode(Node condition, Node whenTrue, Node whenFalse) {
            this.condition = condition;
            this.whenTrue = whenTrue;
            this.whenFalse = whenFalse;
        }

        @Override
        Object eval(ExpressoContext context) {
            return ExpressoOps.truthy(condition.eval(context))
                    ? whenTrue.eval(context)
                    : whenFalse.eval(context);
        }
    }

    private static final class IfNode extends Node {
        private final Node condition;
        private final Node then;
        private final Node otherwise;

        IfNode(Node condition, Node then, Node otherwise) {
            this.condition = condition;
            this.then = then;
            this.otherwise = otherwise;
        }

        @Override
        Object eval(ExpressoContext context) {
            if (ExpressoOps.truthy(condition.eval(context))) {
                return then.eval(context);
            }
            return otherwise != null ? otherwise.eval(context) : null;
        }
    }

    private static final class ReturnNode extends Node {
        private final Node value;

        ReturnNode(Node value) {
            this.value = value;
        }

        @Override
        Object eval(ExpressoContext context) {
            throw new ReturnSignal(value == null ? null : value.eval(context));
        }
    }

    private static final class AssignNode extends Node {
        private final Assignable target;
        private final String op;
        private final Node value;

        AssignNode(Assignable target, String op, Node value) {
            this.target = target;
            this.op = op;
            this.value = value;
        }

        @Override
        Object eval(ExpressoContext context) {
            Object result;
            if ("=".equals(op)) {
                result = value.eval(context);
            } else {
                String arithmetic = op.substring(0, 1);
                result = apply(arithmetic, target.read(context), value.eval(context));
            }
            target.write(context, result);
            return result;
        }
    }

    private static final class CallNode extends Node {
        /** {@code null} for an unqualified built-in call, i.e. JEXL's null namespace. */
        private final Node target;
        private final String name;
        private final List<Node> arguments;

        CallNode(Node target, String name, List<Node> arguments) {
            this.target = target;
            this.name = name;
            this.arguments = arguments;
        }

        @Override
        Object eval(ExpressoContext context) {
            Object receiver = target != null ? target.eval(context) : context.getDefaultNamespace();
            if (!(receiver instanceof ExpressoBuiltins)) {
                throw new ExpressoException("Cannot call '" + name + "' on "
                        + (receiver == null ? "null" : receiver.getClass().getSimpleName()));
            }
            Object[] args = new Object[arguments.size()];
            for (int i = 0; i < args.length; i++) {
                args[i] = arguments.get(i).eval(context);
            }
            return ExpressoBuiltinsDispatch.invoke((ExpressoBuiltins) receiver, name, args);
        }
    }

    /** Unwinds a {@code return} to {@link #execute(ExpressoContext)}. */
    private static final class ReturnSignal extends RuntimeException {
        private static final long serialVersionUID = 1L;
        final Object value;

        ReturnSignal(Object value) {
            super(null, null, false, false);
            this.value = value;
        }
    }

    // ------------------------------------------------------------------
    // Shared evaluation helpers
    // ------------------------------------------------------------------

    private static Object apply(String op, Object l, Object r) {
        if ("+".equals(op)) return ExpressoOps.add(l, r);
        if ("-".equals(op)) return ExpressoOps.subtract(l, r);
        if ("*".equals(op)) return ExpressoOps.multiply(l, r);
        if ("/".equals(op)) return ExpressoOps.divide(l, r);
        if ("%".equals(op)) return ExpressoOps.modulo(l, r);
        if ("==".equals(op)) return Boolean.valueOf(ExpressoOps.equal(l, r));
        if ("!=".equals(op)) return Boolean.valueOf(!ExpressoOps.equal(l, r));
        if ("<".equals(op)) return Boolean.valueOf(ExpressoOps.compare(l, r, op) < 0);
        if ("<=".equals(op)) return Boolean.valueOf(ExpressoOps.compare(l, r, op) <= 0);
        if (">".equals(op)) return Boolean.valueOf(ExpressoOps.compare(l, r, op) > 0);
        if (">=".equals(op)) return Boolean.valueOf(ExpressoOps.compare(l, r, op) >= 0);
        throw new ExpressoException("Unsupported operator '" + op + "'");
    }

    /**
     * Reads {@code name} off {@code target}.
     *
     * <p>Variable sets are exposed as maps, so {@code Namespace.Variable} is a map lookup. Articy
     * objects additionally support their own property paths, which is what {@code self.SomeProperty}
     * means. Anything else is a script error: unlike JEXL there is deliberately no reflective
     * fallback onto arbitrary host getters.
     */
    private static Object readMember(Object target, String name) {
        if (target instanceof Map) {
            return ((Map<?, ?>) target).get(name);
        }
        if (target instanceof ArticyObject) {
            return ((ArticyObject) target).getProperty(name);
        }
        if (target == null) {
            throw new ExpressoException("Cannot read '" + name + "' from null");
        }
        throw new ExpressoException("Cannot read '" + name + "' from a "
                + target.getClass().getSimpleName());
    }

    @SuppressWarnings("unchecked")
    private static void writeMember(Object target, String name, Object value) {
        if (target instanceof Map) {
            // Variable sets are wrapped so this routes through the variable manager's type checks.
            ((Map<String, Object>) target).put(name, value);
            return;
        }
        if (target instanceof ArticyObject) {
            ((ArticyObject) target).setProperty(name, value);
            return;
        }
        if (target == null) {
            throw new ExpressoException("Cannot assign '" + name + "' on null");
        }
        throw new ExpressoException("Cannot assign '" + name + "' on a "
                + target.getClass().getSimpleName());
    }
}
