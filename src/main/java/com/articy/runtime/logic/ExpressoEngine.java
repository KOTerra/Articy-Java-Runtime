package com.articy.runtime.logic;

import com.articy.runtime.core.ArticyDatabase;
import com.articy.runtime.core.ObjectDefinition;
import com.articy.runtime.core.SeenCounterStore;

import org.apache.commons.jexl3.*;
import org.apache.commons.jexl3.introspection.JexlPermissions;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.AbstractMap;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.Deque;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Evaluates Articy Expresso scripts (conditions and instructions) on top of JEXL.
 *
 * <p>Responsibilities:
 * <ul>
 *   <li>Literal- and comment-aware preprocessing (see {@link ScriptTokenizer}) using placeholders
 *       so rewrites work across segment boundaries without touching string literals or comments.</li>
 *   <li>The full Expresso built-in library via {@link ExpressoBuiltins}, resolved as a real JEXL
 *       namespace functor rather than textual substitution.</li>
 *   <li>Re-entrant, thread-safe variable context tracking via a thread-local stack so
 *       {@link IScriptMethodProvider#isShadowState()} always sees the active evaluation context.</li>
 *   <li>Crash isolation: neither {@link #evaluateCondition} nor {@link #executeInstruction} ever
 *       throws for a malformed or failing script (JVM {@link Error}s propagate).</li>
 *   <li>Restrictive {@link JexlPermissions} allowlist blocking reflection, runtime, and I/O.</li>
 * </ul>
 */
public class ExpressoEngine {

    private static final String IDENTIFIER = "[a-zA-Z_][a-zA-Z0-9_]*";
    /** Namespace-aware dotted path, e.g. {@code GameState.playerLevel} (whitespace around dots ok). */
    private static final String PATH =
            "[a-zA-Z_][a-zA-Z0-9_]*(?:\\s*\\.\\s*[a-zA-Z_][a-zA-Z0-9_]*)*";

    private static final Set<String> RESERVED = new HashSet<String>(Arrays.asList(
            "if", "while", "for", "else", "switch", "return", "true", "false",
            "null", "new", "var", "function", "do", "break", "continue",
            "not", "empty", "size"));

    private static final Set<String> BUILTINS = new HashSet<String>(Arrays.asList(
            "getObj", "getProp", "setProp", "incrementProp", "decrementProp",
            "isPropInRange", "isInRange", "getSeenCounter", "setSeenCounter",
            "resetAllSeenCounters", "random", "print", "fallback", "once", "limit"));

    private static final Pattern PRE_INC =
            Pattern.compile("(?<![a-zA-Z0-9_.)\\]])\\+\\+\\s*(" + PATH + ")");
    private static final Pattern PRE_DEC =
            Pattern.compile("(?<![a-zA-Z0-9_.)\\]])--\\s*(" + PATH + ")");
    private static final Pattern POST_INC =
            Pattern.compile("(" + PATH + ")\\s*\\+\\+(?![a-zA-Z0-9_(])");
    private static final Pattern POST_DEC =
            Pattern.compile("(" + PATH + ")\\s*--(?![a-zA-Z0-9_(])");
    private static final Pattern BINARY_MINUS_NEG =
            Pattern.compile("([a-zA-Z0-9_.)\\]])--(?=[a-zA-Z0-9_(])");

    // --- seenCounter / seen / unseen pseudo-value rewrites (CODE segments only) ---
    private static final Pattern SEEN_COUNTER_PRE_INC =
            Pattern.compile("(?<![a-zA-Z0-9_.)\\]])\\+\\+\\s*seenCounter(?![\\w.])");
    private static final Pattern SEEN_COUNTER_POST_INC =
            Pattern.compile("(?<![\\w.])seenCounter\\s*\\+\\+(?![a-zA-Z0-9_(])");
    private static final Pattern SEEN_COUNTER_PRE_DEC =
            Pattern.compile("(?<![a-zA-Z0-9_.)\\]])--\\s*seenCounter(?![\\w.])");
    private static final Pattern SEEN_COUNTER_POST_DEC =
            Pattern.compile("(?<![\\w.])seenCounter\\s*--(?![a-zA-Z0-9_(])");
    private static final Pattern SEEN_COUNTER_COMPOUND =
            Pattern.compile("(?<![\\w.])seenCounter\\s*([-+*/%])=(?!=)\\s*([^;\\n]+)");
    private static final Pattern SEEN_COUNTER_ASSIGN =
            Pattern.compile("(?<![\\w.])seenCounter\\s*=(?!=)\\s*([^;\\n]+)");
    private static final Pattern SEEN_COUNTER_READ =
            Pattern.compile("(?<![\\w.])seenCounter(?![\\w.])");
    private static final Pattern SEEN_READ =
            Pattern.compile("(?<![\\w.])seen(?![\\w.])");
    private static final Pattern UNSEEN_READ =
            Pattern.compile("(?<![\\w.])unseen(?![\\w.])");

    // --- uppercase logical operator synonyms (CODE segments only) ---
    private static final Pattern AND_OP = Pattern.compile("(?<![\\w.])AND(?![\\w.])");
    private static final Pattern OR_OP = Pattern.compile("(?<![\\w.])OR(?![\\w.])");
    private static final Pattern XOR_OP = Pattern.compile("(?<![\\w.])XOR(?![\\w.])");
    private static final Pattern NOT_OP = Pattern.compile("(?<![\\w.])NOT(?![\\w.])");

    private static final Pattern CALL_ARGS =
            Pattern.compile("(?<![a-zA-Z0-9_.])(" + IDENTIFIER + ")\\s*\\(");

    private static final int PREPROCESS_CACHE_MAX = 2048;
    private static final Map<String, String> PREPROCESS_CACHE = Collections.synchronizedMap(
            new LinkedHashMap<String, String>(256, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, String> eldest) {
                    return size() > PREPROCESS_CACHE_MAX;
                }
            });

    /**
     * Thread-local stack of active variable contexts so re-entrant evaluations (e.g. a host method
     * invoking another script) and concurrent threads never clobber each other's shadow state.
     * {@link LinkedList} is used because it permits {@code null} elements.
     */
    private static final ThreadLocal<Deque<ArticyVariableManager>> ACTIVE_VAR_CONTEXT =
            ThreadLocal.withInitial(new Supplier<Deque<ArticyVariableManager>>() {
                @Override
                public Deque<ArticyVariableManager> get() {
                    return new LinkedList<ArticyVariableManager>();
                }
            });

    /**
     * Restrictive JEXL permission allowlist layered on top of {@link JexlPermissions#RESTRICTED}:
     * permits only {@code com.articy.runtime.*} (core, logic, model), safe {@code java.lang}
     * value types, and {@code java.util} collections/maps; blocks {@code Runtime},
     * {@code ProcessBuilder}, {@code Class}, {@code java.lang.reflect.*}, {@code java.io.*},
     * {@code java.nio.*}, and any class not explicitly allowed.
     */
    private static final JexlPermissions SANDBOX_PERMISSIONS = createSandboxPermissions();

    private static JexlPermissions createSandboxPermissions() {
        final JexlPermissions base = JexlPermissions.RESTRICTED.compose(
                "java.lang { Runtime {} ProcessBuilder {} Class {} }",
                "java.lang.reflect.*",
                "java.io.*",
                "java.nio.*"
        );
        final Set<Class<?>> allowedLang = new HashSet<Class<?>>(Arrays.<Class<?>>asList(
                Object.class, String.class, CharSequence.class, Comparable.class,
                Number.class, Boolean.class, Integer.class, Long.class,
                Double.class, Float.class, Short.class, Byte.class, Character.class
        ));
        final Set<String> allowedPackages = new HashSet<String>(Arrays.asList(
                "com.articy.runtime",
                "com.articy.runtime.core",
                "com.articy.runtime.logic",
                "com.articy.runtime.model",
                "java.lang",
                "java.util",
                "java.util.concurrent"
        ));

        return new JexlPermissions() {
            private boolean isArticyClass(Class<?> clazz) {
                if (clazz == null) {
                    return false;
                }
                String name = clazz.getName();
                return name.startsWith("com.articy.runtime.core.")
                        || name.startsWith("com.articy.runtime.logic.")
                        || name.startsWith("com.articy.runtime.model.");
            }

            private boolean isAllowedClass(Class<?> clazz) {
                if (clazz == null) {
                    return false;
                }
                if (clazz.isPrimitive()) {
                    return true;
                }
                if (clazz.isArray()) {
                    return isAllowedClass(clazz.getComponentType());
                }
                if (isArticyClass(clazz)) {
                    return true;
                }
                if (allowedLang.contains(clazz)) {
                    return base.allow(clazz);
                }
                return base.allow(clazz) && (Map.class.isAssignableFrom(clazz)
                        || List.class.isAssignableFrom(clazz)
                        || Set.class.isAssignableFrom(clazz)
                        || Collection.class.isAssignableFrom(clazz)
                        || Map.Entry.class.isAssignableFrom(clazz));
            }

            @Override
            public boolean allow(Package pack) {
                return pack != null && allowedPackages.contains(pack.getName());
            }

            @Override
            public boolean allow(Class<?> clazz) {
                return isAllowedClass(clazz);
            }

            @Override
            public boolean allow(Constructor<?> ctor) {
                if (ctor == null) {
                    return false;
                }
                Class<?> dc = ctor.getDeclaringClass();
                return isArticyClass(dc) || (isAllowedClass(dc) && base.allow(ctor));
            }

            @Override
            public boolean allow(Method method) {
                if (method == null) {
                    return false;
                }
                Class<?> dc = method.getDeclaringClass();
                if (dc == Object.class && "getClass".equals(method.getName())) {
                    return false;
                }
                if (isArticyClass(dc)) {
                    return true;
                }
                return isAllowedClass(dc) && base.allow(method);
            }

            @Override
            public boolean allow(Field field) {
                if (field == null) {
                    return false;
                }
                Class<?> dc = field.getDeclaringClass();
                return isArticyClass(dc) || (isAllowedClass(dc) && base.allow(field));
            }

            @Override
            public JexlPermissions compose(String... src) {
                return base.compose(src);
            }
        };
    }

    private final JexlEngine jexl;
    private final IScriptMethodProvider defaultProvider;
    private volatile ArticyDatabase database;
    private volatile SeenCounterStore seenCounters;
    private volatile Random seededRandom;
    private volatile boolean loggingEnabled = true;
    private volatile boolean strictConditions = false;

    public ExpressoEngine(IScriptMethodProvider provider) {
        this(provider, null);
    }

    public ExpressoEngine(IScriptMethodProvider provider, ArticyDatabase database) {
        this.defaultProvider = provider;
        this.database = database;
        this.jexl = new JexlBuilder()
                .cache(512)
                .strict(true)
                .silent(false)
                .permissions(SANDBOX_PERMISSIONS)
                .create();
    }

    /** Returns an unmodifiable view of the Expresso built-in function names. */
    public static Set<String> getBuiltInNames() {
        return Collections.unmodifiableSet(new HashSet<String>(BUILTINS));
    }

    /** Returns the active {@link ArticyVariableManager} for the current thread, or {@code null}. */
    public static ArticyVariableManager currentVariableContext() {
        Deque<ArticyVariableManager> stack = ACTIVE_VAR_CONTEXT.get();
        return stack.isEmpty() ? null : stack.peek();
    }

    /** Returns {@code true} if the current thread is currently evaluating inside a shadow state. */
    public static boolean isCurrentThreadInShadowState() {
        ArticyVariableManager ctx = currentVariableContext();
        return ctx != null && ctx.isInShadowState();
    }

    public void setDatabase(ArticyDatabase db) {
        this.database = db;
    }

    public void setSeenCounters(SeenCounterStore s) {
        this.seenCounters = s;
    }

    /** Seeds the random generator used by the {@code random()} built-in (for deterministic tests). */
    public void setRandomSeed(long seed) {
        this.seededRandom = new Random(seed);
    }

    /** Allows the host to silence the engine's warning log. */
    public void setLoggingEnabled(boolean enabled) {
        this.loggingEnabled = enabled;
    }

    public boolean isStrictConditions() {
        return strictConditions;
    }

    /**
     * When enabled, {@link #evaluateCondition} wraps variable sets in unmodifiable maps and marks
     * {@link ExpressoBuiltins} read-only so mutating operations are rejected inside conditions.
     */
    public void setStrictConditions(boolean strictConditions) {
        this.strictConditions = strictConditions;
    }

    // --- 3-arg overloads (kept for backward compatibility) ---

    public boolean evaluateCondition(String script, ArticyVariableManager vars, IScriptMethodProvider p) {
        return evaluateCondition(script, vars, p, null);
    }

    public void executeInstruction(String script, ArticyVariableManager vars, IScriptMethodProvider p) {
        executeInstruction(script, vars, p, null);
    }

    // --- 4-arg forms ---

    public boolean evaluateCondition(String script, ArticyVariableManager vars,
                                     IScriptMethodProvider p, ScriptContext ctx) {
        if (ctx != null) {
            ctx.setFallbackRequested(false);
        }
        if (script == null || script.trim().isEmpty()) {
            return true;
        }
        IScriptMethodProvider provider = p != null ? p : defaultProvider;
        Deque<ArticyVariableManager> stack = ACTIVE_VAR_CONTEXT.get();
        ArticyVariableManager prev = stack.peek();
        stack.push(vars);
        try {
            if (provider != null) {
                provider.setVariableContext(vars);
            }
            JexlScript s = jexl.createScript(preprocess(script));
            JexlContext context = createContext(vars, provider, ctx, strictConditions);
            Object result = s.execute(context);
            if (result instanceof Boolean) {
                return (Boolean) result;
            }
            if (result == null) {
                return true;
            }
            if (result instanceof Number) {
                return ((Number) result).doubleValue() != 0.0;
            }
            if (result instanceof String) {
                return !((String) result).isEmpty();
            }
            log("Condition script did not return a Boolean: \"" + oneLine(script) + "\" → "
                    + result.getClass().getSimpleName() + "(" + result + "). Treating as true.");
            return true;
        } catch (Exception e) {
            log("Condition failed, treating as false: \"" + oneLine(script) + "\" → " + e);
            return false;
        } finally {
            stack.pop();
            if (stack.isEmpty()) {
                ACTIVE_VAR_CONTEXT.remove();
            }
            if (provider != null) {
                provider.setVariableContext(prev);
            }
        }
    }

    public void executeInstruction(String script, ArticyVariableManager vars,
                                   IScriptMethodProvider p, ScriptContext ctx) {
        if (ctx != null) {
            ctx.setFallbackRequested(false);
        }
        if (script == null || script.trim().isEmpty()) {
            return;
        }
        IScriptMethodProvider provider = p != null ? p : defaultProvider;
        Deque<ArticyVariableManager> stack = ACTIVE_VAR_CONTEXT.get();
        ArticyVariableManager prev = stack.peek();
        stack.push(vars);
        try {
            if (provider != null) {
                provider.setVariableContext(vars);
            }
            JexlScript s = jexl.createScript(preprocess(script));
            JexlContext context = createContext(vars, provider, ctx, false);
            s.execute(context);
        } catch (Exception e) {
            log("Instruction failed, ignored: \"" + oneLine(script) + "\" → " + e);
        } finally {
            stack.pop();
            if (stack.isEmpty()) {
                ACTIVE_VAR_CONTEXT.remove();
            }
            if (provider != null) {
                provider.setVariableContext(prev);
            }
        }
    }

    // --- preprocessing ---

    /**
     * Rewrites raw Expresso into JEXL-compatible source. String literals and comments are replaced
     * with unique placeholders while rewriting runs on the unified code string (preventing
     * segment-boundary blindness), then restored verbatim.
     */
    String preprocess(String script) {
        if (script == null) {
            return null;
        }
        String cached = PREPROCESS_CACHE.get(script);
        if (cached != null) {
            return cached;
        }

        List<ScriptTokenizer.Segment> segments = ScriptTokenizer.tokenize(script);
        String prefix = "__ARTICY_TOK_";
        while (script.contains(prefix)) {
            prefix += "X";
        }

        List<String> tokens = new ArrayList<String>();
        Set<Integer> lineCommentIndices = new HashSet<Integer>();
        StringBuilder unified = new StringBuilder(script.length() + 32);
        for (ScriptTokenizer.Segment seg : segments) {
            if (seg.kind == ScriptTokenizer.Kind.CODE) {
                unified.append(seg.text);
            } else {
                int idx = tokens.size();
                tokens.add(seg.text);
                if (seg.kind == ScriptTokenizer.Kind.COMMENT && seg.text.startsWith("//")) {
                    lineCommentIndices.add(idx);
                }
                char tag = seg.kind == ScriptTokenizer.Kind.STRING ? 'S' : 'C';
                unified.append(prefix).append(tag).append(idx).append("__");
            }
        }

        String rewritten = rewriteCode(unified.toString(), prefix, lineCommentIndices);

        // Restore original string literals and comments.
        String result;
        if (tokens.isEmpty()) {
            result = rewritten;
        } else {
            Pattern placeholder = Pattern.compile(Pattern.quote(prefix) + "[SC](\\d+)__");
            Matcher m = placeholder.matcher(rewritten);
            StringBuffer sb = new StringBuffer(rewritten.length() + 32);
            while (m.find()) {
                int idx = Integer.parseInt(m.group(1));
                m.appendReplacement(sb, Matcher.quoteReplacement(tokens.get(idx)));
            }
            m.appendTail(sb);
            result = sb.toString();
        }

        PREPROCESS_CACHE.put(script, result);
        return result;
    }

    private String rewriteCode(String s, String prefix, Set<Integer> lineCommentIndices) {
        s = rewriteSeenCounter(s, prefix, lineCommentIndices);
        s = rewriteLogicalWords(s);
        s = rewriteIncDec(s);
        s = rewriteCalls(s, prefix);
        return s;
    }

    /**
     * Rewrites {@code seenCounter} assignments, compound ops, {@code ++}/{@code --}, and bare reads
     * of {@code seenCounter}, {@code seen}, and {@code unseen} so multi-statement scripts always
     * observe live updated values.
     */
    private String rewriteSeenCounter(String s, String prefix, Set<Integer> lineCommentIndices) {
        s = SEEN_COUNTER_PRE_INC.matcher(s).replaceAll("articy.preIncSeen()");
        s = SEEN_COUNTER_POST_INC.matcher(s).replaceAll("articy.postIncSeen()");
        s = SEEN_COUNTER_PRE_DEC.matcher(s).replaceAll("articy.preDecSeen()");
        s = SEEN_COUNTER_POST_DEC.matcher(s).replaceAll("articy.postDecSeen()");

        Pattern lineCommentPh = lineCommentIndices.isEmpty() ? null
                : Pattern.compile(Pattern.quote(prefix) + "C(\\d+)__");

        Matcher mc = SEEN_COUNTER_COMPOUND.matcher(s);
        StringBuffer cb = new StringBuffer();
        while (mc.find()) {
            String op = mc.group(1);
            String rhs = mc.group(2);
            String[] split = splitTrailingLineComment(rhs, lineCommentPh, lineCommentIndices);
            String replacement = "setSeenCounter(getSeenCounter() " + op + " (" + split[0] + "))" + split[1];
            mc.appendReplacement(cb, Matcher.quoteReplacement(replacement));
        }
        mc.appendTail(cb);
        s = cb.toString();

        Matcher ma = SEEN_COUNTER_ASSIGN.matcher(s);
        StringBuffer ab = new StringBuffer();
        while (ma.find()) {
            String rhs = ma.group(1);
            String[] split = splitTrailingLineComment(rhs, lineCommentPh, lineCommentIndices);
            String replacement = "setSeenCounter(" + split[0] + ")" + split[1];
            ma.appendReplacement(ab, Matcher.quoteReplacement(replacement));
        }
        ma.appendTail(ab);
        s = ab.toString();

        s = SEEN_COUNTER_READ.matcher(s).replaceAll("articy.getSeenCounter()");
        s = SEEN_READ.matcher(s).replaceAll("articy.isSeen()");
        s = UNSEEN_READ.matcher(s).replaceAll("articy.isUnseen()");
        return s;
    }

    /** Keeps a trailing {@code // comment} placeholder outside a generated closing parenthesis. */
    private static String[] splitTrailingLineComment(String rhs, Pattern lineCommentPh,
                                                     Set<Integer> lineCommentIndices) {
        if (lineCommentPh != null) {
            Matcher lm = lineCommentPh.matcher(rhs);
            while (lm.find()) {
                int idx = Integer.parseInt(lm.group(1));
                if (lineCommentIndices.contains(idx)) {
                    return new String[] { rhs.substring(0, lm.start()), rhs.substring(lm.start()) };
                }
            }
        }
        return new String[] { rhs, "" };
    }

    /** Normalises uppercase logical synonyms {@code AND}, {@code OR}, {@code XOR}, {@code NOT}. */
    private String rewriteLogicalWords(String s) {
        s = AND_OP.matcher(s).replaceAll("&&");
        s = OR_OP.matcher(s).replaceAll("||");
        s = XOR_OP.matcher(s).replaceAll("^");
        s = NOT_OP.matcher(s).replaceAll("!");
        return s;
    }

    /**
     * Rewrites prefix/postfix {@code ++}/{@code --} on dotted paths into helper calls on
     * {@code articy} so prefix vs postfix return values and operator precedence are preserved.
     */
    private String rewriteIncDec(String s) {
        s = rewriteIncDecPattern(s, PRE_INC, "preInc");
        s = rewriteIncDecPattern(s, PRE_DEC, "preDec");
        s = rewriteIncDecPattern(s, POST_INC, "postInc");
        s = rewriteIncDecPattern(s, POST_DEC, "postDec");
        s = BINARY_MINUS_NEG.matcher(s).replaceAll("$1 - -");
        return s;
    }

    private String rewriteIncDecPattern(String s, Pattern pattern, String helper) {
        Matcher m = pattern.matcher(s);
        StringBuffer sb = new StringBuffer();
        while (m.find()) {
            String rawPath = m.group(1);
            String normalized = rawPath.replaceAll("\\s*\\.\\s*", ".");
            int lastDot = normalized.lastIndexOf('.');
            String replacement;
            if (lastDot > 0) {
                String owner = normalized.substring(0, lastDot);
                String prop = normalized.substring(lastDot + 1);
                replacement = "articy." + helper + "(" + owner + ", '" + prop + "')";
            } else {
                replacement = m.group();
            }
            m.appendReplacement(sb, Matcher.quoteReplacement(replacement));
        }
        m.appendTail(sb);
        return sb.toString();
    }

    /**
     * Leaves built-in calls intact (resolved by the JEXL namespace functor) and rewrites unknown
     * host calls into {@code articy.invokeCustomMethod('name', args)}. Comment placeholders inside
     * an otherwise empty argument list are preserved without emitting a trailing comma.
     */
    private String rewriteCalls(String s, String prefix) {
        String quotedPrefix = Pattern.quote(prefix);
        Pattern callZero = Pattern.compile(
                "(?<![a-zA-Z0-9_.])(" + IDENTIFIER + ")\\s*\\(((?:\\s|" + quotedPrefix + "C\\d+__)*)\\)");

        // Zero-argument calls first (including comment-only arg lists) to avoid a trailing comma.
        Matcher mz = callZero.matcher(s);
        StringBuffer zb = new StringBuffer();
        while (mz.find()) {
            String name = mz.group(1);
            String inner = mz.group(2);
            String replacement;
            if (RESERVED.contains(name) || BUILTINS.contains(name)) {
                replacement = mz.group();
            } else {
                replacement = "articy.invokeCustomMethod('" + name + "'" + inner + ")";
            }
            mz.appendReplacement(zb, Matcher.quoteReplacement(replacement));
        }
        mz.appendTail(zb);
        s = zb.toString();

        // Remaining calls have arguments.
        Matcher ma = CALL_ARGS.matcher(s);
        StringBuffer ab = new StringBuffer();
        while (ma.find()) {
            String name = ma.group(1);
            String replacement;
            if (RESERVED.contains(name) || BUILTINS.contains(name)) {
                replacement = ma.group();
            } else {
                replacement = "articy.invokeCustomMethod('" + name + "', ";
            }
            ma.appendReplacement(ab, Matcher.quoteReplacement(replacement));
        }
        ma.appendTail(ab);
        return ab.toString();
    }

    // --- context ---

    private JexlContext createContext(ArticyVariableManager vars,
                                      final IScriptMethodProvider provider,
                                      ScriptContext ctx,
                                      boolean readOnly) {
        final ExpressoBuiltins functor = new ExpressoBuiltins(
                vars, provider, ctx, database, resolveSeenCounters(ctx), seededRandom, readOnly);

        class ArticyContext extends MapContext implements JexlContext.NamespaceResolver {
            @Override
            public Object resolveNamespace(String name) {
                if (name == null || "articy".equals(name)) {
                    return functor;
                }
                return null;
            }
        }

        ArticyContext context = new ArticyContext();
        if (vars != null) {
            for (Map.Entry<String, Map<String, Object>> entry : vars.getVariableSets().entrySet()) {
                Map<String, Object> varMap = readOnly
                        ? Collections.unmodifiableMap(entry.getValue())
                        : new ValidatingVariableMap(vars, entry.getKey(), entry.getValue());
                context.set(entry.getKey(), varMap);
            }
        }

        ArticyDatabase db = this.database;
        if (db != null) {
            for (ObjectDefinition def : db.getDefinitions().values()) {
                if (def != null && def.isEnum() && def.getType() != null) {
                    String typeName = def.getType();
                    if (!context.has(typeName)) {
                        context.set(typeName, def.getEnumValues());
                    }
                }
            }
        }

        boolean unseenValue = ctx != null ? ctx.isUnseen() : true;
        context.set("unseen", unseenValue);
        context.set("seen", !unseenValue);
        context.set("self", ctx != null ? ctx.getSelf() : null);
        context.set("speaker", ctx != null ? ctx.getSpeaker() : null);
        context.set("seenCounter", functor.getSeenCounter());
        context.set("articy", functor);
        return context;
    }

    private SeenCounterStore resolveSeenCounters(ScriptContext ctx) {
        if (ctx != null && ctx.getSeenCounters() != null) {
            return ctx.getSeenCounters();
        }
        if (seenCounters != null) {
            return seenCounters;
        }
        return database != null ? database.getSeenCounters() : null;
    }

    private void log(String message) {
        if (loggingEnabled) {
            System.err.println("[ArticyRuntime] WARNING: " + message);
        }
    }

    private static String oneLine(String script) {
        return script.replaceAll("\\s+", " ").trim();
    }

    /**
     * A view over one variable set that routes JEXL property writes ({@code Namespace.Var = value})
     * back through {@link ArticyVariableManager#setVariable}, so type enforcement, coercion and the
     * dirty flag are honoured. Reads delegate to the underlying set map.
     */
    static final class ValidatingVariableMap extends AbstractMap<String, Object> {
        private final ArticyVariableManager vars;
        private final String setName;
        private final Map<String, Object> backing;

        ValidatingVariableMap(ArticyVariableManager vars, String setName, Map<String, Object> backing) {
            this.vars = vars;
            this.setName = setName;
            this.backing = backing;
        }

        @Override
        public Object get(Object key) {
            return backing.get(key);
        }

        @Override
        public boolean containsKey(Object key) {
            return backing.containsKey(key);
        }

        @Override
        public Object put(String key, Object value) {
            Object old = backing.get(key);
            vars.setVariable(setName, key, value);
            return old;
        }

        @Override
        public Set<Entry<String, Object>> entrySet() {
            return backing.entrySet();
        }
    }
}
