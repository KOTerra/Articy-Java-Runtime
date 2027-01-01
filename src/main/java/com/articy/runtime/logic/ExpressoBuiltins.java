package com.articy.runtime.logic;

import com.articy.runtime.core.ArticyDatabase;
import com.articy.runtime.core.ObjectPropertyShadow;
import com.articy.runtime.core.SeenCounterStore;
import com.articy.runtime.model.ArticyObject;

import java.util.Map;
import java.util.Random;
import java.util.concurrent.ThreadLocalRandom;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The Articy Expresso built-in function library, exposed to JEXL as a namespace functor.
 *
 * <p>One instance is created per script evaluation and bound to the active
 * {@link ArticyVariableManager}, {@link IScriptMethodProvider}, {@link ScriptContext},
 * {@link ArticyDatabase} and {@link SeenCounterStore}. Unprefixed calls in a script
 * (e.g. {@code getObj("Chr_Manfred")}) are resolved by JEXL directly to the public methods below.
 *
 * <p><b>Dispatch precedence.</b> Each built-in first consults
 * {@link IScriptMethodProvider#overridesBuiltin(String)}; when the host claims a name, the call is
 * forwarded to {@link IScriptMethodProvider#invokeCustomMethod(String, Object...)} instead.
 *
 * <p>No method throws for bad input: unresolvable objects yield {@code null}, missing counters
 * yield {@code 0}. All numeric arguments are normalised so JEXL comparisons against
 * Integer/Long/Double behave sensibly.
 *
 * <p><b>Thread-safety constraint.</b> {@link ExpressoEngine} calls
 * {@link IScriptMethodProvider#setVariableContext(ArticyVariableManager)} on the shared provider
 * before each evaluation, and custom methods read it back via
 * {@link IScriptMethodProvider#isShadowState()}. Therefore an {@code IScriptMethodProvider}
 * instance must <em>not</em> be shared across concurrent evaluations — each concurrent
 * {@code ArticyFlowPlayer} (or any concurrent caller of {@code ExpressoEngine}) must own its
 * own dedicated {@code IScriptMethodProvider} instance.
 */
public class ExpressoBuiltins {

    private static final Pattern FORMAT_PLACEHOLDER = Pattern.compile("\\{(\\d+)\\}");

    private final ArticyVariableManager vars;
    private final IScriptMethodProvider provider;
    private final ScriptContext ctx;
    private final ArticyDatabase database;
    private final SeenCounterStore seenCounters;
    private final Random random;
    private final boolean strictReadOnly;
    private boolean seenCounterMutated;

    public ExpressoBuiltins(ArticyVariableManager vars, IScriptMethodProvider provider,
                            ScriptContext ctx, ArticyDatabase database,
                            SeenCounterStore seenCounters, Random random) {
        this(vars, provider, ctx, database, seenCounters, random, false);
    }

    public ExpressoBuiltins(ArticyVariableManager vars, IScriptMethodProvider provider,
                            ScriptContext ctx, ArticyDatabase database,
                            SeenCounterStore seenCounters, Random random,
                            boolean strictReadOnly) {
        this.vars = vars;
        this.provider = provider;
        this.ctx = ctx;
        this.database = database;
        this.seenCounters = seenCounters;
        this.random = random;
        this.strictReadOnly = strictReadOnly;
    }

    private void enforceWritable(String name) {
        if (strictReadOnly) {
            throw new IllegalStateException(
                    "Mutating built-in '" + name + "' is disallowed in strict condition mode");
        }
    }

    // --- host dispatch (custom, non-built-in method names) ---

    public Object invokeCustomMethod(String name, Object... args) {
        if (provider != null) {
            return provider.invokeCustomMethod(name, args);
        }
        return null;
    }

    private boolean overridden(String name) {
        return provider != null && provider.overridesBuiltin(name);
    }

    // --- object lookup ---

    public ArticyObject getObj(Object nameOrId) {
        if (overridden("getObj")) {
            return asArticyObject(provider.invokeCustomMethod("getObj", nameOrId));
        }
        return resolveObject(nameOrId);
    }

    public ArticyObject getObj(Object nameOrId, Object cloneId) {
        if (overridden("getObj")) {
            return asArticyObject(provider.invokeCustomMethod("getObj", nameOrId, cloneId));
        }
        ArticyObject base = resolveObject(nameOrId);
        if (base == null) {
            return null;
        }
        int instanceId = toInstanceId(cloneId);
        if (instanceId <= 0) {
            return base;
        }
        // Return null when a positive cloneId does not exist instead of silently returning the base.
        if (database != null) {
            return database.getObject(base.getId(), instanceId, ArticyObject.class);
        }
        return null;
    }

    /** Parses a cloneId argument into an instance id; null/blank/non-numeric yields 0 (the base). */
    private static int toInstanceId(Object cloneId) {
        if (cloneId == null) {
            return 0;
        }
        if (cloneId instanceof Number) {
            return ((Number) cloneId).intValue();
        }
        String s = cloneId.toString().trim();
        if (s.isEmpty()) {
            return 0;
        }
        if (s.startsWith("0x") || s.startsWith("0X")) {
            try {
                return (int) Long.parseUnsignedLong(s.substring(2), 16);
            } catch (NumberFormatException ignored) {
                return 0;
            }
        }
        try {
            return (int) Double.parseDouble(s);
        } catch (NumberFormatException ignored) {
            return 0;
        }
    }

    private ArticyObject resolveObject(Object nameOrId) {
        if (nameOrId instanceof ArticyObject) {
            return (ArticyObject) nameOrId;
        }
        if (nameOrId == null || database == null) {
            return null;
        }
        if (nameOrId instanceof Number) {
            return database.getObject(((Number) nameOrId).longValue(), ArticyObject.class);
        }
        String s = nameOrId.toString().trim();
        if (s.isEmpty()) {
            return null;
        }
        if (s.startsWith("0x") || s.startsWith("0X")) {
            try {
                return database.getObject(s, ArticyObject.class);
            } catch (RuntimeException ignored) {
                return null;
            }
        }
        ArticyObject byName = database.getObjectByTechnicalName(s, ArticyObject.class);
        if (byName != null) {
            return byName;
        }
        try {
            return database.getObject(Long.parseLong(s), ArticyObject.class);
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    private static ArticyObject asArticyObject(Object o) {
        return o instanceof ArticyObject ? (ArticyObject) o : null;
    }

    // --- property access ---

    public Object getProp(Object obj, Object property) {
        if (overridden("getProp")) {
            return provider.invokeCustomMethod("getProp", obj, property);
        }
        ArticyObject ao = resolveObject(obj);
        if (ao == null || property == null) {
            return null;
        }
        String path = property.toString();
        ObjectPropertyShadow shadow = ctx != null ? ctx.getObjectShadow() : null;
        if (shadow != null) {
            return shadow.getProperty(ao, path);
        }
        return ao.getProperty(path);
    }

    public Object setProp(Object obj, Object property, Object value) {
        if (overridden("setProp")) {
            return provider.invokeCustomMethod("setProp", obj, property, value);
        }
        enforceWritable("setProp");
        ArticyObject ao = resolveObject(obj);
        if (ao == null || property == null) {
            return null;
        }
        String path = property.toString();
        ObjectPropertyShadow shadow = ctx != null ? ctx.getObjectShadow() : null;
        if (shadow != null) {
            shadow.setOverlay(ao, path, value);
        } else {
            ao.setProperty(path, value);
        }
        return value;
    }

    public Object incrementProp(Object obj, Object property) {
        return incrementProp(obj, property, Integer.valueOf(1));
    }

    public Object incrementProp(Object obj, Object property, Object amount) {
        if (overridden("incrementProp")) {
            return provider.invokeCustomMethod("incrementProp", obj, property, amount);
        }
        enforceWritable("incrementProp");
        return adjustProp(obj, property, toDouble(amount, 1));
    }

    public Object decrementProp(Object obj, Object property) {
        return decrementProp(obj, property, Integer.valueOf(1));
    }

    public Object decrementProp(Object obj, Object property, Object amount) {
        if (overridden("decrementProp")) {
            return provider.invokeCustomMethod("decrementProp", obj, property, amount);
        }
        enforceWritable("decrementProp");
        return adjustProp(obj, property, -toDouble(amount, 1));
    }

    private Object adjustProp(Object obj, Object property, double delta) {
        ArticyObject ao = resolveObject(obj);
        if (ao == null || property == null) {
            return null;
        }
        String path = property.toString();
        ObjectPropertyShadow shadow = ctx != null ? ctx.getObjectShadow() : null;
        Object current = shadow != null ? shadow.getProperty(ao, path) : ao.getProperty(path);
        double base = toDouble(current, 0);
        double result = base + delta;

        final Object toWrite;
        if (current instanceof Double || current instanceof Float) {
            toWrite = Double.valueOf(result);
        } else if (current instanceof Long) {
            toWrite = Long.valueOf((long) result);
        } else if (current instanceof Integer || current instanceof Short || current instanceof Byte) {
            toWrite = Integer.valueOf((int) result);
        } else {
            boolean whole = (result == Math.rint(result));
            toWrite = whole ? (Object) Integer.valueOf((int) result) : (Object) Double.valueOf(result);
        }

        if (shadow != null) {
            shadow.setOverlay(ao, path, toWrite);
        } else {
            ao.setProperty(path, toWrite);
        }
        return toWrite;
    }

    // --- ranges ---

    public boolean isInRange(Object value, Object lower, Object upper) {
        if (overridden("isInRange")) {
            return truthy(provider.invokeCustomMethod("isInRange", value, lower, upper));
        }
        if (value == null) {
            return false;
        }
        if (isNumeric(value) && isNumeric(lower) && isNumeric(upper)) {
            double v = toDouble(value, 0);
            return v >= toDouble(lower, 0) && v <= toDouble(upper, 0);
        }
        String v = value.toString();
        String lo = lower == null ? "" : lower.toString();
        String hi = upper == null ? "" : upper.toString();
        return v.compareTo(lo) >= 0 && v.compareTo(hi) <= 0;
    }

    public boolean isPropInRange(Object obj, Object property, Object lower, Object upper) {
        if (overridden("isPropInRange")) {
            return truthy(provider.invokeCustomMethod("isPropInRange", obj, property, lower, upper));
        }
        ArticyObject ao = resolveObject(obj);
        if (ao == null || property == null) {
            return false;
        }
        String path = property.toString();
        ObjectPropertyShadow shadow = ctx != null ? ctx.getObjectShadow() : null;
        Object val = shadow != null ? shadow.getProperty(ao, path) : ao.getProperty(path);
        return isInRange(val, lower, upper);
    }

    // --- seen counters ---

    public int getSeenCounter() {
        if (overridden("getSeenCounter")) {
            return (int) toDouble(provider.invokeCustomMethod("getSeenCounter"), 0);
        }
        return seenFor(ctx != null ? ctx.getSelf() : null);
    }

    public int getSeenCounter(Object obj) {
        if (overridden("getSeenCounter")) {
            return (int) toDouble(provider.invokeCustomMethod("getSeenCounter", obj), 0);
        }
        return seenFor(resolveObject(obj));
    }

    public int setSeenCounter(Object obj, Object value) {
        if (overridden("setSeenCounter")) {
            return (int) toDouble(provider.invokeCustomMethod("setSeenCounter", obj, value), 0);
        }
        enforceWritable("setSeenCounter");
        ArticyObject ao = resolveObject(obj);
        int n = Math.max(0, (int) toDouble(value, 0));
        if (ao != null && seenCounters != null) {
            seenCounters.set(ao.getId(), n);
            if (ctx != null && ctx.getSelf() != null && ao.getId() == ctx.getSelf().getId()) {
                seenCounterMutated = true;
            }
        }
        return n;
    }

    public int setSeenCounter(Object value) {
        if (overridden("setSeenCounter")) {
            return (int) toDouble(provider.invokeCustomMethod("setSeenCounter", value), 0);
        }
        enforceWritable("setSeenCounter");
        ArticyObject self = ctx != null ? ctx.getSelf() : null;
        int n = Math.max(0, (int) toDouble(value, 0));
        if (self != null && seenCounters != null) {
            seenCounters.set(self.getId(), n);
            seenCounterMutated = true;
        }
        return n;
    }

    public void resetAllSeenCounters() {
        if (overridden("resetAllSeenCounters")) {
            provider.invokeCustomMethod("resetAllSeenCounters");
            return;
        }
        enforceWritable("resetAllSeenCounters");
        if (seenCounters != null) {
            seenCounters.resetAll();
            seenCounterMutated = true;
        }
    }

    /** Live read of {@code unseen} pseudo-variable. */
    public boolean isUnseen() {
        if (seenCounterMutated) {
            return getSeenCounter() == 0;
        }
        return ctx != null ? ctx.isUnseen() : true;
    }

    /** Live read of {@code seen} pseudo-variable. */
    public boolean isSeen() {
        return !isUnseen();
    }

    // --- prefix / postfix increment and decrement helpers ---

    public Object preInc(Map<String, Object> map, String key) {
        return incDecMap(map, key, 1, true);
    }

    public Object postInc(Map<String, Object> map, String key) {
        return incDecMap(map, key, 1, false);
    }

    public Object preDec(Map<String, Object> map, String key) {
        return incDecMap(map, key, -1, true);
    }

    public Object postDec(Map<String, Object> map, String key) {
        return incDecMap(map, key, -1, false);
    }

    private Object incDecMap(Map<String, Object> map, String key, int delta, boolean prefix) {
        if (map == null || key == null) {
            return null;
        }
        enforceWritable(delta >= 0 ? "++" : "--");
        Object old = map.get(key);
        final Object updated;
        if (old instanceof Double || old instanceof Float) {
            updated = Double.valueOf(((Number) old).doubleValue() + delta);
        } else if (old instanceof Long) {
            updated = Long.valueOf(((Long) old).longValue() + delta);
        } else if (old instanceof Integer || old instanceof Short || old instanceof Byte) {
            updated = Integer.valueOf(((Number) old).intValue() + delta);
        } else {
            double next = toDouble(old, 0) + delta;
            updated = (next == Math.rint(next))
                    ? (Object) Integer.valueOf((int) next)
                    : (Object) Double.valueOf(next);
        }
        map.put(key, updated);
        return prefix ? updated : (old != null ? old : Integer.valueOf(0));
    }

    public int preIncSeen() {
        return setSeenCounter(getSeenCounter() + 1);
    }

    public int postIncSeen() {
        int old = getSeenCounter();
        setSeenCounter(old + 1);
        return old;
    }

    public int preDecSeen() {
        return setSeenCounter(getSeenCounter() - 1);
    }

    public int postDecSeen() {
        int old = getSeenCounter();
        setSeenCounter(old - 1);
        return old;
    }

    private int seenFor(ArticyObject o) {
        if (o == null || seenCounters == null) {
            return 0;
        }
        return seenCounters.get(o.getId());
    }

    // --- visit helpers ---

    public boolean once() {
        if (overridden("once")) {
            return truthy(provider.invokeCustomMethod("once"));
        }
        return seenFor(ctx != null ? ctx.getSelf() : null) == 0;
    }

    public boolean limit(Object n) {
        if (overridden("limit")) {
            return truthy(provider.invokeCustomMethod("limit", n));
        }
        return seenFor(ctx != null ? ctx.getSelf() : null) < (int) toDouble(n, 0);
    }

    // --- randomness ---

    public int random(Object upper) {
        if (overridden("random")) {
            return (int) toDouble(provider.invokeCustomMethod("random", upper), 0);
        }
        return randomInclusive(0, (int) toDouble(upper, 0));
    }

    public int random(Object lower, Object upper) {
        if (overridden("random")) {
            return (int) toDouble(provider.invokeCustomMethod("random", lower, upper), 0);
        }
        return randomInclusive((int) toDouble(lower, 0), (int) toDouble(upper, 0));
    }

    private int randomInclusive(int lo, int hi) {
        Random rng = this.random != null ? this.random : ThreadLocalRandom.current();
        long loL = lo;
        long hiL = hi;
        if (hiL < loL) {
            long t = loL;
            loL = hiL;
            hiL = t;
        }
        long span = hiL - loL + 1L;
        long offset;
        if (span <= Integer.MAX_VALUE) {
            offset = rng.nextInt((int) span);
        } else {
            long bits;
            long val;
            do {
                bits = rng.nextLong() & Long.MAX_VALUE;
                val = bits % span;
            } while (bits - val + (span - 1L) < 0L);
            offset = val;
        }
        return (int) (loL + offset);
    }

    // --- output ---

    public void print(Object... args) {
        if (overridden("print")) {
            provider.invokeCustomMethod("print", args);
            return;
        }
        if (vars != null && vars.isInShadowState()) {
            return; // suppress console spam during forecasting
        }
        System.out.println("[Articy] " + formatPrintArgs(args));
    }

    static String formatPrintArgs(Object... args) {
        if (args == null || args.length == 0) {
            return "";
        }
        if (args.length > 1 && args[0] instanceof String) {
            String fmt = (String) args[0];
            Matcher m = FORMAT_PLACEHOLDER.matcher(fmt);
            boolean matched = false;
            StringBuffer sb = new StringBuffer();
            while (m.find()) {
                int idx = Integer.parseInt(m.group(1));
                if (idx >= 0 && idx + 1 < args.length) {
                    matched = true;
                    m.appendReplacement(sb, Matcher.quoteReplacement(String.valueOf(args[idx + 1])));
                }
            }
            if (matched) {
                m.appendTail(sb);
                return sb.toString();
            }
        }
        StringBuilder sb = new StringBuilder();
        for (Object a : args) {
            sb.append(a);
        }
        return sb.toString();
    }

    // --- fallback ---

    public boolean fallback() {
        if (ctx != null) {
            ctx.setFallbackRequested(true);
            return ctx.isFallbackMode();
        }
        return false;
    }

    /**
     * {@code fallback(branchingPointRef)} — asks whether the referenced branching point should take
     * its fallback branch.
     *
     * <p>When the argument is null or names the branching point currently being explored, this is
     * identical to {@link #fallback()}. When an explicit non-null argument fails to resolve to any
     * object in the database, this returns {@code false}. When it names a <em>different</em> node,
     * the question is answered against that node instead: the fallback applies exactly when that
     * branching point has no valid, non-fallback branch of its own.
     */
    public boolean fallback(Object obj) {
        if (ctx == null) {
            return false;
        }
        if (obj == null) {
            return fallback();
        }
        ArticyObject target = getObj(obj);
        if (target == null) {
            return false;
        }
        ArticyObject current = ctx.getBranchingPoint();
        if (current == null || target.getId() == current.getId()) {
            return fallback();
        }
        ScriptContext.IFallbackResolver resolver = ctx.getFallbackResolver();
        if (resolver == null) {
            return fallback();
        }
        ctx.setFallbackRequested(true);
        return !resolver.hasValidNonFallbackBranch(target);
    }

    // --- numeric normalisation ---

    private static boolean isNumeric(Object o) {
        if (o instanceof Number) {
            return true;
        }
        if (o instanceof String) {
            try {
                Double.parseDouble(((String) o).trim());
                return true;
            } catch (NumberFormatException e) {
                return false;
            }
        }
        return false;
    }

    private static double toDouble(Object o, double def) {
        if (o instanceof Number) {
            return ((Number) o).doubleValue();
        }
        if (o instanceof Boolean) {
            return ((Boolean) o) ? 1 : 0;
        }
        if (o instanceof String) {
            try {
                return Double.parseDouble(((String) o).trim());
            } catch (NumberFormatException e) {
                return def;
            }
        }
        return def;
    }

    private static boolean truthy(Object o) {
        if (o instanceof Boolean) {
            return (Boolean) o;
        }
        if (o instanceof Number) {
            return ((Number) o).doubleValue() != 0;
        }
        return o != null;
    }
}
