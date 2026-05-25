package com.articy.runtime.logic;

import org.apache.commons.jexl3.*;
import org.apache.commons.jexl3.introspection.JexlPermissions;
import java.util.HashMap;
import java.util.Map;

/**
 * Evaluates Articy Expresso scripts (conditions and instructions).
 * Uses JEXL as the underlying expression engine.
 */
public class ExpressoEngine {
    private final JexlEngine jexl;

    // Reserved JEXL/Java keywords that must NOT be treated as custom method calls.
    private static final String RESERVED_WORDS =
            "(?:if|while|for|else|switch|return|true|false|null|new|var|function)";
    // Valid Articy/Java identifier (first char letter/underscore, rest alphanumeric/underscore).
    private static final String IDENTIFIER = "[a-zA-Z_][a-zA-Z0-9_]*";

    public ExpressoEngine(IScriptMethodProvider provider) {
        JexlBuilder builder = new JexlBuilder()
                .cache(512)
                .strict(true)
                .silent(false)
                .permissions(JexlPermissions.UNRESTRICTED);

        if (provider != null) {
            Map<String, Object> namespaces = new HashMap<>();
            namespaces.put(null, provider);
            namespaces.put("articy", provider);
            builder.namespaces(namespaces);
        }

        this.jexl = builder.create();
    }

    /**
     * Evaluates a script as a boolean condition.
     * Returns {@code true} if the script produces a {@code null} result (side-effect-only
     * instruction on an input pin — treated as an unconditional pass-through).
     * Logs a warning if the script returns a non-null, non-Boolean value.
     */
    public boolean evaluateCondition(String script, ArticyVariableManager vars, IScriptMethodProvider provider) {
        if (script == null || script.trim().isEmpty()) {
            return true;
        }
        if (provider != null) {
            provider.setVariableContext(vars);
        }
        JexlScript s = jexl.createScript(preprocess(script));
        JexlContext context = createContext(vars, provider);
        Object result = s.execute(context);
        if (result instanceof Boolean) {
            return (Boolean) result;
        }
        if (result != null) {
            // A non-null, non-Boolean result is a designer script error — warn but pass through.
            System.err.println("[ArticyRuntime] WARNING: Condition script did not return a Boolean: \""
                    + script + "\" → " + result.getClass().getSimpleName()
                    + "(" + result + "). Treating as true.");
        }
        // null → side-effect-only script (e.g. instruction on an input pin) — unconditional pass.
        return true;
    }

    /**
     * Executes a script as an instruction (side effects only).
     */
    public void executeInstruction(String script, ArticyVariableManager vars, IScriptMethodProvider provider) {
        if (script == null || script.trim().isEmpty()) {
            return;
        }
        if (provider != null) {
            provider.setVariableContext(vars);
        }
        JexlScript s = jexl.createScript(preprocess(script));
        JexlContext context = createContext(vars, provider);
        s.execute(context);
    }

    /**
     * Preprocesses an Articy Expresso script into valid JEXL syntax.
     *
     * <p>Transformations applied in order:
     * <ol>
     *   <li>Pre-increment/decrement: {@code ++var} / {@code --var} → {@code var = var ± 1}
     *   <li>Post-increment/decrement: {@code var++} / {@code var--} → {@code var = var ± 1}
     *   <li>Zero-argument custom calls: {@code func()} → {@code articy.invokeCustomMethod('func')}
     *   <li>With-argument custom calls: {@code func(args)} → {@code articy.invokeCustomMethod('func', args)}
     * </ol>
     *
     * <p>The negative lookbehind {@code (?<![a-zA-Z0-9_.])} ensures that method calls already
     * qualified with a namespace (e.g. {@code articy.func()}) or object property chains
     * (e.g. {@code obj.func()}) are never double-transformed. Zero-arg calls are handled before
     * with-arg calls so that {@code func()} produces valid JEXL without a trailing comma.
     */
    private String preprocess(String script) {
        if (script == null) return null;

        // 1. Pre-increment / pre-decrement  (must precede post- to avoid double-transform)
        String processed = script.replaceAll("\\+\\+(" + IDENTIFIER + ")", "$1 = $1 + 1");
        processed = processed.replaceAll("--(" + IDENTIFIER + ")", "$1 = $1 - 1");

        // 2. Post-increment / post-decrement
        processed = processed.replaceAll("(" + IDENTIFIER + ")\\s*\\+\\+", "$1 = $1 + 1");
        processed = processed.replaceAll("(" + IDENTIFIER + ")\\s*--", "$1 = $1 - 1");

        // 3. Zero-argument custom calls: funcName() → articy.invokeCustomMethod('funcName')
        //    Lookbehind (?<![a-zA-Z0-9_.]) prevents rewriting obj.method() or already-namespaced
        //    articy.method() calls (the dot immediately before the name blocks the match).
        processed = processed.replaceAll(
                "(?<![a-zA-Z0-9_.])\\b(?!" + RESERVED_WORDS + "\\b)(" + IDENTIFIER + ")\\s*\\(\\s*\\)",
                "articy.invokeCustomMethod('$1')"
        );

        // 4. With-argument custom calls: funcName(args → articy.invokeCustomMethod('funcName', args
        //    Runs after step 3 so zero-arg cases are already eliminated.
        processed = processed.replaceAll(
                "(?<![a-zA-Z0-9_.])\\b(?!" + RESERVED_WORDS + "\\b)(" + IDENTIFIER + ")\\s*\\(",
                "articy.invokeCustomMethod('$1', "
        );

        return processed;
    }

    private JexlContext createContext(ArticyVariableManager vars, final IScriptMethodProvider provider) {
        class ArticyContext extends MapContext implements JexlContext.NamespaceResolver {
            @Override
            public Object resolveNamespace(String name) {
                if (name == null || "articy".equals(name)) {
                    return provider;
                }
                return null;
            }
        }

        ArticyContext context = new ArticyContext();
        for (Map.Entry<String, Map<String, Object>> entry : vars.getVariableSets().entrySet()) {
            context.set(entry.getKey(), entry.getValue());
        }

        context.set("unseen", true);

        if (provider != null) {
            context.set("articy", provider);
        }
        return context;
    }
}
