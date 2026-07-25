package com.articy.runtime.logic;

/**
 * Interface for providing custom methods to the Expresso script engine.
 *
 * <h2>Shadow-state and side effects</h2>
 * <p>The runtime performs <em>shadow-state branch forecasting</em> before presenting choices to
 * the host application. During forecasting, custom methods may be called to evaluate conditions.
 * Implementations <strong>must</strong> override {@link #isShadowState()} to return {@code true}
 * when in a forecasting context; otherwise real side effects (audio, achievements, item grants,
 * etc.) will fire incorrectly during branch evaluation.
 *
 * <p>The recommended pattern is to store the context supplied by {@link #setVariableContext}
 * and delegate to it:
 * <pre>{@code
 *   private ArticyVariableManager context;
 *
 *   {@literal @}Override
 *   public void setVariableContext(ArticyVariableManager vars) { this.context = vars; }
 *
 *   {@literal @}Override
 *   public boolean isShadowState() { return context != null && context.isInShadowState(); }
 * }</pre>
 */
public interface IScriptMethodProvider {
    /**
     * Synchronously invoked when the Expresso evaluation engine attempts to execute a method
     * not native to the standard Articy specification.
     *
     * @param name The literal method name invoked in the script (e.g. {@code "GrantItem"}).
     * @param args The dynamic arguments passed from the script payload.
     * @return The result to return to JEXL ({@code null} for void operations).
     */
    Object invokeCustomMethod(String name, Object... args);

    /**
     * Called by the engine immediately before executing any script, supplying the variable
     * context that is active for this evaluation (either the master state or a shadow clone).
     * Implementations should store this reference and use it in {@link #isShadowState()}.
     */
    void setVariableContext(ArticyVariableManager vars);

    /**
     * Returns {@code true} if the engine is currently performing shadow-state branch
     * forecasting. When {@code true}, implementations <em>must</em> suppress all real-world
     * side effects (audio, UI changes, achievement unlocks, etc.).
     *
     * <p><strong>Warning:</strong> the default implementation always returns {@code false},
     * meaning side effects will fire during forecasting if this method is not overridden.
     * Always override this method by delegating to the context supplied by
     * {@link #setVariableContext}: {@code return context != null && context.isInShadowState();}
     */
    default boolean isShadowState() {
        return false;
    }

    /**
     * Returns {@code true} to take over a built-in Expresso function name
     * (e.g. {@code print}, {@code random}, {@code getObj}, {@code getProp}, {@code getSeenCounter}).
     *
     * <p>Defaults to {@code false}, so the runtime's built-in implementation wins and the host is
     * only consulted for genuinely unknown method names. Hosts that previously registered their own
     * implementation of a now-built-in name (most commonly {@code print}) <strong>must</strong>
     * override this method to return {@code true} for that name to preserve the old behaviour; the
     * engine will then route the call to {@link #invokeCustomMethod(String, Object...)}.
     *
     * @param name the built-in function name being dispatched.
     * @return {@code true} to divert the call to {@link #invokeCustomMethod(String, Object...)}.
     */
    default boolean overridesBuiltin(String name) {
        return false;
    }
}
