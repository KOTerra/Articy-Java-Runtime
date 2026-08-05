package com.articy.runtime.logic;

import com.articy.runtime.core.ArticyDatabase;
import com.articy.runtime.core.SeenCounterStore;

import java.util.AbstractMap;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Evaluates Articy Expresso scripts (conditions and instructions).
 *
 * <p>Responsibilities:
 * <ul>
 *   <li>Literal- and comment-aware preprocessing (see {@link ScriptTokenizer}) so string literals
 *       and comments are never rewritten, and namespace-aware {@code ++}/{@code --} on dotted
 *       variable paths ({@code Namespace.Variable}).</li>
 *   <li>The full Expresso built-in library via {@link ExpressoBuiltins}, resolved through the
 *       evaluation context's default namespace rather than textual substitution.</li>
 *   <li>Crash isolation: neither {@link #evaluateCondition} nor {@link #executeInstruction} ever
 *       throws for a malformed or failing script.</li>
 *   <li>Type-safe writes back to {@link ArticyVariableManager} via a validating context map.</li>
 * </ul>
 *
 * <p>Scripts are parsed by {@link ExpressoScript}, a small purpose-built interpreter. It replaced
 * Apache JEXL so the runtime can be ahead-of-time compiled for console and Xbox/UWP targets, whose
 * class libraries lack the reflection, method handles and bean introspection JEXL requires.
 */
public class ExpressoEngine {

    private static final String IDENTIFIER = "[a-zA-Z_][a-zA-Z0-9_]*";
    /** Namespace-aware dotted path, e.g. {@code GameState.playerLevel} (whitespace around dots ok). */
    private static final String PATH =
            "[a-zA-Z_][a-zA-Z0-9_]*(?:\\s*\\.\\s*[a-zA-Z_][a-zA-Z0-9_]*)*";

    private static final Set<String> RESERVED = new HashSet<String>(Arrays.asList(
            "if", "while", "for", "else", "switch", "return", "true", "false",
            "null", "new", "var", "function", "do", "break", "continue"));

    private static final Set<String> BUILTINS = new HashSet<String>(Arrays.asList(
            "getObj", "getProp", "setProp", "incrementProp", "decrementProp",
            "isPropInRange", "isInRange", "getSeenCounter", "setSeenCounter",
            "resetAllSeenCounters", "random", "print", "fallback", "once", "limit"));

    private static final Pattern PRE_INC = Pattern.compile("\\+\\+(" + PATH + ")");
    private static final Pattern PRE_DEC = Pattern.compile("--(" + PATH + ")");
    private static final Pattern POST_INC = Pattern.compile("(" + PATH + ")\\s*\\+\\+");
    private static final Pattern POST_DEC = Pattern.compile("(" + PATH + ")\\s*--");

    // --- seenCounter pseudo-value l-value rewrites (CODE segments only) ---
    private static final Pattern SEEN_COUNTER_INC = Pattern.compile(
            "(?<![\\w.])(?:seenCounter\\s*\\+\\+|\\+\\+\\s*seenCounter)(?![\\w.])");
    private static final Pattern SEEN_COUNTER_DEC = Pattern.compile(
            "(?<![\\w.])(?:seenCounter\\s*--|--\\s*seenCounter)(?![\\w.])");
    private static final Pattern SEEN_COUNTER_COMPOUND = Pattern.compile(
            "(?<![\\w.])seenCounter\\s*([-+*/])=(?!=)\\s*([^;\\n]+)");
    private static final Pattern SEEN_COUNTER_ASSIGN = Pattern.compile(
            "(?<![\\w.])seenCounter\\s*=(?!=)\\s*([^;\\n]+)");

    // --- uppercase logical operator synonyms (CODE segments only) ---
    private static final Pattern AND_OP = Pattern.compile("(?<![\\w.])AND(?![\\w.])");
    private static final Pattern OR_OP = Pattern.compile("(?<![\\w.])OR(?![\\w.])");
    private static final Pattern CALL_ZERO =
            Pattern.compile("(?<![a-zA-Z0-9_.])(" + IDENTIFIER + ")\\s*\\(\\s*\\)");
    private static final Pattern CALL_ARGS =
            Pattern.compile("(?<![a-zA-Z0-9_.])(" + IDENTIFIER + ")\\s*\\(");

    /**
     * Compiled-script cache, replacing {@code JexlBuilder.cache(512)}. Flow evaluation re-runs the
     * same handful of condition scripts constantly, so caching avoids re-parsing them every frame.
     * Access is synchronized because a host may evaluate from more than one thread.
     */
    private final Map<String, ExpressoScript> scriptCache =
            new LinkedHashMap<String, ExpressoScript>(64, 0.75f, true) {
                private static final long serialVersionUID = 1L;

                @Override
                protected boolean removeEldestEntry(Map.Entry<String, ExpressoScript> eldest) {
                    return size() > SCRIPT_CACHE_SIZE;
                }
            };

    private static final int SCRIPT_CACHE_SIZE = 512;

    private final IScriptMethodProvider defaultProvider;
    private ArticyDatabase database;
    private SeenCounterStore seenCounters;
    private final Random random = new Random();
    private boolean loggingEnabled = true;

    public ExpressoEngine(IScriptMethodProvider provider) {
        this(provider, null);
    }

    public ExpressoEngine(IScriptMethodProvider provider, ArticyDatabase database) {
        this.defaultProvider = provider;
        this.database = database;
    }

    /** Parses {@code script}, reusing a previously compiled instance when possible. */
    private ExpressoScript compile(String script) {
        String source = preprocess(script);
        synchronized (scriptCache) {
            ExpressoScript cached = scriptCache.get(source);
            if (cached != null) {
                return cached;
            }
        }
        // Compiled outside the lock: parsing is pure, so a duplicate compile under contention is
        // wasteful but harmless, whereas holding the lock would serialise every evaluation.
        ExpressoScript compiled = ExpressoScript.compile(source);
        synchronized (scriptCache) {
            scriptCache.put(source, compiled);
        }
        return compiled;
    }

    public void setDatabase(ArticyDatabase db) {
        this.database = db;
    }

    public void setSeenCounters(SeenCounterStore s) {
        this.seenCounters = s;
    }

    /** Seeds the random generator used by the {@code random()} built-in (for deterministic tests). */
    public void setRandomSeed(long seed) {
        this.random.setSeed(seed);
    }

    /** Allows the host to silence the engine's warning log. */
    public void setLoggingEnabled(boolean enabled) {
        this.loggingEnabled = enabled;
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
        try {
            if (provider != null) {
                provider.setVariableContext(vars);
            }
            ExpressoScript s = compile(script);
            ExpressoContext context = createContext(vars, provider, ctx);
            Object result = s.execute(context);
            if (result instanceof Boolean) {
                return (Boolean) result;
            }
            if (result != null) {
                log("Condition script did not return a Boolean: \"" + oneLine(script) + "\" → "
                        + result.getClass().getSimpleName() + "(" + result + "). Treating as true.");
            }
            // null → side-effect-only script — unconditional pass.
            return true;
        } catch (Throwable t) {
            log("Condition failed, treating as false: \"" + oneLine(script) + "\" → " + t);
            return false;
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
        try {
            if (provider != null) {
                provider.setVariableContext(vars);
            }
            ExpressoScript s = compile(script);
            ExpressoContext context = createContext(vars, provider, ctx);
            s.execute(context);
        } catch (Throwable t) {
            log("Instruction failed, ignored: \"" + oneLine(script) + "\" → " + t);
        }
    }

    // --- preprocessing ---

    /**
     * Rewrites raw Expresso into JEXL-compatible source. String literals and comments are masked by
     * {@link ScriptTokenizer} so only real code is rewritten.
     */
    String preprocess(String script) {
        if (script == null) {
            return null;
        }
        List<ScriptTokenizer.Segment> segments = ScriptTokenizer.tokenize(script);
        StringBuilder out = new StringBuilder(script.length() + 32);
        for (ScriptTokenizer.Segment seg : segments) {
            if (seg.kind == ScriptTokenizer.Kind.CODE) {
                out.append(rewriteCode(seg.text));
            } else {
                out.append(seg.text);
            }
        }
        return out.toString();
    }

    private String rewriteCode(String code) {
        String s = code;
        // seenCounter l-value rewrites must run before the generic ++/-- handling so a bare
        // "seenCounter" is never mistaken for a namespaced variable.
        s = rewriteSeenCounter(s);
        s = rewriteLogicalWords(s);
        s = PRE_INC.matcher(s).replaceAll("$1 = $1 + 1");
        s = PRE_DEC.matcher(s).replaceAll("$1 = $1 - 1");
        s = POST_INC.matcher(s).replaceAll("$1 = $1 + 1");
        s = POST_DEC.matcher(s).replaceAll("$1 = $1 - 1");
        s = rewriteCalls(s);
        return s;
    }

    /**
     * Rewrites the assignable {@code seenCounter} pseudo-value into the equivalent
     * {@code setSeenCounter(...)} / {@code getSeenCounter()} calls. Read positions are left as a bare
     * {@code seenCounter} variable, which is bound in the evaluation context.
     */
    private String rewriteSeenCounter(String s) {
        s = SEEN_COUNTER_INC.matcher(s).replaceAll("setSeenCounter(getSeenCounter() + 1)");
        s = SEEN_COUNTER_DEC.matcher(s).replaceAll("setSeenCounter(getSeenCounter() - 1)");

        Matcher mc = SEEN_COUNTER_COMPOUND.matcher(s);
        StringBuffer cb = new StringBuffer();
        while (mc.find()) {
            String op = mc.group(1);
            String rhs = mc.group(2);
            String replacement = "setSeenCounter(getSeenCounter() " + op + " (" + rhs + "))";
            mc.appendReplacement(cb, Matcher.quoteReplacement(replacement));
        }
        mc.appendTail(cb);
        s = cb.toString();

        Matcher ma = SEEN_COUNTER_ASSIGN.matcher(s);
        StringBuffer ab = new StringBuffer();
        while (ma.find()) {
            String rhs = ma.group(1);
            ma.appendReplacement(ab, Matcher.quoteReplacement("setSeenCounter(" + rhs + ")"));
        }
        ma.appendTail(ab);
        return ab.toString();
    }

    /** Normalises the documented uppercase logical synonyms {@code AND}/{@code OR} that JEXL rejects. */
    private String rewriteLogicalWords(String s) {
        s = AND_OP.matcher(s).replaceAll("&&");
        s = OR_OP.matcher(s).replaceAll("||");
        return s;
    }

    /**
     * Leaves built-in calls intact (resolved by the JEXL namespace functor) and rewrites unknown
     * host calls into {@code articy.invokeCustomMethod('name', args)}.
     */
    private String rewriteCalls(String s) {
        // Zero-argument calls first, to avoid a trailing comma.
        Matcher mz = CALL_ZERO.matcher(s);
        StringBuffer zb = new StringBuffer();
        while (mz.find()) {
            String name = mz.group(1);
            String replacement;
            if (RESERVED.contains(name) || BUILTINS.contains(name)) {
                replacement = mz.group();
            } else {
                replacement = "articy.invokeCustomMethod('" + name + "')";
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

    private ExpressoContext createContext(ArticyVariableManager vars,
                                          final IScriptMethodProvider provider, ScriptContext ctx) {
        final ExpressoBuiltins functor = new ExpressoBuiltins(
                vars, provider, ctx, database, resolveSeenCounters(ctx), random);

        // The functor is the default namespace, so bare built-in calls resolve to it; it is also
        // bound as "articy" so the rewritten articy.invokeCustomMethod(...) form reaches the same
        // object.
        ExpressoContext context = new ExpressoContext(functor);
        if (vars != null) {
            for (Map.Entry<String, Map<String, Object>> entry : vars.getVariableSets().entrySet()) {
                context.set(entry.getKey(),
                        new ValidatingVariableMap(vars, entry.getKey(), entry.getValue()));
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

    /**
     * Resolves the seen-counter store for a single evaluation.
     *
     * <p>The {@link ScriptContext} wins when it carries one, because the flow player hands it a
     * <em>shadow</em> store while forecasting branches. Routing through the context keeps that
     * isolation per-evaluation rather than depending on the engine's mutable field, so a speculative
     * {@code setSeenCounter()} on a branch that is never taken cannot reach master state. The engine
     * field and the database store remain as fallbacks for direct, non-flow-player evaluation.
     */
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
